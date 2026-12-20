package com.rokid.context.phone.mark

import com.rokid.context.core.model.MarkPhotoReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** What the phone's "Mark a moment" is doing. [purpose] is an opaque caller tag (never stored, never logged): it only tells a reusing screen which of its own buttons started this. */
sealed interface PhoneMarkState {
    data object Idle : PhoneMarkState
    /** [remaining] whole seconds until the mark (3, 2, 1); the mark is taken when it reaches zero. */
    data class Counting(val remaining: Int, val purpose: String?) : PhoneMarkState
    /** Zero was reached and the link to the glasses is down: the wearer chooses [PhoneMarkTimer.markAnyway] (no photo) or [PhoneMarkTimer.cancel]. Nothing is queued meanwhile. */
    data class LinkDown(val atMs: Long, val purpose: String?) : PhoneMarkState
    /** The mark is being saved. */
    data class Saving(val purpose: String?) : PhoneMarkState
    data class Done(val result: PhoneMarkResult, val purpose: String?) : PhoneMarkState
}

sealed interface PhoneMarkResult {
    /** The mark is saved. [photoReason] null = the glasses were asked for its photo; else the `MarkPhotoReason` token of why no photo was asked for. */
    data class Marked(val photoReason: String?) : PhoneMarkResult
    data object Failed : PhoneMarkResult
}

/**
 * v1.27: a mark taken from the phone after a short delay, so the wearer can look up at the moment before the glasses capture. One countdown at a time: [start] while another is running is refused (false).
 * The mark's time is the wall clock AT ZERO (not the press). The gates are decided at zero by [photoReason] (null = ask the glasses for the photo; else the reason token, and the mark is saved without a photo request).
 * A link that is down is not a quiet failure: the state stops at [PhoneMarkState.LinkDown] until the wearer chooses; nothing is queued. [cancel] works until zero. The owner of the screen calls [onBackground] /
 * [onForeground] (a countdown still unfinished [backgroundGraceMs] after the app left the screen is cancelled) and [onScreenOff]. Reusable: another screen can call [start] with its own [purpose].
 */
