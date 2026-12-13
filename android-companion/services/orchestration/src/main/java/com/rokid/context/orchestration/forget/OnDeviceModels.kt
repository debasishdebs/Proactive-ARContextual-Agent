package com.rokid.context.orchestration.forget

import android.content.Context

/**
 * The master switch for every on-device model (owner ruling 13 Dec 2026): Settings > "On-device models". OFF by default, and OFF when the prefs cannot be read. While it is OFF no local model loads (the offline captioner, the
 * detectors, the classifier): every loader asks [enabled] when it loads, not only at app start. On-device models raise RAM use (the app is held to about 1 GB, plus or minus 25 %) and unload after they sit unused.
 * Its own prefs file: per-device, a user setting rather than a Developer flag; not part of a settings export.
 */
object OnDeviceModels {
    const val PREFS = "on_device_models"
    private const val KEY = "enabled"

    fun enabled(context: Context): Boolean = runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false) }.getOrDefault(false)
    fun setEnabled(context: Context, on: Boolean) { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply() }
}
