package com.rokid.context.phone.activity

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.rokid.context.core.model.activity.PhBlock

/**
 * One cheap read of the phone's signals for the activity timeline: the sticky battery intent (no receiver is registered), the active network's transport,
 * the thermal status and the screen state. Called only when a record is written ([TimelineRecorder] caches it for 30 s). No names, no addresses: `net` is one of four words.
 */
class AndroidPhoneSignals(context: Context, private val inUse: () -> Boolean) : PhoneSignalReader {
    private val app = context.applicationContext

    override fun read(): PhBlock {
        val i = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batt = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val chg = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { it != 0 }
        val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val therm = if (Build.VERSION.SDK_INT >= 29) pm?.currentThermalStatus ?: -1 else -1
        return PhBlock(batt, chg, pm?.isInteractive, inUse(), net(), therm)
    }

    private fun net(): String = try {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            else -> "other"
        }
    } catch (e: SecurityException) { "other" }
}
