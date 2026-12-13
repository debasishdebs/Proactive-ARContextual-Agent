package com.rokid.context.phone.ui.settings.capture

import android.content.Context
import android.content.SharedPreferences
import com.rokid.context.capture.plan.FusionSettings
import com.rokid.context.core.log.PcLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * The phone fusion thresholds the user changed (v0.9.7 B): only NON-default keys, every write and every load passes [FusionSettings.clean]. Prefs file [PREFS] (a per-device setting
 * like the window tolerance: numbers only, no memory content; excluded from backup/transfer). The context hub follows [overrides] without a restart. Logging by event name only.
 */
class FusionSettingsStore(private val prefs: SharedPreferences? = null) {
    private val state = MutableStateFlow(load())
    val overrides: StateFlow<Map<String, Double>> = state.asStateFlow()

    private fun load(): Map<String, Double> = runCatching {
        val o = Json.parseToJsonElement(prefs?.getString(KEY, null) ?: "{}") as JsonObject
        FusionSettings.clean(o.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.doubleOrNull?.let { k to it } }.toMap())
    }.getOrDefault(emptyMap())

    private fun persist(m: Map<String, Double>) {
        val c = FusionSettings.clean(m)
        prefs?.edit()?.putString(KEY, JsonObject(c.mapValues { JsonPrimitive(it.value) }).toString())?.apply()
        state.value = c
        PcLog.i(TAG, "fusion settings saved")
    }

    @Synchronized fun set(key: String, value: Double) {
        if (key !in FusionSettings.RANGES) { PcLog.w(TAG, "fusion settings rejected"); return }
        // s82: a cut-off set below the photo-hint cut-off would make FusionSettings.clean drop BOTH (the Signals presets 0.425 and 0.638 did, silently); the photo-hint cut-off follows it down instead.
        if (key == "stillFrac") {
            val withImage = state.value["stillFracWithImage"] ?: FusionSettings.DEFAULTS.getValue("stillFracWithImage")
            if (value < withImage) { persist(state.value + mapOf(key to value, "stillFracWithImage" to value)); return }
        }
        persist(state.value + (key to value))
    }

    /** Several keys in ONE validated write (a saver level sets the rest cut-off AND its photo-hint cut-off together: set one by one, a lowered cut-off under the other would drop both). */
    @Synchronized fun setAll(values: Map<String, Double>) {
        val bad = values.keys.filter { it !in FusionSettings.RANGES }
        if (bad.isNotEmpty()) { PcLog.w(TAG, "fusion settings rejected"); return }
        persist(state.value + values)
    }

    /** "Back to defaults". */
    @Synchronized fun reset() = persist(emptyMap())

    /**
     * First run on a phone that never saved anything: start from [SEED]. A stored value, even "back to defaults" (an empty map), is never replaced, and the plan's frozen
     * identity defaults stay untouched (only this stored override differs from them).
     */
    @Synchronized fun seedIfNeverSaved(seed: Map<String, Double> = SEED) { if (prefs != null && !prefs.contains(KEY)) persist(seed) }

    companion object {
        const val PREFS = "fusion_settings"
        private const val KEY = "values"
        private const val TAG = "FusionSettings"

        /** Rest cut-off 0.75 (default 0.85): 11 Dec 2026 replay on 8-10 Dec Health Connect labels, walking detection and false walking unchanged, rest share of still time 37 % to 48 %. */
        val SEED: Map<String, Double> = mapOf("stillFrac" to 0.75)

        @Volatile private var instance: FusionSettingsStore? = null
        fun get(context: Context): FusionSettingsStore = instance ?: synchronized(this) {
            instance ?: FusionSettingsStore(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)).also { it.seedIfNeverSaved(); instance = it }
        }
    }
}
