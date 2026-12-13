package com.rokid.context.glasses.capture.session

import com.rokid.context.core.model.MotionState
import com.rokid.context.glasses.capture.motion.MotionClassifier
import com.rokid.context.glasses.capture.motion.SensorRate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * LOW IMU rate once capture has been blocked for [LOW_AFTER_MS] by a reason where the motion rule is not needed.
 * STILL (20 Hz, 0.5 s batching) once capture is running and the classifier has said STILL for the still dwell: [STILL_AFTER_MS] while no STILL->FULL restore happened in the last
 * [RESTORE_WINDOW_MS], then [STILL_AFTER_AFTER_RESTORE_MS] after a restore and [STILL_AFTER_REPEATED_MS] after further restores (hysteresis: every micro movement used to flip the feed back
 * to FULL and re-register the sensors). Movement still restores FULL at once. Restores are counted on the ACTUAL STILL->FULL transition of the rate this policy returned, never per signal
 * (the onset flow and the state flow can report one movement twice); the window is on the caller's clock.
 */
class SensorRatePolicy {
    private var sinceMs = -1L
    private var stillSinceMs = -1L
    private var last = SensorRate.FULL
    private var lastRestoreMs = -1L
    private var restores = 0
    /** 11 Dec: while capture is paused by the wearer or the phone is in use ([OFF_REASONS]), stop the IMU instead of slowing it. The phone's `pauseStopsSensors` setting (default on) sets it. */
    @Volatile var deepPause: Boolean = true
    /**
     * 12 Dec: capture is in the REST row (the phone's REST with "Adjust capture to context" on, or the glasses' own stillness): the still dwell never grows past [STILL_AFTER_AFTER_RESTORE_MS] (30 s), where
     * repeated micro movements used to push it to 60 s and keep the IMU at FULL for most of a desk session. Capped, not removed: the growth exists to stop the sensors being re-registered on every micro
     * movement. Movement still restores FULL at once.
     */
    @Volatile var resting: Boolean = false

    /** A new session starts at FULL: forget any still run from the previous one. */
    fun reset() { sinceMs = -1L; stillSinceMs = -1L; last = SensorRate.FULL; lastRestoreMs = -1L; restores = 0 }

    fun update(reason: String?, nowMs: Long, state: MotionState? = null): SensorRate {
        if (restores > 0 && nowMs - lastRestoreMs >= RESTORE_WINDOW_MS) restores = 0 // two quiet minutes: back to the short dwell
        val r = decide(reason, nowMs, state)
        if (last == SensorRate.STILL && r == SensorRate.FULL) { restores++; lastRestoreMs = nowMs } // an actual STILL->FULL transition
        last = r
        return r
    }

    private fun stillAfterMs() = if (resting) minOf(grownStillAfterMs(), STILL_AFTER_AFTER_RESTORE_MS) else grownStillAfterMs()

    private fun grownStillAfterMs() = when (restores) { 0 -> STILL_AFTER_MS; 1 -> STILL_AFTER_AFTER_RESTORE_MS; else -> STILL_AFTER_REPEATED_MS }

    private fun decide(reason: String?, nowMs: Long, state: MotionState?): SensorRate {
        if (reason != null && reason in LOW_REASONS) {
            stillSinceMs = -1L
            if (sinceMs < 0) sinceMs = nowMs
            return if (nowMs - sinceMs >= LOW_AFTER_MS) (if (deepPause && reason in OFF_REASONS) SensorRate.OFF else SensorRate.LOW) else SensorRate.FULL
        }
        sinceMs = -1L
        if (reason == null && state == MotionState.STILL) {
            if (stillSinceMs < 0) stillSinceMs = nowMs
            return if (nowMs - stillSinceMs >= stillAfterMs()) SensorRate.STILL else SensorRate.FULL
        }
        stillSinceMs = -1L
        return SensorRate.FULL
    }

    companion object {
        const val LOW_AFTER_MS = 10_000L
        const val STILL_AFTER_MS = 10_000L
        const val STILL_AFTER_AFTER_RESTORE_MS = 30_000L
        const val STILL_AFTER_REPEATED_MS = 60_000L
        const val RESTORE_WINDOW_MS = 120_000L
        /** The pause reasons where nothing needs the IMU until the pause ends (not not_worn/parked: those watch for the wearer moving). */
        val OFF_REASONS = setOf("paused", "phone_in_use")
        val LOW_REASONS = setOf("not_worn", "parked", "paused", "rest", "battery_budget", "battery", "phone_in_use", "heat")
    }
}

/**
 * Every sign of movement, without conflation: each onset (a SharedFlow, so a glance that starts and ends inside one
 * sensor batch still shows) as HEAD_MOVING, plus every non-STILL state. The rate job feeds these to the policy.
 */
fun MotionClassifier.movementSignals(): Flow<MotionState> =
    merge(onset.map { MotionState.HEAD_MOVING }, state.filter { it != MotionState.STILL })
