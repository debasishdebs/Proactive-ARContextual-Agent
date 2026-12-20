package com.rokid.context.phone.mark

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rokid.context.canvas.marks.MarkOrigin
import com.rokid.context.canvas.marks.VoiceMark
import com.rokid.context.core.model.zone.ZonePause
import com.rokid.context.phone.canvas.MarkGraph
import com.rokid.context.phone.hub.HubGraph
import com.rokid.context.phone.zone.ZoneHold
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The last delay the wearer chose on Home (0, 3 or 5 seconds), kept across restarts. Not personal data. */
class MarkDelayStore(private val prefs: SharedPreferences) {
    fun read(): Int = try { prefs.getInt(KEY, 0).takeIf { it in PhoneMarkTimer.DELAYS } ?: 0 } catch (e: Exception) { 0 }
    fun write(seconds: Int) { if (seconds in PhoneMarkTimer.DELAYS) try { prefs.edit().putInt(KEY, seconds).apply() } catch (e: Exception) { /* a lost choice is only the default next time */ } }
    companion object { const val PREFS = "mark_delay"; private const val KEY = "seconds" }
}

/** Home's "Mark a moment" control. The countdown lives here, so a rotation keeps it; [timerOf] gets this ViewModel's scope, so clearing it ends any countdown. */
class MarkMomentViewModel(timerOf: (CoroutineScope) -> PhoneMarkTimer, private val store: MarkDelayStore) : ViewModel() {
    private val timer = timerOf(viewModelScope)
    val state: StateFlow<PhoneMarkState> = timer.state
    private val _delay = MutableStateFlow(store.read())
    /** The chosen delay in seconds (0 = now). */
    val delaySeconds: StateFlow<Int> = _delay

    fun chooseDelay(seconds: Int) { if (seconds in PhoneMarkTimer.DELAYS) { _delay.value = seconds; store.write(seconds) } }
    fun mark() { timer.start(_delay.value) }
    fun cancel() = timer.cancel()
    fun markAnyway() = timer.markAnyway()
    fun dismiss() = timer.dismiss()
    fun onBackground() = timer.onBackground()
    fun onForeground() = timer.onForeground()
    fun onScreenOff() = timer.onScreenOff()

    companion object {
        /** The production wiring: the one MarkRecorder (a phone-origin mark, photo asked through the hub) and the pause-zone / link / wear gates it already has. */
        fun create(context: Context): MarkMomentViewModel {
            val app = context.applicationContext
            return MarkMomentViewModel(
                { scope ->
                    PhoneMarkTimer(
                        scope = scope,
                        wallClock = System::currentTimeMillis,
                        photoReason = {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { // the first use opens the database
                                val zone = ZoneHold.held || HubGraph.get(app).activePauses.value.any { ZonePause.isZoneRecord(it.pauseId) }
                                PhoneMarkText.decide(zone, MarkGraph.recorder(app).phonePhotoDecision())
                            }
                        },
                        record = { atMs, reason -> MarkGraph.recorder(app).applyVoice(listOf(VoiceMark.Mark(null)), MarkOrigin.PHONE_CHAT, atMs, reason) },
                    )
                },
                MarkDelayStore(app.getSharedPreferences(MarkDelayStore.PREFS, Context.MODE_PRIVATE)),
            )
        }
    }
}
