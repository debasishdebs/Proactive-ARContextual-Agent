package com.rokid.context.work.budget

/** Why an optional model call was not admitted. Tokens only: a log line or a card row carries the token, never a reading of the phone. */
enum class AdmitRefusal(val token: String) {
    BATTERY_SAVER("battery_saver"), PHONE_LOW("phone_low"), GLASSES_LOW("glasses_low"), NO_NETWORK("no_network"), HEAT("heat"),
}

/** The user's battery limits (Settings > Capture): at or below this percent the phone / the glasses pause cards and optional background AI calls. 0 = never pause for battery. [placeChecksInSaver]: place-card checks (not background AI) still run while the system Battery Saver is on. */
data class PauseLimits(val phonePct: Int = DEFAULT_PCT, val glassesPct: Int = DEFAULT_PCT, val placeChecksInSaver: Boolean = true) {
    companion object { const val DEFAULT_PCT = 20 }
}

/** The one admission rule for optional model calls, pure so the reason of every refusal can be tested. The heat check is last because it takes a thermal allowance: an earlier refusal must not spend it. */
object AdmissionRule {
    fun refusal(
        batterySaver: Boolean, phonePct: Int?, phoneCharging: Boolean, glassesPct: Int?, limits: PauseLimits, networkValidated: Boolean, place: Boolean = false, heatOk: () -> Boolean,
    ): AdmitRefusal? = when {
        batterySaver && !(place && limits.placeChecksInSaver) -> AdmitRefusal.BATTERY_SAVER
        limits.phonePct > 0 && phonePct != null && phonePct <= limits.phonePct && !phoneCharging -> AdmitRefusal.PHONE_LOW
        limits.glassesPct > 0 && glassesPct != null && glassesPct <= limits.glassesPct -> AdmitRefusal.GLASSES_LOW
        !networkValidated -> AdmitRefusal.NO_NETWORK
        !heatOk() -> AdmitRefusal.HEAT
        else -> null
    }

    /** A reading rounded down to tens for the log ("70", "na"): enough to see a trend, never an exact value. */
    fun bucket(pct: Int?): String = pct?.let { "${(it / 10) * 10}" } ?: "na"
}

/** The glasses battery as admission may use it: a reading older than [STALE_MS] is unknown (the hub keeps the last value when a later message carries none, which could pause cards for good). */
object GlassesBattery {
    const val STALE_MS = 15 * 60_000L
    fun fresh(pct: Int?, readAtMs: Long?, nowMs: Long): Int? = if (pct != null && readAtMs != null && nowMs - readAtMs in 0..STALE_MS) pct else null
}
