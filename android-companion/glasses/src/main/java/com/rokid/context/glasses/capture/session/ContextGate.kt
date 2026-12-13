package com.rokid.context.glasses.capture.session

import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.core.model.context.MotionContextMessage

/**
 * Glasses side of the motion hub (spec 2026-10-21 §9.1). Holds the last `pc_motion_ctx` with its receipt time (glasses
 * `elapsedRealtime`; the TTL runs from receipt) and says which [ContextState] to apply to capture right now. Pure.
 *
 * The local walking veto is unconditional: within [VETO_WINDOW_MS] of locally seen walking, a REST / VEHICLE_* / FLIGHT
 * message is not applied, whatever its reasons. A manual capture and the A3 rules are never touched here.
 *
 * 9 Dec (owner: capture slowly while sitting, faster while moving): the glasses' OWN motion classifier can also put capture in REST. After [restAfterMs] of continuous STILL (per-second reports through [onLocalMotion]) the gate
 * applies REST when the phone is applying nothing or says WALKING (a wrong WALKING label must not stop it); [LOCAL_REST_EXIT_MS] of non-STILL ends it. A phone vehicle or flight state still wins, and the
 * source name `local_rest` in the sources-off list switches it off.
 */
class ContextGate {
    private var msg: MotionContextMessage? = null
    private var receivedAtMs = 0L
    private var vetoes = 0
    private var vetoing = false
    /** Continuous STILL needed before the local REST latch; the phone's `restStillSec` setting changes it (default [LOCAL_REST_AFTER_MS]). */
    @Volatile var restAfterMs: Long = LOCAL_REST_AFTER_MS
    private var stillRunSinceMs: Long? = null   // start of the current uninterrupted STILL run (entry)
    private var nonStillSinceMs: Long? = null    // first non-STILL report since the latch was set (exit grace)
    private var latched = false                  // local REST is on
    private var lastReportMs = Long.MIN_VALUE
    private var localResting = false
    private var localRests = 0

    @Synchronized fun onMessage(m: MotionContextMessage?, receivedAtMs: Long) {
        msg = m
        this.receivedAtMs = receivedAtMs
        if (m == null) vetoing = false
    }

    /** The state to apply now (UNKNOWN = the A3 rules alone). A veto is counted once per veto spell, not per call. */
    @Synchronized fun effective(nowMs: Long, localState: MotionState, lastLocalWalkAtMs: Long?, sourcesOff: List<String>): ContextState {
        val fromPhone = fromPhone(nowMs, localState, lastLocalWalkAtMs, sourcesOff)
        val restLocally = (fromPhone == ContextState.UNKNOWN || fromPhone == ContextState.WALKING) && LOCAL_REST_SOURCE !in sourcesOff &&
            localState != MotionState.WALKING && latched && nowMs - lastReportMs in 0..LOCAL_REST_MAX_GAP_MS
        if (restLocally && !localResting) localRests++
        localResting = restLocally
        return if (restLocally) ContextState.REST else fromPhone
    }

    /**
     * One FRESH report per second of the glasses classifier's state (the caller reports only when new gyro and accelerometer samples arrived since the last second). REST latches after [LOCAL_REST_AFTER_MS] of
     * uninterrupted STILL reports: any non-STILL report clears an unfinished entry at once. Once latched, WALKING ends it at once and other motion after [LOCAL_REST_EXIT_MS]; a new run of
     * [LOCAL_REST_AFTER_MS] is needed after an exit. Reports that stop for more than [LOCAL_REST_MAX_GAP_MS] end it (a stalled sensor must not keep capture slow); out-of-order reports are ignored.
     */
    @Synchronized fun onLocalMotion(state: MotionState, nowMs: Long) {
        if (nowMs < lastReportMs) return
        if (lastReportMs != Long.MIN_VALUE && nowMs - lastReportMs > LOCAL_REST_MAX_GAP_MS) { stillRunSinceMs = null; nonStillSinceMs = null; latched = false }
        lastReportMs = nowMs
        when (state) {
            MotionState.STILL -> {
                nonStillSinceMs = null
                val since = stillRunSinceMs ?: nowMs.also { stillRunSinceMs = it }
                if (!latched && nowMs - since >= restAfterMs) latched = true
            }
            MotionState.WALKING -> { stillRunSinceMs = null; nonStillSinceMs = null; latched = false }
            else -> {
                if (!latched) stillRunSinceMs = null
                else {
                    val since = nonStillSinceMs ?: nowMs.also { nonStillSinceMs = it }
                    if (nowMs - since >= LOCAL_REST_EXIT_MS) { latched = false; stillRunSinceMs = null; nonStillSinceMs = null }
                }
            }
        }
    }

    /** A supervisor beat with no fresh sensor samples: an unfinished entry or exit count is dropped (missing beats count toward neither timer); an already latched REST still expires through the gap rule. */
    @Synchronized fun onLocalMiss() { if (!latched) stillRunSinceMs = null; nonStillSinceMs = null }

    /** Capture stopped or the session closed: forget the still stretch. */
    @Synchronized fun resetLocal() { stillRunSinceMs = null; nonStillSinceMs = null; latched = false; lastReportMs = Long.MIN_VALUE; localResting = false }

    /** Local REST spells since the last call (for the heartbeat or a log line). */
    @Synchronized fun takeLocalRests(): Int { val v = localRests; localRests = 0; return v }

    private fun fromPhone(nowMs: Long, localState: MotionState, lastLocalWalkAtMs: Long?, sourcesOff: List<String>): ContextState {
        val m = msg
        if (m == null || nowMs - receivedAtMs > m.validForMs || !m.apply || "phone_motion" in sourcesOff) { vetoing = false; return ContextState.UNKNOWN }
        val reduces = m.state == ContextState.REST || m.state == ContextState.VEHICLE_PASSENGER ||
            m.state == ContextState.VEHICLE_DRIVING || m.state == ContextState.FLIGHT
        val walking = localState == MotionState.WALKING || (lastLocalWalkAtMs != null && nowMs - lastLocalWalkAtMs in 0 until VETO_WINDOW_MS)
        if (reduces && walking) {
            if (!vetoing) { vetoing = true; vetoes++ }
            return ContextState.UNKNOWN
        }
        vetoing = false
        return m.state
    }

    /** The last message's state whatever its age or apply flag; null before any message. */
    @Synchronized fun raw(): ContextState? = msg?.state

    @Synchronized fun ageMs(nowMs: Long): Long? = msg?.let { (nowMs - receivedAtMs).coerceAtLeast(0) }

    /** Vetoes since the last call (for the heartbeat). */
    @Synchronized fun takeVetoes(): Int { val v = vetoes; vetoes = 0; return v }

    companion object {
        const val VETO_WINDOW_MS = 15_000L
        const val LOCAL_REST_AFTER_MS = 30_000L
        const val LOCAL_REST_EXIT_MS = 3_000L
        const val LOCAL_REST_MAX_GAP_MS = 5_000L
        const val LOCAL_REST_SOURCE = "local_rest"
    }
}
