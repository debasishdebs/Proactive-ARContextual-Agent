package com.rokid.context.core.model

/**
 * Battery saver (12 Dec 2026 owner design): ONE dial per device, levels = the amount of saving (higher = more saving). With Developer mode off the user sees only the level; with it on every
 * sub-setting shows under it and an override wins (shown as "custom"). Glasses and phone have separate dials.
 *
 * Slice 1: the GLASSES level maps onto settings that EXIST today. NOTE: the 30 s upload hold (Medium) needs the glasses build that knows it (UPLOAD_BACKLOG_SEC_ALLOWED gained 30 on 12 Dec); an older glasses app reads it as 0 (off). Phone and glasses are installed together. PROVISIONAL values: no level has a measured battery figure yet (the s78 windows give the first ones). Planned, not here yet:
 * photos per hour (its own dial), scan budget (cone rule, costs photos), too-dark/too-bright skip, card flashes on the display, diagnostics follow the level (the 5-minute probe stays at every level),
 * and the phone dial. "Battery target" stays a separate setting (unmeasured).
 */
enum class SaverLevel { OFF, LOW, MEDIUM, HIGH, EXTREME }

/** What a level sets. null = the level leaves that setting alone. */
data class GlassesSaverValues(
    /** Context Sources > "Adjust capture to context" (its own store). */
    val adjustToContext: Boolean?,
    /** Phone fusion "Rest: still share of the last 5 min" (the fusion override store). */
    val restStillFrac: Double?,
    /** Phone fusion "Rest with a photo hint: still share": must stay at or below [restStillFrac] (else the fusion store drops both). */
    val restStillFracWithImage: Double?,
    /** [HudSettings.restStillSec] (REST_STILL_SEC_ALLOWED). */
    val restStillSec: Int?,
    /** [HudSettings.imuBatchMs] (IMU_BATCH_MS_ALLOWED). */
    val imuBatchMs: Int?,
    /** [HudSettings.uploadBacklogRestSec] (UPLOAD_BACKLOG_SEC_ALLOWED; 0 = off). 0 at EVERY level until the phone-side Forget fence ships (s82, Codex 12 Dec): a held photo could be written after a Forget. The holds (30/60/120 s) return with that fence. */
    val uploadBacklogRestSec: Int?,
    /** [HudSettings.pauseStopsSensors]. */
    val pauseStopsSensors: Boolean?,
    /** [HudSettings.wakeForCards]: switch the screen on for a place card (at most one wake a minute); Extreme turns it off. */
    val wakeForCards: Boolean?,
    /**
     * [HudSettings.photosPerHour] (PHOTOS_PER_HOUR_ALLOWED; 0 = no limit). Its OWN dial: a level writes it as a starting point when selected, but changing it by hand does NOT make the level read back
     * as Off ([levelOf] ignores it).
     */
    val photosPerHour: Int?,
    /** [HudSettings.thinLogs]: High and Extreme write the heartbeat and probe lines every 5 minutes instead of every minute. */
    val thinLogs: Boolean?,
) {
    companion object { val UNTOUCHED = GlassesSaverValues(null, null, null, null, null, null, null, null, null, null) }
}

object BatterySaver {
    fun glasses(level: SaverLevel): GlassesSaverValues = when (level) {
        SaverLevel.OFF -> GlassesSaverValues.UNTOUCHED
        // Low: nothing that costs quality, and the most contextual feature stays out.
        SaverLevel.LOW -> GlassesSaverValues(adjustToContext = false, restStillFrac = 0.85, restStillFracWithImage = 0.70, restStillSec = 30, imuBatchMs = 250, uploadBacklogRestSec = 0, pauseStopsSensors = true, wakeForCards = true, photosPerHour = 0, thinLogs = false)
        SaverLevel.MEDIUM -> GlassesSaverValues(adjustToContext = true, restStillFrac = 0.75, restStillFracWithImage = 0.70, restStillSec = 30, imuBatchMs = 500, uploadBacklogRestSec = 0, pauseStopsSensors = true, wakeForCards = true, photosPerHour = 0, thinLogs = false)
        SaverLevel.HIGH -> GlassesSaverValues(adjustToContext = true, restStillFrac = 0.70, restStillFracWithImage = 0.70, restStillSec = 15, imuBatchMs = 500, uploadBacklogRestSec = 0, pauseStopsSensors = true, wakeForCards = true, photosPerHour = 90, thinLogs = true)
        SaverLevel.EXTREME -> GlassesSaverValues(adjustToContext = true, restStillFrac = 0.65, restStillFracWithImage = 0.65, restStillSec = 10, imuBatchMs = 500, uploadBacklogRestSec = 0, pauseStopsSensors = true, wakeForCards = false, photosPerHour = 60, thinLogs = true)
    }
}
