package com.rokid.context.capture.replay

import com.rokid.context.capture.plan.PlanResolver
import com.rokid.context.capture.plan.PlanRow
import com.rokid.context.capture.plan.PlanState
import com.rokid.context.capture.plan.reservedBoundMs
import com.rokid.context.capture.trace.EpisodeCause
import com.rokid.context.capture.trace.EpisodeOutcome
import com.rokid.context.capture.trace.Exactness
import com.rokid.context.capture.trace.GateOutcome
import com.rokid.context.capture.trace.Inexact
import com.rokid.context.capture.trace.Manifest
import com.rokid.context.capture.trace.ReplayRule
import com.rokid.context.capture.trace.ReplayTally
import com.rokid.context.capture.trace.TraceEvent
import com.rokid.context.core.model.CameraWake
import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.context.ContextCapturePolicy
import com.rokid.context.core.model.context.ContextPolicies
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.glasses.capture.keyframe.Candidate
import com.rokid.context.glasses.capture.keyframe.GateParams
import com.rokid.context.glasses.capture.keyframe.GateResult
import com.rokid.context.glasses.capture.keyframe.GateStore
import com.rokid.context.glasses.capture.keyframe.KeyframeGate
import com.rokid.context.glasses.capture.keyframe.Nv21Frame
import com.rokid.context.glasses.capture.keyframe.Thumb
import com.rokid.context.glasses.capture.motion.GlanceParams
import com.rokid.context.glasses.capture.motion.MotionClassifier
import com.rokid.context.glasses.capture.session.BackoffCause
import com.rokid.context.glasses.capture.session.BackoffDecision
import com.rokid.context.glasses.capture.session.CameraPolicy
import com.rokid.context.glasses.capture.session.CaptureProfile
import com.rokid.context.glasses.capture.session.GlanceAdmission
import com.rokid.context.glasses.capture.session.ResetCounts
import com.rokid.context.capture.plan.ExprRunner
import com.rokid.context.capture.plan.ExprSignals
import com.rokid.context.glasses.capture.motion.model.SecondFeatures

/**
 * How a replay treats the still-scene backoff (A1 design, section 5). BASELINE: the step is the RECORDED one (`Backoff` events are consumed), and the pre-L1/L2 rule is recomputed
 * alongside from the same frames and checked against it ([BackoffReplayStats.stepsReproduced]); a replay must reproduce the recording before its candidate estimates are believed.
 * CANDIDATE: the L1+L2 rule is recomputed (`BackoffDecision`), recorded `Backoff` events are IGNORED, the candidate's cadence is its own, and a recorded episode the candidate would not
 * have opened is not admitted: its frames never touch the candidate's state, except a recorded explicit request (`force`), which is kept and counted as a manual open.
 */
enum class ReplayMode { BASELINE, CANDIDATE }

/**
 * A counterfactual config to replay the same recording under (Task 21 builds the full one from a `CapturePlan`). [configHash] is the identity the result
 * carries; [glance] and [gate], when set, replace what the recording was made with. Without a candidate a replay is the BASE: the recorded config, checked
 * against the recording.
 */
class ReplayCandidate(
    val configHash: String, val glance: GlanceParams? = null, val gate: GateParams? = null,
    /**
     * The plan's policy rows (`ActiveConfig.table`, Task 24). When set, the candidate's capture profile is composed as a plan does (SETTLE wake on the recorded budget tier, the row of the
     * recorded context applied as minima, WorkRest's `forRest()`), the row's `capPerMin` replaces the recorded context cap, and the candidate's cadence is its OWN: a decided open sets its
     * next check, instead of the recorded closes (the recording was made under other gaps).
     */
    val table: Map<ContextState, ContextCapturePolicy>? = null,
    /** False: the phone's context is not applied to capture (the UNKNOWN row is used whatever it says). */
    val ctxBound: Boolean = true,
    /** True: replay a recording made under another wake with the SETTLE profile, as a plan always does (S27). Implied by [table]. */
    val forceSettle: Boolean = false,
    /** The plan's lowered expression programs (3c X4): each replay builds its OWN [ExprRunner] from them (the shared runner, no second evaluator), so counters never leak between replays. */
    val exprs: List<kotlinx.serialization.json.JsonObject> = emptyList(),
    /** [ReplayMode.CANDIDATE] recomputes the backoff with the combined L1+L2 policy; the default keeps the recorded steps. */
    val mode: ReplayMode = ReplayMode.BASELINE,
) {
    companion object {
        /** The candidate of a plan: what a LIVE plan of this config would apply (`ActiveConfig.of`), labelled with the plan's own hash. */
        fun of(plan: com.rokid.context.capture.plan.CapturePlan): ReplayCandidate {
            val g = plan.config.glance
            val gt = plan.config.gate
            return ReplayCandidate(
                plan.configHash,
                glance = GlanceParams(
                    onsetRadS = g.onsetRadS, releaseRadS = g.releaseRadS, bridgeMs = g.bridgeMs, minBoutMs = g.minBoutMs, minBoutRad = g.minBoutRad,
                    settleMs = g.settleMs, noveltyWindowMs = g.noveltyWindowMs, noveltyMinRad = g.noveltyMinRad, bigTurnRad = g.bigTurnRad,
                ),
                gate = GateParams(gt.hamming, gt.bigChange, gt.ringCompare == "all"),
                table = policyTable(plan.config.policy),
                ctxBound = plan.config.ctxBound,
                exprs = plan.config.exprs,
            )
        }

        /** The table of a plan: the editable rows given, every other state the locked default row (an editable row left out is the UNKNOWN row, as in `ActiveConfig.of`). */
        fun policyTable(rows: Map<PlanState, PlanRow>): Map<ContextState, ContextCapturePolicy> {
            val unknown = ContextPolicies.DEFAULT.getValue(ContextState.UNKNOWN)
            return ContextPolicies.DEFAULT + PlanState.entries.associate { s -> ContextState.valueOf(s.name) to (rows[s]?.let { PlanResolver.toContextPolicy(it) } ?: unknown) }
        }
    }
}

/**
 * What the backoff replay saw (counts and tokens only). [resets] and [grows] count the decisions of the recomputed rule after the pre-roll; [stepsReproduced] and [stepsMismatched]
 * compare the pre-L1/L2 rule with the recorded `Backoff` events (BASELINE only); [suppressedScores] are recorded frames of episodes a CANDIDATE did not open; [forcedOpens] the
 * recorded explicit requests kept inside such episodes. The three distributions bucket the brief-check frames: distance to the previous check ([DIST_BUCKETS]), the smallest distance
 * to the gate's ring, and the net head turn since the last mark ([ROT_BUCKETS]).
 */
data class BackoffReplayStats(
    val mode: ReplayMode = ReplayMode.BASELINE,
    val finalStep: Int = 0,
    val resets: ResetCounts = ResetCounts(),
    val grows: Int = 0,
    val imuGrows: Int = 0,
    val stepsReproduced: Int = 0,
    /** Recorded step changes the recomputed rule did not make (either value) plus, at the end, recomputed changes no recorded event matched ([unmatchedRecomputed]). */
    val stepsMismatched: Int = 0,
    val unmatchedRecomputed: Int = 0,
    val suppressedScores: Int = 0,
    val forcedOpens: Int = 0,
    /** Gate results of the ADMITTED recorded frames (what the recording's imagery says), kept apart from the candidate-only open estimates below. */
    val admittedKeeps: Int = 0,
    val admittedSkips: Int = 0,
    /** Opens the candidate decided that no recorded episode answers: no imagery behind them, so only an estimate. Excludes the manual opens in [forcedOpens]. */
    val candidateOnlyOpens: Int = 0,
    /** JOINT counts of the brief-check frames: `dist=<check distance>,ring=<ring distance>,rot=<net turn>,out=<outcome>` -> count ([DIST_BUCKETS], [ROT_BUCKETS]). */
    val joint: Map<String, Int> = emptyMap(),
) {
    companion object {
        val DIST_BUCKETS = listOf("le10", "le22", "gt22", "none")
        val ROT_BUCKETS = listOf("lt0.1", "lt0.3", "ge0.3")
    }
}

