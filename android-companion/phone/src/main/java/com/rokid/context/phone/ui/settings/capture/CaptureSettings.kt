package com.rokid.context.phone.ui.settings.capture

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rokid.context.core.model.BATTERY_TARGET_HOURS_ALLOWED
import com.rokid.context.core.model.CameraWake
import com.rokid.context.core.model.CaptureMode
import com.rokid.context.core.model.HudSettings
import com.rokid.context.core.model.MotionLabel
import com.rokid.context.core.model.MARK_PHOTO_HOLD_DEFAULT_MS
import com.rokid.context.core.model.REST_STILL_SEC_ALLOWED
import com.rokid.context.core.model.REST_STILL_SEC_DEFAULT
import com.rokid.context.core.model.IMU_BATCH_MS_ALLOWED
import com.rokid.context.core.model.IMU_BATCH_MS_DEFAULT
import com.rokid.context.core.model.WALKING_HINT_SEC_ALLOWED
import com.rokid.context.core.model.WALKING_HINT_SEC_DEFAULT
import com.rokid.context.core.model.UPLOAD_BACKLOG_SEC_ALLOWED
import com.rokid.context.core.model.UPLOAD_BACKLOG_REST_DEFAULT_SEC
import com.rokid.context.core.model.UPLOAD_BACKLOG_VEHICLE_DEFAULT_SEC
import com.rokid.context.core.model.MARK_PHOTO_HOLD_OPTIONS_MS
import com.rokid.context.core.model.QUICK_LOOK_MS_ALLOWED
import com.rokid.context.core.model.REST_MINUTES_ALLOWED
import com.rokid.context.core.model.WORK_MINUTES_ALLOWED
import com.rokid.context.canvas.plan.ActivePlan
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.core.model.normalized
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Sensors
import com.rokid.context.core.ui.components.ChipRow
import com.rokid.context.core.ui.theme.PcColors
import com.rokid.context.phone.ui.settings.ChoiceRow
import com.rokid.context.phone.ui.settings.HudSettingsControl
import com.rokid.context.phone.ui.settings.NoticeText
import com.rokid.context.phone.ui.settings.SettingsCard
import com.rokid.context.phone.ui.settings.SettingsPage
import com.rokid.context.phone.ui.settings.SwitchRow
import com.rokid.context.work.frames.KeyframeStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Glasses `CaptureCadence` accepts 30 s – 1 h (Phase 3 ruling); everything shown or saved is clamped to that. */
object CaptureIntervals {
    const val MIN_SEC = 30
    const val MAX_SEC = 3_600
    val PRESETS_SEC = listOf(30, 60, 120, 300, 600, 900, 1_800, 3_600)

    fun clamp(sec: Int): Int = sec.coerceIn(MIN_SEC, MAX_SEC)
    fun label(sec: Int): String = when {
        sec >= 3_600 && sec % 3_600 == 0 -> "${sec / 3_600} h"
        sec >= 60 && sec % 60 == 0 -> "${sec / 60} min"
        else -> "$sec s"
    }
    /** The presets, plus a stored custom value so it stays selectable. */
    fun options(current: Int): List<Int> = (PRESETS_SEC + clamp(current)).distinct().sorted()
}

/** Quick look labels: 1 s, 1.5 s, 2 s, 3 s. */
object CaptureLabels {
    fun quickLook(ms: Int): String = if (ms % 1_000 == 0) "${ms / 1_000} s" else "${ms / 1_000}.${(ms % 1_000) / 100} s"
    fun pace(ms: Long): String = "${ms / 1_000} s"
    /** Whole seconds up to a minute, then minutes ("30 s", "1 min", "2 min"). */
    fun seconds(sec: Int): String = if (sec < 60) "$sec s" else "${sec / 60} min"
    /** Upload backlog: 0 = "At once". */
    fun backlog(sec: Int): String = if (sec <= 0) "At once" else seconds(sec)
}

