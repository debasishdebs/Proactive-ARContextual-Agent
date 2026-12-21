package com.rokid.context.phone.mark

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rokid.context.canvas.marks.MarkOrigin
import com.rokid.context.canvas.marks.VoiceMark
import com.rokid.context.core.model.MarkPhotoReason
import com.rokid.context.core.model.zone.ZonePause
import com.rokid.context.phone.canvas.MarkGraph
import com.rokid.context.phone.hub.HubGraph
import com.rokid.context.phone.zone.ZoneHold
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** The last delay the wearer chose on Home (0, 3 or 5 seconds), kept across restarts. Not personal data. */
class MarkDelayStore(private val prefs: SharedPreferences) {
    fun read(): Int = try { prefs.getInt(KEY, 0).takeIf { it in PhoneMarkTimer.DELAYS } ?: 0 } catch (e: Exception) { 0 }
    fun write(seconds: Int) { if (seconds in PhoneMarkTimer.DELAYS) try { prefs.edit().putInt(KEY, seconds).apply() } catch (e: Exception) { /* a lost choice is only the default next time */ } }
    companion object { const val PREFS = "mark_delay"; private const val KEY = "seconds" }
}

/** What the app-wide guard tells the ViewModel while a countdown runs: the app left the screen, came back, or the screen turned off. */
class MarkGuardEvents(val onBackground: () -> Unit, val onForeground: () -> Unit, val onScreenOff: () -> Unit)

/**
 * Home's "Mark a moment" control. The countdown lives here, so a rotation keeps it; [timerOf] gets this ViewModel's scope, so clearing it ends any countdown.
 * [guard] arms the app-wide background / screen-off watch ONLY while a countdown (or its save) is running and is closed when it ends or this ViewModel is cleared, so a trip to another tab or a locked phone
 * cannot leave a countdown that would ask the glasses for a photo with the screen off (the watch does not depend on Home being on screen).
 */
class MarkMomentViewModel(
    timerOf: (CoroutineScope) -> PhoneMarkTimer,
    private val store: MarkDelayStore,
    private val guard: (MarkGuardEvents) -> AutoCloseable = { AutoCloseable { } },
) : ViewModel() {
    private val timer = timerOf(viewModelScope)
    val state: StateFlow<PhoneMarkState> = timer.state
    private val _delay = MutableStateFlow(store.read())
    /** The chosen delay in seconds (0 = now). */
    val delaySeconds: StateFlow<Int> = _delay
    private var armed: AutoCloseable? = null

    init {
        viewModelScope.launch {
            state.map { it is PhoneMarkState.Counting || it is PhoneMarkState.LinkDown || it is PhoneMarkState.Saving }.distinctUntilChanged().collect { running ->
                if (running && armed == null) armed = guard(MarkGuardEvents(::onBackground, ::onForeground, ::onScreenOff))
                else if (!running) disarm()
            }
        }
    }

    private fun disarm() { armed?.let { try { it.close() } catch (e: Exception) { /* already gone */ } }; armed = null }
    override fun onCleared() { disarm() }

    fun chooseDelay(seconds: Int) { if (seconds in PhoneMarkTimer.DELAYS) { _delay.value = seconds; store.write(seconds) } }
    fun mark() { timer.start(_delay.value) }
    fun cancel() = timer.cancel()
    fun markAnyway() = timer.markAnyway()
    fun dismiss() = timer.dismiss()
    fun onBackground() = timer.onBackground()
    fun onForeground() = timer.onForeground()
    fun onHomeHidden() = timer.onHomeHidden()
    fun onHomeShown() = timer.onHomeShown()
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
                                val paused = zone || com.rokid.context.phone.capture.PhoneCaptureControl.storedPauses({ com.rokid.context.memory.MemoryGraph.get(app).db.pauseDao() }, quietHours = { HubGraph.get(app).hudSettings.value.quietHours })()
                                PhoneMarkText.decide(zone, paused, MarkGraph.recorder(app).phonePhotoDecision())
                            }
                        },
                        record = { atMs, reason, gate -> MarkGraph.recorder(app).applyVoice(listOf(VoiceMark.Mark(null)), MarkOrigin.PHONE_CHAT, atMs, reason, gate) },
                        photoState = { atMs -> MarkGraph.recorder(app).phonePhotoState(atMs) },
                        gateNow = { syncGate(app) },
                    )
                },
                MarkDelayStore(app.getSharedPreferences(MarkDelayStore.PREFS, Context.MODE_PRIVATE)),
                { e -> appGuard(app, e) },
            )
        }

        /**
         * Every gate that can change while the save is suspended, read from in-memory state only (no suspension): screen off, a pause zone, an active pause record, quiet hours now.
         * The database-backed pause read happened at zero; this catches what began after it.
         */
        private fun syncGate(app: Context): String? {
            val now = System.currentTimeMillis()
            val hub = HubGraph.get(app)
            if (!(app.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive.let { it != false }) return MarkPhotoReason.CANCELLED
            if (ZoneHold.held || hub.activePauses.value.any { ZonePause.isZoneRecord(it.pauseId) }) return MarkPhotoReason.PAUSE_ZONE
            if (hub.activePauses.value.any { it.isActiveAt(now) }) return MarkPhotoReason.CAPTURE_PAUSED
            val q = hub.hudSettings.value.quietHours
            if (q != null && com.rokid.context.core.model.QuietWindow.occurrenceAt(q, now, java.time.ZoneId.systemDefault()) != null) return MarkPhotoReason.CAPTURE_PAUSED
            return null
        }

        /** The process leaving the screen (the activity observer would die with Home's composition) and a screen-off broadcast, both registered on the application. */
        private fun appGuard(app: Context, e: MarkGuardEvents): AutoCloseable {
            val owner = androidx.lifecycle.ProcessLifecycleOwner.get()
            val observer = androidx.lifecycle.LifecycleEventObserver { _, ev ->
                if (ev == androidx.lifecycle.Lifecycle.Event.ON_STOP) e.onBackground() else if (ev == androidx.lifecycle.Lifecycle.Event.ON_START) e.onForeground()
            }
            owner.lifecycle.addObserver(observer)
            val off = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context, i: android.content.Intent) { e.onScreenOff() } }
            androidx.core.content.ContextCompat.registerReceiver(app, off, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            return AutoCloseable { owner.lifecycle.removeObserver(observer); runCatching { app.unregisterReceiver(off) } }
        }
    }
}