/** One guard verdict at a glance candidate: [keep] false = the candidate was dropped. */
data class GuardDecision(val atMs: Long, val keep: Boolean)

/** A camera open the replay decided (after the pre-roll). */
data class ReplayOpen(val atMs: Long, val cause: EpisodeCause, val lateSlackMs: Long = ReplayRule.LATE_SLACK_MS)

/** The sensor delivery stalls a replay saw after the pre-roll: gaps in the delivery time `tMs` of the gyro/accel events longer than [CaptureSimulator.STALL_MS]. */
data class StallStats(val count: Int = 0, val ms: Long = 0L)

/** A window the verdict excluded: the recorded span `[startMs, endMs)` (the recorded open that starts it up to the one that ends it) and why. */
data class InexactSpan(val startMs: Long, val endMs: Long, val reasons: Set<Inexact>)

/** One place where the replay and the recording disagree. [kind]: `open_missed`, `open_extra`, `gate`, `gate_missing`, `gate_extra`. */
data class ReplayMismatch(val kind: String, val atMs: Long, val detail: String)

/**
 * The outcome of one replay. [configHash] identifies the config that was replayed: the recorded plan's hash for a BASE replay (`"0"` = settings, no plan),
 * the candidate's for a counterfactual one. [compared] is false for a candidate: nothing is checked against the recording, so [passed], [failed] and [inexact]
 * stay 0 and only [opens], [gates], [keeps] and [skips] mean anything.
 *
 * The verdict counts windows (see [CaptureSimulator]): [passed] and [failed] are the exact windows, [inexact] the windows excluded from pass/fail
 * (a `captureNow` request, a bind failure or back-off, or an async dwell/onset episode), and [inexactReasons] how many windows each reason touched. This
 * model is not on the wire.
 */
data class ReplayResult(
    val configHash: String,
    val compared: Boolean,
    val opens: List<ReplayOpen>,
    val gates: List<TraceEvent.Gate>,
    val keeps: Int,
    val skips: Int,
    val passed: Int,
    val failed: Int,
    val inexact: Int,
    val inexactReasons: Map<Inexact, Int>,
    /** The first [CaptureSimulator.MAX_MISMATCHES] disagreements; [mismatchCount] is the total. */
    val mismatches: List<ReplayMismatch>,
    val mismatchCount: Int,
    /** Where the excluded windows lie (BASE replay only), the recorded opens after the pre-roll and the delivery stalls: the bounds of [CounterfactualReplay] are computed from them. */
    val inexactSpans: List<InexactSpan> = emptyList(),
    val recordedOpens: List<Long> = emptyList(),
    val stalls: StallStats = StallStats(),
    /** Glances (dwell) that `GlanceAdmission` admitted after the pre-roll, whatever the camera was doing: what the shadow counts (`shOpen`), on the replay's own keep bookkeeping. */
    val glanceAdmissions: Int = 0,
    /** 3c X4: per guard id, the glance candidates the guard would DROP (a candidate replay with guards acts on them too); empty without guards. */
    val guardDrops: Map<String, Int> = emptyMap(),
    /** Every guard decision in order (`keep` false = dropped), for parity with the live runner. Evaluations the 2/s limit answered from the previous verdict are included. */
    val guardDecisions: List<GuardDecision> = emptyList(),
    /** Expression errors the replayed guards ended in (div0 apart, as live). */
    val exprErr: Int = 0,
    val exprDiv0: Int = 0,
    /**
     * 3c E2a: the longest window horizon (seconds) of the candidate's programs, 0 without windows. A replay starts its windows EMPTY at its first event, exactly as the
     * device does at a plan apply (no ring snapshot in the trace). A trace recorded while the plan was already running had full windows on the device, so the
     * decisions of its first [windowWarmingS] seconds are warming (guards keep, values take the row default), not exact against the recording.
     */
    val windowWarmingS: Int = 0,
    /** 3c E2a: per value program id, the one-second ticks on which it overrode its row field (an UNAVAILABLE or ERROR tick keeps the row default and is not counted). */
    val valueTicks: Map<String, Int> = emptyMap(),
    /** The backoff replay (see [BackoffReplayStats]). */
    val backoff: BackoffReplayStats = BackoffReplayStats(),
) {
    /** True when no window had to be excluded. */
    val exact: Boolean get() = inexact == 0
    /** True when window terms were replayed from empty rings: see [windowWarmingS]. */
    val warming: Boolean get() = windowWarmingS > 0
}

/**
 * Replays a recorded IMU trace (frozen schema 1) through the real scheduler code and compares it with what was recorded.
 *
 * The recorded events drive the clock: sensor events feed [MotionClassifier] (sensor time `sMs`, as the live classifier saw it), and the replay runs the
 * session tick every 250 ms of event time (and at once after anything that kicks the live loop), calling [CameraPolicy.decide], [GlanceAdmission.decide] and
 * [KeyframeGate] (`offerScored`, `flushWindow`, `timerHoldUntil`) with the recorded `Profile`, `Backoff`, `Blocked`, `Ctx`, `Resting` and `DarkStreak`
 * inputs and the snapshot's start state. The tick body (the loop around those calls: brief lead, hold, reserved attempt) lives in `SamplingSession`, which
 * is a glasses class, so it is mirrored here; Task 21's bit-identical session test is what keeps the two together.
 *
 * Replay is APPROXIMATE (controller ruling), in these ways:
 * - Episodes follow the recording (an `ep` open or close is a fact the scheduler state adopts), and the replay only decides OPENS: whenever no episode is
 *   open it asks the scheduler "would you open now, and why". A decision matches a recorded open when the cause is equal and the times differ by at most
 *   the [ReplayRule] slacks (a tick is not recorded; the live loop is late by its wake-up latency).
 * - Gates are replayed from fully recorded inputs and must be EQUAL ([ReplayRule.gatesMatch]). The session bookkeeping times (`gt.keptAtMs`, `gt.encoded`)
 *   are recorded facts the replay adopts for a keep it reproduced, not something it can derive (the frame-entry time and the encoder are not in the trace).
 * - The trace is cut into windows at every recorded open (a window runs from one recorded open to the next, both ends included). A window that contains a
 *   `captureNow` request, a bind failure or back-off, or a dwell/onset episode WITHOUT a replayed twin ([Exactness.classify]) is INEXACT: excluded from pass/fail and counted.
 * - Sensor delivery (Task 23c): the glasses deliver sensor data late, in bursts (`tMs` jumps, `sMs` stays continuous) and the live loop decides nothing meanwhile. A delivery gap
 *   longer than [STALL_MS] is a stall: the replay does not tick inside it, decides at the delivery instant on the burst as delivered (the classifier reads `sMs`), and
 *   lets the first decision after it match a recorded open up to [ReplayRule.STALL_LATE_SLACK_MS] later. A window with a stall in which the replay and the recording still
 *   disagree is INEXACT with the reason [Inexact.STALL] (bounded in the report, not failed).
 * - Everything before `PreRollEnd` warms the state up and is discarded.
 *
 * Assumption about the recorder (Task 16), pinned by the tests here: one `gt` follows every `sc` for the seq the gate judged, and a window or flush keep appends
 * a `gt` for the WINNER's seq (the candidate the gate returned, which can be an earlier frame); a flush that keeps nothing appends none.
 *
 * Input is consumed once, event by event; memory is bounded by the open window, the open decisions and the results (not by the trace length).
 */
