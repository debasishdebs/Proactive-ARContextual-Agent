package com.rokid.context.glasses.capture.diag

import java.util.Locale

/**
 * 10 Dec: battery calibration per activity. A single current reading per heartbeat could not tell the camera from the base load (r 0.09 against opens), so this samples every few seconds and files each sample
 * under what the glasses were doing: the phone's context label, the glasses' own motion state, the sensor rate and whether the camera was open. [take] returns one log line (counts and mean milliamps per
 * bucket, no content) and starts a new window. Charging, not-worn and zero readings are not counted. Pure: the caller owns the clock and the reading.
 */
class PowerLedger {
    private class Bucket { var n = 0; var sumUa = 0L; var maxUa = 0 }
    private val buckets = HashMap<String, Bucket>()
    private var samples = 0

    @Synchronized fun sample(ua: Int, ctx: String, motion: String, sensors: String, camOpen: Boolean, worn: Boolean, charging: Boolean) {
        val a = kotlin.math.abs(ua)
        if (charging || !worn || a == 0) return
        val b = buckets.getOrPut("$ctx/$motion/$sensors/${if (camOpen) "cam" else "nocam"}") { Bucket() }
        b.n++; b.sumUa += a; if (a > b.maxUa) b.maxUa = a
        samples++
    }

    /** One line for the window so far, or null when nothing was counted. Buckets with the most samples first (at most [MAX_BUCKETS]). */
    @Synchronized fun take(spanS: Long): String? {
        if (samples == 0) return null
        val total = buckets.values.sumOf { it.sumUa }
        val parts = buckets.entries.sortedByDescending { it.value.n }.take(MAX_BUCKETS)
            .joinToString(" ") { (k, b) -> String.format(Locale.US, "%s:n=%d,mA=%.0f,max=%.0f", k, b.n, b.sumUa / 1000.0 / b.n, b.maxUa / 1000.0) }
        val line = String.format(Locale.US, "power v=1 spanS=%d n=%d meanMa=%.1f %s", spanS, samples, total / 1000.0 / samples, parts)
        buckets.clear(); samples = 0
        return line
    }

    companion object { const val MAX_BUCKETS = 10 }
}
