package com.rokid.context.glasses.capture.session

import com.rokid.context.core.model.CaptureMode
import com.rokid.context.core.model.HudSettings
import com.rokid.context.glasses.capture.KeyframeOut
import com.rokid.context.glasses.capture.keyframe.GateStore
import com.rokid.context.glasses.capture.keyframe.KeyframeGate
import com.rokid.context.glasses.capture.keyframe.Nv21Frame
import com.rokid.context.glasses.capture.keyframe.Thumb
import com.rokid.context.glasses.capture.motion.GlanceParams
import com.rokid.context.glasses.capture.motion.MotionClassifier
import com.rokid.context.glasses.capture.motion.WearDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import java.nio.ByteBuffer
import kotlin.random.Random

/** Synthetic scenes: random grey rectangles plus fine texture, so the real blur and hash code has something to see. */
object Scenes {
    private val cache = HashMap<Int, Thumb>()

    /** [soft] divides the contrast: 1 = sharp, 100 = a blurred frame (below the blur floor). */
    fun thumb(id: Int, soft: Int = 1): Thumb = cache.getOrPut(id * 1000 + soft) {
        val r = Random(id * 7919L + 13)
        val luma = IntArray(160 * 120) { 128 }
        repeat(40) {
            val x0 = r.nextInt(160); val y0 = r.nextInt(120); val w = 10 + r.nextInt(60); val h = 10 + r.nextInt(50); val v = r.nextInt(256)
            for (y in y0 until minOf(120, y0 + h)) for (x in x0 until minOf(160, x0 + w)) luma[y * 160 + x] = v
        }
        val out = ByteArray(luma.size) { i ->
            val v = (luma[i] + r.nextInt(41) - 20).coerceIn(0, 255)
            (128 + (v - 128) / soft).toByte()
        }
        Thumb(160, 120, out)
    }

    /** Pixel payload that records which scene it shows and when it was captured, so tests can read a keyframe's origin. */
    fun tag(scene: Int, atMs: Long): ByteArray = ByteBuffer.allocate(12).putInt(scene).putLong(atMs).array()
    fun sceneOf(jpeg: ByteArray): Int = ByteBuffer.wrap(jpeg).int
    fun capturedAtOf(jpeg: ByteArray): Long = ByteBuffer.wrap(jpeg).getLong(4)

    /** A frame below the dark floor (mean luma 8). */
    fun dark(atMs: Long) = FrameCopy(Thumb(160, 120, ByteArray(160 * 120) { 3 }), Nv21Frame(640, 480, 0, tag(0, atMs)))

    fun frame(scene: Int, soft: Int, atMs: Long) = FrameCopy(thumb(scene, soft), Nv21Frame(640, 480, 0, tag(scene, atMs)))
}

class MemStore : GateStore {
    val ring = ArrayDeque<Pair<Long, Long>>()
    var kept = 0L
    override fun lastKeyframes() = ring.toList()
    override fun push(d: Long, p: Long) { ring.addLast(d to p); while (ring.size > 5) ring.removeFirst() }
    override fun lastKeptAt() = kept
    override fun setLastKeptAt(t: Long) { kept = t }
}

/**
 * A camera with an injectable start-up latency (first frame [startupMs] after open) and frame interval, in virtual time.
 * [frames] makes the frame for the instant it is taken.
 */
class FakeCamera(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    var startupMs: () -> Long = { 535L },
    private val frameIntervalMs: Long = 40L,
    var frames: (Long) -> FrameCopy?,
) : SamplingCamera {
    /** open() takes this long before returning (a slow bind on the main thread), then the first frame comes [startupMs] later. */
    var bindDelayMs = 0L
    /** The first this-many frames after each open are too dark to use (auto-exposure still ramping). */
    var darkFrames = 0
    /** open() fails because another app holds the camera. */
    var busyOpens = false
    override val busy: Boolean get() = busyOpens
    /** open() never returns (a hung provider future). */
    var hangOpens = false
    /** Frames stop after this many have been delivered per open (null = never). */
    var stallAfterFrames: Int? = null
    var isOpen = false; private set
    var opens = 0; private set
    var closes = 0; private set
    var failOpens = 0
    val events = ArrayList<String>()
    val openTimes = ArrayList<Long>()
    private var gen: Job? = null

    override suspend fun open(onFrame: (FrameSource) -> Unit): Boolean {
        opens++
        events += "open@${now()}"
        openTimes += now()
        if (hangOpens) delay(1_000_000L)
        if (bindDelayMs > 0) delay(bindDelayMs)
        if (busyOpens) return false
        if (failOpens > 0) { failOpens--; return false }
        isOpen = true
        val startup = startupMs()
        gen = scope.launch {
            delay(startup)
            var n = 0
            while (isActive) {
                val t = now()
                val dark = n < darkFrames
                if (stallAfterFrames?.let { n >= it } != true) {
                    onFrame(object : FrameSource { override fun copy(): FrameCopy? = if (dark) Scenes.dark(t) else frames(t) })
                }
                n++
                delay(frameIntervalMs)
            }
        }
        return true
    }

    override fun close() {
        if (isOpen) { closes++; events += "close@${now()}" }
        gen?.cancel(); gen = null
        isOpen = false
    }
}

/** Keeps the pixel payload as the "JPEG" so a test can see which candidate was encoded. */
class TagEncoder(var width: Int = 640, var height: Int = 480) : KeyframeEncoder {
    override fun encode(frame: Nv21Frame) = EncodedKeyframe(frame.data.copyOf(), width, height)
}