object CaptureSimulator {
    /** The classifier a replay runs: the glance config plus the thresholds the glasses recorded in the start snapshot (the defaults for an older trace). */
    internal fun classifierFor(snap: com.rokid.context.capture.trace.StartSnapshot, glance: GlanceParams, clock: () -> Long): MotionClassifier =
        MotionClassifier(clock, glance).also { it.setThresholds(com.rokid.context.core.model.signals.ClassifierThresholds.from(snap.classifier)) }

    const val TICK_MS = 250L
    const val MAX_MISMATCHES = 64
    /** A delivery gap of the sensor events longer than this is a stall: the live loop made no decision inside one (real traces: 38 stalls, 1.0-8.1 s, no recorded open inside any). */
    const val STALL_MS = 1_000L

    /** A BASE replay (no [candidate]) of the recorded config, or a counterfactual one. `IllegalArgumentException("approximate trace")` for a trace that is not exact. */
    fun replay(events: Sequence<TraceEvent>, m: Manifest, candidate: ReplayCandidate? = null): ReplayResult {
        require(m.snapshot.exact) { "approximate trace" }
        val run = Run(m, candidate)
        for (e in events) run.accept(e)
        return run.finish()
    }

    // Constants of SamplingSession (glasses), which this mirrors.
    private const val BRIEF_LEAD_MS = 535L
    private const val MIN_LEAD_SAMPLES = 3
    private const val MIN_LEAD_MS = 250L
    private const val MAX_LEAD_MS = 1_500L
    private const val STARTUP_WINDOW = 20
    private const val DUE_NOW_MS = 40_000L
    /** How long a candidate's own open lasts before its next check counts (the mean open of `CounterfactualReplay.DEFAULT_OPEN_S`). */
    private const val CANDIDATE_OPEN_MS = 700L
    private const val PENDING_MS = 3_000L
    private const val HOLD_MIN_WAIT_MS = 50L
    private const val DARK_BACKOFF_AFTER = 3
    private const val BUSY_BACKOFF_MS = 30_000L
    private const val BIND_BACKOFF_MS = 1_000L
    private const val COLD_START_RETRY_MS = 500L
    private const val MAX_BIND_FAILURES = 3
    private const val TEN_MIN_MS = 10 * 60_000L
    private const val DECISION_HOLD_MS = 1_000L
    private const val GATE_PAIR_MS = 2_000L
    /** How long after a resume decision whose slack ran out a recorded open of its cause still explains it (twice the slack). */
    private const val STALL_EXCUSE_MS = 2 * ReplayRule.STALL_LATE_SLACK_MS

    /** The replay's gate store: the last five keyframes and the last keep time, seeded from the snapshot. */
    private class Store : GateStore {
        private val ring = ArrayDeque<Pair<Long, Long>>()
        private var last = 0L
        var frozen = false
        override fun lastKeyframes(): List<Pair<Long, Long>> = ring.toList()
        override fun push(d: Long, p: Long) { if (frozen) return; ring.addLast(d to p); while (ring.size > 5) ring.removeFirst() }
        override fun lastKeptAt(): Long = last
        override fun setLastKeptAt(t: Long) { if (!frozen) last = t }
        fun seed(r: List<Pair<Long, Long>>, lastKept: Long) { ring.clear(); ring.addAll(r.takeLast(5)); last = lastKept }
    }

    private class Win(val startMs: Long, val carryFailures: Int, val carryBackoff: Long?) {
        /** Only the events [Exactness.classify] reads: episodes and forced scores. */
        val flagged = ArrayList<TraceEvent>()
        var endMs = -1L
        var extra = 0
        var missed = 0
        var gateBad = 0
        /** Resume decisions of a stall whose cause-matched recorded open came later than the stall slack: the only thing a stall excuses (see [Inexact.STALL]). */
        var stallExcused = 0
    }

    /** The still-scene backoff state of the replay (step and the previous check's hash); [legacy] = the pre-L1/L2 rule. */
    private class BackoffMachine(initialStep: Int, var hash: Pair<Long, Long>?, val legacy: Boolean) {
        private var stepV = initialStep
        /** Called with the new value on every change the rule itself makes (not on [adopt]). */
        var onChange: ((Int) -> Unit)? = null
        var step: Int
            get() = stepV
            set(v) { if (v != stepV) { stepV = v; onChange?.invoke(v) } }
        fun adopt(v: Int) { stepV = v }
        var counts = ResetCounts()
        var grows = 0
        var imuGrows = 0
        fun reset(c: BackoffCause, clearHash: Boolean = false) { step = 0; if (clearHash) hash = null; counts = counts.plus(c) }
        fun clearStats() { counts = ResetCounts(); grows = 0; imuGrows = 0 }
    }

    private class RecOpen(val ev: TraceEvent.Episode, val win: Win)
    private class RepOpen(val open: ReplayOpen, val win: Win)
    private class Expected(val seq: Long, val gate: TraceEvent.Gate, val slot: Int, val nowMs: Long, val win: Win)

    private class Run(val m: Manifest, val cand: ReplayCandidate?) {
        val snap = m.snapshot
        val start = m.startElapsedMs
        val base = cand == null
        var now = start
        var gateNow = start
        var gateParams: GateParams = cand?.gate ?: GateParams()
        val glance: GlanceParams = cand?.glance ?: snap.glance
        val store = Store()
        val gate = KeyframeGate(store, { gateNow }, { gateParams })
        val cls = classifierFor(snap, glance) { now }
        // 3c X4: the candidate's guards, evaluated by the same ExprRunner the glasses run, on the classifier's own per-second features (read once a second of event time, as the sensor feed does).
        val runner: ExprRunner? = cand?.exprs?.takeIf { it.isNotEmpty() }?.let { ExprRunner.of(it) }
        val signals = ExprSignals().also { runner?.bind(it) }   // the plan apply: the window rings start empty at the replay's start, as on the device
        var lastFeatAt = Long.MIN_VALUE
        var ctxAt = start
        val guardLog = ArrayList<GuardDecision>()

        // recorded inputs
        var pf: TraceEvent.Profile = CaptureProfile.of(CameraWake.MOTION, snap.tier).let {
            TraceEvent.Profile(start, it.wake, it.settledCheckMs, it.quietCheckMs, it.walkCheckMs, it.stillCapMs, it.analysisMs, snap.tier, false, false, 3000, null, false)
        }.let { if (cand?.forceSettle == true) settled(it) else it }
        var ctx = snap.ctx
        var resting = snap.resting
        var blocked: String? = null
        var stillStep = snap.stillStep
        var darkStreak = snap.darkStreak
        var recordedHash: String? = null

