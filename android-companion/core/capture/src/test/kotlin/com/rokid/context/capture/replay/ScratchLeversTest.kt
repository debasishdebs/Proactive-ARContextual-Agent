package com.rokid.context.capture.replay

import com.rokid.context.capture.trace.ChunkCodec
import com.rokid.context.capture.trace.TraceEvent
import com.rokid.context.capture.trace.TraceFiles
import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.context.ContextCapturePolicy
import com.rokid.context.core.model.context.ContextPolicies
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.core.model.signals.ClassifierThresholds
import com.rokid.context.glasses.capture.motion.GlanceParams
import com.rokid.context.glasses.capture.motion.MotionClassifier
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test

/** SCRATCH (untracked): capture levers on a real trace. Env PCA_SCRATCH_TRACE. */
class ScratchLeversTest {
    @Test fun run() {
        val d = System.getenv("PCA_SCRATCH_TRACE") ?: ""
        assumeTrue(d.isNotBlank())
        val dir = File(d)
        val (m, _) = TraceFiles.verify(dir.list()!!.toSet()) { File(dir, it).readText() }.getOrThrow()
        val raw = { (0 until m.chunkCount).asSequence().flatMap { i -> ChunkCodec.decode(TraceFiles.decodeFile(File(dir, TraceFiles.chunkFile(i)).readText()).getOrThrow()).getOrThrow().events.asSequence() } }
        val t0 = m.startElapsedMs
        val hrs = (m.endElapsedMs - t0) / 3.6e6
        val id = m.traceId.take(8)
        val ctxCounts = HashMap<String, Int>(); raw().forEach { if (it is TraceEvent.Ctx) ctxCounts.merge(it.state.name, 1, Int::plus) }
        // prepass: per-second glasses motion class -> REST switches (enter after 10 s STILL, leave after 3 s non-STILL)
        val switches = ArrayList<Pair<Long, ContextState>>()
        run {
            val cls = MotionClassifier({ 0L }, GlanceParams())
            var curSec = -1L; var lastState = MotionState.STILL
            var stillRun = 0; var moveRun = 0; var rest = false
            var restSecs = 0; var secs = 0
            fun sec(s: Long, st: MotionState) {
                secs++
                if (st == MotionState.STILL) { stillRun++; moveRun = 0 } else { moveRun++; stillRun = 0 }
                if (!rest && stillRun >= 10) { rest = true; switches += (t0 + s * 1000) to ContextState.REST }
                if (rest && moveRun >= 3) { rest = false; switches += (t0 + s * 1000) to ContextState.UNKNOWN }
                if (rest) restSecs++
            }
            for (e in raw()) {
                if (e !is TraceEvent.Gyro && e !is TraceEvent.Accel) continue
                val s = (e.tMs - t0) / 1000L
                if (curSec < 0) curSec = s
                while (s > curSec) { sec(curSec, cls.state.value); curSec++ }
                if (e is TraceEvent.Gyro) cls.onGyro(e.x, e.y, e.z, e.sMs) else if (e is TraceEvent.Accel) cls.onLinearAccel(e.x, e.y, e.z, e.sMs)
            }
            println("LV $id hours=${"%.2f".format(hrs)} recordedCtxEvents=$ctxCounts injectedRESTshare=${"%.1f".format(100.0 * restSecs / maxOf(secs, 1))}% switches=${switches.size}")
        }
        val withRest = {
            var i = 0
            raw().filter { it !is TraceEvent.Ctx }.flatMap { e ->
                val out = ArrayList<TraceEvent>()
                while (i < switches.size && switches[i].first <= e.tMs) { out += TraceEvent.Ctx(switches[i].first, switches[i].second); i++ }
                out += e; out.asSequence()
            }
        }
        val U = ContextPolicies.DEFAULT.getValue(ContextState.UNKNOWN)
        fun tbl(f: (ContextCapturePolicy) -> ContextCapturePolicy) = ContextPolicies.DEFAULT + mapOf(ContextState.UNKNOWN to f(U), ContextState.WALKING to f(U))
        fun gaps(ms: Long) = tbl { it.copy(minSettledCheckMs = ms, minQuietCheckMs = ms, minWalkCheckMs = ms) }
        val C = ReplayMode.CANDIDATE
        fun g(w: Long = 20_000, r: Float = 0.30f) = GlanceParams(noveltyWindowMs = w, noveltyMinRad = r)
        class Cfg(val name: String, val cand: ReplayCandidate, val rest: Boolean = false)
        val cfgs = listOf(
            Cfg("BASELINE", ReplayCandidate("b", mode = ReplayMode.BASELINE)),
            Cfg("CTRL candidate(default)", ReplayCandidate("c", glance = g(), mode = C)),
            Cfg("A1 novelty 45s", ReplayCandidate("a1", glance = g(45_000), mode = C)),
            Cfg("A2 novelty 90s", ReplayCandidate("a2", glance = g(90_000), mode = C)),
            Cfg("B1 keep cap 3/min", ReplayCandidate("b1", glance = g(), table = tbl { it.copy(capPerMin = 3) }, mode = C)),
            Cfg("B2 keep cap 2/min (~1 per 30s)", ReplayCandidate("b2", glance = g(), table = tbl { it.copy(capPerMin = 2) }, mode = C)),
            Cfg("C1 pose angle 0.6 rad + 45s", ReplayCandidate("c1", glance = g(45_000, 0.6f), mode = C)),
            Cfg("C2 pose angle 1.0 rad + 45s", ReplayCandidate("c2", glance = g(45_000, 1.0f), mode = C)),
            Cfg("D1 fixed gap 60s (timer)", ReplayCandidate("d1", glance = g(), table = gaps(60_000), mode = C)),
            Cfg("D2 fixed gap 120s (timer)", ReplayCandidate("d2", glance = g(), table = gaps(120_000), mode = C)),
            Cfg("E1 REST row in STILL only (BASELINE mode)", ReplayCandidate("e1", glance = g(), table = ContextPolicies.DEFAULT, mode = ReplayMode.BASELINE), true),
            Cfg("E2 REST row in STILL only (CANDIDATE mode)", ReplayCandidate("e2", glance = g(), table = ContextPolicies.DEFAULT, mode = C), true),
            Cfg("F A45 + B3 + C0.6 combined", ReplayCandidate("f", glance = g(45_000, 0.6f), table = tbl { it.copy(capPerMin = 3) }, mode = C)),
            Cfg("G E2 + A45 + C0.6", ReplayCandidate("g", glance = g(45_000, 0.6f), table = ContextPolicies.DEFAULT, mode = C), true),
        )
        var bo = 0.0; var bk = 0.0
        for (c in cfgs) {
            val r = try { CaptureSimulator.replay((if (c.rest) withRest() else raw()), m, c.cand) } catch (ex: Throwable) { println("LV $id ${c.name} FAILED ${ex}"); continue }
            val o = r.opens.size / hrs; val k = r.keeps / hrs
            if (c.name == "BASELINE") { bo = o; bk = k }
            val b = r.backoff
            println("LV $id | ${c.name} | opens/h=${"%.0f".format(o)} (${"%+.0f".format(100 * (o / bo - 1))}%) keeps/h=${"%.0f".format(k)} (${"%+.0f".format(100 * (k / bk - 1))}%) candOnlyOpens=${b.candidateOnlyOpens} suppressedScores=${b.suppressedScores} admK=${b.admittedKeeps} admS=${b.admittedSkips} recOpens=${r.recordedOpens.size} causes=${r.opens.groupingBy { it.cause.name }.eachCount()} glanceAdm=${r.glanceAdmissions}")
        }
    }
}