data class CaptureSettingsUiState(
    val mode: CaptureMode = CaptureMode.SMART,
    val intervalSec: Int = 300,
    val quickLookMs: Int = 1_000,
    val pauseWhenNotWorn: Boolean = true,
    /** Fix wave H: blink a mark on the HUD for each saved keyframe. */
    val captureCue: Boolean = true,
    val workMinutes: Int = 45,
    val restMinutes: Int = 15,
    val paceMs: Long = AiCallPaceStore.DEFAULT_MS,
    /** Keyframes stored in the last hour (the glasses send no SessionStatus, so the phone counts its own). */
    val keyframesPerHour: Int = 0,
    val wake: CameraWake = CameraWake.SETTLE,
    val batteryTargetHours: Int = 0,
    val pauseWhenPhoneInUse: Boolean = false,
    val workRestEnabled: Boolean = false,
    val motionLabel: MotionLabel = MotionLabel.NONE,
    val motionSourcesOff: List<String> = emptyList(),
    /** The committed context state in words (Unknown / Resting / Walking / Passenger / Driving / Flying). */
    val contextWord: String = "Unknown",
    val wearParkEnabled: Boolean = true,
    val wearParkUnknownSec: Int = 120,
    val wearParkWornSec: Int = 600,
    /** Hi Rokid's wear signal reached the phone. */
    val wearSignalKnown: Boolean = true,
    /** The signal has been missing for more than [WearGuide.MISSING_AFTER_MS]. */
    val wearMissingLong: Boolean = false,
    /** The active canvas capture plan (S12): the rows it resolved show "Frozen in canvas plan vN" and the Capture plan row offers "Use settings". Null when settings run the capture. */
    val plan: ActivePlan? = null,
    /** Settings > Capture > Window tolerance: percent of a window's seconds that must have sensor data (applies to plans compiled from now on). */
    val windowMinValidPct: Int = WindowToleranceStore.DEFAULT,
    /** Settings > Capture > Glasses watchdog (minutes of silence before it acts; seconds between its checks). */
    val watchdogSilentMin: Int = CaptureTimingStore.DEFAULT_SILENT_MIN,
    val watchdogTickSec: Int = CaptureTimingStore.DEFAULT_TICK_SEC,
    /** Settings > Capture > Stop when the glasses are away: minutes (5..120), 0 = Never. */
    val autoStopMin: Int = com.rokid.context.phone.hub.BackgroundPolicy.AUTO_STOP_DEFAULT_MIN,
    /** Settings > Capture > Forget: seconds around a forgotten photo whose marks and Moments go with it. */
    val forgetRadiusSec: Int = CaptureTimingStore.DEFAULT_FORGET_RADIUS_SEC,
    /** Settings > Capture > Forget: how much a Forget photo / fact / Moment removes (default Photo). */
    val forgetScope: com.rokid.context.memory.forget.ForgetScope = com.rokid.context.memory.forget.ForgetScope.PHOTO,
    /** Moment and Scene Forget scope are experimental: offered only while Developer mode is on. */
    val developerMode: Boolean = false,
    /** Settings > Capture > Scenes: rebuilds a day (more often = more compute). */
    val sceneRebuildsPerDay: Int = com.rokid.context.canvas.moment.SceneCadence.DEFAULT_PER_DAY,
    /** Settings > Capture > Mark photo hold: how long the camera stays open for the photo of a mark (v0.9.6; a mark photo is taken even while capture is paused). */
    val markPhotoHoldMs: Int = MARK_PHOTO_HOLD_DEFAULT_MS,
    /** Settings > Capture schedule > Frequency: seconds of stillness before the slow sitting row; and the motion-sensor batching in ms (10 Dec). */
    val restStillSec: Int = REST_STILL_SEC_DEFAULT,
    val imuBatchMs: Int = IMU_BATCH_MS_DEFAULT,
    val walkingHintSec: Int = WALKING_HINT_SEC_DEFAULT,
    /** Settings > Capture schedule > Frequency > Motion sensors while paused: true = stop them, false = keep them slow (11 Dec). */
    val pauseStopsSensors: Boolean = true,
    /** Settings > Capture schedule > Upload backlog: seconds kept frames wait before sending while sitting, and while in a vehicle (0 = at once). */
    val uploadBacklogRestSec: Int = UPLOAD_BACKLOG_REST_DEFAULT_SEC,
    val uploadBacklogVehicleSec: Int = UPLOAD_BACKLOG_VEHICLE_DEFAULT_SEC,
) {
    /** 0 Smart, 1 Settle, 2 Fixed. */
    val modeIndex: Int get() = when {
        mode == CaptureMode.FIXED -> 2
        wake == CameraWake.SETTLE -> 1
        else -> 0
    }

    /** "Smart · N keyframes in the last 10 min": the hourly count scaled to 10 min. */
    val statusLine: String get() {
        val n = Math.round(keyframesPerHour / 6.0).toInt()
        return "${listOf("Smart", "Settle", "Fixed")[modeIndex]} \u00b7 $n keyframe${if (n == 1) "" else "s"} in the last 10 min"
    }
}

