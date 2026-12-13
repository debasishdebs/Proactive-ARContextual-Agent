package com.rokid.context.phone.ui.settings.capture

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rokid.context.core.model.BatterySaver
import com.rokid.context.core.model.GlassesSaverValues
import com.rokid.context.core.model.HudSettings
import com.rokid.context.core.model.SaverLevel
import com.rokid.context.core.model.normalized
import com.rokid.context.phone.context.ContextSourceSettings
import com.rokid.context.phone.ui.settings.HudSettingsControl
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Battery saver for the GLASSES (12 Dec 2026 owner design, slice 1): one level that writes the individual settings below it ([BatterySaver.glasses]). The level is not stored: it is READ BACK
 * from the settings, so a level shows only while every setting it owns still has its value (change one by hand and the dial reads "Off", the user's own settings). OFF writes nothing.
 */
class BatterySaverViewModel(
    private val hud: HudSettingsControl,
    private val fusion: FusionSettingsStore,
    private val context: ContextSourceSettings,
) : ViewModel() {
    val level: StateFlow<SaverLevel> = combine(hud.settings, fusion.overrides, context.changes) { h, o, _ -> levelOf(h, context.applyToCapture, o) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), levelOf(hud.settings.value, context.applyToCapture, fusion.overrides.value))

    /** Synchronized: a level is written to three stores and must not interleave with another selection. */
    /** The level that was last picked, when one of the settings it owns no longer has its value ("Custom (was High)"); null while the dial is Off or the level still holds. */
    val custom: StateFlow<SaverLevel?> = combine(hud.settings, fusion.overrides, context.changes) { h, o, _ -> customOf(h, context.applyToCapture, o) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), customOf(hud.settings.value, context.applyToCapture, fusion.overrides.value))

    /** The photos-per-hour dial's value (its own dial: not part of the level read-back). */
    val photosPerHour: StateFlow<Int> = hud.settings.map { it.normalized().photosPerHour }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), hud.settings.value.normalized().photosPerHour)

    fun setPhotosPerHour(n: Int) = hud.update { it.copy(photosPerHour = n).normalized() }

    @Synchronized fun select(level: SaverLevel) {
        val v = BatterySaver.glasses(level)
        if (v == GlassesSaverValues.UNTOUCHED) { hud.update { it.copy(saverLevel = 0).normalized() }; return } // Off: the values stay as they are, the dial just stops claiming a level
        v.adjustToContext?.let { context.applyToCapture = it }
        val cut = buildMap { v.restStillFrac?.let { put("stillFrac", it) }; v.restStillFracWithImage?.let { put("stillFracWithImage", it) } }
        if (cut.isNotEmpty()) fusion.setAll(cut)
        hud.update { h -> h.copy(
            restStillSec = v.restStillSec ?: h.restStillSec, imuBatchMs = v.imuBatchMs ?: h.imuBatchMs,
            uploadBacklogRestSec = v.uploadBacklogRestSec ?: h.uploadBacklogRestSec, pauseStopsSensors = v.pauseStopsSensors ?: h.pauseStopsSensors,
            wakeForCards = v.wakeForCards ?: h.wakeForCards, photosPerHour = v.photosPerHour ?: h.photosPerHour, thinLogs = v.thinLogs ?: h.thinLogs,
            saverLevel = level.ordinal,
        ).normalized() }
    }

    companion object {
        /** The level whose every value is in force now; OFF (the user's own settings) when none is. */
        fun levelOf(h: HudSettings, applyToCapture: Boolean, fusionOverrides: Map<String, Double>): SaverLevel {
            val n = h.normalized()
            if (n.saverLevel == 0) return SaverLevel.OFF // the user chose Off: the settings may still equal a level's, but the dial must not claim one (s82)
            val cut = fusionOverrides["stillFrac"] ?: com.rokid.context.capture.plan.FusionSettings.DEFAULTS.getValue("stillFrac")
            val cutImg = fusionOverrides["stillFracWithImage"] ?: com.rokid.context.capture.plan.FusionSettings.DEFAULTS.getValue("stillFracWithImage")
            fun near(a: Double?, b: Double) = a == null || kotlin.math.abs(a - b) < 1e-6
            return SaverLevel.entries.filter { it != SaverLevel.OFF }.firstOrNull { l ->
                val v = BatterySaver.glasses(l)
                (v.adjustToContext == null || v.adjustToContext == applyToCapture) && near(v.restStillFrac, cut) && near(v.restStillFracWithImage, cutImg) &&
                    (v.restStillSec == null || v.restStillSec == n.restStillSec) && (v.imuBatchMs == null || v.imuBatchMs == n.imuBatchMs) &&
                    (v.uploadBacklogRestSec == null || v.uploadBacklogRestSec == n.uploadBacklogRestSec) && (v.pauseStopsSensors == null || v.pauseStopsSensors == n.pauseStopsSensors) &&
                    (v.wakeForCards == null || v.wakeForCards == n.wakeForCards) && (v.thinLogs == null || v.thinLogs == n.thinLogs)
            } ?: SaverLevel.OFF
        }

        /** The last picked level when it no longer holds (a hand change), else null. */
        fun customOf(h: HudSettings, applyToCapture: Boolean, fusionOverrides: Map<String, Double>): SaverLevel? {
            val stored = SaverLevel.entries.getOrNull(h.normalized().saverLevel) ?: SaverLevel.OFF
            return if (stored != SaverLevel.OFF && levelOf(h, applyToCapture, fusionOverrides) != stored) stored else null
        }

        val LABELS = listOf("Off (my settings)", "Low", "Medium", "High", "Extreme")
        /** Photos per hour, in [com.rokid.context.core.model.PHOTOS_PER_HOUR_ALLOWED] order (0, 30, 60, 90). */
        val PHOTO_LABELS = listOf("Normal", "Minimal (30)", "Low (60)", "Reduced (90)")
    }
}