        /** The candidate's policy row for the recorded context (`ActiveConfig.policyFor`), or null when the candidate has no table (the recorded profile is used). */
        fun candRow(): ContextCapturePolicy? = cand?.table?.let { t ->
            val state = if (cand.ctxBound) ctx else ContextState.UNKNOWN
            ContextPolicies.of(state, t).let { row -> runner?.tune(state, row) ?: row }   // 3c E2a: the value programs' overrides, the same hook as ActiveConfig.policyFor
        }
        val candMode = cand?.mode == ReplayMode.CANDIDATE
        val ownCadence = cand?.table != null || candMode

        // still-scene backoff: CANDIDATE drives the step with the L1+L2 rule; BASELINE keeps the recorded step and checks the pre-L1/L2 rule against it
        val bo = BackoffMachine(snap.stillStep, snap.lastCheckHash?.let { it.d to it.p }, legacy = !candMode)
        val effStep: Int get() = if (candMode) bo.step else stillStep
        var recEpCause: EpisodeCause? = null
        var recEp: TraceEvent.Episode? = null
        /** CANDIDATE: the current recorded episode has a candidate decision of its own (or is part of the warm-up). */
        var epAdmitted = true
        var epForcedCounted = false
        var stepsReproduced = 0
        var stepsMismatched = 0
        /** The steps the recomputed rule moved to since the last recorded `Backoff` event, oldest first: each must be answered by one. */
        val pendingSteps = ArrayDeque<Int>()
        var twinnedOpens = 0
        init { bo.onChange = { v -> if (!preRoll && !candMode) pendingSteps.addLast(v) } }
        var suppressedScores = 0
        var forcedOpens = 0
        val joint = LinkedHashMap<String, Int>()

        // scheduler state (SamplingSession)
        var lastBriefAt = snap.lastBriefAt ?: (start - DUE_NOW_MS)
        var lastKeyframeAt = snap.lastKeyframeAt ?: start
        var lastPhotoAttemptAt = snap.lastPhotoAttemptAtMs ?: start
        var bindFailures = snap.bindFailures
        var bindBackoffUntil = snap.bindBackoffUntil ?: 0L
        var coldStartGrace = snap.coldStartGrace
        var stopped = false
        val startups = ArrayDeque(snap.startups)
        val keptAt = ArrayDeque(snap.keptAt)
        var wasMoving = false
        var motionEndAt: Long? = null
        var pendingDwellAt: Long? = null
        var pendingNowAt: Long? = null
        var forceBrief = false
        var episodeOpen = false
        var epContinuous = false
        var suppressUntil = 0L
        var nextTickAt = start
        var dwellFired = false
        var onsetFired = false

        // sensor delivery (the recorded `tMs` of the gyro/accel events) and its stalls
        var lastSensorT: Long? = null
        var resumeAt = 0L
        var afterStall = false
        var stallCount = 0
        var stallMs = 0L
        /** The recorded opens (by `tMs`) that had a replayed twin: a dwell/onset window is exact only for those ([Exactness.classify]). */
        val twinned = HashSet<Long>()
        val recordedOpens = ArrayList<Long>()
        var admissions = 0
        val spans = ArrayList<InexactSpan>()
        /** First decisions after a stall whose own slack ran out unmatched: they wait [STALL_EXCUSE_MS] for a recorded open of their cause, else they are plain extras. */
        val stallPending = ArrayList<RepOpen>()

        // comparison state
        val compared = base
        var preRoll = true
        val tally = ReplayTally()
        val reasonCounts = java.util.EnumMap<Inexact, Int>(Inexact::class.java)
        val opens = ArrayList<ReplayOpen>()
        val gates = ArrayList<TraceEvent.Gate>()
        var keeps = 0
        var skips = 0
        val mismatches = ArrayList<ReplayMismatch>()
        var mismatchCount = 0
        var cur = newWin(start)
        val closing = ArrayDeque<Win>()
        val awaiting = ArrayList<RecOpen>()
        val pendingReplayed = ArrayList<RepOpen>()
        val expected = ArrayList<Expected>()

        init {
            cls.restoreForReplay(snap.prevGyroMs, snap.pose.rx, snap.pose.ry, snap.pose.rz, snap.pose.walked, snap.pose.qx, snap.pose.qy, snap.pose.qz, snap.pose.quietSinceMs)
            cls.dwellListener = { dwellFired = true }
            cls.onsetListener = { onsetFired = true }
            store.frozen = true
            val dummy = Candidate(0, Thumb(0, 0, ByteArray(0)), Nv21Frame(0, 0, 0, ByteArray(0)))
            snap.gateKeptAt.forEach { gate.recordKeep(dummy, 0, 0, it) }
            store.frozen = false
            store.seed(snap.ring.map { it.d to it.p }, snap.gateLastKeptAt ?: 0L)
        }

        /** A plan runs SETTLE (S27): the recorded profile with the SETTLE wake and the SETTLE tier's gaps as floors (the row minima already in it stay). */
        fun settled(e: TraceEvent.Profile): TraceEvent.Profile {
            if (e.wake == CameraWake.SETTLE) return e
            val b = CaptureProfile.of(CameraWake.SETTLE, e.tier)
            return e.copy(
                wake = CameraWake.SETTLE, settledMs = maxOf(e.settledMs, b.settledCheckMs), quietMs = maxOf(e.quietMs, b.quietCheckMs),
                walkMs = maxOf(e.walkMs ?: 0L, b.walkCheckMs ?: 0L), stillCapMs = maxOf(e.stillCapMs, b.stillCapMs),
            )
        }

        fun newWin(t: Long) = Win(t, bindFailures, bindBackoffUntil.takeIf { it > t })

        fun mismatch(kind: String, at: Long, detail: String) {
            mismatchCount++
            if (mismatches.size < MAX_MISMATCHES) mismatches += ReplayMismatch(kind, at, detail)
        }

        // ---- the event loop ----

        fun accept(e: TraceEvent) {
            // The session decides, then appends the `ep` open at the tick's own instant: the tick due AT an open's time runs before the open is applied (an open that
            // fails is recorded with its close at the same instant, and the close's back-off must not hide the decision that produced it).
            if (e is TraceEvent.Gyro || e is TraceEvent.Accel) onDelivery(e.tMs)
            advanceTo(if (e is TraceEvent.Episode && e.open) e.tMs + 1 else e.tMs)
            if (e.tMs > now) now = e.tMs
            featureTick(now)
            when (e) {
                is TraceEvent.Gyro -> { val s = cls.state.value; val d = cls.decelerating.value; cls.onGyro(e.x, e.y, e.z, e.sMs); afterSensor(e.tMs, s, d) }
                is TraceEvent.Accel -> { val s = cls.state.value; val d = cls.decelerating.value; cls.onLinearAccel(e.x, e.y, e.z, e.sMs); afterSensor(e.tMs, s, d) }
                is TraceEvent.Ctx -> { if (!bo.legacy && e.state != ctx) bo.reset(BackoffCause.CTX, clearHash = true); ctx = e.state; ctxAt = e.tMs }
                is TraceEvent.Resting -> { if (e.on != resting) bo.reset(BackoffCause.CTX); resting = e.on }
                is TraceEvent.Profile -> {
                    val before = currentProfile()
                    pf = if (cand?.forceSettle == true) settled(e) else e
                    if (!bo.legacy && currentProfile() != before) bo.reset(BackoffCause.CTX)   // the scene is the same: only the cadence moved
                }
                is TraceEvent.GateParams -> if (cand?.gate == null) gateParams = GateParams(e.hamming, e.bigChange, e.ringAll)
                is TraceEvent.Plan -> recordedHash = e.configHash
                is TraceEvent.Backoff -> if (!candMode) {
                    // the recorded step is the truth in BASELINE; the pre-L1/L2 rule recomputed from the same frames is checked against it, then adopted so one miss does not cascade
                    if (!preRoll) { if (pendingSteps.firstOrNull() == e.stillStep) { pendingSteps.removeFirst(); stepsReproduced++ } else { stepsMismatched++; pendingSteps.clear() } }
                    bo.adopt(e.stillStep)
                    stillStep = e.stillStep; kick(e.tMs)
                }
                is TraceEvent.Blocked -> { if (blocked != null && e.reason == null) bo.reset(BackoffCause.CTX); blocked = e.reason; kick(e.tMs) }
                is TraceEvent.DarkStreak -> darkStreak = e.streak
                is TraceEvent.Episode -> if (e.open) onRecordedOpen(e) else onRecordedClose(e)
                is TraceEvent.Score -> onScore(e)
                is TraceEvent.Gate -> onRecordedGate(e)
                is TraceEvent.Flush -> onFlush(e)
                is TraceEvent.PreRollEnd -> onPreRollEnd(e)
                is TraceEvent.Close -> Unit
            }
        }

