package com.rokid.context.phone.hub

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * WP-C: the one-line tip about Hi Rokid's Head-up display. Attribution of a force-stop is not possible with the signals we have, so the tip only follows the COUNT of force-stops whose caller could
 * not be verified (already in every hello: no new link traffic): it shows while that count is above the one the user last acknowledged. Counts only; no id, no name.
 */
object HeadUpTip {
    /** TODO-owner-approval (D26): PLACEHOLDER wording; the owner approves or changes it before any install. The ONE place the string lives. */
    const val TEXT = "Hi Rokid's Head-up display can close the glasses app. Keep it off while capturing."

    /** The tip while [unverifiedCloses] rose past [acknowledged]; null at zero or when nothing is new. */
    fun tip(unverifiedCloses: Int, acknowledged: Int): String? = TEXT.takeIf { unverifiedCloses > 0 && unverifiedCloses > acknowledged }
}

/** The unverified-close count the user last acknowledged (the tip's "Got it"); in memory per process mirror of one preference. */
class HeadUpTipStore(private val prefs: () -> SharedPreferences) {
    private val _acked = MutableStateFlow(runCatching { prefs().getInt(KEY, 0) }.getOrDefault(0))
    val acked: StateFlow<Int> = _acked

    fun ack(count: Int) {
        _acked.value = count
        runCatching { prefs().edit().putInt(KEY, count).apply() }
    }

    companion object {
        private const val KEY = "acked_unverified_closes"
        @Volatile private var instance: HeadUpTipStore? = null
        fun get(context: Context): HeadUpTipStore = instance ?: synchronized(this) {
            instance ?: HeadUpTipStore { context.applicationContext.getSharedPreferences("head_up_tip", Context.MODE_PRIVATE) }.also { instance = it }
        }
    }
}