class PhoneMarkTimer(
    private val scope: CoroutineScope,
    private val wallClock: () -> Long,
    /** The photo decision at zero: null = ask the glasses; else a [MarkPhotoReason] token. [MarkPhotoReason.GLASSES_NOT_CONNECTED] = the link is down. */
    private val photoReason: suspend () -> String?,
    /** Saves the mark at [atMs] (production: the one MarkRecorder). Throws when it could not. */
    private val record: suspend (atMs: Long, photoReason: String?) -> Unit,
    private val backgroundGraceMs: Long = BACKGROUND_GRACE_MS,
    private val tickMs: Long = 1_000L,
) {
    private val lock = Any()
    private val _state = MutableStateFlow<PhoneMarkState>(PhoneMarkState.Idle)
    val state: StateFlow<PhoneMarkState> = _state
    private var job: Job? = null
    private var grace: Job? = null

    /** Starts a countdown of [delaySeconds] (0 = now, still through the gates). False = refused: one is already running or waiting for a choice. */
    fun start(delaySeconds: Int, purpose: String? = null): Boolean = synchronized(lock) {
        if (_state.value !is PhoneMarkState.Idle && _state.value !is PhoneMarkState.Done) return false
        val n = delaySeconds.coerceIn(0, MAX_DELAY_SECONDS)
        _state.value = if (n > 0) PhoneMarkState.Counting(n, purpose) else PhoneMarkState.Saving(purpose)
        job = scope.launch { run(n, purpose) }
        true
    }

    private suspend fun run(seconds: Int, purpose: String?) {
        var left = seconds
        while (left > 0) {
            delay(tickMs)
            left--
            if (left > 0) synchronized(lock) { if (_state.value !is PhoneMarkState.Counting) return; _state.value = PhoneMarkState.Counting(left, purpose) }
        }
        val atMs = wallClock() // the time of the mark is the time at ZERO
        val reason = try { photoReason() } catch (e: CancellationException) { throw e } catch (e: Exception) { MarkPhotoReason.NO_FRAME }
        synchronized(lock) {
            if (seconds > 0 && _state.value !is PhoneMarkState.Counting) return // cancelled at the last instant: no mark
            _state.value = if (reason == MarkPhotoReason.GLASSES_NOT_CONNECTED) PhoneMarkState.LinkDown(atMs, purpose) else PhoneMarkState.Saving(purpose)
        }
        if (reason != MarkPhotoReason.GLASSES_NOT_CONNECTED) save(atMs, reason, purpose)
    }

    private suspend fun save(atMs: Long, reason: String?, purpose: String?) {
        val result = try { record(atMs, reason); PhoneMarkResult.Marked(reason) } catch (e: CancellationException) { throw e } catch (e: Exception) { PhoneMarkResult.Failed }
        _state.value = PhoneMarkState.Done(result, purpose)
    }

    /** From [PhoneMarkState.LinkDown]: mark the moment with no photo, at the time of zero. Never asks the glasses for a photo later. */
    fun markAnyway() {
        val s = synchronized(lock) {
            val s = _state.value as? PhoneMarkState.LinkDown ?: return
            _state.value = PhoneMarkState.Saving(s.purpose)
            s
        }
        job = scope.launch { save(s.atMs, MarkPhotoReason.GLASSES_NOT_CONNECTED, s.purpose) }
    }

    /** Cancels a countdown, or a wait for a choice, with no mark and no request. Too late once the mark is being saved. */
    fun cancel() { synchronized(lock) { if (_state.value is PhoneMarkState.Counting || _state.value is PhoneMarkState.LinkDown) { job?.cancel(); _state.value = PhoneMarkState.Idle } } }

    /** The wearer read the result. */
    fun dismiss() { synchronized(lock) { if (_state.value is PhoneMarkState.Done) _state.value = PhoneMarkState.Idle } }

    /** The app left the screen: an unfinished countdown is cancelled after the grace (a rotation is back well before it). */
    fun onBackground() {
        synchronized(lock) {
            if (_state.value !is PhoneMarkState.Counting && _state.value !is PhoneMarkState.LinkDown) return
            grace?.cancel()
            grace = scope.launch { delay(backgroundGraceMs); cancel() }
        }
    }

    fun onForeground() { synchronized(lock) { grace?.cancel(); grace = null } }

    /** The screen turned off: no surprise mark later. */
    fun onScreenOff() = cancel()

    companion object {
        const val BACKGROUND_GRACE_MS = 2_000L
        const val MAX_DELAY_SECONDS = 10
        /** The choices of the Home control, seconds (0 = now). */
        val DELAYS = listOf(0, 3, 5)
    }
}

/** The plain words of a [PhoneMarkState.Done] / refusal, for the Home card. */
object PhoneMarkText {
    const val MARKED_ASKING = "Marked. Asking the glasses for the photo."
    const val FAILED = "Couldn't mark this moment. Try again."
    const val LINK_DOWN = "The glasses are not connected. Mark this moment without a photo, or cancel?"

    fun done(r: PhoneMarkResult): String = when (r) {
        is PhoneMarkResult.Marked -> r.photoReason?.let { "Marked, no photo: ${reasonWords(it)}." } ?: MARKED_ASKING
        PhoneMarkResult.Failed -> FAILED
    }

    fun reasonWords(token: String): String = when (token) {
        MarkPhotoReason.GLASSES_NOT_CONNECTED -> "the glasses are not connected"
        MarkPhotoReason.GLASSES_NOT_WORN -> "the glasses are not worn"
        MarkPhotoReason.CAMERA_BUSY -> "the camera is busy"
        MarkPhotoReason.PAUSE_ZONE -> "photos are not allowed in a pause zone"
        else -> com.rokid.context.phone.ui.activity.MarkRows.reasonWords(token)
    }

    /** The gate order at zero: a pause zone first (the glasses would refuse it), then the link, support, call and wear decision of the one MarkRecorder. */
    fun decide(zone: Boolean, recorderDecision: String?): String? = if (zone) MarkPhotoReason.PAUSE_ZONE else recorderDecision
}
