package com.rokid.context.capture.replay

import com.rokid.context.capture.trace.ChunkCodec
import com.rokid.context.capture.trace.TraceEvent
import com.rokid.context.capture.trace.TraceFiles
import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.signals.ClassifierThresholds
import com.rokid.context.glasses.capture.motion.GlanceParams
import com.rokid.context.glasses.capture.motion.MotionClassifier
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test

/** SCRATCH (untracked): per-second classifier state from the recorded raw IMU, MotionHintSender logic replicated, phone hint rule. Env PCA_SCRATCH_TRACE. */
class ScratchMotionStateTest {
    private fun pct(l: List<Long>, p: Double): Long = if (l.isEmpty()) 0 else l.sorted().let { it[((it.size - 1) * p).toInt()] }
    private fun pctD(l: List<Double>, p: Double): Double = if (l.isEmpty()) 0.0 else l.sorted().let { it[((it.size - 1) * p).toInt()] }

    @Test fun run() {
        val d = System.getenv("PCA_SCRATCH_TRACE") ?: ""
        assumeTrue(d.isNotBlank())
        val dir = File(d)
        val (manifest, _) = TraceFiles.verify(dir.list()!!.toSet()) { File(dir, it).readText() }.getOrThrow()
        val events = (0 until manifest.chunkCount).asSequence().flatMap { i -> ChunkCodec.decode(TraceFiles.decodeFile(File(dir, TraceFiles.chunkFile(i)).readText()).getOrThrow()).getOrThrow().events.asSequence() }
        val t0 = manifest.startElapsedMs
        val n = ((manifest.endElapsedMs - t0) / 1000L).toInt() + 2
        val st = IntArray(n) { -1 }            // -1 = no sensor event that second; else MotionState ordinal
        val vari = FloatArray(n); val hz = DoubleArray(n); val strict = BooleanArray(n)
        val cls = MotionClassifier({ 0L }, GlanceParams())
        val th = ClassifierThresholds.DEFAULT
        var cur = -1
        var gy = 0; var ac = 0
        fun close(sec: Int) { if (sec < 0 || sec >= n) return; val f = cls.features(); st[sec] = f.state.ordinal; vari[sec] = f.accVariance; hz[sec] = f.stepHz; strict[sec] = f.accVariance > th.walkVariance && f.stepHz in th.walkMinHz..th.walkMaxHz }
        for (e in events) {
            if (e !is TraceEvent.Gyro && e !is TraceEvent.Accel) continue
            val sec = ((e.tMs - t0) / 1000L).toInt()
            if (cur < 0) cur = sec
            if (sec > cur) { close(cur); cur = sec }
            if (e is TraceEvent.Gyro) { cls.onGyro(e.x, e.y, e.z, e.sMs); gy++ } else if (e is TraceEvent.Accel) { cls.onLinearAccel(e.x, e.y, e.z, e.sMs); ac++ }
        }
        close(cur)
        val id = manifest.traceId.take(8)
        val states = MotionState.values()
        val covered = st.count { it >= 0 }
        println("MS $id seconds=${n - 2} covered=$covered noSensorSeconds=${n - 2 - covered} gyroEv=$gy accelEv=$ac")
        fun share(from: Int, to: Int): String {
            val c = (from until minOf(to, n)).count { st[it] >= 0 }
            return states.joinToString(" ") { s -> "${s.name}=${"%.1f".format(100.0 * (from until minOf(to, n)).count { st[it] == s.ordinal } / maxOf(c, 1))}%" } + " (cov=$c)"
        }
        println("MS $id ALL ${share(0, n)}")
        for (h in 0 until (n + 3599) / 3600) println("MS $id hour$h ${share(h * 3600, (h + 1) * 3600)}")
        val W = MotionState.WALKING.ordinal; val S = MotionState.STILL.ordinal
        // bursts
        data class B(val s: Int, val e: Int)
        fun bursts(maxGap: Int): List<B> { val r = ArrayList<B>(); var s = -1; var last = -1
            for (i in 0 until n) { if (st[i] == W) { if (s < 0) s = i else if (i - last > maxGap + 0) { r += B(s, last); s = i }; last = i } }
            if (s >= 0) r += B(s, last); return r }
        for (mg in listOf(1, 5)) {
            val b = bursts(mg); val dur = b.map { (it.e - it.s + 1).toLong() }; val gaps = b.zipWithNext { a, c -> (c.s - a.e - 1).toLong() }
            println("MS $id bursts(merge gap<=${mg}s) count=${b.size} durS median=${pct(dur, .5)} p90=${pct(dur, .9)} max=${dur.maxOrNull() ?: 0} gapS median=${pct(gaps, .5)} p90=${pct(gaps, .9)} max=${gaps.maxOrNull() ?: 0}")
        }
        val b1 = bursts(1)
        fun frac(at: Int): Double { var c = 0; var s = 0; for (i in maxOf(0, at - 300) until at) if (st[i] >= 0) { c++; if (st[i] == S) s++ }; return if (c < 60) -1.0 else s.toDouble() / c }
        val fr = b1.map { frac(it.s) }
        println("MS $id burst still5m: unknown(<60s cov)=${fr.count { it < 0 }} <0.6=${fr.count { it in 0.0..<0.6 }} >=0.6=${fr.count { it >= 0.6 }} >=0.85=${fr.count { it >= 0.85 }} of ${b1.size}; median frac(known)=${"%.2f".format(pctD(fr.filter { it >= 0 }, .5))}")
        // independent evidence
        val wSecs = (0 until n).filter { st[it] == W }
        val sSecs = (0 until n).filter { st[it] == S }
        println("MS $id WALKING secs=${wSecs.size}: strictRule=${wSecs.count { strict[it] }} relaxedOnly=${wSecs.count { !strict[it] }}; accVar median=${"%.2f".format(pctD(wSecs.map { vari[it].toDouble() }, .5))} p90=${"%.2f".format(pctD(wSecs.map { vari[it].toDouble() }, .9))}; stepHz median=${"%.2f".format(pctD(wSecs.map { hz[it] }, .5))} p90=${"%.2f".format(pctD(wSecs.map { hz[it] }, .9))}; stepHz in 1.5-2.5: ${wSecs.count { hz[it] in 1.5..2.5 }}")
        println("MS $id STILL secs=${sSecs.size}: accVar median=${"%.4f".format(pctD(sSecs.map { vari[it].toDouble() }, .5))} p90=${"%.4f".format(pctD(sSecs.map { vari[it].toDouble() }, .9))}")
        val hm = (0 until n).filter { st[it] == MotionState.HEAD_MOVING.ordinal }
        println("MS $id HEAD_MOVING secs=${hm.size}: accVar median=${"%.3f".format(pctD(hm.map { vari[it].toDouble() }, .5))} p90=${"%.3f".format(pctD(hm.map { vari[it].toDouble() }, .9))}; accVar>0.25 secs=${hm.count { vari[it] > 0.25f }}")
        val wv = wSecs.map { vari[it].toDouble() }
        println("MS $id WALKING accVar buckets: <0.1=${wv.count { it < .1 }} 0.1-0.25=${wv.count { it in .1..<.25 }} 0.25-0.5=${wv.count { it in .25..<.5 }} 0.5-1=${wv.count { it in .5..<1.0 }} >=1=${wv.count { it >= 1.0 }}")
        // MotionHintSender replica
        class Hint(val atS: Int, val walking: Boolean, val frac: Double)
        val hints = ArrayList<Hint>()
        val ring = BooleanArray(300); val at = IntArray(300); var filled = 0; var next = 0; var stills = 0
        var lastSend = 0; var lastW = false; var lastState = MotionState.STILL
        for (i in 0 until n - 2) {
            if (st[i] >= 0) lastState = states[st[i]]
            val state = lastState; val nowS = i; val walking = state == MotionState.WALKING
            while (filled > 0) { val o = (next - filled + 300) % 300; if (at[o] > nowS - 300) break; if (ring[o]) stills--; filled-- }
            val since = nowS - lastSend
            val force = i == 0
            if (force || (walking != lastW && since >= 5) || since >= 60) {
                val f = if (filled < 60) -1.0 else stills.toDouble() / filled
                hints += Hint(i, walking, f); lastSend = nowS; lastW = walking
            }
            val still = state == MotionState.STILL
            if (filled == 300 && ring[next]) stills--
            ring[next] = still; at[next] = nowS; if (still) stills++
            next = (next + 1) % 300; if (filled < 300) filled++
        }
        val hw = hints.filter { it.walking }
        println("MS $id hints sent=${hints.size} walkingHints=${hw.size} stillHints=${hints.size - hw.size}; walkingHints frac: unknown=${hw.count { it.frac < 0 }} <0.6=${hw.count { it.frac in 0.0..<0.6 }} >=0.6=${hw.count { it.frac >= 0.6 }} >=0.85=${hw.count { it.frac >= 0.85 }}")
        // phone: latest hint decides; hintWalk = latest hint WALKING and age<=90s
        fun label(ruleB: Boolean): Pair<Int, IntArray> { var idx = -1; var walkS = 0; val perH = IntArray((n + 3599) / 3600)
            for (i in 0 until n - 2) { while (idx + 1 < hints.size && hints[idx + 1].atS <= i) idx++
                if (idx >= 0) { val h = hints[idx]; if (h.walking && i - h.atS <= 90 && (!ruleB || h.frac < 0 || h.frac < 0.6)) { walkS++; perH[i / 3600]++ } } }
            return walkS to perH }
        val (a, ah) = label(false); val (b, bh) = label(true)
        val tot = n - 2
        println("MS $id phone WALKING (hint rule, before exit dwell 60s): A every WALKING hint 90s = $a s (${"%.1f".format(100.0 * a / tot)}%) perHourS=${ah.toList()}")
        println("MS $id phone WALKING: B only when stillFrac5m<0.6 or unknown = $b s (${"%.1f".format(100.0 * b / tot)}%) perHourS=${bh.toList()}")
    }
}
