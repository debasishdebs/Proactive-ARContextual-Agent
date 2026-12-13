package com.rokid.context.phone.context

import com.rokid.context.core.model.MotionHint
import com.rokid.context.core.model.context.ContextDecision
import com.rokid.context.core.model.context.ContextFusion
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.core.model.context.Evidence
import com.rokid.context.core.model.context.FusionParams
import com.rokid.context.core.model.context.MotionContextMessage
import com.rokid.context.core.model.context.WatchMotionRing
import com.rokid.context.core.model.context.WatchSample
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The phone's context hub (spec §3-§6): reconciles the opt-in sources against [settings] and [registry], fuses their evidence
 * (plus the glasses' motion hint) into a [ContextState] and publishes it as [message] for `pc_motion_ctx`.
 *
 * One serial executor: evidence intake, reconcile and the 10 s tick are commands on a single channel read by one coroutine on
 * [scope]; callers on other threads only enqueue. [ContextFusion] is touched only there.
 */
class ContextHub(
    private val scope: CoroutineScope,
    private val settings: ContextSourceSettings,
    private val registry: ContextSourceRegistry,
    private val params: FusionParams = FusionParams(watchTtlMs = 1_500_000),
    private var fusion: ContextFusion = ContextFusion(params),
    /** v0.9.7 B: the user's changed fusion thresholds (non-default keys of [com.rokid.context.capture.plan.FusionSettings]); applied over [params] on this hub's actor, no restart. Null = the fixed [params]. */
    private val overrides: StateFlow<Map<String, Double>>? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    val stats: ContextHubStats = ContextHubStats(clock),
    private val log: (String) -> Unit = {},
    /** Called (on the hub's actor, must not block) after the watch source was switched off and its ring emptied: whatever else holds the values it gave must drop them too. */
    private val onWatchOff: () -> Unit = {},
    /** v3.0 T14: every evidence this hub accepted, and every evaluation (the hub is alive). Must not block; a throw is swallowed. */
    private val onAccepted: (Evidence) -> Unit = {},
    private val onEvaluated: (ContextDecision) -> Unit = {},
    /** Codex v3 r3 P1-1: a MONOTONIC clock, only for the age of a glasses hint (the wall clock can jump). */
    private val mono: () -> Long = android.os.SystemClock::elapsedRealtime,
    /** Activity training timeline (design 2026-12-08): told about every evaluation, the tick and the stop; null = no timeline (tests). */
    private val timeline: CtxTimeline? = null,
    /** Settings > Capture schedule > Frequency > Walking detection delay (seconds), read on every tick; null = the fusion default. */
    private val walkingHintSec: (() -> Int)? = null,
) : EvidenceSink {
    private sealed interface Cmd {
        class Ev(val e: Evidence, val sourceId: String?, val gen: Int, /** wall time the hub RECEIVED it (the timeline's Delete-all boundary) */ val recvAt: Long) : Cmd
        data object Reconcile : Cmd
        class Fail(val id: String, val gen: Int) : Cmd
        class Params(val overrides: Map<String, Double>) : Cmd
        data object Drain : Cmd
        data object Tick : Cmd
        data object Stop : Cmd
    }

    private val inbox = Channel<Cmd>(Channel.UNLIMITED)
    /** The params the fusion runs with: [params] plus the user's overrides (actor-only after construction). */
    private var effective: FusionParams = params
    private var appliedHash = "default"
    private val lock = Any()
    private val evq = ArrayDeque<Cmd.Ev>()
    private val drainSignalled = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var started = false
    private var actor: Job? = null
    private var feeders: List<Job> = emptyList()

    private val _message = MutableStateFlow<MotionContextMessage?>(null)
    /** Null while no source is running; the Hub sends every non-null value on `pc_motion_ctx`. */
    val message: StateFlow<MotionContextMessage?> = _message
    private val _decision = MutableStateFlow(ContextDecision(ContextState.UNKNOWN, 0f, clock(), emptySet(), null, ContextState.UNKNOWN, false))
    val decision: StateFlow<ContextDecision> = _decision
    private val _status = MutableStateFlow(ALL_IDS.associateWith { SourceStatus.OFF })
    val status: StateFlow<Map<String, SourceStatus>> = _status

    @Volatile var speedWanted: Boolean = false
        private set

    /** id -> generation of the running instance; written on the actor, read by the sink wrappers. */
    private val live = ConcurrentHashMap<String, Int>()

    // --- actor-only state
    private val running = HashMap<String, Int>()
    private val failed = HashSet<String>()
    private var nextGen = 0
    private class Held(val e: Evidence, val recvAt: Long)
    private val retained = LinkedHashMap<String, Held>()

    // --- the timeline path's own fusion (review2 P1-c): after a Delete all the activity timeline is evaluated from a SEPARATE engine that only ever saw evidence received AND observed after the wipe boundary.
    // The live engine (glasses message, HUD, `decision`) is untouched. Null until the first wipe of this process; actor-only.
    private var tlFusion: ContextFusion? = null
    private var tlFloor = 0L

    /** The recent watch values this hub accepted (memory only, bounded): what a canvas `src.watch_motion` run reads. Emptied when the watch source is switched off. */
    val watchRing = WatchMotionRing()
    private var retainSeq = 0
    private var lastEvalAt = 0L
    private var committed = ContextState.UNKNOWN
    private var appliedWalkSec = -1
    private var lastStatsLogAt = 0L
    private var lastSpeedCall: Boolean? = null
    private var lastSpeedObj: SpeedControl? = null

    /** Idempotent. Also called again after [stop]: the sources are then started once more. */
    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
            val prev = actor
            actor = scope.launch { prev?.join(); runActor() }
            val now = clock()
            feeders = listOf(
                scope.launch { settings.changes.collect { inbox.trySend(Cmd.Reconcile) } },
                scope.launch { registry.changes.collect { inbox.trySend(Cmd.Reconcile) } },
                scope.launch { overrides?.collect { inbox.trySend(Cmd.Params(it)) } },
                scope.launch { while (true) { delay(TICK_MS); inbox.trySend(Cmd.Tick) } },
            )
            lastEvalAt = now; lastStatsLogAt = now
        }
    }

    /** Idempotent: stops every running source and the loop; the revoke and a null [message] follow on the executor. */
    fun stop() {
        synchronized(lock) {
            if (!started) return
            started = false
            feeders.forEach { it.cancel() }; feeders = emptyList()
            inbox.trySend(Cmd.Stop)
        }
    }

    /** The shared sink: any thread. Evidence of a source that is not running is dropped on the executor. */
    override fun accept(e: Evidence) { if (started) offer(Cmd.Ev(e, null, 0, clock())) }

    /** Evidence waits in a bounded queue (drop-oldest, counted); the actor drains it on a [Cmd.Drain] signal. */
    private fun offer(c: Cmd.Ev) {
        var dropped = false
        synchronized(evq) { evq.addLast(c); if (evq.size > MAX_PENDING) { evq.removeFirst(); dropped = true } }
        if (dropped) stats.onDropped()
        if (drainSignalled.compareAndSet(false, true)) inbox.trySend(Cmd.Drain)
    }

    /**
     * The sink for one run of source [id]: a source calls this **inside its `start()`** and uses the result for that run only.
     * The generation is captured here, so after a stop (and a restart) the old run's sink is dropped. Taken while the source is
     * not being started or running, the sink is a no-op. [accept] is for the glasses hint and tests (kind-based check only).
     */
    fun sinkFor(id: String): EvidenceSink {
        val gen = live[id] ?: return EvidenceSink { }
        return EvidenceSink { e -> if (started) offer(Cmd.Ev(e, id, gen, clock())) }
    }

    /**
     * For a source whose request fails asynchronously (after `start()` returned true): call the result to mark that run FAILED
     * (the source is stopped, and a settings toggle starts it again). Take it inside `start()` like [sinkFor]; a stale run's call is ignored.
     */
    fun failFor(id: String): () -> Unit {
        val gen = live[id] ?: return { }
        return { if (started) inbox.trySend(Cmd.Fail(id, gen)) }
    }

    /** New thresholds: a fresh engine on the retained evidence (hysteresis restarts from UNKNOWN, like a source change); nothing happens when the effective values did not change. */
    private fun onParams(o: Map<String, Double>) {
        val h = com.rokid.context.capture.plan.FusionSettings.hash(o)
        if (h == appliedHash) return
        appliedHash = h; effective = com.rokid.context.capture.plan.FusionSettings.apply(params, o).let { if (appliedWalkSec >= 0) it.copy(hintWalkMinMs = appliedWalkSec * 1000L) else it }
        safe(Unit) { timeline?.fusionApplied(h) }
        log("fusion settings applied")
        rebuild(); publish(clock())
    }

    private fun onSourceFailed(c: Cmd.Fail) {
        if (running[c.id] != c.gen) return
        stopSource(c.id, registry.get(c.id)); failed.add(c.id)
        _status.value = _status.value + (c.id to SourceStatus.FAILED)
        rebuild(); publish(clock())
    }

    /** The hint is stamped with the receipt time for fusion; the driving signal uses it as vehicle evidence only, never as calm evidence. */
    fun onMotionHint(h: MotionHint) {
        GlassesClassifierStatus.report(h.classifierHash)
        accept(Evidence.GlassesMotion(clock(), h.state, h.stillFrac5m))
    }

    private suspend fun runActor() {
        for (c in inbox) {
            try {
                when (c) {
                    is Cmd.Ev -> onEvidence(c)
                    Cmd.Drain -> drain()
                    Cmd.Reconcile -> { reconcile(); publish(clock()) }
                    is Cmd.Fail -> onSourceFailed(c)
                    is Cmd.Params -> onParams(c.overrides)
                    Cmd.Tick -> { checkWalkingDelay(); onTick() }
                    Cmd.Stop -> { shutdown(); safe(Unit) { timeline?.flushOnStop() }; return } // last: the glasses already got their revoke; the final drain is awaited off this thread (review2 P2-a)
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { log("ctx hub ${c::class.simpleName} failed: ${e.javaClass.simpleName}") }
        }
    }

    /** Applies a changed walking-detection delay (the setting) on this actor: a fresh engine on the retained evidence, like any threshold change. */
    private fun checkWalkingDelay() {
        val s = (walkingHintSec ?: return).let { f -> runCatching { f() }.getOrNull() } ?: return
        val sec = s.coerceIn(0, 120)
        if (sec == appliedWalkSec) return
        val first = appliedWalkSec < 0
        appliedWalkSec = sec
        if (first && effective.hintWalkMinMs == sec * 1000L) return
        effective = effective.copy(hintWalkMinMs = sec * 1000L)
        log("walking delay applied")
        rebuild(); publish(clock())
    }

    private fun drain() {
        drainSignalled.set(false)
        while (true) {
            val c = synchronized(evq) { evq.removeFirstOrNull() } ?: return
            try { onEvidence(c) } catch (e: CancellationException) { throw e } catch (e: Exception) { log("ctx hub evidence failed: ${e.javaClass.simpleName}") }
        }
    }

    private fun onEvidence(c: Cmd.Ev) {
        val src = c.sourceId ?: sourceOf(c.e)
        if (src != null && running[src] == null) return
        if (c.sourceId != null && running[c.sourceId] != c.gen) return
        fusion.onEvidence(c.e)
        safe(Unit) { onAccepted(c.e) }
        (c.e as? Evidence.WatchMotion)?.let { watchRing.add(WatchSample(it.atMs, it.state, it.confidence)) }
        retain(c.e, c.recvAt)
        tlFusion?.let { if (eligible(c.e, c.recvAt, tlFloor)) it.onEvidence(c.e) }
        stats.count(c.e)
        publish(clock())
    }

    private fun onTick() {
        val now = clock()
        publish(now)
        if (speedWanted && registry.speed?.requesting == true) stats.addLocOnSeconds(TICK_MS / 1000)
        safe(Unit) { timeline?.tick() }
        if (now - lastStatsLogAt >= STATS_LOG_MS) { lastStatsLogAt = now; log(stats.line(_decision.value.state)) }
    }

    // --- reconcile
    private fun wanted(id: String) =
        if (id == AIRPLANE) settings.enabled("phone_activity") || settings.enabled("phone_speed") else settings.enabled(id)

    private fun reconcile() {
        var revoked = false
        val next = HashMap<String, SourceStatus>()
        for (id in ALL_IDS) {
            val s = registry.get(id)
            next[id] = when {
                !wanted(id) -> {
                    failed.remove(id)
                    if (running.containsKey(id)) { stopSource(id, s); revoked = true }
                    SourceStatus.OFF
                }
                running.containsKey(id) -> SourceStatus.ON
                id in failed -> SourceStatus.FAILED
                s == null || !safe(false) { s.available() } -> SourceStatus.UNAVAILABLE
                else -> {
                    // The generation exists before start(): a sink taken inside start() carries it, and evidence sent during start() is accepted.
                    running[id] = ++nextGen; live[id] = nextGen
                    if (safe(false) { s.start() }) SourceStatus.ON
                    else { running.remove(id); live.remove(id); failed.add(id); SourceStatus.FAILED }
                }
            }
        }
        _status.value = next
        if (revoked) rebuild()
    }

    private inline fun <T> safe(fallback: T, f: () -> T): T = try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) { fallback }

    /** Marks the source revoked (late callbacks are dropped) and forgets its evidence; the caller rebuilds the fusion. */
    private fun stopSource(id: String, s: ContextSource?) {
        running.remove(id); live.remove(id)
        if (id == "watch_app") { watchRing.clear(); safe(Unit) { onWatchOff() } } // a source switched off forgets what it gave
        safe(Unit) { s?.stop() }
        retained.keys.removeAll { retained[it]?.let { h -> sourceOf(h.e) } == id }
    }

    /** Task 2's engine has no "forget": a fresh engine replays the retained evidence of the sources still on (hysteresis restarts from UNKNOWN). */
    private fun rebuild() {
        fusion = ContextFusion(effective)
        committed = ContextState.UNKNOWN
        retained.values.forEach { fusion.onEvidence(it.e) }
        rebuildTimelineFusion()
        forcePublish = true
    }

    /** Evidence may feed a timeline record only when it was RECEIVED and OBSERVED at or after [floor]: activity and speed carry the observation time, an image intent its capture time, a steps bucket its end (so the bucket's start counts), hints and the rest the receipt. */
    private fun eligible(e: Evidence, recvAt: Long, floor: Long): Boolean {
        val observed = if (e is Evidence.Steps) e.atMs - StepSource.BUCKET_MS else e.atMs
        return recvAt >= floor && observed >= floor
    }

    private fun rebuildTimelineFusion() {
        if (tlFloor <= 0L) { tlFusion = null; return }
        tlFusion = ContextFusion(effective).also { tf -> retained.values.forEach { h -> if (eligible(h.e, h.recvAt, tlFloor)) tf.onEvidence(h.e) } }
    }
    private var forcePublish = false

    private fun retain(e: Evidence, recvAt: Long) {
        val key = when (e) {
            is Evidence.GlassesMotion -> "g"
            is Evidence.ActivityTransition -> "act"
            is Evidence.Steps -> "steps"
            is Evidence.CarLink -> "car:${e.kind}"
            is Evidence.Airplane -> "air"
            is Evidence.WatchMotion -> "watch"
            is Evidence.Speed -> "speed:${retainSeq++}"
            is Evidence.Intent -> "intent:${retainSeq++}"
        }
        // Retain what the live engine would KEEP, so a rebuild replays the same state (Codex, 10 Dec): an EXIT for an activity that is not the active one is ignored live, and an older reading never replaces a newer one.
        when (e) {
            is Evidence.ActivityTransition -> if (!e.enter) {
                val cur = (retained[key]?.e as? Evidence.ActivityTransition)?.takeIf { it.enter }
                if (cur == null || cur.activity != e.activity) return
            }
            is Evidence.Steps -> (retained[key]?.e as? Evidence.Steps)?.let { if (e.atMs < it.atMs) return }
            is Evidence.GlassesMotion -> (retained[key]?.e as? Evidence.GlassesMotion)?.let { if (e.atMs < it.atMs) return }
            is Evidence.WatchMotion -> (retained[key]?.e as? Evidence.WatchMotion)?.let { if (e.atMs < it.atMs) return }
            else -> Unit
        }
        retained.remove(key); retained[key] = Held(e, recvAt)
        trim("speed:", MAX_SPEEDS); trim("intent:", MAX_INTENTS)
    }

    private fun trim(prefix: String, max: Int) {
        val keys = retained.keys.filter { it.startsWith(prefix) }
        keys.dropLast(max).forEach { retained.remove(it) }
    }

    // --- evaluate and publish
    private fun publish(now: Long) {
        val tlBoundary = safe(0L) { timeline?.begin() ?: 0L } // BEFORE any evaluation: the recorder reads its admission stamp with it
        val d = fusion.evaluate(now)
        stats.addStateTime(_decision.value.state, now - lastEvalAt); lastEvalAt = now
        safe(Unit) { com.rokid.context.core.log.LoopCounters.shared.noteContext(d.state.name) } // battery calibration per activity (PcLoops ctx line)
        if (d.state != committed) { committed = d.state; stats.onChange() }
        _decision.value = d
        safe(Unit) { onEvaluated(d) }
        safe(Unit) {
            val t = timeline
            if (t != null) {
                if (tlBoundary != tlFloor) { tlFloor = tlBoundary; rebuildTimelineFusion() }
                val tf = tlFusion
                if (tf == null) t.evaluated(now, d, _status.value, applyNow, forcePublish, retained.values.map { it.e })
                else t.evaluated(now, tf.evaluate(now), _status.value, applyNow, forcePublish, retained.values.filter { eligible(it.e, it.recvAt, tlFloor) }.map { it.e })
            }
        }
        applySpeed(settings.enabled("phone_speed") && d.vehicleSuspected)

        val force = forcePublish; forcePublish = false
        val cur = _message.value
        if (SIX_IDS.none { running.containsKey(it) }) {
            if (cur != null) revokeThenNull(now)
            return
        }
        val apply = settings.applyToCapture
        val next = MotionContextMessage(
            state = d.state, confidence = d.confidence.coerceIn(0f, 1f), sinceMs = d.sinceMs, atMs = now, apply = apply,
            reasons = d.reasons.map { it.name },
        )
        val send = force || cur == null || cur.state != next.state || cur.apply != apply ||
            (next.state != ContextState.UNKNOWN && now - cur.atMs >= RESEND_MS)
        if (!send) return
        if (cur != null && cur.apply != apply && cur.state != ContextState.UNKNOWN) { _message.value = revoke(now, apply); stats.onSend() }
        _message.value = next; stats.onSend()
    }

    private fun revoke(now: Long, apply: Boolean) =
        MotionContextMessage(state = ContextState.UNKNOWN, confidence = 0f, sinceMs = now, atMs = now, apply = apply, reasons = emptyList())

    private fun revokeThenNull(now: Long) {
        _message.value = revoke(now, settings.applyToCapture); stats.onSend()
        _message.value = null
    }

    private fun applySpeed(want: Boolean) {
        speedWanted = want
        val sc = registry.speed
        if (want == lastSpeedCall && sc === lastSpeedObj) return
        lastSpeedCall = want; lastSpeedObj = sc
        safe(Unit) { sc?.setWanted(want) }
    }

    private val applyNow: () -> Boolean = { settings.applyToCapture }

    private fun shutdown() {
        safe(Unit) { timeline?.stopped() }
        for (id in running.keys.toList()) stopSource(id, registry.get(id))
        failed.clear(); synchronized(evq) { evq.clear() }
        _status.value = ALL_IDS.associateWith { SourceStatus.OFF }
        fusion = ContextFusion(effective); committed = ContextState.UNKNOWN; retained.clear(); tlFusion = null; tlFloor = 0L
        applySpeed(false)
        if (_message.value != null) revokeThenNull(clock())
        _decision.value = _decision.value.copy(state = ContextState.UNKNOWN, reasons = emptySet(), vehicleSuspected = false)
    }

    companion object {
        const val AIRPLANE = "phone_airplane"
        val SIX_IDS = listOf("phone_activity", "phone_steps", "phone_speed", "phone_car", "watch_app", "image_intent")
        private val ALL_IDS = SIX_IDS + AIRPLANE
        const val TICK_MS = 10_000L
        const val RESEND_MS = 60_000L
        const val STATS_LOG_MS = 600_000L
        /** Evidence waiting for the executor; beyond this the oldest is dropped and counted (`dropped` in the stats snapshot). */
        const val MAX_PENDING = 1024
        private const val MAX_SPEEDS = 8
        private const val MAX_INTENTS = 3

        /** Which source produces an evidence kind; null = the glasses hint (always on, never revoked). */
        fun sourceOf(e: Evidence): String? = when (e) {
            is Evidence.GlassesMotion -> null
            is Evidence.ActivityTransition -> "phone_activity"
            is Evidence.Steps -> "phone_steps"
            is Evidence.Speed -> "phone_speed"
            is Evidence.CarLink -> "phone_car"
            is Evidence.Airplane -> AIRPLANE
            is Evidence.WatchMotion -> "watch_app"
            is Evidence.Intent -> "image_intent"
        }
    }
}
