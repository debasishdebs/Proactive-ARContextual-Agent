package com.rokid.context.glasses.mark

import com.rokid.context.core.model.MarkMessage
import com.rokid.context.core.model.MarkPhotoReason
import com.rokid.context.core.model.MarkPhotoResult
import com.rokid.context.core.model.MarkRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** The wearer's feedback for a mark, local and never waiting for the phone: a corner "✓" for 600 ms, or "mark undone" on undo. */
class MarkCue(private val scope: CoroutineScope, private val durationMs: Long = DURATION_MS) {
    private val _text = MutableStateFlow<String?>(null)
    val text: StateFlow<String?> = _text
    private var generation = 0L

    fun show(text: String, forMs: Long = durationMs) {
        val g = synchronized(this) { _text.value = text; ++generation }
        scope.launch { delay(forMs); synchronized(this@MarkCue) { if (generation == g) _text.value = null } }
    }

    companion object {
        const val DURATION_MS = 600L; const val MARKED = "✓"; const val UNDONE = "mark undone"
        /** The UNDO_MARK gesture found no mark of these glasses within the window (12 characters: the corner holds 14). */
        const val NOTHING_TO_UNDO = "none to undo"
        /** The undo could not be stored (11 characters); nothing changed and a second press retries. */
        const val UNDO_FAILED = "undo failed"
        /** v0.9.6 slice C: the photo of the mark was taken (one short confirm, after the check). */
        const val PHOTO_OK = "photo ✓"
        /** The error line stays long enough to read (one line, once per mark). */
        const val ERROR_MS = 2_500L
        /** One short line per reason token (never more than 14 characters: it sits in a corner of the display). */
        fun errorText(reason: String): String = when (reason) {
            MarkPhotoReason.CAMERA_BUSY -> "no photo: busy"
            MarkPhotoReason.HEAT -> "no photo: warm"
            MarkPhotoReason.NOT_STORED -> "no photo: full"
            MarkPhotoReason.PAUSE_ZONE -> "zone: no photo"
            else -> "no photo"
        }
    }
}

/**
 * Slice 3a Task 30 (design §4.3): a D-pad tap while our app is in the foreground takes a mark, then the normal push-to-talk goes on.
 * The mark is queued (persisted) first, sent if the link is up, and the cue shows at once. A double-tap while that listen is recording
 * undoes its mark ([onUndo]); once the listen is finished or cancelled the mark is final.
 *
 * **v0.9.6 slice C: a mark touches capture** (this supersedes slice 3a's S45 "a mark never touches capture"). With a [photo] runner the mark says
 * `photo = true` and ONE photo job is started for it (a tap and a voice mark are the same tap): the camera is opened explicitly, even when capture is
 * paused or the battery policy would stop it (see [MarkPhotoCapture] for the bound). The tap never waits for it; the wearer sees one short confirm, or
 * one short error line, and a failure is reported to the phone (`pc_mark_photo`, best effort: a lost report is the phone's photo timeout). At most
 * [MAX_IN_FLIGHT] photos run at once (rapid taps cannot hold the camera). Undoing the mark cancels its photo and throws away an undelivered one.
 */
