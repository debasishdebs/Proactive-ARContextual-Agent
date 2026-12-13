package com.rokid.context.capture.replay

import com.rokid.context.capture.trace.ChunkCodec
import com.rokid.context.capture.trace.GateOutcome
import com.rokid.context.capture.trace.TraceEvent
import com.rokid.context.capture.trace.TraceFiles
import com.rokid.context.core.model.MotionState
import com.rokid.context.glasses.capture.motion.GlanceParams
import com.rokid.context.glasses.capture.motion.MotionClassifier
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test

/** SCRATCH (untracked): post-hoc slow-while-STILL policies on the exact BASELINE replay. Env PCA_SCRATCH_TRACE. */
class ScratchStillPolicyTest {
    @Test fun run() {
        val d = System.getenv("PCA_SCRATCH_TRACE") ?: ""
        assumeTrue(d.isNotBlank())
        val dir = File(d)
        val (m, _) = TraceFiles.verify(dir.list()!!.toSet()) { File(dir, it).readText() }.getOrThrow()
        val raw = { (0 until m.chunkCount).asSequence().flatMap { i -> ChunkCodec.decode(TraceFiles.decodeFile(File(dir, TraceFiles.chunkFile(i)).readText()).getOrThrow()).getOrThrow().events.asSequence() } }
        val t0 = m.startElapsedMs
        val totS = (m.endElapsedMs - t0) / 1000L
        val iv = ArrayList<LongArray>()   // [startMs, endMs) of REST stretches
        var stillSecs = 0L; var covered = 0L; var restSecs = 0L
        run {
            val cls = MotionClassifier({ 0L }, GlanceParams())
            var cur = -1L; var stillRun = 0; var moveRun = 0; var rest = false; var rs = 0L
            fun sec(s: Long, st: MotionState) {
                covered++; if (st == MotionState.STILL) { stillSecs++; stillRun++; moveRun = 0 } else { moveRun++; stillRun = 0 }
                if (!rest && stillRun >= 10) { rest = true; rs = t0 + s * 1000 }
                if (rest && moveRun >= 3) { rest = false; iv += longArrayOf(rs, t0 + s * 1000); }
                if (rest) restSecs++
            }
            for (e in raw()) {
                if (e !is TraceEvent.Gyro && e !is TraceEvent.Accel) continue
                val s = (e.tMs - t0) / 1000L
                if (cur < 0) cur = s
                while (s > cur) { sec(cur, cls.state.value); cur++ }
                if (e is TraceEvent.Gyro) cls.onGyro(e.x, e.y, e.z, e.sMs) else if (e is TraceEvent.Accel) cls.onLinearAccel(e.x, e.y, e.z, e.sMs)
            }
            if (rest) iv += longArrayOf(rs, t0 + (cur + 1) * 1000)
        }
        fun inRest(t: Long) = iv.any { t >= it[0] && t < it[1] }
        val r = CaptureSimulator.replay(raw(), m, ReplayCandidate("b", mode = ReplayMode.BASELINE))
        val hrs = totS / 3600.0
        val id = m.traceId.take(8)
        val opens = r.opens.map { it.atMs }
        val keepsT = r.gates.filter { it.outcome == GateOutcome.KEEP }.map { it.tMs }
        val skipsT = r.gates.filter { it.outcome == GateOutcome.SKIP }
        val oIn = opens.count { inRest(it) }; val kIn = keepsT.count { inRest(it) }; val sIn = skipsT.count { inRest(it.tMs) }
        val keepReasons = r.gates.filter { it.outcome == GateOutcome.KEEP && inRest(it.tMs) }.groupingBy { it.reason }.eachCount()
        val skipReasons = skipsT.filter { inRest(it.tMs) }.groupingBy { it.reason }.eachCount()
        println("SP $id hours=${"%.3f".format(hrs)} totS=$totS stillSecPct=${"%.1f".format(100.0 * stillSecs / maxOf(covered, 1))} restStretchSecPct=${"%.1f".format(100.0 * restSecs / maxOf(covered, 1))} stretches=${iv.size} restSecs=$restSecs")
        println("SP $id BASE opens=${opens.size} keeps=${keepsT.size} | inRest opens=$oIn keeps=$kIn skips=$sIn | keepReasonsInRest=$keepReasons skipReasonsInRest=$skipReasons")
        for ((name, per) in listOf("E3" to 120, "E4" to 300, "E5" to 600)) {
            var timer = 0L
            for (s in iv) timer += ((s[1] - s[0]) / 1000L) / per   // whole periods inside the stretch
            val newOpens = opens.size - oIn + timer
            val keepsKept = keepsT.size - kIn + minOf(timer, kIn.toLong())   // optimistic: every timer open would land on a keep
            val droppedMin = maxOf(0L, kIn - timer); val droppedMax = kIn.toLong()
            println("SP $id $name period=${per}s timerOpens=$timer opens/h=${"%.0f".format(newOpens / hrs)} (${"%+.0f".format(100.0 * (newOpens / opens.size.toDouble() - 1))}%) keeps/h upperBound=${"%.0f".format(keepsKept / hrs)} (${"%+.0f".format(100.0 * (keepsKept / keepsT.size.toDouble() - 1))}%) lowerBound=${"%.0f".format((keepsT.size - kIn) / hrs)} (${"%+.0f".format(100.0 * ((keepsT.size - kIn) / keepsT.size.toDouble() - 1))}%) droppedKeepsInStill min=$droppedMin max=$droppedMax")
        }
        println("SP $id RAW baseOpens=${opens.size} baseKeeps=${keepsT.size} hrs=$hrs oIn=$oIn kIn=$kIn restSecs=$restSecs")
    }
}
