package com.rokid.context.glasses.capture

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.rokid.context.core.model.context.ContextPolicies
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.glasses.capture.motion.MotionHintSender
import com.rokid.context.glasses.capture.diag.DiagFlags
import com.rokid.context.glasses.capture.diag.DiagLog
import com.rokid.context.glasses.capture.diag.StatusLogThrottle
import androidx.camera.core.ImageProxy
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.rokid.context.core.model.CaptureMode
import com.rokid.context.core.model.MotionState
import com.rokid.context.glasses.BufferResult
import com.rokid.context.glasses.BuildConfig
import com.rokid.context.glasses.GlassesRuntime
import com.rokid.context.glasses.capture.keyframe.Candidate
import com.rokid.context.glasses.capture.keyframe.GateResult
import com.rokid.context.glasses.capture.keyframe.KeyframeGate
import com.rokid.context.glasses.capture.keyframe.PrefsGateStore
import com.rokid.context.glasses.capture.plan.AutoRevert
import com.rokid.context.glasses.capture.plan.GlanceGuard
import com.rokid.context.glasses.capture.trace.TraceInfo
import com.rokid.context.glasses.capture.trace.appliedTraceInfo
import com.rokid.context.glasses.capture.trace.TraceSettingsHash
import com.rokid.context.glasses.capture.plan.ShadowCounts
import com.rokid.context.glasses.capture.plan.ShadowRunner
import com.rokid.context.glasses.capture.motion.AndroidSensorFeed
import com.rokid.context.glasses.capture.motion.GlanceParams
import com.rokid.context.glasses.capture.motion.MotionClassifier
import com.rokid.context.glasses.capture.session.movementSignals
import com.rokid.context.glasses.capture.motion.SensorFeed
import com.rokid.context.glasses.capture.session.AndroidKeyframeEncoder
import com.rokid.context.glasses.capture.session.BatteryBudget
import com.rokid.context.glasses.capture.session.CaptureProfile
import com.rokid.context.glasses.capture.session.SensorRatePolicy
import com.rokid.context.glasses.capture.session.DiagStats
import com.rokid.context.glasses.capture.diag.Heartbeat
import com.rokid.context.glasses.capture.diag.PowerLedger
import com.rokid.context.glasses.capture.diag.PowerProbe
import com.rokid.context.glasses.capture.diag.ProbeCounters
import com.rokid.context.glasses.capture.diag.ProbeExtra
import com.rokid.context.glasses.capture.motion.SensorRate
import com.rokid.context.glasses.capture.session.CameraXBind
import com.rokid.context.glasses.capture.session.CameraXSamplingCamera
import com.rokid.context.glasses.capture.session.KeyframeEncoder
import com.rokid.context.glasses.capture.session.HeatGuard
import com.rokid.context.glasses.capture.session.HeatLevel
import com.rokid.context.glasses.capture.session.HeatPoller
import com.rokid.context.glasses.capture.session.HeatReading
import com.rokid.context.glasses.capture.session.ImageProxyFrame
import com.rokid.context.glasses.capture.session.SamplingSession
import com.rokid.context.glasses.capture.session.WorkRest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * The capture owner (spec §3.1, P1.1): a foreground camera service. In Smart mode it runs a [SamplingSession] (motion-driven
 * camera, keyframes with metadata) while the HUD keep-alive is up; the AlarmManager chain is then only a watchdog. In Fixed
 * mode (and for rest captures, "Capture now" while the session cannot sample, the 30 s fallback and a background wake) one
 * frame is taken per [captureNow] through the same [KeyframeGate]; [FrameGuard] keeps the battery and dark skips. Every
 * camera use goes through `GlassesRuntime.cameraOwner`, so a mode switch releases the session before a Fixed capture runs.
 * Local pauses are checked first (fail-closed). Logs carry counts and states only (tag PcCapture).
 */
class CaptureService : LifecycleService() {
    /** A throw in a launched job must never crash the process on Main; only the exception's simple name is logged. */
    private val errors = CoroutineExceptionHandler { _, e -> DiagLog.w(TAG, "capture job failed: ${e.javaClass.simpleName}") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + errors)
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val scheduler by lazy { CaptureScheduler(this) }
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val runtime by lazy { GlassesRuntime.get(this) }
    private val inFlight = AtomicBoolean(false)
    /** The one gate for Smart and Fixed: its last-5 ring and last keep time survive a service restart. */
    private val gate by lazy { KeyframeGate(PrefsGateStore(prefs), SystemClock::elapsedRealtime, params = { runtime.plan.active.gate }) }
    private val heat = HeatGuard(::readHeat, SystemClock::elapsedRealtime)
    private val heatPoller = HeatPoller(heat, SystemClock::elapsedRealtime)
    private class Smart(val session: SamplingSession, val feed: SensorFeed, val motion: MotionClassifier, val shadow: ShadowRunner, val guard: GlanceGuard) { var rateJob: Job? = null; var kickJob: Job? = null; var lastGyroSeen: Long? = null; var lastAccelSeen: Long? = null }
    private var smart: Smart? = null
    /** Local auto-revert rules (the hard ceiling); fed by the session, checked on the supervisor's 1 s beat. */
    private val autoRevert = AutoRevert()
    private val exprSignals = com.rokid.context.capture.plan.ExprSignals()
    /** The applied context as of the supervisor's last beat: SHADOW reads it on the sensor thread, where the hub must not be polled. */
    @Volatile private var appliedCache = ContextState.UNKNOWN
    private var hintSender: MotionHintSender? = null

    private var wasSessionOpen = false

    /** The context state applied to capture right now (see [GlassesRuntime.contextApplied]); also feeds it the local motion. */
    private fun appliedContext(): ContextState {
        val now = SystemClock.elapsedRealtime()
        // deep pause (Codex 11 Dec): with the IMU off the classifier's state is frozen, so it must not look like fresh WALKING (it would veto the phone's REST/vehicle context and advance the walk time)
        val imuOff = (smart?.feed as? AndroidSensorFeed)?.rate == SensorRate.OFF || now < motionStaleUntilMs
        runtime.noteLocalMotion(if (imuOff) MotionState.UNKNOWN else (smart?.motion?.state?.value ?: MotionState.STILL), now)
        return runtime.contextApplied(now)
    }