        /**
         * Sensor delivery model (Task 23c). The glasses deliver sensor data in bursts after a delay (the recorded `tMs` jumps, the sensor time `sMs` stays continuous, see
         * `TraceEvent.Gyro`) and the live loop decides nothing while the data is held back: no recorded open lies inside any of the 38 stalls of a real 25 minute trace. So a
         * delivery gap longer than [STALL_MS] is a STALL: the replay does not tick through it (it would decide, and re-decide every second, on data the live loop did not have)
         * and resumes ticking at the delivery instant, deciding on the burst as delivered (the classifier still reads `sMs`).
         */
        fun onDelivery(t: Long) {
            val last = lastSensorT
            if (last != null && t - last > STALL_MS) {
                advanceTo(t)                          // the ticks up to the start of the stall (see the limit in advanceTo)
                nextTickAt = maxOf(nextTickAt, t)
                afterStall = true; resumeAt = t
                if (!preRoll) { stallCount++; stallMs += t - last }
            }
            lastSensorT = t
        }

        /** The device's 1 Hz second: features into the signals, then the value programs' row tick. Runs on every simulated tick too, so a stretch with no events still re-evaluates each second. */
        fun featureTick(at: Long) {
            if (runner == null || !(lastFeatAt == Long.MIN_VALUE || at - lastFeatAt >= 1_000L)) return
            val saved = now
            if (at > now) now = at
            val f = cls.features(); lastFeatAt = at
            signals.set(SecondFeatures(f.gyroMax, f.gyroMean, f.gyroRms, f.aboveOnFrac, f.accVariance, f.stepHz.toFloat(), f.rotRad), at)
            runner.tickValues(at, signals, ctx, (at - ctxAt) / 1000L)
            now = saved
        }

        fun advanceTo(t: Long) {
            // No tick runs more than one tick after the last delivered sensor event once the delivery has been silent for longer than a stall.
            val last = lastSensorT
            val limit = if (last != null && t - last > STALL_MS) minOf(t, last + TICK_MS) else t
            while (nextTickAt < limit) {
                val at = nextTickAt
                featureTick(at)
                val wait = tick(at)
                nextTickAt = at + wait.coerceAtLeast(1L)
                settle(at)
            }
        }

        /** Something the live loop is kicked by (state change, onset, dwell, episode end, block change): the next tick runs now. */
        fun kick(t: Long) { if (t < nextTickAt) nextTickAt = t }

        fun afterSensor(t: Long, s0: MotionState, d0: Boolean) {
            var kicked = cls.state.value != s0 || cls.decelerating.value != d0
            if (onsetFired) { onsetFired = false; onOnset(); kicked = true }
            if (dwellFired) { dwellFired = false; onDwell(t); kicked = true }
            if (kicked) kick(t)
        }

        // ---- glance admission (SamplingSession.onOnset / onDwell) ----

        /** The context cap the decision reads: the recorded one, or the candidate row's (`ActiveConfig.contextCap`). */
        fun ctxCapNow(): Int? = candRow().let { r -> if (r != null) r.capPerMin else pf.ctxCap }

        /** The hard flag: with a candidate table it is `resting || context cap` (`SamplingSession.hardNow`), else the recorded one. */
        fun hardNow(): Boolean = candRow().let { r -> if (r != null) resting || r.capPerMin != null else pf.hard }

        fun capNowFor(cc: Int?): Int = minOf(if (resting) glance.restCapPerMin else glance.capPerMin, cc ?: Int.MAX_VALUE)

        fun onOnset() {
            if (currentProfile().wake == CameraWake.MOTION) bo.reset(BackoffCause.CTX)   // SamplingSession.onOnset: micro-motion resets only in MOTION wake
            if (!resting && pf.wake == CameraWake.MOTION) forceBrief = true   // the immediate check at the first sign of movement (stillStep resets come as `bo`)
        }

        fun onDwell(t: Long) {
            val k = keptAt.count { t - it < 60_000L }
            val keepGuard = runner?.keep(t, signals, ctx, (t - ctxAt) / 1000L)?.also { if (!preRoll) guardLog += GuardDecision(t, it) } ?: true
            val d = GlanceAdmission.decide(t - lastKeyframeAt, k, capNowFor(ctxCapNow()), hardNow(), cls.rotationSinceMarkRad(), cls.walkedSinceMark(), glance, keepGuard)
            if (bo.legacy) bo.reset(BackoffCause.DWELL_OPEN)   // before L1 every glance reset the step
            else if (d == GlanceAdmission.Decision.OPEN && (cls.rotationSinceMarkRad() >= glance.noveltyMinRad || cls.walkedSinceMark())) bo.reset(BackoffCause.DWELL_OPEN)
            else bo.counts = bo.counts.plus(BackoffCause.DWELL_SKIP)
            if (d == GlanceAdmission.Decision.OPEN) { pendingDwellAt = t; if (!preRoll) admissions++ }
        }

        // ---- the tick (SamplingSession.tick) ----