class Rig(
    val test: TestScope,
    var settings: HudSettings = HudSettings(captureMode = CaptureMode.SMART),
    startupMs: () -> Long = { 535L },
    var scene: Int = 1,
    var soft: Int = 1,
    val encoder: KeyframeEncoder = TagEncoder(),
    var work: Int = 90, var rest: Int = 15,
    val workRest: WorkRest? = null,
    val glance: GlanceParams = GlanceParams.LEGACY,
    /** Slice 3a Task 16: the IMU trace recorder under test (null = none). */
    val trace: com.rokid.context.glasses.capture.trace.SessionTrace? = null,
    /** LGC5: where the session reports why it offered no clean boundary. */
    val boundary: com.rokid.context.glasses.capture.trace.TraceBoundaryReporter? = null,
) {
    /** What the session reports to the trace as the settings hash, plan and tier in force; a test changes it to simulate a plan or settings change. */
    @Volatile var traceInfo: com.rokid.context.glasses.capture.trace.TraceInfo? = com.rokid.context.glasses.capture.trace.TraceInfo("a1b2c3d4e5f6", 0, null, com.rokid.context.core.model.PlanMode.SETTINGS, BudgetTier.T0)
    val sched = test.testScheduler
    val clock: () -> Long = { sched.currentTime }
    /** The virtual time this rig was built at: where a test that starts its session at once counts attempts from. */
    val createdAt: Long = sched.currentTime
    val motion = MotionClassifier(clock, glance)
    val wear = WearDetector(clock)
    val store = MemStore()
    /** Slice 3a: the active plan config, read the way CaptureService does (gate values, glance tunables). Null = no plan machinery. */
    @Volatile var activePlan: (() -> com.rokid.context.glasses.capture.plan.ActiveConfig)? = null
    val gate = KeyframeGate(store, clock, params = { activePlan?.invoke()?.gate ?: com.rokid.context.glasses.capture.keyframe.GateParams() })
    var heatReading = HeatReading(0, Float.NaN, 30f)
    val heat = HeatGuard({ heatReading }, clock)
    val sessionWorkRest = workRest ?: WorkRest(clock, { work }, { rest }, enabled = { settings.workRestEnabled })
    val owner = CameraOwner()
    val camera = FakeCamera(test.backgroundScope, clock, startupMs) { t -> Scenes.frame(scene, soft, t) }
    val keyframes = ArrayList<Pair<Long, KeyframeOut>>()
    var paused = false
    var fallbacks = 0
    var onFallbackAction: suspend () -> Unit = {}
    var gyroMag = 0f
    var profile: CaptureProfile = CaptureProfile.DEFAULT
    var contextCap: Int? = null
    /** 3c X3: the expression guard at a glance candidate (true = keep). */
    @Volatile var glanceKeep: (Long) -> Boolean = { true }
    /** The times the session reported a refusal by the hard ceiling (2 x the cap); the auto-revert counts these. */
    val ceilingHits = ArrayList<Long>()
    /** The context state applied to capture now (the service passes the hub's); it picks the reserved timer attempt's bound. */
    var applied: com.rokid.context.core.model.context.ContextState = com.rokid.context.core.model.context.ContextState.UNKNOWN
    /** The plan generation the session reads (lock-free in production); a test bumps it to simulate an activation, reversion or expiry. */
    @Volatile var planGen = 0L
    /** The classifier generation the plan snapshot expects (ANY = unconstrained). */
    @Volatile var planClsGen = com.rokid.context.glasses.capture.plan.PlanSnapshot.ANY
    var profileReads = 0 // one read per policy tick: counts loop wake-ups
    var phoneInUse = false
    var fixedCaptures = ArrayList<Long>()
    var fixedDuring: suspend () -> Unit = {}
    val logs = ArrayList<String>()

    val session = SamplingSession(
        scope = test.backgroundScope, camera = camera, owner = owner, motion = motion, wear = wear, gate = gate, heat = heat,
        workRest = sessionWorkRest, encoder = encoder, sink = { k, _ -> keyframes += clock() to k }, clock = clock, settings = { settings },
        capturePaused = { paused }, profile = { profileReads++; profile }, phoneInUse = { phoneInUse }, onFallback = { fallbacks++; test.backgroundScope.launch { onFallbackAction() } }, log = { logs += it }, glance = glance, glanceNow = { activePlan?.invoke()?.glance ?: glance }, contextCap = { contextCap }, glanceKeep = { glanceKeep(it) }, appliedState = { applied }, onCeilingHit = { ceilingHits += it }, trace = trace, traceInfo = { traceInfo }, traceBoundary = boundary, planSnapshot = { com.rokid.context.glasses.capture.plan.PlanSnapshot(planGen, planClsGen) },
        fixedCapture = { owner.acquire("fixed") { fixedCaptures += clock(); fixedDuring() } },
    )

    /** The sensor feed: gyro at 50 Hz from [gyroMag], and the heat poll every 30 s like the service does. */
    fun startSensors() {
        test.backgroundScope.launch { while (isActive) { motion.onGyro(gyroMag, 0f, 0f, clock()); delay(20) } }
        val poller = HeatPoller(heat, clock)
        test.backgroundScope.launch { while (isActive) { poller.tick(); delay(1000) } }
    }

    suspend fun advance(ms: Long) = delay(ms)
    val scenesKept get() = keyframes.map { Scenes.sceneOf(it.second.jpeg) }
}
