package com.rokid.context.glasses.capture.diag

/**
 * Sensor rate changes counted for the heartbeat: a session restart recreates the sensor feed, so what the old feed counted since the last heartbeat is carried here
 * instead of being lost. [take] returns the raw count since the previous heartbeat (the heartbeat prints it with its span); local log only.
 */
class RateSwitchCarry {
    private var carried = 0

    /** The feed is going away: keep what it counted. */
    @Synchronized fun carry(n: Int) { carried += n }

    /** The heartbeat: [live] is what the current feed counted since its last take; returns carried plus live and starts a new interval. */
    @Synchronized fun take(live: Int): Int = (carried + live).also { carried = 0 }
}
