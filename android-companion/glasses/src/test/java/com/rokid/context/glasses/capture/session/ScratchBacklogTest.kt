package com.rokid.context.glasses.capture.session

import com.rokid.context.capture.trace.ChunkCodec
import com.rokid.context.capture.trace.GateOutcome
import com.rokid.context.capture.trace.TraceEvent
import com.rokid.context.capture.trace.TraceFiles
import com.rokid.context.core.model.MotionState
import com.rokid.context.glasses.capture.motion.GlanceParams
import com.rokid.context.glasses.capture.motion.MotionClassifier
import com.rokid.context.glasses.link.UploadBacklog
import java.io.File
import kotlin.test.Test

/** SCRATCH (untracked): on real traces, with the real classifier and ContextGate (30 s), what share of KEPT frames would wait in the upload backlog, and how bunched would the sends be? Env PCA_SCRATCH_TRACES (':'-separated). */
class ScratchBacklogTest {
    @Test fun run() {
        val ds = (System.getenv("PCA_SCRATCH_TRACES") ?: "").split(":").filter { it.isNotBlank() }
        if (ds.isEmpty()) return
        for (restSec in listOf(10, 30, 60)) for (backlogSec in listOf(60, 300)) {
            var minutes = 0.0; var keeps = 0; var held = 0; var sends = 0; var sendsImmediate = 0; var maxWaitS = 0L; var sumWaitS = 0L
            for (d in ds) {
                val dir = File(d)
                val (manifest, _) = TraceFiles.verify(dir.list()!!.toSet()) { File(dir, it).readText() }.getOrThrow()
                val events = (0 until manifest.chunkCount).flatMap { i -> ChunkCodec.decode(TraceFiles.decodeFile(File(dir, TraceFiles.chunkFile(i)).readText()).getOrThrow()).getOrThrow().events }
                val t0 = manifest.startElapsedMs
                minutes += (manifest.endElapsedMs - t0) / 60000.0
                val cls = MotionClassifier({ 0L }, GlanceParams())
                val gate = ContextGate().apply { restAfterMs = restSec * 1000L }
                val bl = UploadBacklog(backlogSec, 120)
                val pending = ArrayList<Long>() // capture times of held frames
                var cur = -1L; var lastG = -1L; var lastA = -1L
                fun second(sec: Long) {
                    val t = t0 + sec * 1000
                    val ob = cls.observe(); val fresh = ob.gyroMs > 0 && ob.accelMs > 0 && ob.gyroMs != lastG && ob.accelMs != lastA
                    lastG = ob.gyroMs; lastA = ob.accelMs
                    if (fresh) gate.onLocalMotion(ob.state, t) else gate.onLocalMiss()
                    // would the backlog release now?
                    if (pending.isNotEmpty()) {
                        val sitting = gate.effective(t, ob.state, null, emptyList()) == com.rokid.context.core.model.context.ContextState.REST
                        val mode = if (sitting) UploadBacklog.Mode.SITTING else UploadBacklog.Mode.IMMEDIATE
                        if (!bl.hold(t - pending.first(), mode, false)) {
                            sends++; for (c in pending) { val w = (t - c) / 1000; sumWaitS += w; if (w > maxWaitS) maxWaitS = w }
                            pending.clear(); bl.onEmpty()
                        }
                    }
                }
                for (e in events) {
                    val sec = (e.tMs - t0) / 1000L
                    if (cur < 0) cur = sec
                    while (cur < sec) { second(cur); cur++ }
                    when (e) {
                        is TraceEvent.Gyro -> cls.onGyro(e.x, e.y, e.z, e.sMs)
                        is TraceEvent.Accel -> cls.onLinearAccel(e.x, e.y, e.z, e.sMs)
                        is TraceEvent.Gate -> if (e.outcome == GateOutcome.KEEP) {
                            keeps++
                            val t = e.tMs
                            val ob = cls.observe()
                            val sitting = gate.effective(t, ob.state, null, emptyList()) == com.rokid.context.core.model.context.ContextState.REST
                            val mode = if (sitting) UploadBacklog.Mode.SITTING else UploadBacklog.Mode.IMMEDIATE
                            if (pending.isEmpty() && !bl.wouldHold(0, mode, false)) { sendsImmediate++; sends++ }
                            else { held++; pending.add(t) }
                        }
                        else -> Unit
                    }
                }
                if (pending.isNotEmpty()) { sends++ } // flushed at the end of the trace
            }
            println("BL rest=${restSec}s backlog=${backlogSec}s: minutes=${"%.0f".format(minutes)} keeps=$keeps held=$held (${"%.0f".format(100.0 * held / maxOf(keeps, 1))}%) sendBatches=$sends (vs $keeps frames) avgWait=${if (held > 0) sumWaitS / held else 0}s maxWait=${maxWaitS}s")
        }
    }
}
