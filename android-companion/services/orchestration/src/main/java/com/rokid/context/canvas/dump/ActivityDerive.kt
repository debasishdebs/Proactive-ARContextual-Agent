package com.rokid.context.canvas.dump

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Derived at EXPORT time for the activity training table (design 2026-12-08 section 4.4): pure functions on numbers handed in by [DumpReader], the one reader that may read the
 * saved Moment location. Nothing here names a store. Coordinates never leave in the default export: only the place CLASS and the speed class do.
 */
object ActivityDerive {
    /** A user pin as the classifier sees it: its kind word, id and circle. */
    class Pin(val id: String, val kind: String, val lat: Double, val lon: Double, val radiusM: Double)

    class Place(val cls: String, val pinId: String?, val src: String)
    class Speed(val kmh: Double, val cls: String)

    const val SPEED_WINDOW_MS = 600_000L

    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1); val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    private val TOKEN = Regex("^[A-Za-z0-9_.:\\-]{1,40}$")
    private fun token(s: String?): String? = s?.trim()?.lowercase()?.takeIf { TOKEN.matches(it) }

    /**
     * Inside a pin's circle: the pin kind (the nearest one wins). Else the kind of a place card shown for this frame (`card`). Else `none`. No saved location at all: `unknown`.
     * A kind that is not a plain token is exported as `other`, an id that is not a valid pin id as null (never free text).
     */
    fun place(lat: Double?, lon: Double?, pins: List<Pin>, cardKind: String?): Place {
        if (lat == null || lon == null) return Place("unknown", null, "none")
        val hit = pins.map { it to distanceM(lat, lon, it.lat, it.lon) }.filter { (p, d) -> d <= p.radiusM }.minByOrNull { it.second }?.first
        if (hit != null) return Place(token(hit.kind) ?: "other", hit.id.takeIf { com.rokid.context.memory.place.UserPlace.isValidId(it) }, "pin") // a real pin id is `user:<uuid>` (41 characters): the pin id validator, not the 40-character token check
        token(cardKind)?.let { return Place(it, null, "card") }
        return Place("none", null, "none")
    }

    fun speedClass(kmh: Double): String = when {
        kmh < 1.0 -> "STATIONARY"
        kmh < 7.0 -> "WALK"
        kmh < 25.0 -> "RUN_BIKE"
        kmh < 150.0 -> "VEHICLE"
        else -> "FLIGHT"
    }

    /** Speed from the previous saved location within 10 minutes; null without such a pair. A stored class (null on live rows) wins for the class. */
    fun speed(curAt: Long, curLat: Double, curLon: Double, prevAt: Long?, prevLat: Double?, prevLon: Double?, storedClass: String?): Speed? {
        val stored = token(storedClass)?.takeIf { it != "unknown" }
        if (prevAt == null || prevLat == null || prevLon == null || curAt - prevAt !in 1_000..SPEED_WINDOW_MS) return stored?.let { Speed(Double.NaN, it.uppercase()) }
        val kmh = distanceM(prevLat, prevLon, curLat, curLon) / ((curAt - prevAt) / 1000.0) * 3.6
        return Speed(Math.round(kmh * 10) / 10.0, stored?.uppercase() ?: speedClass(kmh))
    }

    /** Local hour 0-23 and ISO weekday 1=Mon..7=Sun from a time and a UTC offset in minutes. */
    fun hour(ts: Long, tzMin: Int): Int = (Math.floorMod(ts + tzMin * 60_000L, 86_400_000L) / 3_600_000L).toInt()
    fun dow(ts: Long, tzMin: Int): Int = java.time.LocalDate.ofEpochDay(Math.floorDiv(ts + tzMin * 60_000L, 86_400_000L)).dayOfWeek.value
}