class CaptureSettingsViewModel(
    private val hud: HudSettingsControl,
    private val pace: AiCallPaceStore = AiCallPaceStore(),
    private val keyframes: StateFlow<KeyframeStats> = MutableStateFlow(KeyframeStats()),
    private val context: kotlinx.coroutines.flow.Flow<ContextState> = MutableStateFlow(ContextState.UNKNOWN),
    /** Phone clock ms since Hi Rokid's wear signal went missing; null = available. */
    private val wearUnknownSince: StateFlow<Long?> = MutableStateFlow(null),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Re-evaluates the missing-signal warning; the destination passes the 30 s one (a ViewModel never polls). */
    private val ticker: kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.flowOf(Unit),
    private val plan: CapturePlanControl = CapturePlanControl.None,
    private val tolerance: WindowToleranceStore = WindowToleranceStore(),
    private val timing: CaptureTimingStore = CaptureTimingStore(),
    private val sceneRebuilds: SceneRebuildControl = SceneRebuildControl.None,
) : ViewModel() {
    private val sceneState = MutableStateFlow(com.rokid.context.canvas.moment.SceneCadence.DEFAULT_PER_DAY)
    init { viewModelScope.launch { runCatching { sceneState.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { sceneRebuilds.perDay() } } } }
    private class Timings(val autoStop: Int, val silent: Int, val tick: Int, val radius: Int, val scenes: Int, val scope: com.rokid.context.memory.forget.ForgetScope, val dev: Boolean)
    private val timings = combine(combine(timing.silentMin, timing.autoStopMin) { a, b -> a to b }, timing.tickSec, timing.forgetRadiusSec, sceneState, combine(timing.forgetScope, timing.developerMode) { s, dev -> s to dev }) { a, b, c, d, e -> Timings(a.second, a.first, b, c, d, e.first, e.second) }
    private fun of(h: HudSettings, paceMs: Long, kf: KeyframeStats, cs: ContextState, active: ActivePlan?, tol: Int = tolerance.pct.value): CaptureSettingsUiState {
        val n = h.normalized()
        return CaptureSettingsUiState(n.captureMode, CaptureIntervals.clamp(n.captureIntervalSec), n.quickLookMs, n.pauseWhenNotWorn, n.captureCue, n.workMinutes, n.restMinutes, paceMs, kf.keyframesPerHour, n.cameraWake, n.batteryTargetHours, n.pauseWhenPhoneInUse, n.workRestEnabled, n.motionLabel, n.motionSourcesOff, ContextSourcesUiState.word(cs), n.wearParkEnabled, n.wearParkUnknownSec, n.wearParkWornSec, plan = active, windowMinValidPct = tol, markPhotoHoldMs = n.markPhotoHoldMs).copy(restStillSec = n.restStillSec, imuBatchMs = n.imuBatchMs, walkingHintSec = n.walkingHintSec, pauseStopsSensors = n.pauseStopsSensors, uploadBacklogRestSec = n.uploadBacklogRestSec, uploadBacklogVehicleSec = n.uploadBacklogVehicleSec)
    }
    private val wear = combine(wearUnknownSince, ticker) { since, _ -> since }
    val state: StateFlow<CaptureSettingsUiState> = combine(combine(hud.settings, pace.paceMs, keyframes, context, plan.active, ::of), wear, tolerance.pct, timings) { ui, since, tol, t ->
        ui.copy(wearSignalKnown = since == null, wearMissingLong = WearGuide.missingLong(since, clock()), windowMinValidPct = tol,
            watchdogSilentMin = t.silent, autoStopMin = t.autoStop, watchdogTickSec = t.tick, forgetRadiusSec = t.radius, sceneRebuildsPerDay = t.scenes, forgetScope = t.scope, developerMode = t.dev)
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), of(hud.settings.value, pace.paceMs.value, keyframes.value, ContextState.UNKNOWN, null))

    fun setMode(m: CaptureMode) = hud.update { it.copy(captureMode = m) }
    /** 0 Smart (motion wake), 1 Settle, 2 Fixed (wake untouched). */
    fun setModeChoice(i: Int) = hud.update {
        when (i) {
            0 -> it.copy(captureMode = CaptureMode.SMART, cameraWake = CameraWake.MOTION)
            1 -> it.copy(captureMode = CaptureMode.SMART, cameraWake = CameraWake.SETTLE)
            else -> it.copy(captureMode = CaptureMode.FIXED)
        }
    }
    fun setBatteryTarget(h: Int) = hud.update { it.copy(batteryTargetHours = h).normalized() }
    fun setPauseWhenPhoneInUse(on: Boolean) = hud.update { it.copy(pauseWhenPhoneInUse = on) }
    fun setInterval(sec: Int) = hud.update { it.copy(captureIntervalSec = CaptureIntervals.clamp(sec)) }
    /** Kept for callers that still toggle the legacy field; the protocol ignores it. */
    fun setBurst(on: Boolean) = hud.update { it.copy(burstOnChange = on) }
    fun setQuickLook(ms: Int) = hud.update { it.copy(quickLookMs = ms).normalized() }
    fun setMarkPhotoHold(ms: Int) = hud.update { it.copy(markPhotoHoldMs = ms).normalized() }
    fun setRestStill(sec: Int) = hud.update { it.copy(restStillSec = sec).normalized() }
    fun setImuBatch(ms: Int) = hud.update { it.copy(imuBatchMs = ms).normalized() }
    fun setWalkingHint(sec: Int) = hud.update { it.copy(walkingHintSec = sec).normalized() }
    fun setPauseStopsSensors(stop: Boolean) = hud.update { it.copy(pauseStopsSensors = stop).normalized() }
    fun setBacklogRest(sec: Int) = hud.update { it.copy(uploadBacklogRestSec = sec).normalized() }
    fun setBacklogVehicle(sec: Int) = hud.update { it.copy(uploadBacklogVehicleSec = sec).normalized() }
    fun setPauseWhenNotWorn(on: Boolean) = hud.update { it.copy(pauseWhenNotWorn = on) }
    fun setWearParkEnabled(on: Boolean) = hud.update { it.copy(wearParkEnabled = on) }
    fun setWearParkUnknownSec(sec: Int) = hud.update { it.copy(wearParkUnknownSec = sec).normalized() }
    fun setWearParkWornSec(sec: Int) = hud.update { it.copy(wearParkWornSec = sec).normalized() }
    fun setCaptureCue(on: Boolean) = hud.update { it.copy(captureCue = on) }
    /** A Work over 45 min raises a lower Rest to 15 ([normalized]). */
    fun setWork(min: Int) = hud.update { it.copy(workMinutes = min).normalized() }
    fun setRest(min: Int) = hud.update { it.copy(restMinutes = min).normalized() }
    fun setWorkRestEnabled(on: Boolean) = hud.update { it.copy(workRestEnabled = on).normalized() }
    fun setMotionLabel(l: MotionLabel) = hud.update { it.copy(motionLabel = l).normalized() }
    /** [on] = the source is used; off ids are stored. glasses_imu is always on (no-op). */
    fun setMotionSource(id: String, on: Boolean) {
        if (id == "glasses_imu") return
        hud.update { it.copy(motionSourcesOff = (it.motionSourcesOff.filter { s -> s != id } + if (on) emptyList() else listOf(id))).normalized() }
    }
    fun setPace(ms: Long) = pace.set(ms)
    fun setWindowTolerance(pct: Int) = tolerance.set(pct)
    fun setWatchdogSilentMin(min: Int) = timing.setSilentMin(min)
    fun setWatchdogTickSec(sec: Int) = timing.setTickSec(sec)
    fun setAutoStopMin(min: Int) = timing.setAutoStopMin(min)
    fun setForgetRadiusSec(sec: Int) = timing.setForgetRadiusSec(sec)
    fun setForgetScope(scope: com.rokid.context.memory.forget.ForgetScope) = timing.setForgetScope(scope)
    fun setSceneRebuilds(perDay: Int) {
        val n = perDay.coerceIn(1, com.rokid.context.canvas.moment.SceneCadence.MAX_PER_DAY)
        sceneState.value = n
        viewModelScope.launch { runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { sceneRebuilds.set(n) } } }
    }
    /** "Use settings" (S26): the capture overrides are disabled and the settings run the capture again. */
    fun useSettings() { viewModelScope.launch { runCatching { plan.useSettings() } } }
}