        fun briefLeadMs(): Long {
            if (startups.size < MIN_LEAD_SAMPLES) return BRIEF_LEAD_MS
            val sorted = startups.sorted()
            return sorted[(Math.ceil(0.95 * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)].coerceIn(MIN_LEAD_MS, MAX_LEAD_MS)
        }

        /** The profile the scheduler runs on now: the candidate's plan row when it has a table, else the recorded one. */
        fun currentProfile(): CaptureProfile = candRow()?.let { row ->
            // A plan: SETTLE wake on the recorded budget tier, the row as minima, then WorkRest's forRest() (ActiveConfig.profile, SamplingSession.tick).
            CaptureProfile.of(CameraWake.SETTLE, pf.tier).withContext(row).let { if (resting) it.forRest() else it }
        } ?: CaptureProfile(pf.wake, pf.settledMs, pf.quietMs, pf.walkMs, pf.analysisMs, false, pf.stillCapMs)

        /** `SamplingSession.backoffBase`: the gap the backoff doubles. */
        fun backoffBase(prof: CaptureProfile): Long {
            val low = if (pf.lowPower) 10_000L else 0L
            return if (prof.wake == CameraWake.SETTLE) maxOf(low, prof.settledCheckMs) else if (pf.lowPower) low else prof.settledCheckMs
        }

        fun tick(t: Long): Long {
            now = t
            var wait = TICK_MS
            if (!compared) awaiting.removeAll { it.ev.tMs + ReplayRule.EARLY_SLACK_MS < t }   // a candidate's recorded opens wait only one early slack for the replay's own decision
            if (stopped) return wait
            if (blocked != null) { pendingDwellAt = null; pendingNowAt = null; forceBrief = false; return wait }
            val st = cls.state.value
            val moving = st == MotionState.HEAD_MOVING || st == MotionState.WALKING
            if (moving) motionEndAt = null else if (wasMoving) motionEndAt = t
            wasMoving = moving
            pendingDwellAt?.let { if (t - it > PENDING_MS) pendingDwellAt = null }
            pendingNowAt?.let { if (t - it > PENDING_MS) pendingNowAt = null }
            val prof = currentProfile()
            val d = CameraPolicy.decide(
                st, cls.decelerating.value, motionEndAt?.let { t - it }, t - lastKeyframeAt, pf.quickLookMs.toInt(), pf.lowPower, pf.heatSlow, t, lastBriefAt,
                quiet = darkStreak >= DARK_BACKOFF_AFTER, profile = prof, stillStep = effStep,
            )
            val canBind = t >= bindBackoffUntil
            // A replayed decision is only taken while no episode is open, or while a recorded open is still waiting for its (possibly later) twin.
            val decidable = canBind && (!episodeOpen || awaiting.isNotEmpty()) && t >= suppressUntil
            if (d.open) {
                forceBrief = false
                if (!episodeOpen || awaiting.isNotEmpty()) { if (decidable) decide(t, EpisodeCause.STREAM) } else if (!epContinuous) epContinuous = true
            } else if (decidable && !(episodeOpen && epContinuous && awaiting.isEmpty())) {
                val dueAt = d.nextBriefCheckAtMs
                val forced = forceBrief || pendingDwellAt != null || pendingNowAt != null
                val lead = briefLeadMs()
                val timerDue = dueAt != null && t + lead >= dueAt
                val hold = if (!forced && timerDue) gate.timerHoldUntil(capNowFor(ctxCapNow()), t)?.takeIf { it > t } else null
                val resv = !forced && t - lastPhotoAttemptAt >= reservedBoundMs(ctx, resting) && (!timerDue || hold != null)
                if (hold != null && !resv) wait = (hold - t).coerceIn(HOLD_MIN_WAIT_MS, TICK_MS)
                else if (forced || timerDue || resv) {
                    decide(t, when { pendingNowAt != null -> EpisodeCause.NOW; pendingDwellAt != null -> EpisodeCause.DWELL; forceBrief -> EpisodeCause.ONSET; resv -> EpisodeCause.RESV; else -> EpisodeCause.TIMER })
                } else if (dueAt != null) wait = (dueAt - lead - t).coerceIn(1L, TICK_MS)
            }
            return wait
        }

        /** The scheduler would open the camera now, for [cause]. */
        fun decide(t: Long, cause: EpisodeCause) {
            forceBrief = false
            // The first decision after a stall: the live loop follows the burst by up to STALL_LATE_SLACK_MS, so the recorded open may be that late and the replay waits for it
            // instead of deciding again every second (a live session decides once, the open follows at once).
            val post = afterStall && t - resumeAt <= ReplayRule.STALL_LATE_SLACK_MS
            afterStall = false
            val slack = if (post) ReplayRule.STALL_LATE_SLACK_MS else ReplayRule.LATE_SLACK_MS
            suppressUntil = t + if (post) ReplayRule.STALL_LATE_SLACK_MS + 1 else DECISION_HOLD_MS
            if (ownCadence) { lastBriefAt = t + CANDIDATE_OPEN_MS; lastPhotoAttemptAt = t }   // the candidate's next check follows ITS open, not the recorded close
            if (preRoll) return
            val ro = ReplayOpen(t, cause, slack)
            opens += ro
            // A candidate keeps no verdict, but a recorded open at the same instant is the SAME decision (not a pre-emption of it): consume it, so the candidate's opens are counted.
            if (!compared) { awaiting.firstOrNull { ReplayRule.opensMatch(it.ev.tMs, it.ev.cause, t, cause, slack) }?.let { awaiting.remove(it); twinnedOpens++; if (it.ev === recEp) epAdmitted = true }; return }
            val rec = awaiting.firstOrNull { ReplayRule.opensMatch(it.ev.tMs, it.ev.cause, t, cause, slack) }
            if (rec != null) { awaiting.remove(rec); twinned += rec.ev.tMs } else pendingReplayed += RepOpen(ro, cur)
        }

        // ---- recorded episodes ----

        fun onRecordedOpen(e: TraceEvent.Episode) {
            recEp = e; recEpCause = e.cause; epAdmitted = true; epForcedCounted = false
            episodeOpen = true
            epContinuous = e.cause == EpisodeCause.STREAM
            suppressUntil = 0L
            if (preRoll) { forceBrief = false; return }
            recordedOpens += e.tMs
            cur.flagged += e
            cur.endMs = e.tMs
            if (!compared) {
                forceBrief = false
                // the candidate's own decision at this instant (the tick runs just before the open is applied) is the same open: nothing waits for a twin
                val own = opens.lastOrNull()
                if (own == null || !ReplayRule.opensMatch(e.tMs, e.cause, own.atMs, own.cause, own.lateSlackMs)) { awaiting += RecOpen(e, cur); if (candMode) epAdmitted = false } else twinnedOpens++
                return
            }
            // The latency of the live loop after a stall is excused for the resume decision only, and only by a recorded open of ITS cause.
            val late = stallPending.firstOrNull { it.open.cause == e.cause && e.tMs - it.open.atMs in 0..STALL_EXCUSE_MS }
            if (late != null) { stallPending.remove(late); late.win.stallExcused++; mismatch("stall_resume", late.open.atMs, "resume decision (${late.open.cause}) after a stall; the recorded open followed ${e.tMs - late.open.atMs} ms later") }
            // One recorded open explains ONE decision: when it excused the stalled resume decision it is not also the twin of a later pending one (that stays an extra).
            val twin = if (late != null) null else pendingReplayed.firstOrNull { ReplayRule.opensMatch(e.tMs, e.cause, it.open.atMs, it.open.cause, it.open.lateSlackMs) }
            if (twin != null) { pendingReplayed.remove(twin); twinned += e.tMs } else if (late != null) twinned += e.tMs else awaiting += RecOpen(e, cur)
            closing += cur
            cur = newWin(e.tMs).also { it.flagged += e }
        }

        fun onRecordedClose(e: TraceEvent.Episode) {
            val wasContinuous = epContinuous || e.cause == EpisodeCause.STREAM
            // A CANDIDATE only lives the close effects of an episode it opened (or the manual-open exception below): the recorded bind failure, start-up, stream end and
            // cadence of a suppressed episode are facts of ANOTHER run.
            val eff = !candMode || preRoll || epAdmitted || epForcedCounted
            if (wasContinuous && eff) bo.hash = null   // SamplingSession.endEpisode: an open camera ends the run of brief checks
            // an explicit request kept inside an episode the candidate did not open is a recorded fact: its close drives the next check like any manual open
            val adopt = !ownCadence || epForcedCounted
            recEpCause = null; recEp = null; epAdmitted = true; epForcedCounted = false
            episodeOpen = false
            epContinuous = false
            if (!preRoll) cur.flagged += e
            if (!eff) { kick(e.tMs); return }
            val first = e.firstFrameAtMs
            if (first != null) {
                bindFailures = 0; coldStartGrace = false
                val opened = e.openedAtMs
                if (adopt) lastPhotoAttemptAt = maxOf(lastPhotoAttemptAt, if (opened != null && opened > 0) opened else first)
                if (opened != null && opened > 0) { startups.addLast(first - opened); while (startups.size > STARTUP_WINDOW) startups.removeFirst() }
                if (wasContinuous && adopt) lastPhotoAttemptAt = maxOf(lastPhotoAttemptAt, e.tMs)
            }
            if (adopt) lastBriefAt = e.tMs
            val outcome = e.outcome
            if (outcome != null && outcome != EpisodeOutcome.OK) {
                if (adopt) lastBriefAt = e.tMs - DUE_NOW_MS      // retry after the back-off, not on the 5 s beat
                val asCold = outcome == EpisodeOutcome.COLD || ((outcome == EpisodeOutcome.OPEN_FAILED || outcome == EpisodeOutcome.NO_FRAMES) && coldStartGrace)
                when {
                    asCold -> { coldStartGrace = false; bindBackoffUntil = e.tMs + COLD_START_RETRY_MS }
                    outcome == EpisodeOutcome.BUSY -> bindBackoffUntil = e.tMs + BUSY_BACKOFF_MS
                    else -> {
                        bindFailures++
                        bindBackoffUntil = e.tMs + BIND_BACKOFF_MS
                        if (bindFailures >= MAX_BIND_FAILURES) stopped = true
                    }
                }
            }
            kick(e.tMs)
        }

        // ---- frames and the gate ----

        fun gateOf(r: GateResult, offeredSeq: Long): Pair<Long, TraceEvent.Gate> = when (r) {
            is GateResult.Keep -> r.candidate.seq to TraceEvent.Gate(now, r.candidate.seq, GateOutcome.KEEP, "", encoded = true, keptAtMs = gateNow)
            is GateResult.Skip -> offeredSeq to TraceEvent.Gate(now, offeredSeq, GateOutcome.SKIP, r.reason)
        }

        fun record(seq: Long, g: TraceEvent.Gate) {
            if (g.outcome == GateOutcome.KEEP) keeps++ else skips++
            val slot = gates.size
            gates += g
            if (compared) expected += Expected(seq, g, slot, gateNow, cur)
        }

        fun bucketDist(d: Int?): String = when { d == null -> "none"; d <= 10 -> "le10"; d <= 22 -> "le22"; else -> "gt22" }

        /** A candidate does not see the frames of an episode it would not have opened; only a recorded explicit request survives, and it is a manual open of its own. */
        fun admitted(e: TraceEvent.Score): Boolean {
            if (!candMode || preRoll || epAdmitted) return true
            if (!e.force) { suppressedScores++; return false }
            if (!epForcedCounted) {
                epForcedCounted = true
                forcedOpens++
                val at = recEp?.tMs ?: e.tMs
                opens += ReplayOpen(at, EpisodeCause.NOW)
                lastBriefAt = at + CANDIDATE_OPEN_MS; lastPhotoAttemptAt = at   // the recorded close then moves them to the real end (onRecordedClose)
            }
            return true
        }

        /** The backoff after a usable brief-check frame (`SamplingSession.updateBackoff`), from the classifier's observation taken BEFORE the keep's pose reset. */
        fun backoffCommit(e: TraceEvent.Score, r: GateResult, obs: com.rokid.context.glasses.capture.motion.MotionObservation, ringMin: Int?) {
            if (epContinuous || !e.passedBlur) return
            val prev = bo.hash
            val h = e.d to e.p
            val dist = prev?.let { minOf(java.lang.Long.bitCount(h.first xor it.first), java.lang.Long.bitCount(h.second xor it.second)) }
            val quiet = obs.rotationRad < glance.noveltyMinRad && !obs.walked
            val fresh = obs.gyroMs > 0 && obs.accelMs > 0 && e.nowMs - obs.gyroMs <= BackoffDecision.FRESH_MS && e.nowMs - obs.accelMs <= BackoffDecision.FRESH_MS
            val timerEp = recEpCause == EpisodeCause.TIMER || recEpCause == EpisodeCause.RESV
            val s = BackoffDecision.Snapshot(
                revision = 0, classifierGen = 0, ctx = ctx, motion = e.motion, quiet = quiet, motionFresh = fresh, prevHash = prev, hash = h,
                hamming = gateParams.hamming, backoffHamming = gateParams.bigChange,
                timerCheck = if (bo.legacy) timerEp else timerEp && !e.dwellArmed && !e.force,
                forced = e.force, dwellArmed = e.dwellArmed, offeredSeq = e.seq, imuGrowth = !bo.legacy,
            )
            val frame = if (r is GateResult.Keep) BackoffDecision.Frame.KEEP else if ((r as GateResult.Skip).reason == KeyframeGate.CAPPED) BackoffDecision.Frame.CAPPED else BackoffDecision.Frame.OTHER_SKIP
            val winner = (r as? GateResult.Keep)?.candidate?.seq ?: e.seq
            val o = BackoffDecision.decide(s, frame, winner, BackoffDecision.Current(0, 0, ctx))
            if (!preRoll) {
                val rot = if (obs.rotationRad < 0.1f) "lt0.1" else if (obs.rotationRad < 0.3f) "lt0.3" else "ge0.3"
                val out = when (o) { is BackoffDecision.Outcome.Grow -> if (o.viaImu) "growImu" else "grow"; is BackoffDecision.Outcome.Reset -> "reset:${o.cause.name.lowercase()}"; BackoffDecision.Outcome.Unchanged -> "unchanged"; BackoffDecision.Outcome.Rejected -> "rejected" }
                joint.merge("dist=${bucketDist(dist)},ring=${bucketDist(ringMin)},rot=$rot,out=$out", 1, Int::plus)
            }
            when (o) {
                is BackoffDecision.Outcome.Grow -> {
                    val prof = currentProfile()
                    if (BackoffDecision.canGrow(backoffBase(prof), bo.step, prof.stillCapMs)) { bo.step++; bo.grows++; if (o.viaImu) bo.imuGrows++ }
                }
                is BackoffDecision.Outcome.Reset -> bo.reset(o.cause)
                BackoffDecision.Outcome.Unchanged, BackoffDecision.Outcome.Rejected -> Unit
            }
            bo.hash = h
        }

        fun onScore(e: TraceEvent.Score) {
            if (!admitted(e)) return
            if (e.force && !preRoll) cur.flagged += e
            val obs = cls.observe()   // before the gate's keep and the pose reset that follows it
            val ringMin = store.lastKeyframes().let { if (gateParams.ringCompareAll) it else it.takeLast(1) }.minOfOrNull { (d, p) -> minOf(java.lang.Long.bitCount(e.d xor d), java.lang.Long.bitCount(e.p xor p)) }
            gateNow = e.nowMs
            val cap = if (base) e.cap ?: Int.MAX_VALUE else capNowFor(ctxCapNow())
            val hard = if (base) e.hard else hardNow()
            val r = gate.offerScored(e.seq, e.d, e.p, e.blur, e.motion, e.dwellArmed, e.force, cap, hard, e.nowMs)
            if (e.dwellArmed && e.passedBlur) pendingDwellAt = null
            if (e.force) pendingNowAt = null
            val (seq, g) = gateOf(r, e.seq)
            backoffCommit(e, r, obs, ringMin)
            if (!base && r is GateResult.Keep) bookKeep(e.nowMs)
            if (!preRoll) record(seq, g)
        }

        fun onFlush(e: TraceEvent.Flush) {
            gateNow = e.nowMs
            val r = gate.flushWindow(capNowFor(ctxCapNow()), hardNow())
            if (r is GateResult.Keep) {
                if (!base) bookKeep(e.nowMs)
                if (!preRoll) { val (seq, g) = gateOf(r, r.candidate.seq); record(seq, g) }
            }
        }

        fun onRecordedGate(e: TraceEvent.Gate) {
            if (base && e.outcome == GateOutcome.KEEP && e.encoded && e.keptAtMs != null) bookKeep(e.keptAtMs)
            if (preRoll || !compared) return
            val x = expected.firstOrNull { it.seq == e.seq }
            if (x == null) { cur.gateBad++; mismatch("gate_extra", e.tMs, "recorded gt seq=${e.seq} has no replayed gate"); return }
            expected.remove(x)
            val rep = if (x.gate.outcome == GateOutcome.KEEP) x.gate.copy(tMs = e.tMs, encoded = e.encoded, keptAtMs = if (e.encoded) (e.keptAtMs ?: x.nowMs) else null) else x.gate.copy(tMs = e.tMs)
            gates[x.slot] = rep
            if (!ReplayRule.gatesMatch(e, rep)) {
                x.win.gateBad++
                mismatch("gate", e.tMs, "seq=${e.seq} recorded ${e.outcome}/${e.reason} replayed ${rep.outcome}/${rep.reason}")
            }
        }

        /** The session's keep bookkeeping (`SamplingSession.emit`): the last keyframe time, the keep list and the pose reset. */
        fun bookKeep(t: Long) {
            lastKeyframeAt = t
            keptAt.addLast(t)
            while (keptAt.isNotEmpty() && t - keptAt.first() > TEN_MIN_MS) keptAt.removeFirst()
            cls.markPose()
        }

        fun onPreRollEnd(e: TraceEvent.PreRollEnd) {
            preRoll = false
            bo.clearStats(); pendingSteps.clear()
            awaiting.clear(); pendingReplayed.clear(); expected.clear(); closing.clear()
            cur = newWin(e.tMs)
        }

        // ---- verdicts ----

        /** Expires what can no longer match at [t] and settles the windows whose recorded open has had its tolerance. */
        fun settle(t: Long) {
            val it1 = pendingReplayed.iterator()
            while (it1.hasNext()) {
                val p = it1.next()
                if (p.open.atMs + p.open.lateSlackMs < t) {
                    it1.remove()
                    if (p.open.lateSlackMs > ReplayRule.LATE_SLACK_MS) stallPending += p
                    else { p.win.extra++; mismatch("open_extra", p.open.atMs, "replay would open (${p.open.cause}) with no recorded open") }
                }
            }
            val it1b = stallPending.iterator()
            while (it1b.hasNext()) {
                val p = it1b.next()
                if (p.open.atMs + STALL_EXCUSE_MS < t) { it1b.remove(); p.win.extra++; mismatch("open_extra", p.open.atMs, "replay would open (${p.open.cause}) after a stall with no recorded open of that cause") }
            }
            val it2 = awaiting.iterator()
            while (it2.hasNext()) {
                val a = it2.next()
                if (a.ev.tMs + ReplayRule.EARLY_SLACK_MS < t) {
                    it2.remove(); a.win.missed++; forceBrief = false
                    mismatch("open_missed", a.ev.tMs, "recorded open (${a.ev.cause}) was not recomputed")
                }
            }
            val it3 = expected.iterator()
            while (it3.hasNext()) {
                val x = it3.next()
                if (x.nowMs + GATE_PAIR_MS < t) { it3.remove(); x.win.gateBad++; mismatch("gate_missing", x.nowMs, "replayed gate seq=${x.seq} has no recorded gt") }
            }
            while (closing.isNotEmpty() && closing.first().endMs + STALL_EXCUSE_MS < t) finalize(closing.removeFirst())
        }

        fun finalize(w: Win) {
            if (!compared) return
            val carry = snap.copy(bindFailures = w.carryFailures, bindBackoffUntil = w.carryBackoff)
            val reasons = LinkedHashSet(Exactness.classify(w.flagged, carry, twinned))
            // The first decision after a stall met its recorded open later than the stall slack and nothing else in the window disagrees: the resume latency of the live loop is
            // the only thing unmodelled, so the window is excluded and BOUNDED (the span, the stall totals and the [low, high] opens of the report). Any other extra, miss or gate
            // disagreement in the window still FAILS it: a stall excuses its own resume decision, not the window.
            if (w.stallExcused > 0 && w.extra == 0 && w.missed == 0 && w.gateBad == 0) reasons += Inexact.STALL
            if (reasons.isNotEmpty()) spans += InexactSpan(w.startMs, if (w.endMs >= 0) w.endMs else now + 1, reasons)
            reasons.forEach { reasonCounts.merge(it, 1, Int::plus) }
            tally.record(reasons, w.extra == 0 && w.missed == 0 && w.gateBad == 0)
        }

        fun finish(): ReplayResult {
            if (compared && !preRoll) {
                // what falls inside the last tolerance of the trace cannot be judged: its twin would have come after the close
                pendingReplayed.removeAll { it.open.atMs + it.open.lateSlackMs >= now }
                stallPending.removeAll { it.open.atMs + STALL_EXCUSE_MS >= now }
                awaiting.removeAll { it.ev.tMs + ReplayRule.EARLY_SLACK_MS >= now }
                expected.removeAll { it.nowMs + GATE_PAIR_MS >= now }
                settle(now + 1)
                while (closing.isNotEmpty()) finalize(closing.removeFirst())
                finalize(cur)
            }
            val hash = cand?.configHash ?: recordedHash ?: snap.planHash ?: "0"
            val counts = runner?.takeCounts()
            return ReplayResult(
                hash, compared, opens, gates, keeps, skips, tally.passed, tally.failed, tally.inexact, LinkedHashMap(reasonCounts), mismatches, mismatchCount,
                inexactSpans = spans, recordedOpens = recordedOpens, stalls = StallStats(stallCount, stallMs), glanceAdmissions = admissions,
                guardDrops = runner?.let { r -> r.guardIds.indices.associate { r.guardIds[it] to r.drops(it) } } ?: emptyMap(),
                guardDecisions = guardLog, exprErr = counts?.get(0) ?: 0, exprDiv0 = counts?.get(1) ?: 0,
                windowWarmingS = runner?.windowHorizonS ?: 0,
                valueTicks = runner?.let { r -> r.valueIds.indices.associate { r.valueIds[it] to r.tunedTicks(it) } } ?: emptyMap(),
                backoff = BackoffReplayStats(
                    mode = if (candMode) ReplayMode.CANDIDATE else ReplayMode.BASELINE, finalStep = effStep, resets = bo.counts, grows = bo.grows, imuGrows = bo.imuGrows,
                    stepsReproduced = stepsReproduced, stepsMismatched = stepsMismatched + pendingSteps.size, unmatchedRecomputed = pendingSteps.size,
                    suppressedScores = suppressedScores, forcedOpens = forcedOpens, admittedKeeps = keeps, admittedSkips = skips,
                    candidateOnlyOpens = if (candMode) (opens.size - twinnedOpens - forcedOpens).coerceAtLeast(0) else 0, joint = joint,
                ),
            )
        }
    }
}
