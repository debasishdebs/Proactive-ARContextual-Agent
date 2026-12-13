package com.rokid.context.glasses.capture

/**
 * How often the capture supervisor loop runs (battery, 12 Dec 2026: the loop did the settings read, the pause check, the latch, the plan tick and the status line every second even
 * while the sensors were off and nothing could change; about 1.3 s of main-thread work a minute in a paused-Stop window). With the sensors OFF (deep pause) it ticks every
 * [IDLE_MS]; a pause or resume wakes it at once (the caller kicks it on a reason change), and every other state keeps the one-second beat.
 */
internal object SupervisorCadence {
    const val ACTIVE_MS = 1_000L
    const val IDLE_MS = 5_000L

    fun stepMs(sensorsOff: Boolean): Long = if (sensorsOff) IDLE_MS else ACTIVE_MS

    /**
     * The next tick number: always a whole multiple of the step in seconds, so the `tick % 60` beats (budget sample, status line, memory line) still land (60 is a multiple of 5)
     * after a switch between the two cadences.
     */
    fun nextTick(tick: Int, stepMs: Long): Int { val s = (stepMs / 1_000L).toInt().coerceAtLeast(1); return (tick / s + 1) * s }
}
