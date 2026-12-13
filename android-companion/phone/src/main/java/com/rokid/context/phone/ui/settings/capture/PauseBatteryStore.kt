package com.rokid.context.phone.ui.settings.capture

import android.content.Context
import android.content.SharedPreferences
import com.rokid.context.work.budget.PauseLimits
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "Pause cards and background AI": at or below this battery level the phone (while not charging) and the glasses stop place-card checks and optional background model calls.
 * One value per device, 0 = never pause for battery, default 20 % ([PauseLimits.DEFAULT_PCT]). Persisted in the phone prefs; with no prefs it is in memory only.
 */
class PauseBatteryStore(private val prefs: SharedPreferences? = null) {
    private val phone = MutableStateFlow(clean(prefs?.getInt(KEY_PHONE, DEFAULT) ?: DEFAULT))
    private val glasses = MutableStateFlow(clean(prefs?.getInt(KEY_GLASSES, DEFAULT) ?: DEFAULT))
    private val placeSaver = MutableStateFlow(prefs?.getBoolean(KEY_PLACE_IN_SAVER, true) ?: true)
    val phonePct: StateFlow<Int> = phone.asStateFlow()
    /** Place-card checks keep running while the system Battery Saver is on (default on); background AI still pauses. */
    val placeInSaver: StateFlow<Boolean> = placeSaver.asStateFlow()
    val glassesPct: StateFlow<Int> = glasses.asStateFlow()

    fun setPhone(pct: Int) { val v = clean(pct); prefs?.edit()?.putInt(KEY_PHONE, v)?.apply(); phone.value = v }
    fun setGlasses(pct: Int) { val v = clean(pct); prefs?.edit()?.putInt(KEY_GLASSES, v)?.apply(); glasses.value = v }
    fun setPlaceInSaver(on: Boolean) { prefs?.edit()?.putBoolean(KEY_PLACE_IN_SAVER, on)?.apply(); placeSaver.value = on }
    fun limits(): PauseLimits = PauseLimits(phone.value, glasses.value, placeSaver.value)

    companion object {
        const val PREFS = "battery_limits"
        const val KEY_PHONE = "phone_pct"
        const val KEY_GLASSES = "glasses_pct"
        const val KEY_PLACE_IN_SAVER = "place_in_saver"
        const val DEFAULT = PauseLimits.DEFAULT_PCT
        val OPTIONS: List<Int> = listOf(0, 10, 15, 20, 30, 40, 50)

        /** Snaps a stored or wild value to the nearest allowed level (ties to the lower). */
        fun clean(pct: Int): Int = OPTIONS.minByOrNull { kotlin.math.abs(it - pct) } ?: DEFAULT

        @Volatile private var instance: PauseBatteryStore? = null
        fun get(context: Context): PauseBatteryStore = instance ?: synchronized(this) {
            instance ?: PauseBatteryStore(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)).also { instance = it }
        }
    }
}
