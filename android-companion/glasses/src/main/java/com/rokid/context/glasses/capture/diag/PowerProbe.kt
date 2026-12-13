package com.rokid.context.glasses.capture.diag

import android.os.SystemClock
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 11 Dec: probes for "why does the app cost ~22 mA when paused and ~65-77 mA when capturing, and why does the glasses' processor stay awake". One `probe` log line a minute (counts and names only):
 * the share of time the CPU was awake (uptime / elapsed: the part not spent in suspend), CPU time per thread, how many IMU samples arrived and in how many delivery bursts (each burst is a wake-up
 * unless the hardware batched it), how long ANY camera was held (ours or Rokid's), the Bluetooth link's messages and characters each way, and the system's doze, power-save and process-importance state.
 * Everything here is passive: it reads, it never changes capture.
 */
object ProbeCounters {
    private const val BURST_GAP_NS = 100_000_000L
    private val gyro = AtomicLong(); private val accel = AtomicLong(); private val bursts = AtomicLong()
    @Volatile private var lastEvNs = 0L
    private val tx = AtomicLong(); private val txChars = AtomicLong(); private val rx = AtomicLong(); private val rxChars = AtomicLong()
    private val busyIds = ConcurrentHashMap.newKeySet<String>()
    private var busySinceMs = -1L; private var busyAccMs = 0L; private var busyTakenAtMs = -1L
    private val lock = Any()

    /** One IMU sample reached the classifier (delivery time [nowNs], monotonic). A gap over 100 ms since the previous sample starts a new burst. */
    fun onSample(isGyro: Boolean, nowNs: Long = System.nanoTime()) {
        if (isGyro) gyro.incrementAndGet() else accel.incrementAndGet()
        if (nowNs - lastEvNs > BURST_GAP_NS) bursts.incrementAndGet()
        lastEvNs = nowNs
    }
    fun onLinkTx(chars: Int) { tx.incrementAndGet(); txChars.addAndGet(chars.toLong()) }
    fun onLinkRx(chars: Int) { rx.incrementAndGet(); rxChars.addAndGet(chars.toLong()) }

    /** A camera became unavailable (someone opened it) or available again. [nowMs] is elapsedRealtime. */
    fun onCamera(id: String, available: Boolean, nowMs: Long = SystemClock.elapsedRealtime()) = synchronized(lock) {
        val was = busyIds.isNotEmpty()
        if (available) busyIds.remove(id) else busyIds.add(id)
        val now = busyIds.isNotEmpty()
        if (!was && now) busySinceMs = nowMs
        if (was && !now) { busyAccMs += nowMs - maxOf(busySinceMs, busyTakenAtMs); busySinceMs = -1L }   // from the last take, never twice
    }

    class Snapshot(val gyro: Long, val accel: Long, val bursts: Long, val tx: Long, val txChars: Long, val rx: Long, val rxChars: Long, val camBusyMs: Long)

    /** The counts since the previous call. */
    fun take(nowMs: Long = SystemClock.elapsedRealtime()): Snapshot {
        val busy = synchronized(lock) {
            var b = busyAccMs; busyAccMs = 0L
            if (busySinceMs >= 0) { b += nowMs - maxOf(busySinceMs, busyTakenAtMs); }
            busyTakenAtMs = nowMs
            b
        }
        return Snapshot(gyro.getAndSet(0), accel.getAndSet(0), bursts.getAndSet(0), tx.getAndSet(0), txChars.getAndSet(0), rx.getAndSet(0), rxChars.getAndSet(0), busy)
    }
}

/** CPU milliseconds per thread name (own process), as a delta since the previous call. */
class ThreadCpu(private val read: () -> Map<String, String> = ::readProc) {
    private var prev = HashMap<String, Pair<String, Long>>()   // tid -> (name, ticks)

    /** Top [topN] thread names by CPU ms since the last call; threads that share a name (pool workers) are added together. */
    fun take(topN: Int = 5): List<Pair<String, Long>> {
        val cur = HashMap<String, Pair<String, Long>>()
        for ((tid, line) in read()) parseStat(line)?.let { cur[tid] = it }
        val byName = HashMap<String, Long>()
        for ((tid, nv) in cur) { val before = prev[tid]?.second ?: nv.second; val d = (nv.second - before).coerceAtLeast(0) * TICK_MS; if (d > 0) byName.merge(baseName(nv.first), d, Long::plus) }
        prev = cur
        return byName.entries.sortedByDescending { it.value }.take(topN).map { it.key to it.value }
    }

    companion object {
        const val TICK_MS = 10L   // _SC_CLK_TCK = 100 on Android
        /** `tid (comm) S ... utime stime ...` -> (comm, utime + stime ticks). The name may hold spaces and parentheses, so the LAST ')' ends it. */
        fun parseStat(line: String): Pair<String, Long>? {
            val open = line.indexOf('('); val close = line.lastIndexOf(')')
            if (open < 0 || close < open) return null
            val f = line.substring(close + 1).trim().split(' ')
            val u = f.getOrNull(11)?.toLongOrNull() ?: return null; val s = f.getOrNull(12)?.toLongOrNull() ?: return null
            return line.substring(open + 1, close) to (u + s)
        }
        fun baseName(n: String) = n.trimEnd { it.isDigit() || it == '-' || it == '_' }.ifEmpty { n }
        fun readProc(): Map<String, String> = runCatching {
            File("/proc/self/task").listFiles()?.mapNotNull { d -> runCatching { d.name to File(d, "stat").readText() }.getOrNull() }?.toMap() ?: emptyMap()
        }.getOrDefault(emptyMap())
    }
}

/** What the caller adds: state words and system flags (all plain). */
class ProbeExtra(val running: Boolean, val reason: String?, val sensors: String, val ctx: String, val wear: Boolean, val doze: Boolean, val powerSave: Boolean, val interactive: Boolean, val importance: Int, val diagRecord: Boolean)

class PowerProbe(private val uptime: () -> Long = SystemClock::uptimeMillis, private val elapsed: () -> Long = SystemClock::elapsedRealtime, private val threads: ThreadCpu = ThreadCpu(), private val counters: () -> ProbeCounters.Snapshot = { ProbeCounters.take() }) {
    private var lastUp = uptime(); private var lastEl = elapsed()

    fun take(x: ProbeExtra): String {
        val up = uptime(); val el = elapsed()
        val spanMs = (el - lastEl).coerceAtLeast(1); val awake = ((up - lastUp).coerceAtLeast(0) * 100.0 / spanMs).coerceIn(0.0, 100.0)
        lastUp = up; lastEl = el
        val thr = threads.take()
        val c = counters()
        val cpuMs = thr.sumOf { it.second }
        return String.format(Locale.US,
            "probe v=1 spanS=%d awakePct=%.0f cpuTopPct=%.1f thr=%s gyroEv=%d accelEv=%d bursts=%d camBusyMs=%d linkTx=%d/%d linkRx=%d/%d doze=%d psave=%d inter=%d imp=%d diagRec=%d running=%s reason=%s sensors=%s ctx=%s wear=%d",
            spanMs / 1000, awake, cpuMs * 100.0 / spanMs, if (thr.isEmpty()) "-" else thr.joinToString(",") { "${it.first.replace(' ', '_')}:${it.second}" },
            c.gyro, c.accel, c.bursts, c.camBusyMs, c.tx, c.txChars, c.rx, c.rxChars, b(x.doze), b(x.powerSave), b(x.interactive), x.importance, b(x.diagRecord),
            x.running, x.reason ?: "-", x.sensors, x.ctx, b(x.wear))
    }
    private fun b(v: Boolean) = if (v) 1 else 0
}