class MarkTap(
    private val outbox: MarkOutbox,
    private val cue: MarkCue,
    private val send: (MarkMessage) -> Boolean,
    private val enabled: () -> Boolean,
    private val wallClock: () -> Long,
    private val elapsed: () -> Long,
    private val bootCount: () -> Int,
    /** Takes the photo of a mark; null = this build cannot (the mark then does not promise one). */
    private val photo: MarkPhotoRunner? = null,
    /** Where the photo jobs run (never the main thread of the tap). */
    private val scope: CoroutineScope? = null,
    /** Best-effort `pc_mark_photo`: false = it could not be sent now. */
    private val sendPhotoResult: (MarkPhotoResult) -> Boolean = { false },
    /** Where the undo work runs: the gesture handler returns at once (the undo waits for a flush on this worker, never on the UI thread). Default = inline (tests). */
    private val worker: (Runnable) -> Unit = { it.run() },
) {
    @Volatile private var current: Long? = null
    private val jobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    /** The last [UNDO_DEPTH] marks taken here, oldest first, for [onUndoLast]. A mark enters only when it is completely made (sent or queued, photo job registered); guarded by [undoLock]. */
    private val recent = java.util.ArrayDeque<Taken>()
    /** A mark chosen for undo: a plain value handed to the worker. [assumeSent] = no record of its send (it left the list): treat the phone as knowing it. */
    private class Taken(val seq: Long, val at: Long, val epoch: String?, val photo: Boolean, val assumeSent: Boolean = false)
    /** Guards [recent], [popped] and [stopped] only; held for a few instructions, never across I/O or a send, so a gesture never waits on it. */
    private val undoLock = Any()
    /** Seqs handed out for undo (a second undo of the same mark, by gesture or by a listen-cancel, finds it here and does nothing); pruned with [sentSeqs]. Guarded by [undoLock]. */
    private val popped = HashSet<Long>()
    private var stopped = false
    /** Seqs a send accepted (the phone may have them); a mark not in here never left the glasses. Written under [sendLock]. */
    private val sentSeqs = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    /** Every send of a mark and every undo's outbox work hold this, so a flush on the bridge thread cannot send a mark that an undo is just removing from the outbox. Never taken by a gesture thread. */
    private val sendLock = Any()
    private val photoEnabled get() = photo != null && scope != null
    /** Photo jobs holding a slot (a wearer mark and a phone request share it). A slot is reserved atomically BEFORE the job exists and released when the job completes, however it ends, so two entry points can never both see "one free". */
    private val inFlight = java.util.concurrent.atomic.AtomicInteger(0)

    private fun reserveSlot(): Boolean {
        while (true) {
            val n = inFlight.get()
            if (n >= MAX_IN_FLIGHT) return false
            if (inFlight.compareAndSet(n, n + 1)) return true
        }
    }

    /** Takes the mark now; [listen] = a push-to-talk is about to start. Returns its seq, or null (setting off). Never throws. */
    fun onTap(listen: Boolean): Long? = take(listen, track = true)

    /**
     * The MARK gesture (v1.27): a mark and its one photo now, with the microphone closed. It is not tied to a listen (nothing to undo by double-tap: a wearer undoes it from the Marks list on the phone), so it never
     * becomes [current] and cannot disturb the mark of a listen in progress. Extension point: a later audio clip would be started here, next to the photo job.
     */
    fun onMark(): Long? = take(listen = false, track = false)

    private fun take(listen: Boolean, track: Boolean): Long? {
        if (!enabled()) return null
        val m = try { outbox.record(wallClock(), elapsed(), bootCount(), listen, photo = photoEnabled) } catch (e: Exception) { return null }
        cue.show(MarkCue.MARKED)
        trySend(m)
        if (photoEnabled) startPhoto(m)
        // published last: an undo can only pick a mark that is completely made
        synchronized(undoLock) {
            recent.addLast(Taken(m.seq, elapsed(), m.epoch, m.photo)); while (recent.size > UNDO_DEPTH) recent.removeFirst()
            val floor = m.seq - PRUNE_SEQS; popped.removeAll { it < floor }; sentSeqs.removeAll { it < floor }
            if (track) current = m.seq
        }
        return m.seq
    }

    /** Double-tap while recording: undo this listen's mark (once; the same mark is never undone twice, by this or by [onUndoLast]). */
    fun onUndo() {
        val t = synchronized(undoLock) {
            val seq = current ?: return
            current = null
            if (seq in popped) return
            pop { it.seq == seq } ?: Taken(seq, 0, null, photo = false, assumeSent = true).also { popped += seq }
        }
        dispatch(t)
    }

    /**
     * The UNDO_MARK gesture (v1.31): undoes the most recent mark TAKEN ON THESE GLASSES (a tap or the MARK gesture; never a phone or voice mark, which never enter [recent]) within [UNDO_WINDOW_MS],
     * with the same effect as [onUndo]. The target is chosen HERE, on the gesture thread, in a few instructions: a press pops one mark, so a second press undoes the previous one if it is still inside the window and
     * not already undone, and a mark taken after the press can never be its target. The work then runs on the worker. Nothing to undo = a short cue, no change.
     * Wire note: a NEW phone with OLD glasses maps this gesture to NONE in the legacy field, so an old build falls back to its default for it (a Tap then does Ask); phone and glasses must be updated together.
     * The list is memory only: a process restart forgets it (nothing is undone by mistake; the Marks list on the phone still can).
     */
    fun onUndoLast() {
        val t = synchronized(undoLock) {
            val last = recent.lastOrNull()
            if (last == null || elapsed() - last.at > UNDO_WINDOW_MS) null else pop { it === last }
        }
        if (t == null) { cue.show(MarkCue.NOTHING_TO_UNDO); return }
        dispatch(t)
    }

    /** Removes the first matching entry of [recent] and records it as handed out. Caller holds [undoLock]. */
    private fun pop(match: (Taken) -> Boolean): Taken? = recent.firstOrNull(match)?.also { recent.remove(it); popped += it.seq; if (current == it.seq) current = null }

    private fun pushBack(t: Taken) = synchronized(undoLock) { popped -= t.seq; recent.addLast(t); while (recent.size > UNDO_DEPTH) recent.removeFirst() }

    private fun fail(t: Taken) { pushBack(t); cue.show(MarkCue.UNDO_FAILED, MarkCue.ERROR_MS) }

    /** Hands [t] to the worker; a worker that is gone or refuses it leaves the mark undoable again. */
    private fun dispatch(t: Taken) {
        try { worker(Runnable { run(t) }) } catch (e: Exception) { fail(t) }
    }

    /** Ends the undo for good (the runtime is being reset): tasks already queued do nothing. */
    fun stop() { synchronized(undoLock) { stopped = true } }

    private fun run(t: Taken) {
        if (synchronized(undoLock) { stopped }) return
        try { undo(t) } catch (e: Exception) { fail(t) } // never silently dead: the wearer is told and can press again
    }

    /**
     * The worker's part. Order: (1) the undo INTENT (`undo=seq`) is persisted in the outbox first; if that write fails nothing changed, the cue says so and the mark is undoable again. (2) A mark that never left the
     * glasses is then removed from the outbox so it is not sent; if that removal fails, both stay consistent: the mark is sent first and the undo after it (outbox order), so the phone ends with the mark undone, and a
     * restart still delivers the undo from the outbox. (3) The photo is cancelled and an undelivered one discarded (by the epoch kept here, so an ACK of the mark does not lose it). (4) The undo is sent if the link is up.
     */
    private fun undo(t: Taken) = synchronized(sendLock) {
        val m = outbox.record(wallClock(), elapsed(), bootCount(), listen = false, undo = t.seq)
        if (!outbox.lastWriteOk) { outbox.forget(m); return@synchronized fail(t) }
        if (!(t.assumeSent || t.seq in sentSeqs)) outbox.remove(t.seq)
        cancelPhoto(t)
        trySend(m)
        cue.show(MarkCue.UNDONE)
    }

    /** The listen ended (sent, auto-ended or cancelled): its mark is final. */
    fun onListenFinished() { current = null }

    /** Session open or hello: re-send what the phone has not acked (at most one burst), whatever its age up to 24 h. */
    fun flush() { synchronized(sendLock) { for (m in outbox.pending()) if (!trySend(m)) break } }

    /** Admitted refs -> when (glasses wall clock). Only admitted refs are stored; kept [CONSUMED_MS], at most [MAX_CONSUMED] (expired first, then the oldest). A replay of an evicted ref is still limited by [arrivals]. */
    private val consumed = LinkedHashMap<String, Long>()
    /** The arrival times of the last [com.rokid.context.core.model.MarkPhotoRequestLimits.PER_MINUTE] well-formed requests, a fixed ring (O(1) memory): the camera opens at most that often per rolling minute. */
    private val arrivals = LongArray(com.rokid.context.core.model.MarkPhotoRequestLimits.PER_MINUTE) { Long.MIN_VALUE / 2 }
    private var arrivalAt = 0
    private val remote = java.util.concurrent.ConcurrentHashMap<String, Job>()
    internal val consumedCount: Int get() = synchronized(consumed) { consumed.size }

    /**
     * The phone asks for the photo of its own mark ([MarkPhotoRequest.ref], `phone:<ms>`): the SAME photo job as a tap mark. The paired, authenticated link is the trust boundary; this is a hard BOUND on abuse by
     * the glasses' OWN clock only: a malformed ref is dropped before any bookkeeping; every well-formed arrival (admitted, refused or a replay) takes a slot in a ring of [PER_MINUTE] arrival times, so at most that
     * many camera opens happen per rolling minute (`rate_limited` beyond); a ref admitted before is ignored for [CONSUMED_MS]; at most [MAX_IN_FLIGHT] run at once (`camera_busy`). Never throws.
     */
    fun onPhoneRequest(r: com.rokid.context.core.model.MarkPhotoRequest) {
        val runner = photo ?: return; val sc = scope ?: return
        val ref = r.ref
        if (!MarkRef.isValid(ref)) return
        val epoch = ref.substringBeforeLast(':'); val seq = ref.substringAfterLast(':').toLongOrNull() ?: return
        val m = MarkMessage(epoch = epoch, seq = seq, atMs = 0, atElapsedMs = 0)
        val now = wallClock()
        val verdict = synchronized(consumed) {
            val limited = now - arrivals[arrivalAt] < 60_000L // the arrival 6 slots ago is still inside the minute
            arrivals[arrivalAt] = now; arrivalAt = (arrivalAt + 1) % arrivals.size
            consumed.entries.removeIf { now - it.value > CONSUMED_MS }
            when {
                limited -> Verdict.RATE
                consumed.containsKey(ref) -> Verdict.IGNORE
                !reserveSlot() -> Verdict.BUSY
                else -> { consumed[ref] = now; while (consumed.size > MAX_CONSUMED) consumed.remove(consumed.keys.first()); Verdict.RUN }
            }
        }
        when (verdict) {
            Verdict.IGNORE -> return
            Verdict.RATE -> { fail(m, MarkPhotoReason.RATE_LIMITED); return }
            Verdict.BUSY -> { fail(m, MarkPhotoReason.CAMERA_BUSY); return }
            Verdict.RUN -> Unit
        }
        val job = try { sc.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val out = try { runner.take(ref) } catch (e: CancellationException) { throw e } catch (e: Exception) { MarkPhotoOutcome.Failed(MarkPhotoReason.NO_FRAME) }
            remote.remove(ref)
            when (out) {
                is MarkPhotoOutcome.Taken -> cue.show(MarkCue.PHOTO_OK)
                is MarkPhotoOutcome.Failed -> fail(m, out.reason)
            }
        } } catch (e: Exception) { inFlight.decrementAndGet(); throw e }
        job.invokeOnCompletion { inFlight.decrementAndGet() }
        remote[ref] = job
        job.start()
    }

    private enum class Verdict { RUN, IGNORE, RATE, BUSY }

    private fun startPhoto(m: MarkMessage) {
        val runner = photo ?: return; val sc = scope ?: return
        val ref = MarkRef.of(m.epoch, m.seq)
        if (!reserveSlot()) { fail(m, MarkPhotoReason.CAMERA_BUSY); return }
        // registered BEFORE it starts: a photo that ends at once (on another thread) must find its entry to remove
        val job = try { sc.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val r = try { runner.take(ref) } catch (e: CancellationException) { throw e } catch (e: Exception) { MarkPhotoOutcome.Failed(MarkPhotoReason.NO_FRAME) }
            jobs.remove(m.seq)
            when (r) {
                is MarkPhotoOutcome.Taken -> cue.show(MarkCue.PHOTO_OK)
                is MarkPhotoOutcome.Failed -> fail(m, r.reason)
            }
        } } catch (e: Exception) { inFlight.decrementAndGet(); throw e }
        job.invokeOnCompletion { inFlight.decrementAndGet() }
        jobs[m.seq] = job
        job.start()
    }

    private fun fail(m: MarkMessage, reason: String) {
        cue.show(MarkCue.errorText(reason), MarkCue.ERROR_MS)
        try { sendPhotoResult(MarkPhotoResult(epoch = m.epoch, seq = m.seq, reason = reason)) } catch (e: Exception) { /* the phone times the photo out */ }
    }

    /** The mark was undone: no photo for it, running or buffered. */
    private fun cancelPhoto(t: Taken) {
        jobs.remove(t.seq)?.cancel()
        val runner = photo ?: return
        val epoch = t.epoch ?: outbox.all().firstOrNull { it.seq == t.seq }?.epoch ?: return
        runner.discard(MarkRef.of(epoch, t.seq))
    }

    private fun trySend(m: MarkMessage): Boolean = synchronized(sendLock) {
        val ok = try { send(m) } catch (e: Exception) { false }
        if (ok && m.undo == null) sentSeqs.add(m.seq)
        ok
    }

    companion object { const val UNDO_WINDOW_MS = 300_000L; const val UNDO_DEPTH = 5; private const val MAX_IN_FLIGHT = 3; private const val PRUNE_SEQS = 200L; private const val CONSUMED_MS = 600_000L; private const val MAX_CONSUMED = 64 }
}
