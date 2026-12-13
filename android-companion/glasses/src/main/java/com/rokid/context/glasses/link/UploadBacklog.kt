package com.rokid.context.glasses.link

/**
 * 10 Dec (owner): while the wearer sits, the radio need not send every kept frame at once; the phone's long and medium memory does not need a frame the minute it is taken. Capture and keeping are unchanged:
 * this only decides when a KEPT frame leaves the glasses. Walking, standing and unknown always send at once; a mark or manual photo is never held; a place or ask frame that could not wait is sent the moment the wearer
 * stands up, because the mode returns to IMMEDIATE and the whole backlog is released together. Pure: the caller supplies the age of the oldest buffered frame and the current mode.
 */
class UploadBacklog(restSec: Int = DEFAULT_REST_SEC, vehicleSec: Int = DEFAULT_VEHICLE_SEC) {
    enum class Mode { IMMEDIATE, SITTING, VEHICLE }

    @Volatile var restSec: Int = restSec
    @Volatile var vehicleSec: Int = vehicleSec
    /** Set once the oldest frame has waited its time: everything buffered is sent in one go, until the buffer is empty again. */
    private var releasing = false

    private fun secFor(mode: Mode) = when (mode) { Mode.SITTING -> restSec; Mode.VEHICLE -> vehicleSec; Mode.IMMEDIATE -> 0 }

    /** True = leave the oldest frame in the buffer for now. Latches the release when its time is up. */
    @Synchronized fun hold(oldestAgeMs: Long, mode: Mode, urgent: Boolean): Boolean {
        val sec = secFor(mode)
        if (urgent || sec <= 0) { releasing = false; return false }
        if (releasing) return false
        if (oldestAgeMs >= sec * 1000L) { releasing = true; return false }
        return true
    }

    /** The same answer without latching: used by the caller that decides whether to start a send. */
    @Synchronized fun wouldHold(oldestAgeMs: Long, mode: Mode, urgent: Boolean): Boolean {
        val sec = secFor(mode)
        return !(urgent || sec <= 0 || releasing || oldestAgeMs >= sec * 1000L)
    }

    /** The buffer ran empty: the next frame starts a new wait. */
    @Synchronized fun onEmpty() { releasing = false }

    companion object {
        const val DEFAULT_REST_SEC = 0; const val DEFAULT_VEHICLE_SEC = 0
        /** A phone label older than this no longer counts (the phone re-sends its context about every minute). */
        const val LABEL_MAX_AGE_MS = 300_000L

        /**
         * SITTING while capture is in the REST row ([applied]: the phone's REST when "Adjust capture to context" is on, or the glasses' own stillness) OR the phone's fresh REST label even when that switch is off
         * (the backlog only changes WHEN a kept frame is sent, never what is captured). VEHICLE while the phone's fresh label is driver, passenger or flight. Anything else sends at once.
         */
        fun modeFor(applied: com.rokid.context.core.model.context.ContextState, raw: com.rokid.context.core.model.context.ContextState?, rawAgeMs: Long?): Mode {
            val fresh = raw != null && rawAgeMs != null && rawAgeMs <= LABEL_MAX_AGE_MS
            if (applied == com.rokid.context.core.model.context.ContextState.REST || (fresh && raw == com.rokid.context.core.model.context.ContextState.REST)) return Mode.SITTING
            if (fresh && (raw == com.rokid.context.core.model.context.ContextState.VEHICLE_DRIVING || raw == com.rokid.context.core.model.context.ContextState.VEHICLE_PASSENGER || raw == com.rokid.context.core.model.context.ContextState.FLIGHT)) return Mode.VEHICLE
            return Mode.IMMEDIATE
        }
    }
}
