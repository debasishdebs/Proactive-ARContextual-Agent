package com.rokid.context.capture.replay

import com.rokid.context.capture.trace.ChunkCodec
import com.rokid.context.capture.trace.TraceEvent
import com.rokid.context.capture.trace.TraceFiles
import com.rokid.context.core.model.MotionState
import com.rokid.context.glasses.capture.motion.GlanceParams
import com.rokid.context.glasses.capture.motion.MotionClassifier
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test

/** SCRATCH (untracked): does keeping every k-th IMU sample change the classifier's per-second state or its glance counts? Env PCA_SCRATCH_TRACE. */
class ScratchRateTest {
    @Test fun run() {
        val d = System.getenv("PCA_SCRATCH_TRACE") ?: ""
        assumeTrue(d.isNotBlank())
        val dir = File(d)
        val (manifest, _) = TraceFiles.verify(dir.list()!!.toSet()) { File(dir, it).readText() }.getOrThrow()
        val events = (0 until manifest.chunkCount).flatMap { i -> ChunkCodec.decode(TraceFiles.decodeFile(File(dir, TraceFiles.chunkFile(i)).readText()).getOrThrow()).getOrThrow().events.filter { it is TraceEvent.Gyro || it is TraceEvent.Accel } }
        val t0 = manifest.startElapsedMs
        val n = ((manifest.endElapsedMs - t0) / 1000L).toInt() + 2
        val id = manifest.traceId.take(8)
        val g = events.count { it is TraceEvent.Gyro }; val a = events.count { it is TraceEvent.Accel }
        println("RT $id seconds=${n - 2} gyroHz=${"%.1f".format(g / (n - 2.0))} accelHz=${"%.1f".format(a / (n - 2.0))}")
        class Run(val st: IntArray, val gl: IntArray, val mi: IntArray)
        fun run(k: Int): Run {
            val cls = MotionClassifier({ 0L }, GlanceParams())
            val st = IntArray(n) { -1 }; val gl = IntArray(n); val mi = IntArray(n)
            var cur = -1; var cg = 0; var ca = 0
            fun close(s: Int) { if (s in 0 until n) { st[s] = cls.state.value.ordinal; val c = cls.takeGlanceCounts(); gl[s] = c.glances; mi[s] = c.micro } }
            for (e in events) {
                val sec = ((e.tMs - t0) / 1000L).toInt()
                if (cur < 0) cur = sec
                if (sec > cur) { close(cur); cur = sec }
                if (e is TraceEvent.Gyro) { if (cg++ % k == 0) cls.onGyro(e.x, e.y, e.z, e.sMs) } else if (e is TraceEvent.Accel) { if (ca++ % k == 0) cls.onLinearAccel(e.x, e.y, e.z, e.sMs) }
            }
            close(cur)
            return Run(st, gl, mi)
        }
        val base = run(1)
        val bw = base.st.count { it == MotionState.WALKING.ordinal }
        println("RT $id k=1 glances=${base.gl.sum()} micro=${base.mi.sum()} walkingSecs=$bw stillSecs=${base.st.count { it == MotionState.STILL.ordinal }}")
        for (k in listOf(2, 3, 4, 5)) {
            val r = run(k)
            var agree = 0; var cov = 0
            for (i in 0 until n) if (base.st[i] >= 0) { cov++; if (base.st[i] == r.st[i]) agree++ }
            // per-minute glance count difference
            var minAbs = 0; var minN = 0
            for (m in 0 until n / 60) { val x = (0 until 60).sumOf { base.gl[m * 60 + it] }; val y = (0 until 60).sumOf { r.gl[m * 60 + it] }; minAbs += kotlin.math.abs(x - y); minN += x }
            println("RT $id k=$k stateAgree=${"%.2f".format(100.0 * agree / maxOf(cov, 1))}% glances=${r.gl.sum()} (${"%+.1f".format(100.0 * (r.gl.sum() - base.gl.sum()) / maxOf(base.gl.sum(), 1))}%) micro=${r.mi.sum()} perMinuteGlanceAbsDiff=${"%.1f".format(100.0 * minAbs / maxOf(minN, 1))}% walkingSecs=${r.st.count { it == MotionState.WALKING.ordinal }}")
        }
    }
}