@Composable
fun CaptureSettingsScreen(
    state: CaptureSettingsUiState, onBack: () -> Unit,
    onRestStill: (Int) -> Unit = {}, onImuBatch: (Int) -> Unit = {}, onWalkingHint: (Int) -> Unit = {}, onPauseStopsSensors: (Boolean) -> Unit = {}, onBacklogRest: (Int) -> Unit = {}, onBacklogVehicle: (Int) -> Unit = {},
    onModeChoice: (Int) -> Unit = {}, onBatteryTarget: (Int) -> Unit = {}, onPauseWhenPhoneInUse: (Boolean) -> Unit = {}, onInterval: (Int) -> Unit = {}, onQuickLook: (Int) -> Unit = {}, onMarkPhotoHold: (Int) -> Unit = {},
    onPauseWhenNotWorn: (Boolean) -> Unit = {}, onCaptureCue: (Boolean) -> Unit = {}, onWork: (Int) -> Unit = {}, onRest: (Int) -> Unit = {}, onPace: (Long) -> Unit = {}, onWindowTolerance: (Int) -> Unit = {},
    onWatchdogSilent: (Int) -> Unit = {}, onWatchdogTick: (Int) -> Unit = {}, onAutoStop: (Int) -> Unit = {}, onForgetRadius: (Int) -> Unit = {}, onForgetScope: (com.rokid.context.memory.forget.ForgetScope) -> Unit = {}, onSceneRebuilds: (Int) -> Unit = {},
    onWorkRestEnabled: (Boolean) -> Unit = {}, onMotionLabel: (MotionLabel) -> Unit = {}, onOpenContext: () -> Unit = {}, onUseSettings: () -> Unit = {}, onOpenSignals: () -> Unit = {},
    onWearParkEnabled: (Boolean) -> Unit = {}, onWearParkUnknown: (Int) -> Unit = {}, onWearParkWorn: (Int) -> Unit = {}, onOpenHiRokid: (() -> Unit)? = null,
    /** Run in the background card: already exempt from battery optimization, and the user's tap on the button (the destination starts the system dialog). */
    batteryExempt: Boolean = false, onRequestBattery: () -> Unit = {},
    /** Settings > Capture > AI: the battery level above which on-device indexing runs without a charger ([IndexBatteryStore]). */
    indexBatteryPct: Int = com.rokid.context.ai.embed.LocalModelPower.DEFAULT_MIN_BATTERY_PCT, onIndexBattery: (Int) -> Unit = {},
    /** Settings > Capture > AI: the battery levels (phone, glasses) at or below which cards and optional background AI pause ([PauseBatteryStore]); 0 = never. */
    pausePhonePct: Int = PauseBatteryStore.DEFAULT, onPausePhone: (Int) -> Unit = {}, pauseGlassesPct: Int = PauseBatteryStore.DEFAULT, onPauseGlasses: (Int) -> Unit = {},
    /** Place checks keep running in the system Battery Saver ([PauseBatteryStore.placeInSaver]). */
    placeInSaver: Boolean = true, onPlaceInSaver: (Boolean) -> Unit = {},
    /** WP-C: the one-line Head-up display tip (null = nothing new) and its "Got it". */
    headUpTip: String? = null, onHeadUpTipAck: () -> Unit = {},
    /** 11 Dec: the Health Connect labels card (null in tests that do not need it). */
    healthLabels: (@Composable () -> Unit)? = null,
    /** 12 Dec: the battery saver dial for the glasses ([BatterySaverViewModel.LABELS] index: 0 = Off, the user's own settings); null = the card is not shown (tests). */
    saverLevel: Int? = null, saverCustom: String? = null, onSaverLevel: (Int) -> Unit = {}, photosPerHourIndex: Int = 0, onPhotosPerHour: (Int) -> Unit = {},
) {
    val options = CaptureIntervals.options(state.intervalSec)
    val longWork = state.workMinutes > 45
    SettingsPage("Capture schedule", onBack, tag = "capture_settings") {
        headUpTip?.let { tip ->
            item {
                SettingsCard {
                    NoticeText(tip, tag = "head_up_tip")
                    com.rokid.context.phone.ui.settings.SecondaryAction("Got it", onHeadUpTipAck, tag = "head_up_tip_ack")
                }
            }
        }
        state.plan?.let { plan ->
            item {
                SettingsCard(Modifier.testTag("capture_plan")) {
                    androidx.compose.foundation.layout.Box(Modifier.testTag("capture_plan_row")) {
                        ChipRow(Icons.Outlined.Sensors, PcColors.ChipSky, plan.settingsRow, "Tap to run the capture from these settings again", onClick = onUseSettings)
                    }
                }
            }
        }
        saverLevel?.let { lvl ->
            item {
                SettingsCard(Modifier.testTag("battery_saver_card")) {
                    Text("Battery saver (glasses)", style = MaterialTheme.typography.titleMedium)
                    ChoiceRow("Level", BatterySaverViewModel.LABELS.mapIndexed { i, l -> if (i == 0 && saverCustom != null) "Custom (was $saverCustom)" else l }, lvl, onSaverLevel, tag = "battery_saver_level")
                    ChoiceRow("Photos per hour", BatterySaverViewModel.PHOTO_LABELS, photosPerHourIndex, onPhotosPerHour, tag = "photos_per_hour")
                    NoticeText("Its own limit: the saver level suggests one when you pick it, and you can change it after. Photos you take on purpose (a mark, a manual photo, an Ask photo) are never held back.", tag = "photos_per_hour_note")
                    NoticeText("One dial for the settings below. Off leaves them as you set them; change one by hand and the dial reads Off again. Medium and above use the phone's context to take fewer photos while you sit.", tag = "battery_saver_note")
                }
            }
        }
        item {
            SettingsCard {
                Text("How the glasses take photos", style = MaterialTheme.typography.titleMedium)
                NoticeText(state.statusLine, tag = "capture_status")
                ChoiceRow("Capture mode", listOf("Smart", "Settle", "Fixed"), state.modeIndex, onModeChoice, tag = "mode")
                state.plan?.let { NoticeText(it.frozenLabel, tag = "frozen_mode") }
                if (state.mode == CaptureMode.FIXED) {
                    ChoiceRow("Every", options.map(CaptureIntervals::label), options.indexOf(state.intervalSec), { onInterval(options[it]) }, tag = "interval")
                    state.plan?.let { NoticeText(it.frozenLabel, tag = "frozen_interval") }
                    NoticeText("Doubled automatically when the glasses battery is low.")
                } else if (state.wake == CameraWake.SETTLE) {
                    NoticeText("Photos only when your head settles on something (about 1.5\u20132 s). Uses much less battery.", tag = "settle_note")
                } else {
                    NoticeText("Smart takes photos when you look at something new. Needs the latest glasses app; older glasses keep taking photos at a fixed interval.", tag = "smart_note")
                    ChoiceRow("Quick look", QUICK_LOOK_MS_ALLOWED.map(CaptureLabels::quickLook), QUICK_LOOK_MS_ALLOWED.indexOf(state.quickLookMs), { onQuickLook(QUICK_LOOK_MS_ALLOWED[it]) }, tag = "quick_look")
                    NoticeText("Shorter catches quicker glances; the camera light is on more.", tag = "quick_look_note")
                    state.plan?.let { NoticeText(it.frozenLabel, tag = "frozen_quick_look") }
                }
                ChoiceRow("Battery target", BATTERY_TARGET_HOURS_ALLOWED.map { if (it == 0) "Off" else "$it h" }, BATTERY_TARGET_HOURS_ALLOWED.indexOf(state.batteryTargetHours), { onBatteryTarget(BATTERY_TARGET_HOURS_ALLOWED[it]) }, tag = "battery_target")
                NoticeText("Takes fewer photos when the glasses battery would not last this long.")
                val hold = MARK_PHOTO_HOLD_OPTIONS_MS.minBy { kotlin.math.abs(it - state.markPhotoHoldMs) }
                ChoiceRow("Mark photo hold", MARK_PHOTO_HOLD_OPTIONS_MS.map(CaptureLabels::quickLook), MARK_PHOTO_HOLD_OPTIONS_MS.indexOf(hold), { onMarkPhotoHold(MARK_PHOTO_HOLD_OPTIONS_MS[it]) }, tag = "mark_photo_hold")
                NoticeText("A mark opens the camera and keeps one photo, even when capture is paused or the battery would stop it. The camera stays on this long.", tag = "mark_photo_hold_note")
                SwitchRow("Pause when not worn", null, state.pauseWhenNotWorn, onPauseWhenNotWorn, tag = "pause_not_worn")
                SwitchRow("Pause while I use my phone", null, state.pauseWhenPhoneInUse, onPauseWhenPhoneInUse, tag = "pause_phone_use")
            }
        }
        item {
            SettingsCard(Modifier.testTag("frequency_card")) {
                Text("Frequency", style = MaterialTheme.typography.titleMedium)
                if (saverLevel == null || state.developerMode) { // managed by the battery saver dial: Developer mode only
                ChoiceRow("Slow capture after stillness", REST_STILL_SEC_ALLOWED.map(CaptureLabels::seconds), REST_STILL_SEC_ALLOWED.indexOf(state.restStillSec), { onRestStill(REST_STILL_SEC_ALLOWED[it]) }, tag = "rest_still")
                NoticeText("When your head has been still this long (sitting), capture drops to at most 2 photos a minute. Any movement or a glance brings it back. Walking and driving keep the normal rate.", tag = "rest_still_note")
                }
                ChoiceRow("Walking detection delay", WALKING_HINT_SEC_ALLOWED.map { if (it == 0) "At once" else "$it s" }, WALKING_HINT_SEC_ALLOWED.indexOf(state.walkingHintSec), { onWalkingHint(WALKING_HINT_SEC_ALLOWED[it]) }, tag = "walking_hint")
                NoticeText("How long the glasses must keep saying you are walking before it counts. Short (5 to 10 s) for places of interest close together, such as a monastery; long (30 to 60 s) ignores head movements while you sit.", tag = "walking_hint_note")
                if (saverLevel == null || state.developerMode) {
                ChoiceRow("Motion sensors while paused", listOf("Keep slow", "Stop"), if (state.pauseStopsSensors) 1 else 0, { onPauseStopsSensors(it == 1) }, tag = "pause_sensors")
                NoticeText("After 10 seconds of a pause (or while the phone is in use), Stop turns the glasses' gyroscope and accelerometer off completely; only the wear sensor stays. They come back the moment the pause ends. Keep slow is the old behaviour: sensors slow to 10 Hz after the same 10 seconds.", tag = "pause_sensors_note")
                ChoiceRow("Motion sensor batching", IMU_BATCH_MS_ALLOWED.map { if (it == 0) "Off" else "$it ms" }, IMU_BATCH_MS_ALLOWED.indexOf(state.imuBatchMs), { onImuBatch(IMU_BATCH_MS_ALLOWED[it]) }, tag = "imu_batch")
                NoticeText("The glasses deliver their motion readings in small groups instead of one by one, which saves battery. A glance is seen up to this much later.", tag = "imu_batch_note")
                }
            }
        }
        item {
            SettingsCard(Modifier.testTag("upload_backlog_card")) {
                Text("Upload backlog", style = MaterialTheme.typography.titleMedium)
                NoticeText("Photos are sent at once. Holding them for 30 seconds or more is switched off until Forget can also remove a photo that is still waiting on the glasses.", tag = "backlog_note")
            }
        }
        item { WearDetectionCard(state, onWearParkEnabled, onWearParkUnknown, onWearParkWorn, onOpenHiRokid) }
        healthLabels?.let { card -> item { card() } }
        item {
            SettingsCard {
                Text("Work and rest", style = MaterialTheme.typography.titleMedium)
                SwitchRow("Work and rest", "Off: capture never rests. On: rest captures glances only, at most 2 photos a minute.", state.workRestEnabled, onWorkRestEnabled, tag = "work_rest")
                state.plan?.let { NoticeText(it.frozenLabel, tag = "frozen_work_rest") }
                if (state.workRestEnabled) {
                    ChoiceRow("Work", WORK_MINUTES_ALLOWED.map { "$it min" }, WORK_MINUTES_ALLOWED.indexOf(state.workMinutes), { onWork(WORK_MINUTES_ALLOWED[it]) }, tag = "work")
                    val locked = if (longWork) REST_MINUTES_ALLOWED.indices.filter { REST_MINUTES_ALLOWED[it] < 15 }.toSet() else emptySet()
                    ChoiceRow("Rest", REST_MINUTES_ALLOWED.map { "$it min" }, REST_MINUTES_ALLOWED.indexOf(state.restMinutes), { onRest(REST_MINUTES_ALLOWED[it]) }, tag = "rest",
                        disabled = locked, disabledReason = "needs Work of 45 min or less")
                    if (longWork) NoticeText("Rest is at least 15 min when Work is over 45 min.", tag = "rest_note")
                }
                SwitchRow("Capture blink on HUD", null, state.captureCue, onCaptureCue, tag = "capture_cue")
            }
        }
        item {
            SettingsCard(Modifier.testTag("motion_sources")) {
                Text("Motion sources", style = MaterialTheme.typography.titleMedium)
                SwitchRow("Glasses motion sensor", "Always on", true, {}, tag = "source_glasses_imu", enabled = false)
                androidx.compose.foundation.layout.Box(Modifier.testTag("context_sources_link")) {
                    ChipRow(Icons.Outlined.Sensors, PcColors.ChipSky, "Phone, car, watch and photo context", state.contextWord, onClick = onOpenContext)
                }
                Text("Motion labels (training)", style = MaterialTheme.typography.titleMedium)
                val labels = listOf("None", "Sitting", "Glancing", "Chores", "Eating", "Walking", "Not worn")
                ChoiceRow("Motion label", labels, MotionLabel.entries.indexOf(state.motionLabel), { onMotionLabel(MotionLabel.entries[it]) }, tag = "motion_label")
                if (state.motionLabel != MotionLabel.NONE) NoticeText("Recording motion features on the glasses. Set back to None when done.", tag = "motion_label_note")
            }
        }
        item {
            SettingsCard {
                Text("AI", style = MaterialTheme.typography.titleMedium)
                val paces = AiCallPaceStore.OPTIONS_MS
                ChoiceRow("AI call pace", paces.map(CaptureLabels::pace), paces.indexOf(state.paceMs), { onPace(paces[it]) }, tag = "pace")
                NoticeText("One background AI call per this long.")
                val levels = com.rokid.context.ai.embed.LocalModelPower.OPTIONS_PCT
                ChoiceRow("On-device indexing on battery", levels.map { "Above $it%" }, levels.indexOf(indexBatteryPct).coerceAtLeast(0), { onIndexBattery(levels[it]) }, tag = "index_battery")
                NoticeText("Below this, and not charging, new memories wait for a charger before semantic search can find them. Lower keeps search fresher and uses more battery.")
                val pauseLevels = PauseBatteryStore.OPTIONS
                ChoiceRow("Pause cards and background AI: phone battery", pauseLevels.map { if (it == 0) "Never" else "At or below $it%" }, pauseLevels.indexOf(pausePhonePct).coerceAtLeast(0), { onPausePhone(pauseLevels[it]) }, tag = "pause_phone")
                ChoiceRow("Pause cards and background AI: glasses battery", pauseLevels.map { if (it == 0) "Never" else "At or below $it%" }, pauseLevels.indexOf(pauseGlassesPct).coerceAtLeast(0), { onPauseGlasses(pauseLevels[it]) }, tag = "pause_glasses")
                NoticeText("At or below these levels (the phone only while it is not charging) place cards and optional background AI calls wait, so the battery lasts. Capture itself keeps running. Default 20%. Never = no battery pause (heat still applies). Battery Saver still pauses background AI calls.")
                SwitchRow("Place checks in Battery Saver", "On: place cards keep checking where you are while Battery Saver is on (the battery limits above still apply). Off: Battery Saver pauses place cards too.", placeInSaver, onPlaceInSaver, tag = "place_in_saver")
            }
        }
        item {
            SettingsCard {
                Text("Capture windows", style = MaterialTheme.typography.titleMedium)
                val pcts = WindowToleranceStore.options(state.windowMinValidPct)
                ChoiceRow("Window tolerance (% of seconds with sensor data)", pcts.map { "$it%" }, pcts.indexOf(state.windowMinValidPct), { onWindowTolerance(pcts[it]) }, tag = "window_tolerance")
                NoticeText("A canvas window answers once this share of its seconds had sensor data (90% of 60 s is 54 s). Applies to plans compiled from now on; each window can set its own in the editor.", tag = "window_tolerance_note")
            }
        }
        item {
            SettingsCard {
                Text("Glasses watchdog", style = MaterialTheme.typography.titleMedium)
                val silent = CaptureTimingStore.SILENT_MIN_PRESETS
                ChoiceRow("Silence before it acts", silent.map { "$it min" }, silent.indexOf(state.watchdogSilentMin), { onWatchdogSilent(silent[it]) }, tag = "watchdog_silent")
                val ticks = CaptureTimingStore.TICK_SEC_PRESETS
                ChoiceRow("Check every", ticks.map { "$it s" }, ticks.indexOf(state.watchdogTickSec), { onWatchdogTick(ticks[it]) }, tag = "watchdog_tick")
                NoticeText("How long the glasses app may stay quiet before the phone reopens it, and how often the phone looks. Off while capture is paused.", tag = "watchdog_note")
            }
        }
        item {
            SettingsCard {
                Text("Forget and Scenes", style = MaterialTheme.typography.titleMedium)
                val radii = CaptureTimingStore.FORGET_RADIUS_SEC_PRESETS
                ChoiceRow("Photo Forget radius", radii.map { "$it s" }, radii.indexOf(state.forgetRadiusSec), { onForgetRadius(radii[it]) }, tag = "forget_radius")
                NoticeText("Forgetting a photo also removes the marks, Moments and results within this time of it.", tag = "forget_radius_note")
                val scopes = com.rokid.context.memory.forget.ForgetScope.values().toList()
                ChoiceRow("Forget scope", scopes.map { com.rokid.context.phone.ui.memory.ForgetScopeCopy.label(it) }, scopes.indexOf(state.forgetScope), { onForgetScope(scopes[it]) }, tag = "forget_scope",
                    disabled = if (state.developerMode) emptySet() else setOf(1, 2), disabledReason = com.rokid.context.phone.ui.memory.ForgetScopeCopy.EXPERIMENTAL)
                if (!state.developerMode) NoticeText(com.rokid.context.phone.ui.memory.ForgetScopeCopy.EXPERIMENTAL, tag = "forget_scope_experimental")
                scopes.forEach { NoticeText(com.rokid.context.phone.ui.memory.ForgetScopeCopy.settingLine(it), tag = "forget_scope_note_${it.name.lowercase()}") }
                val rebuilds = (com.rokid.context.canvas.moment.SceneCadence.PRESETS_PER_DAY + state.sceneRebuildsPerDay).distinct().sorted()
                ChoiceRow("Scene rebuilds per day", rebuilds.map { "$it" }, rebuilds.indexOf(state.sceneRebuildsPerDay), { onSceneRebuilds(rebuilds[it]) }, tag = "scene_rebuilds")
                NoticeText("More often = more compute.", tag = "scene_rebuilds_note")
            }
        }
        item { AutoStopCard(state.autoStopMin, onAutoStop) }
        item { BackgroundRunCard(batteryExempt, onRequestBattery) }
        item {
            SettingsCard {
                androidx.compose.foundation.layout.Box(Modifier.testTag("signals_link")) {
                    ChipRow(Icons.Outlined.Sensors, PcColors.ChipSky, "Signals and classifier thresholds", "Which signals guards use, walking and head-moving cut-offs", onClick = onOpenSignals)
                }
            }
        }
    }
}