    private val budget = BatteryBudget(SystemClock::elapsedRealtime).also { it.onChange = { l -> DiagLog.i(TAG, l) } }
    private val ratePolicy = SensorRatePolicy()
    private var lastUpBytes = 0L
    private var lastUpAt = -1L
    private var supervisor: Job? = null
    @Volatile private var thinLogs = false
    private val supervisorKick = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var lastMode: CaptureMode? = null
    /** Three failed binds: Fixed 30 s, until the mode setting changes, the service restarts or the watchdog retries Smart (5 min). */
    private val degradedLatch = DegradedLatch(SystemClock::elapsedRealtime, DEGRADED_RETRY_MS)
    private val degraded: Boolean get() = degradedLatch.tripped
    private val statusThrottle = StatusLogThrottle()
    private var fixedSeq = 0L
    @Volatile private var lastStartId = 0
    @Volatile private var keepAliveMode = false
    /** 1 while a Smart session is held, else 0 (a test seam: a restart must never leave two). */
    internal val smartSessionCount: Int get() = if (smart != null) 1 else 0
    @Volatile internal var capturesStarted = 0
        private set
    @Volatile internal var lastOutcome: Outcome? = null
        private set

    internal enum class Outcome { BUFFERED, SKIPPED, FAILED }

    private val screenOnReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { runtime.screenWakes.onScreenOn() }
    }

    override fun onCreate() {
        super.onCreate()
        runCatching { registerReceiver(screenOnReceiver, IntentFilter(Intent.ACTION_SCREEN_ON)) }
        runCatching { registerReceiver(sensorRecPowerReceiver, IntentFilter().apply { addAction(Intent.ACTION_BATTERY_CHANGED); addAction(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) }) }
        watchSensorRecStates()
        runCatching { getSystemService(android.hardware.camera2.CameraManager::class.java)?.registerAvailabilityCallback(cameraAvailability, android.os.Handler(mainLooper)) } // probe: how long ANY camera is held (ours or Rokid's)
        lastUpBytes = runtime.uplink.bytesSent; lastUpAt = SystemClock.elapsedRealtime() // the first heartbeat must not count pre-restart bytes
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Capture", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onDestroy() {
        if (liveInstance === this) liveInstance = null
        runCatching { unregisterReceiver(screenOnReceiver) }
        runCatching { unregisterReceiver(sensorRecPowerReceiver) }
        runCatching { getSystemService(android.hardware.camera2.CameraManager::class.java)?.unregisterAvailabilityCallback(cameraAvailability) }
        stopSmart("destroyed")
        stopSensorRecording()
        cameraExecutor.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val action = intent?.action
        if (action == ACTION_KEEP_ALIVE) {
            // Started while the HUD is in front: this foreground service keeps while-in-use camera access after the
            // app goes to the background, as long as nothing restarts it from the background (alarms come in-process).
            val started = startForegroundOrStop(start = { startForeground(NOTIFICATION_ID, notification()) }) { stopSelf(startId) }
            if (started) { keepAliveMode = true; liveInstance = this; startSupervisor(); DiagLog.i(TAG, "keep-alive started") }
            return START_NOT_STICKY
        }
        if (action != ACTION_SCHEDULED && action != ACTION_NOW) { if (!keepAliveMode) stopSelf(startId); return START_NOT_STICKY }
        lastStartId = startId
        val started = startForegroundOrStop(start = { startForeground(NOTIFICATION_ID, notification()) }) {
            scheduleNextCapture(failed = true)
            if (!keepAliveMode) stopSelf(startId)
        }
        if (!started) return START_NOT_STICKY
        // ACTION_NOW is the user's "Capture now" (forced); ACTION_SCHEDULED is the alarm (never forced).
        captureNow(skipDedupeHonoured(BuildConfig.DEBUG, intent?.getBooleanExtra(EXTRA_SKIP_DEDUPE, false) == true), userRequest = action == ACTION_NOW)
        return START_NOT_STICKY
    }

    // ---- Smart mode ----

    /** Once a second while the keep-alive is up: quiet hours, the 30 s heat poll (STOP included), mode changes, the status. */
    private fun startSupervisor() {
        if (supervisor?.isActive == true) return
        // A pause or a resume wakes the (idle, 5 s) loop at once: the sensors leave OFF and the capture starts on THIS beat, not up to five seconds later.
        // Sources: the pause set itself, the status this loop publishes, and (while a Smart session exists) the session's own status: a resume that lands while the loop sleeps must not wait for it.
        scope.launch { runtime.pauses.records.collect { supervisorKick.trySend(Unit) } }
        scope.launch { runtime.captureStatus.map { it.reason }.distinctUntilChanged().collect { supervisorKick.trySend(Unit) } }
        supervisor = scope.launch {
            var tick = 0
            while (isActive) {
              try {
                // Smart sampling needs the pause set loaded and quiet hours turned into pauses (it never goes through captureNow).
                // Off Main, so a holder of the pause lock never waits on the main thread.
                if (runtime.settingsCache.capture().captureMode == CaptureMode.SMART) {
                    try { withContext(Dispatchers.Default) { runtime.pauses.ensureLoaded() } } catch (e: CancellationException) { throw e } catch (e: Exception) { DiagLog.w(TAG, "pause load failed: ${e.javaClass.simpleName}") }
                }
                val open = runtime.controller?.sessionOpen?.value == true
                if (open && !wasSessionOpen) hintSender?.forceNext() // the phone has no hint until the session opens
                wasSessionOpen = open
                smart?.let { sm ->
                    // one synchronized snapshot: the state and both sensor timestamps come from the same instant (a gyro callback between separate reads could pair an old STILL with new timestamps)
                    val ob = sm.motion.observe(); val t = SystemClock.elapsedRealtime()
                    if ((sm.feed as? AndroidSensorFeed)?.rate != SensorRate.OFF && t >= motionStaleUntilMs) hintSender?.onSecond(ob.state, t)   // no sensors, no fresh motion: do not send the phone a stale state
                    // the local REST latch hears the classifier only while BOTH sensors delivered a new sample since the last second: a stalled IMU leaves the classifier on its last state and must not keep capture slow
                    val g = ob.gyroMs.takeIf { it > 0 }; val a = ob.accelMs.takeIf { it > 0 }
                    val fresh = g != null && a != null && g != sm.lastGyroSeen && a != sm.lastAccelSeen
                    sm.lastGyroSeen = g; sm.lastAccelSeen = a
                    if (fresh) runtime.contextGate.onLocalMotion(ob.state, t) else runtime.contextGate.onLocalMiss()
                }
                appliedCache = appliedContext()
                // Settings > Capture schedule > Frequency / Upload backlog, applied live (a throw here must not stop the tick)
                runCatching {
                    val cs = runtime.settingsCache.readNormalized()
                    runtime.contextGate.restAfterMs = cs.restStillSec * 1000L
                    ratePolicy.deepPause = cs.pauseStopsSensors
                    gate.maxPerHour = cs.photosPerHour // the Battery saver's photos-per-hour dial (0 = no limit)
                    thinLogs = cs.thinLogs // High/Extreme saver levels: the heartbeat and probe lines every 5 minutes
                    runCatching { (smart?.feed as? AndroidSensorFeed)?.setFullBatchMs(cs.imuBatchMs) } // its own boundary: a failed re-registration must not skip the backlog check below
                    runtime.uploadBacklog.restSec = cs.uploadBacklogRestSec; runtime.uploadBacklog.vehicleSec = cs.uploadBacklogVehicleSec
                    // a held backlog is sent when its time is up or the wearer is no longer sitting: nothing else would start that send
                    val un = SystemClock.elapsedRealtime()
                    if (un - lastBacklogKickAt >= BACKLOG_KICK_MS) {
                        lastBacklogKickAt = un
                        runtime.buffer.oldest()?.let { f -> if (!runtime.uploadBacklog.wouldHold(runtime.buffer.heldAgeMs(f), runtime.backlogMode(un), f.meta.markRef != null || runtime.buffer.hasMarkPhoto())) runtime.uplink.kick() }
                    }
                }
                // battery calibration per activity: a current sample every 5 s, one log line every 5 minutes (a throw here must not stop the tick)
                runCatching {
                    val pn = SystemClock.elapsedRealtime()
                    if (pn - lastPowerSampleAt >= POWER_SAMPLE_MS) {
                        lastPowerSampleAt = pn
                      if (runtime.wear.worn.value && !isCharging()) { // skip before the two battery-service reads when nothing would be counted
                        powerLedger.sample(
                            batteryCurrentUa(), runtime.contextGate.raw()?.name ?: "none", smart?.motion?.state?.value?.name ?: "off",
                            Heartbeat.sensorsLabel(smart != null, (smart?.feed as? AndroidSensorFeed)?.rate?.name?.lowercase()),
                            smart?.session?.episodeOpen() == true, worn = true, charging = false,
                        )
                      }
                    }
                    if (pn - lastPowerLineAt >= POWER_LINE_MS) { powerLedger.take((pn - lastPowerLineAt) / 1000)?.let { DiagLog.i(TAG, it) }; lastPowerLineAt = pn }
                }
                if (heatPoller.tick()) logHeat()
                reconcile()
                // Own guard: a throw here must not stop the status or the tick.
                try {
                    if (tick % 60 == 0) budget.onSample(batteryPercent(), isCharging(), runtime.settingsCache.readNormalized().batteryTargetHours)
                    applyRate()
                    applyClassifier()
                    applySensorRecording()
                } catch (e: CancellationException) { throw e } catch (e: Exception) { DiagLog.w(TAG, "budget/rate update failed: ${e.javaClass.simpleName}") }
                // Own guard: a throw above must not skip the TRIAL limit check.
                try {
                    val planNow = SystemClock.elapsedRealtime()
                    runtime.plan.tick(planNow) // TRIAL end and staged activation ride this existing 1 s loop
                    smart?.guard?.tickValues(planNow) // 3c E2a: the value programs' row tick (caps and gaps of the editable rows), errors count toward auto:exprErr
                    runtime.plan.active.exprRunner?.tick(exprSignals) // 3c C1b: the window rings read the seconds the sensor feed wrote (a plan's rings start empty at its apply)
                    val running = runtime.plan.runningId()
                    autoRevert.check(planNow, running)?.let { reason -> DiagLog.w(TAG, "plan auto-revert: $reason"); running?.let { id -> runtime.plan.revertIf(id, reason) } }
                } catch (e: CancellationException) { throw e } catch (e: Exception) { DiagLog.w(TAG, "plan tick failed: ${e.javaClass.simpleName}") }
                publishStatus(tick)
              } catch (e: CancellationException) { throw e } catch (e: Exception) { DiagLog.w(TAG, "supervisor tick failed: ${e.javaClass.simpleName}") }
                val stepMs = SupervisorCadence.stepMs((smart?.feed as? AndroidSensorFeed)?.rate == SensorRate.OFF)
                tick = SupervisorCadence.nextTick(tick, stepMs)
                if (stepMs <= SupervisorCadence.ACTIVE_MS) delay(stepMs) else withTimeoutOrNull(stepMs) { supervisorKick.receive() }
            }
        }
    }

    /** Smart configured and the HUD keep-alive up: a session runs. Anything else: none, and the Fixed chain takes over. */
    private fun reconcile() {
        val s = runtime.settingsCache.capture()
        if (lastMode != s.captureMode) {
            if (lastMode != null) { degradedLatch.reset(); scheduleNextCapture(failed = false) } // a switch re-arms the alarm for the new mode
            lastMode = s.captureMode
        }
        if (degradedLatch.retryDue()) { DiagLog.i(TAG, "watchdog: retrying Smart after the camera fallback"); scheduleNextCapture(failed = false) }
        val wantSmart = s.captureMode == CaptureMode.SMART && keepAliveMode && !degraded
        // The trace recorder is built on the writer thread (never here on Main): a session starts at the first beat after it exists (it is built within moments of process start).
        if (wantSmart && smart == null) { if (runtime.traceRecorderReady) startSmart() }
        else if (!wantSmart && smart != null) stopSmart(if (degraded) "bind" else "mode")
    }

    /** Feed `setRate` is @Synchronized and idempotent, so the supervisor and the rateJob may both call this. */
    private fun applyRate(state: MotionState? = null) {
        smart?.let {
            val prev = (it.feed as? AndroidSensorFeed)?.rate
            ratePolicy.resting = appliedCache == ContextState.REST // the REST row is in force: no long still dwell after a micro movement
            val next = ratePolicy.update(runtime.captureStatus.value.reason, SystemClock.elapsedRealtime(), state ?: it.motion.state.value)
            val leaving = prev == SensorRate.OFF && next != SensorRate.OFF; val entering = prev != SensorRate.OFF && next == SensorRate.OFF
            // Entering or leaving OFF (Codex 11 Dec): no half-finished glance bout may settle across the gap, the pose baseline restarts, and no still run may survive to count the gap as stillness.
            // Leaving: reset BEFORE the sensors register again, and treat the classifier's frozen state as unknown until fresh samples have had two seconds to arrive. Entering: reset after they are unregistered.
            if (leaving) { it.motion.abortBout(); it.motion.markPose(); runtime.wear.resetStillRun(); motionStaleUntilMs = SystemClock.elapsedRealtime() + RESUME_STALE_MS }
            it.feed.setRate(next)
            if (entering) { it.motion.abortBout(); it.motion.markPose(); runtime.wear.resetStillRun() }
        }
    }

    // ---- developer sensor recording (v0.9.7 B): a read-only tap on the samples the classifier's own feed delivers; no sensor registration, no rate change, nothing read back by the classifier ----
    private var sensorRecorder: com.rokid.context.glasses.capture.trace.SensorRecorder? = null

    /**
     * Recomputes the recording: [com.rokid.context.glasses.capture.trace.SensorRecPolicy] over the phone's rate and every blocker (pause, park, heat, battery, saver, the rate policy's lowered states). It runs on the
     * supervisor's beat AND at once on every transition of those states ([watchSensorRecStates], the power receiver), so the per-sample eligibility flag the tap reads is never a beat stale. Not eligible = the
     * buffered samples are DROPPED; the user turning the rate off (still eligible) writes them.
     */
    private fun applySensorRecording() {
        val tr = runtime.traceRecorderOrNull ?: return
        val sm = smart
        val setting = runtime.settingsCache.readNormalized().sensorRecHz
        val allowedNow = com.rokid.context.glasses.capture.trace.SensorRecPolicy.rateFor(
            com.rokid.context.core.model.SENSOR_REC_PRESETS_HZ.first(), sessionRunning = sm != null, captureAllowed = runtime.pauses.captureAllowed(), parked = runtime.wear.parked.value,
            heatStop = heat.level.value == HeatLevel.STOP, lowBattery = FrameGuard.lowBattery(batteryPercent(), isCharging()), batterySaver = isBatterySaverOn(),
            sessionReason = runtime.captureStatus.value.reason?.toString(),
        ) > 0
        val rate = if (allowedNow) com.rokid.context.glasses.capture.trace.SensorRecPolicy.rateFor(setting, true, true, false, false, false, false) else 0
        val rec = sensorRecorder
        if (rec == null && rate == 0) return
        val r = rec ?: com.rokid.context.glasses.capture.trace.SensorRecorder(
            tr.sensorStore, SystemClock::elapsedRealtime, System::currentTimeMillis, io = { w -> runtime.traceWriterExecute(w) }, log = { DiagLog.i(TAG, it) },
        ).also { sensorRecorder = it; tr.onCleanupQueued = it::discard }
        sm?.motion?.addTap(r) // idempotent; the tap ignores samples while not eligible or at rate 0
        r.setEligible(allowedNow)
        r.configure(rate)
        r.poll()
    }

    /** Re-evaluates the recording the moment a blocker changes (not on the 1 s beat). */
    private fun watchSensorRecStates() {
        scope.launch {
            kotlinx.coroutines.flow.merge(
                runtime.captureStatus.map { }, runtime.wear.parked.map { }, heat.level.map { }, runtime.pauses.records.map { },
            ).collect { try { applySensorRecording() } catch (e: CancellationException) { throw e } catch (e: Exception) { DiagLog.w(TAG, "sensor recording update failed: ${e.javaClass.simpleName}") } }
        }
    }

    private val sensorRecPowerReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { runCatching { applySensorRecording() } }
    }

    /** Test seams: the running session's classifier and what the recording tap holds. */
    internal val smartMotionForTest: MotionClassifier? get() = smart?.motion
    internal fun sensorRecBuffered(): Int = sensorRecorder?.buffered() ?: 0

    private fun stopSensorRecording(motion: MotionClassifier? = null) { sensorRecorder?.let { r -> motion?.removeTap(r); r.configure(0) } }

    /** v0.9.7 A: the classifier thresholds in force (hash echoed to the phone and recorded in the trace settings hash). */
    @Volatile private var classifierHashNow = "default"
    private var classifierApplied: String? = null

    /** Applies the phone's classifier thresholds to the running classifier and the shadow heuristic; no-op while unchanged unless [force] (a fresh session starts on defaults). */
    private fun applyClassifier(force: Boolean = false) {
        val raw = runtime.settingsCache.readNormalized().classifier
        val hash = com.rokid.context.core.model.signals.ClassifierThresholds.hash(raw)
        classifierHashNow = hash
        val sm = smart ?: return
        if (!force && classifierApplied == hash) return
        val t = com.rokid.context.core.model.signals.ClassifierThresholds.from(raw)
        sm.motion.setThresholds(t); sm.feed.setThresholds(t)
        classifierApplied = hash
        DiagLog.i(TAG, "classifier thresholds applied")
    }

    private fun startSmart() {
        val clock: () -> Long = SystemClock::elapsedRealtime
        val plan = runtime.plan
        val glance = plan.active.glance // the classifier starts on the config in force; a later plan swaps both together (PlanHost)
        val motion = MotionClassifier(clock, glance)
        ratePolicy.reset()
        val wear = runtime.wear
        wear.resetStillRun() // a still run from before a session restart must not park the glasses at once
        val guard = GlanceGuard({ plan.active }, exprSignals, { appliedContext() }, { (runtime.contextGate.ageMs(clock()) ?: 0L) / 1000L }, autoRevert) { plan.runningId() }
        val session = SamplingSession(
            scope = scope, camera = CameraXSamplingCamera(this, this, cameraExecutor), owner = runtime.cameraOwner, motion = motion,
            wear = wear, gate = gate, heat = heat, workRest = runtime.workRest, encoder = AndroidKeyframeEncoder, sink = ::onKeyframe, clock = clock,
            settings = { runtime.settingsCache.readNormalized() },
            capturePaused = { !runtime.pauses.captureAllowed() },
            batteryPct = ::batteryPercent, charging = ::isCharging, batterySaver = ::isBatterySaverOn,
            // S68: settings tier profile, then the plan row (SETTINGS config = ContextPolicies.DEFAULT), then forRest / heat / battery in the session.
            profile = { val s = runtime.settingsCache.readNormalized(); plan.active.profile(s.cameraWake, budget.tier.value, appliedContext()) },
            // A hard cap (no dwell bonus); a manual "Capture now" is forced and stays exempt (see SamplingSession.contextCap).
            contextCap = { plan.active.contextCap(appliedContext()) },
            appliedState = { appliedContext() }, onCeilingHit = { autoRevert.onCeilingHit(it, plan.runningId()) },
            phoneInUse = { runtime.phoneUse.active(SystemClock.elapsedRealtime()) },
            trace = runtime.traceRecorder, traceBoundary = runtime.traceBoundary,
            traceInfo = { val k = plan.traceKey(); appliedTraceInfo(runtime.settingsCache.readNormalized(), motion.thresholds, k.gen, k.configHash, k.mode, budget.tier.value) },
            fixedCapture = { fixedOneShot() }, onFallback = ::onSessionFallback, log = { DiagLog.i(TAG, it) }, workContext = Dispatchers.Default, glance = glance, glanceNow = { plan.active.glance },
            glanceKeep = guard::keep, planSnapshot = { plan.snapshot() },
        )
        hintSender = MotionHintSender(clock, classifierHash = { classifierHashNow }, wearEst = { runtime.wear.estimated.value }) { h -> runtime.controller?.sendMotionHint(h) == true }
        val verbose = DiagFlags.verboseFeatures(filesDir)
        DiagLog.i(TAG, "diag verbose features=${if (verbose) "on" else "off"}")
        exprSignals.reset() // a capture session restart empties every window history (3c C1b)
        val feed = AndroidSensorFeed(this, verbose, label = { runtime.settingsCache.readNormalized().motionLabel }, csvDir = filesDir, signals = exprSignals).also { it.start(motion, wear) }
        runtime.wear.imuSampleAt = { motion.prevGyroMs() } // the estimate counts only seconds with fresh gyro AND acceleration samples
        runtime.wear.accSampleAt = { motion.accelNewestMs() }
        val shadow = ShadowRunner({ plan.shadow }, { appliedCache }, { runtime.workRest.resting.value != null }, exprSignals, { (runtime.contextGate.ageMs(SystemClock.elapsedRealtime()) ?: 0L) / 1000L }) // SHADOW: counts only, no camera
        motion.addTap(shadow)
        motion.addTap(probeTap)
        motion.addTap(runtime.traceRecorder) // records only while a trace runs (collect on, clean boundary); one volatile read otherwise
        val sm = Smart(session, feed, motion, shadow, guard)
        smart = sm
        applyClassifier(force = true)
        // Motion leaving STILL must restore FULL at once, not at the next supervisor tick.
        sm.kickJob = scope.launch { session.status.map { it.reason }.distinctUntilChanged().collect { supervisorKick.trySend(Unit) } } // the session's own reason: no wait for the idle loop to copy it
        sm.rateJob = scope.launch {
            motion.movementSignals().collect { // the collected state, not state.value: a glance may already be over
                try { applyRate(it) } catch (e: CancellationException) { throw e } catch (e: Exception) { DiagLog.w(TAG, "rate update failed: ${e.javaClass.simpleName}") }
            }
        }
        plan.attach(object : com.rokid.context.glasses.capture.plan.PlanHost { // installs the glance config in force: an activation racing the start is not lost
            override fun quiet() = motion.quiet() && !session.episodeOpen()
            override fun abortBout() = motion.abortBout()
            override fun install(cfg: com.rokid.context.glasses.capture.plan.ActiveConfig) = motion.setConfig(cfg.glance)
            override fun classifierGeneration() = motion.configGeneration()
        })
        runtime.smartCapture.value = true
        session.start()
        scheduleNextCapture(failed = false) // the watchdog
        DiagLog.i(TAG, "smart session started")
    }

    /** Releases the camera (through the owner) and the sensors. Idempotent. */
    private val rateCarry = com.rokid.context.glasses.capture.diag.RateSwitchCarry()

    private fun stopSmart(reason: String) {
        val cur = smart ?: return
        smart = null
        runtime.plan.host = null
        // Codex r1 finding 2: sensing stops, so the estimate ends and the phone is told (withdrawn) before the hint sender goes
        runtime.wear.stopSensing()
        hintSender?.withdrawEstimate(SystemClock.elapsedRealtime())
        hintSender = null
        runtime.resetLocalMotion()
        cur.rateJob?.cancel(); cur.kickJob?.cancel()
        cur.session.stop(reason)
        runtime.traceRecorderOrNull?.let { cur.motion.removeTap(it) }
        cur.motion.removeTap(probeTap)
        runtime.workRest.onPaused() // leaving counts as a pause: only one of R minutes or more restarts the work clock
        (cur.feed as? AndroidSensorFeed)?.let { rateCarry.carry(it.takeRateSwitches()) } // the heartbeat after a restart still reports these
        cur.feed.stop()
        stopSensorRecording(cur.motion)
        runtime.smartCapture.value = false
    }

    private fun onSessionFallback() {
        DiagLog.w(TAG, "capture degraded: three camera binds failed, Fixed ${CaptureCadence.FALLBACK_INTERVAL_SEC} s for this session")
        degradedLatch.trip()
        stopSmart("bind")
        scheduleNextCapture(failed = false)
    }

    /** A kept keyframe from the session (camera thread): buffer it with its metadata, then flush on the main thread. */
    private fun onKeyframe(k: KeyframeOut, luma: Int) {
        val nowMs = System.currentTimeMillis()
        val frameId = newFrameId(nowMs)
        when (runtime.bufferCaptured(frameId, k, nowMs, luma, batteryPercent().takeIf { it in 0..100 })) {
            BufferResult.STORED -> scope.launch { runtime.onFrameBuffered(); runtime.fallback.onCaptureSucceeded() }
            BufferResult.PAUSED -> DiagLog.i(TAG, "keyframe dropped: paused")
            BufferResult.NOT_STORED -> DiagLog.w(TAG, "keyframe not buffered")
        }
    }

    private fun newFrameId(nowMs: Long) = "g${nowMs}_${Random.nextInt(0x1000000).toString(16).padStart(6, '0')}"

    private fun publishStatus(tick: Int) {
        val st = smart?.session?.status?.value
        val why = st?.reason ?: if (degraded) "bind" else if (runtime.settingsCache.capture().captureMode == CaptureMode.SMART) "idle" else "fixed"
        val shown = (st ?: SessionStatus(false, MotionState.STILL, 0, null, why)).copy(cooling = heat.level.value == HeatLevel.STOP, degraded = degraded)
        runtime.captureStatus.value = shown
        try { runtime.pollTraceState() } catch (e: Exception) { /* never skips the status line */ }
        // Counts and states only. One line when it changes, and a heartbeat every minute.
        val pauseSrc = com.rokid.context.glasses.pause.PauseSource.forReason(shown.reason?.toString(), runtime.pauses.sourceLabel())
        val line = "status running=${shown.running} reason=${shown.reason} pause_src=$pauseSrc motion=${shown.motion} keyframes10m=${shown.keyframesLast10Min} resting=${shown.restingUntilMs != null} heat=${heat.level.value} degraded=$degraded ${smart?.session?.startupStats() ?: ""}"
        // Fix wave K3/K4: the heartbeat (every minute) adds what the retest could not show: ui mode, rate, camera share, battery temp, wear, restart gap.
        if (tick % (if (thinLogs) 300 else 60) == 0) {
            // A20: everything that builds the heartbeat is inside the guard, so a throw never skips the status line below.
            // The counters that reset on read (screen wakes, context vetoes, uplink baseline) are taken last, after nothing can throw.
            Heartbeat.guarded({ DiagLog.w(TAG, it) }) {
                heartbeatFault?.invoke()
                val now = SystemClock.elapsedRealtime()
                val settings = runtime.settingsCache.readNormalized()
                val upTotal = runtime.uplink.bytesSent
                val upDelta = (upTotal - lastUpBytes).coerceAtLeast(0)
                val upSpan = if (lastUpAt < 0) 60_000L else now - lastUpAt
                val applied = appliedContext()
                val ps = runtime.plan.status()
                val hb = Heartbeat(
                    running = shown.running, reason = shown.reason.toString(), uiMode = runtime.uiMode.get(),
                    wake = (smart?.session?.effectiveWake() ?: runtime.plan.active.effectiveWake(settings.cameraWake, budget.tier.value, applied)).name, tier = budget.tier.value.name, targetH = settings.batteryTargetHours,
                    batt = batteryPercent(), charging = isCharging(), drainPctPerMin = budget.drainPctPerMin, projectedHours = budget.projectedHours,
                    stats = smart?.session?.diagSnapshot() ?: DiagStats(0, 0, 0, 0), upBytes = upDelta, upSpanMs = upSpan,
                    heat = heat.level.value.toString(), batteryC = heat.lastReading?.batteryTempC,
                    wear = runtime.wear.worn.value, known = runtime.wear.known, parked = runtime.wear.parked.value,
                    sensors = Heartbeat.sensorsLabel(smart != null, (smart?.feed as? AndroidSensorFeed)?.rate?.name?.lowercase()), phoneUse = runtime.phoneUse.active(now),
                    restartGapSec = runtime.restarts.lastGapSec, stillGapMs = smart?.session?.stillGapMs() ?: 0L,
                    csvFail = (smart?.feed as? AndroidSensorFeed)?.csvFailures ?: 0,
                    curUa = batteryCurrentUa(), procCpuMs = cpuSinceLastHeartbeatMs(),
                    rateSw = rateCarry.take((smart?.feed as? AndroidSensorFeed)?.takeRateSwitches() ?: 0),
                    ctx = runtime.contextGate.raw()?.name ?: "none", ctxAgeS = runtime.contextGate.ageMs(now)?.div(1000),
                    ctxApplied = applied.name,
                    plan = ps.hash8 ?: "none", gen = ps.gen, planMode = ps.mode.name, planRevert = ps.revert ?: "none", pauseSrc = pauseSrc,
                )
                lastUpBytes = upTotal; lastUpAt = now
                val (scrOn, scrOurs, nudgeOff) = runtime.screenWakes.take()
                val sh = smart?.shadow?.take() ?: ShadowCounts(0, 0)
                val act = runtime.plan.active.exprRunner?.takeCounts()
                hb.copy(scrOn = scrOn, scrOurs = scrOurs, nudgeOff = nudgeOff, ctxVeto = runtime.contextGate.takeVetoes(), shOpen = sh.open, shSkip = sh.skip, shDrop = sh.drop, exprErr = sh.exprErr + (act?.get(0) ?: 0), exprDiv0 = sh.exprDiv0 + (act?.get(1) ?: 0)).format()
            }?.let { DiagLog.i(TAG, it) }
            // 11 Dec probes: one passive line a minute (awake share, CPU per thread, IMU deliveries, camera held, link traffic, doze); a throw here never touches the heartbeat or capture
            runCatching {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                val imp = android.app.ActivityManager.RunningAppProcessInfo().also { android.app.ActivityManager.getMyMemoryState(it) }.importance
                DiagLog.i(TAG, powerProbe.take(ProbeExtra(
                    running = shown.running, reason = shown.reason?.toString(), sensors = Heartbeat.sensorsLabel(smart != null, (smart?.feed as? AndroidSensorFeed)?.rate?.name?.lowercase()),
                    ctx = runtime.contextGate.raw()?.name ?: "none", wear = runtime.wear.worn.value, doze = pm?.isDeviceIdleMode == true, powerSave = pm?.isPowerSaveMode == true,
                    interactive = pm?.isInteractive == true, importance = imp, diagRecord = runtime.settingsCache.readNormalized().diagRecord)))
            }
        }
        val key = "${shown.running}|${shown.reason}|$pauseSrc|${shown.restingUntilMs != null}|${heat.level.value}|$degraded"
        if (statusThrottle.shouldLog(key, line, tick, force = tick % 60 == 0)) DiagLog.i(TAG, line)
    }

    /** The raw reading, headroom NaN included: Diagnostics must show that this HAL gives none. */
    private fun logHeat() {
        val r = heat.lastReading ?: return
        DiagLog.i(TAG, "heat level=${heat.level.value} thermal=${r.thermalStatus} headroom=${r.headroom} batteryC=${r.batteryTempC} lastFiniteHeadroom=${heat.lastHeadroom}")
    }

    private fun readHeat(): HeatReading {
        val pm = getSystemService(PowerManager::class.java)
        val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) pm?.currentThermalStatus ?: 0 else 0
        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching { pm?.getThermalHeadroom(30) ?: Float.NaN }.getOrDefault(Float.NaN) else Float.NaN
        val raw = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        return HeatReading(status, headroom, if (raw == Int.MIN_VALUE) Float.NaN else raw / 10f)
    }

    // ---- entry points ----

    /**
     * The alarm: in Smart mode only a watchdog (restart a session that is not running, re-arm); otherwise a Fixed capture.
     * False when a Fixed capture is already in flight.
     */
    internal fun onAlarm(): Boolean {
        if (runtime.settingsCache.capture().captureMode == CaptureMode.SMART && !degraded && keepAliveMode) {
            startSupervisor() // restarts a supervisor that died
            if (smart?.session?.alive == false) stopSmart("dead") // a session whose loop died is replaced by reconcile()
            reconcile()
            scheduleNextCapture(failed = false)
            DiagLog.i(TAG, "watchdog: smart session ${if (smart?.session?.alive == true) "alive" else "not running"}")
            return true
        }
        return captureNow(false)
    }

    /**
     * "Capture now" (and every Fixed wake). Smart with a sampling session: forces one keyframe past the change test.
     * Otherwise one Fixed capture in this (already foreground) service; False when one is already in flight (it schedules
     * the next). Outside keep-alive mode the service stops after the capture, as before.
     */
    internal fun captureNow(skipDedupe: Boolean, userRequest: Boolean = false): Boolean {
        smart?.let { if (it.session.captureNow()) { capturesStarted++; return true } }
        if (!inFlight.compareAndSet(false, true)) return false
        capturesStarted++
        scope.launch {
            var failed = false
            try {
                runtime.pauses.ensureLoaded()
                val outcome = runtime.cameraOwner.acquire("fixed") { captureOnce(gateForce(skipDedupe, userRequest)) }
                lastOutcome = outcome
                failed = outcome == Outcome.FAILED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                lastOutcome = Outcome.FAILED
                DiagLog.w(TAG, "capture failed: ${e.javaClass.simpleName}")
            } finally {
                scheduleNextCapture(failed)
                inFlight.set(false)
                if (!keepAliveMode) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    // The latest start, so a start that arrived during this capture is not cut off early.
                    stopSelfResult(lastStartId)
                }
            }
        }
        return true
    }

    /**
     * v0.9.6 slice C: the photo of a mark (see [com.rokid.context.glasses.mark.MarkPhotoCapture] for the bounded exception). Runs on Main (CameraX binds there). Needs this service to be the live
     * keep-alive instance; the camera goes through the same [runtime.cameraOwner] as every other use.
     */
    internal suspend fun takeMarkPhoto(markRef: String): com.rokid.context.glasses.mark.MarkPhotoOutcome = withContext(Dispatchers.Main) { markCapture.take(markRef) }

    private val markCapture by lazy {
        com.rokid.context.glasses.mark.MarkPhotoCapture(
            runtime.cameraOwner, CameraXSamplingCamera(this, this, cameraExecutor), KeyframeEncoder { AndroidKeyframeEncoder.encode(it) },
            store = { id, out, at, luma, ref -> runtime.bufferMarkPhoto(id, out, at, luma, batteryPercent().takeIf { it in 0..100 }, ref) },
            holdMs = { runtime.settingsCache.readNormalized().markPhotoHoldMs.toLong() },
            heatStop = { heat.level.value == HeatLevel.STOP },
            clock = System::currentTimeMillis, newFrameId = ::newFrameId,
            onKeep = { c, d, p -> gate.recordKeep(c, d, p, SystemClock.elapsedRealtime()); smart?.session?.onMarkKeep() }, // an EXPLICIT mark keep resets the still-scene backoff (the ordinary emit() pose reset does not)
            zoneActive = { runtime.pauses.ensureLoaded(); runtime.pauses.zoneActive() },
            zoneActiveNow = { runtime.pauses.zoneActive() },
        )
    }

    /** A rest-period capture for the session: one Fixed capture through the owner, without touching the alarm or the service. */
    private suspend fun fixedOneShot() {
        if (!inFlight.compareAndSet(false, true)) return
        try {
            runtime.pauses.ensureLoaded()
            lastOutcome = runtime.cameraOwner.acquire("fixed") { captureOnce(false) }
        } finally {
            inFlight.set(false)
        }
    }

    /** The wearer exited the app: leave keep-alive mode and stop (after a capture in flight, which then stops it). */
    internal fun endKeepAlive() {
        keepAliveMode = false
        if (liveInstance === this) liveInstance = null
        supervisor?.cancel()
        stopSmart("exit")
        runtime.captureStatus.value = SessionStatus(false, MotionState.STILL, 0, null, "exit")
        if (!inFlight.get()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        DiagLog.i(TAG, "keep-alive stopped")
    }

    internal val captureInFlight: Boolean get() = inFlight.get()

    /** Fixed: the settings interval (30 s when degraded). Smart: only the watchdog. */
    private fun scheduleNextCapture(failed: Boolean) {
        val s = runtime.settingsCache.capture()
        val delayMs = if (s.captureMode == CaptureMode.SMART && !degraded) CaptureCadence.WATCHDOG_MS
        else CaptureCadence.nextDelayMs(if (degraded) CaptureCadence.FALLBACK_INTERVAL_SEC else s.captureIntervalSec, batteryPercent(), isBatterySaverOn(), failed)
        scheduler.scheduleNext(delayMs)
        runtime.onCaptureScheduled()
    }

    // ---- the Fixed one-shot ----

    /** [force]: past the change test and the throttle (a user request or the debug skip); the alarm never forces. */
    private suspend fun captureOnce(force: Boolean): Outcome {
        if (!runtime.pauses.captureAllowed()) { DiagLog.i(TAG, "capture skipped: paused"); return Outcome.SKIPPED }
        if (isBatterySaverOn()) { DiagLog.i(TAG, "capture skipped: battery saver"); return Outcome.SKIPPED }
        if (heat.level.value == HeatLevel.STOP) { DiagLog.i(TAG, "capture skipped: heat"); return Outcome.SKIPPED }
        // Low battery skips before the camera opens; FrameGuard checks again per frame. Unknown battery fails open.
        if (FrameGuard.lowBattery(batteryPercent(), isCharging())) { DiagLog.i(TAG, "capture skipped: ${SkipReason.LOW_BATTERY}"); return Outcome.SKIPPED }
        val provider = CameraXBind.provider(this) ?: return Outcome.FAILED
        val analysis = CameraXBind.analysis()
        val result = CompletableDeferred<Outcome>()
        val analyzed = AtomicInteger(0)
        var lastAnalyzeAtMs = 0L
        analysis.setAnalyzer(cameraExecutor) { image ->
            try {
                if (result.isCompleted) return@setAnalyzer
                // Paused mid-window: stop now so the camera unbinds promptly (spec §5.5).
                if (!runtime.pauses.captureAllowed()) { DiagLog.i(TAG, "capture skipped: paused"); result.complete(Outcome.SKIPPED); return@setAnalyzer }
                analyzed.incrementAndGet()
                val now = System.currentTimeMillis()
                if (now - lastAnalyzeAtMs < ANALYZE_INTERVAL_MS) return@setAnalyzer
                lastAnalyzeAtMs = now
                evaluate(image, now, force)?.let { result.complete(it) }
            } catch (e: Exception) {
                DiagLog.w(TAG, "analyze failed: ${e.javaClass.simpleName}")
                result.complete(Outcome.FAILED)
            } finally {
                image.close()
            }
        }
        val bound = CameraXBind.bind(this, provider, analysis, cameraExecutor)
        if (bound == null) { DiagLog.w(TAG, "camera bind failed"); return Outcome.FAILED }
        return bound.use {
            withTimeoutOrNull(WINDOW_MS) { result.await() } ?: run {
                if (analyzed.get() == 0 || isBackgroundRestricted()) runtime.fallback.maybeLaunch(this)
                Outcome.FAILED
            }
        }
    }

    /** Null = this camera frame is unusable (blurred); the analyzer tries the next one. */
    private fun evaluate(image: ImageProxy, nowMs: Long, force: Boolean): Outcome? {
        val copy = ImageProxyFrame(image).copy() ?: return null
        var sum = 0L
        for (i in copy.thumb.luma.indices step 4) sum += copy.thumb.luma[i].toInt() and 0xFF
        val luma = (sum / ((copy.thumb.luma.size + 3) / 4).coerceAtLeast(1)).toInt()
        val battery = batteryPercent()
        FrameGuard.checkBatteryAndDark(battery, isCharging(), luma.toDouble())?.let { DiagLog.i(TAG, "capture skipped: $it"); return Outcome.SKIPPED }
        // One frame, a still scene as far as the gate goes; the user's "Capture now" and the debug skip force it past the change test.
        val keep = when (val r = gate.offer(Candidate(++fixedSeq, copy.thumb, copy.pixels), MotionState.STILL, dwellArmed = false, force = force)) {
            is GateResult.Keep -> r
            is GateResult.Skip -> { if (r.reason == KeyframeGate.BLUR) return null; DiagLog.i(TAG, "capture skipped: ${r.reason}"); return Outcome.SKIPPED }
        }
        val enc = AndroidKeyframeEncoder.encode(keep.candidate.pixels) ?: return null
        val out = KeyframeOut(
            enc.jpeg, enc.width, MotionState.UNKNOWN, dwell = false, blur = keep.blur,
            dhash = hex(keep.dhash), phash = hex(keep.phash), sampleSeq = keep.candidate.seq, sessionId = FIXED_SESSION,
        )
        val frameId = newFrameId(nowMs)
        when (runtime.bufferCaptured(frameId, out, nowMs, luma, battery.takeIf { it in 0..100 })) {
            BufferResult.STORED -> Unit
            BufferResult.PAUSED -> { DiagLog.i(TAG, "capture skipped: paused"); return Outcome.SKIPPED }
            // OutboundBuffer logged the exception class; the capture fails and retries in 15 s (CaptureCadence.RETRY_MS).
            BufferResult.NOT_STORED -> { DiagLog.w(TAG, "capture failed: frame not buffered"); return Outcome.FAILED }
        }
        DiagLog.i(TAG, "buffered frame (${out.jpeg.size / 1024} KB, w=${out.width}) buffer=${runtime.buffer.size}")
        runtime.onFrameBuffered()
        runtime.fallback.onCaptureSucceeded()
        return Outcome.BUFFERED
    }

    private fun hex(v: Long) = v.toULong().toString(16).padStart(16, '0')

    private fun notification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.presence_video_online)
        .setContentTitle("Proactive Context")
        .setContentText("Capturing")
        .setOngoing(true)
        .build()

    private fun isBackgroundRestricted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return activityManager?.isBackgroundRestricted == true
    }

    /** Battery current in microamps now (negative while discharging); 0 when the platform does not report it. */
    private fun batteryCurrentUa(): Int = runCatching {
        (getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)?.let(Heartbeat::currentUaOrZero) ?: 0
    }.getOrDefault(0)

    private val powerLedger = PowerLedger()
    private val powerProbe = PowerProbe()
    /** After the IMU comes back from a deep pause the classifier still holds its pre-pause state for a moment: until this time it counts as unknown (no walk veto, no phone hint). */
    @Volatile private var motionStaleUntilMs = 0L
    /** Counts IMU deliveries for the probe line (read-only second consumer: it can never change capture). */
    private val probeTap = object : com.rokid.context.glasses.capture.motion.SampleTap {
        override fun onGyro(x: Float, y: Float, z: Float, tMs: Long, state: com.rokid.context.core.model.MotionState) = ProbeCounters.onSample(true)
        override fun onAccel(x: Float, y: Float, z: Float, tMs: Long, gyroNewestMs: Long, state: com.rokid.context.core.model.MotionState) = ProbeCounters.onSample(false)
    }
    private val cameraAvailability = object : android.hardware.camera2.CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) = ProbeCounters.onCamera(cameraId, true)
        override fun onCameraUnavailable(cameraId: String) = ProbeCounters.onCamera(cameraId, false)
    }
    private var lastBacklogKickAt = 0L
    private var lastPowerSampleAt = 0L
    private var lastPowerLineAt = SystemClock.elapsedRealtime()
    private var lastProcCpuMs = -1L
    /** This process's CPU milliseconds since the previous heartbeat (-1 for the first one). */
    private fun cpuSinceLastHeartbeatMs(): Long {
        val now = android.os.Process.getElapsedCpuTime()
        val d = if (lastProcCpuMs < 0) -1L else now - lastProcCpuMs
        lastProcCpuMs = now
        return d
    }

    private fun batteryPercent(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        return bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    }

    private fun isBatterySaverOn(): Boolean {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.isPowerSaveMode == true
    }

    private fun isCharging(): Boolean {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    companion object {
        /** Tests only: runs first inside the heartbeat guard (A20). */
        @androidx.annotation.VisibleForTesting @Volatile internal var heartbeatFault: (() -> Unit)? = null
        const val TAG = "PcCapture"
        const val ACTION_SCHEDULED = "com.rokid.context.glasses.action.CAPTURE_SCHEDULED"
        const val ACTION_NOW = "com.rokid.context.glasses.action.CAPTURE_SERVICE_NOW"
        const val ACTION_KEEP_ALIVE = "com.rokid.context.glasses.action.CAPTURE_KEEP_ALIVE"
        /** Debug builds only: ignore dedupe and throttle so adb checks can capture a static scene. */
        const val EXTRA_SKIP_DEDUPE = "skip_dedupe"
        private const val DEGRADED_RETRY_MS = 5 * 60_000L
        private const val CHANNEL_ID = "pc_capture"
        private const val POWER_SAMPLE_MS = 5_000L
        private const val RESUME_STALE_MS = 2_000L
        private const val BACKLOG_KICK_MS = 5_000L
        const val POWER_LINE_MS = 300_000L
        const val NOTIFICATION_ID = 30_102
        private const val PREFS = "capture_guard"
        private const val FIXED_SESSION = "fixed"
        private const val WINDOW_MS = 8_000L
        private const val ANALYZE_INTERVAL_MS = 1_000L

        /** The running keep-alive service in this process, if any; alarms and capture-now go to it in-process. */
        @Volatile internal var liveInstance: CaptureService? = null

        /** Call only while the HUD activity is visible: a foreground start from the background loses the camera. */
        fun startKeepAlive(context: Context) {
            if (liveInstance != null) return
            runCatching { context.startForegroundService(Intent(context, CaptureService::class.java).setAction(ACTION_KEEP_ALIVE)) }
                .onFailure { DiagLog.w(TAG, "keep-alive start refused: ${it.javaClass.simpleName}") }
        }

        fun stopKeepAlive(context: Context) {
            liveInstance?.endKeepAlive()
        }

        /** The skip-dedupe request is a debug-only aid: a release build ignores it and always dedupes. */
        internal fun skipDedupeHonoured(debugBuild: Boolean, requested: Boolean): Boolean = debugBuild && requested

        fun captureNow(context: Context, skipDedupe: Boolean = false) {
            liveInstance?.let { if (!it.captureNow(skipDedupeHonoured(BuildConfig.DEBUG, skipDedupe), userRequest = true)) DiagLog.i(TAG, "capture already in flight"); return }
            context.startForegroundService(Intent(context, CaptureService::class.java).setAction(ACTION_NOW).putExtra(EXTRA_SKIP_DEDUPE, skipDedupe))
        }
    }
}

/** What forces a Fixed capture past the gate: the debug-only skip or the user's own "Capture now". Alarms and rest captures never do. */
internal fun gateForce(skipDedupe: Boolean, userRequest: Boolean): Boolean = skipDedupe || userRequest

/** The Smart-to-Fixed fallback after failed binds, and when the watchdog may try Smart again ([retryAfterMs] later). */
internal class DegradedLatch(private val clock: () -> Long, private val retryAfterMs: Long) {
    @Volatile private var at: Long? = null
    val tripped: Boolean get() = at != null
    fun trip() { at = clock() }
    fun reset() { at = null }
    /** True once, [retryAfterMs] after the trip: the latch is cleared. */
    fun retryDue(): Boolean {
        val t = at ?: return false
        if (clock() - t < retryAfterMs) return false
        at = null
        return true
    }
}
