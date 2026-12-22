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
    /** The last [UNDO_DEPTH] marks taken here as (seq, elapsed time), oldest first, for [onUndoLast]. */
    private val recent = java.util.ArrayDeque<Taken>()
    /** [sent] = a send accepted it (the phone may have it); false = it never left the glasses. */
    private class Taken(val seq: Long, val at: Long, val epoch: String?, val photo: Boolean, var sent: Boolean = false)
    /** Every send of a mark and every undo decision hold this, so a flush on the bridge thread cannot send a mark that an undo is just removing from the outbox. */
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
        if (track) current = m.seq
        synchronized(recent) { recent.addLast(Taken(m.seq, elapsed(), m.epoch, m.photo)); while (recent.size > UNDO_DEPTH) recent.removeFirst() }
        cue.show(MarkCue.MARKED)
        trySend(m)
        if (photoEnabled) startPhoto(m)
        return m.seq
    }

    /** Double-tap while recording: undo this listen's mark (once). */
    fun onUndo() {
        val seq = current ?: return
        current = null
        worker(Runnable { undo(synchronized(recent) { recent.firstOrNull { it.seq == seq } } ?: Taken(seq, 0, null, photo = false, sent = true)) })
    }

    /**
     * The UNDO_MARK gesture (v1.31): undoes the most recent mark TAKEN ON THESE GLASSES (a tap or the MARK gesture; never a phone or voice mark, which never enter [recent]) within [UNDO_WINDOW_MS],
     * with the same effect as [onUndo]. A press pops one mark, so a second press undoes the previous one if it is still inside the window and not already undone. Nothing to undo = a short cue, no change.
     * Wire note: a NEW phone with OLD glasses maps this gesture to NONE in the legacy field, so an old build falls back to its default for it (a Tap then does Ask); phone and glasses must be updated together.
     * The list is memory only: a process restart forgets it (nothing is undone by mistake; the Marks list on the phone still can).
     */
    fun onUndoLast() = worker(Runnable { undoLast() })

    private fun undoLast() = synchronized(sendLock) { // the pick and the undo are one step: a flush cannot mark it sent in between
        val taken = synchronized(recent) {
            val last = recent.lastOrNull()
            if (last == null || elapsed() - last.at > UNDO_WINDOW_MS) null else { recent.removeLast(); last }
        }
        if (taken == null) { cue.show(MarkCue.NOTHING_TO_UNDO); return@synchronized }
        if (current == taken.seq) current = null
        undo(taken)
    }

    private fun undo(t: Taken) = synchronized(sendLock) {
        synchronized(recent) { recent.removeAll { it.seq == t.seq } }
        // never delivered (the link was down since it was taken): drop it from the outbox instead, so no ghost mark reaches the phone later
        if (!t.sent && outbox.all().any { it.seq == t.seq && it.undo == null }) {
            if (!outbox.remove(t.seq)) return@synchronized undoFailed(t) // the store refused the write: nothing changed (the photo is kept), a second press retries
            if (!t.photo) { cancelPhoto(t); cue.show(MarkCue.UNDONE); return@synchronized }
            // a photo upload is separate from pc_mark and may have reached the phone: the undo below tells it the seq
        }
        cancelPhoto(t) // by the epoch kept here: an ACK of the mark does not lose the buffered photo
        val m = try { outbox.record(wallClock(), elapsed(), bootCount(), listen = false, undo = t.seq) } catch (e: Exception) { return@synchronized undoFailed(t) }
        val out = trySend(m)
        // the undo is neither stored nor sent: a restart would lose it and the phone may keep the mark
        if (!out && !outbox.lastWriteOk) return@synchronized undoFailed(t)
        cue.show(MarkCue.UNDONE)
    }

    private fun undoFailed(t: Taken) {
        synchronized(recent) { recent.addLast(t) }
        cue.show(MarkCue.UNDO_FAILED, MarkCue.ERROR_MS)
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
        if (ok && m.undo == null) synchronized(recent) { recent.firstOrNull { it.seq == m.seq }?.sent = true }
        ok
    }

    companion object { const val UNDO_WINDOW_MS = 300_000L; const val UNDO_DEPTH = 5; private const val MAX_IN_FLIGHT = 3; private const val CONSUMED_MS = 600_000L; private const val MAX_CONSUMED = 64 }
}
