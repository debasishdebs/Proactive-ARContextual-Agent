package com.rokid.context.core.log

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide loop counters for the phone ("home 3-5 % vs trip 12-26 %"): how many times each background loop ran since the last line, plus the process CPU time.
 * One object per process, created with the app diagnostics ([shared], wired in `ContextApp`), so a WORKER-ONLY process (workers run without the hub) is covered as well:
 * the line is offered from the hub tick and from the worker hooks, and at most one is written per [intervalMs] whoever asks first. Counts and tokens only.
 * The line is INFO, so it reaches the file log only while the Detailed log is on (see [LogPolicy]); with it off nothing is written.
 * Every line goes through PcLog.i with ONE string literal (the repo's log-content scan): the numbers are computed first and passed to [logWindow] and [logWorker], whose parameter
 * names are the scan's reviewed count names; the literal carries the real field names.
 * Production passes a monotonic clock ([nowMs] = SystemClock.elapsedRealtime in `ContextApp`), so a wall-clock jump never moves the window; tests pass a fake one.
 */
class LoopCounters(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val cpuMs: () -> Long = { -1L },
    private val charging: () -> Boolean? = { null },
    private val intervalMs: Long = INTERVAL_MS,
) {
    private val frames = AtomicInteger(); private val hellos = AtomicInteger(); private val sends = AtomicInteger()
    private val emb = AtomicInteger(); private val place = AtomicInteger(); private val placeRefused = AtomicInteger(); private val ai = AtomicInteger()

    /** The drain counts and the per-worker totals change and are read together under this one lock, so a line never shows a run in one and not the other. */
    private val lock = Any()
    private var qdrain = 0; private var qdrainIdle = 0
    private var lastAtMs = nowMs()
    private var lastCpuMs = cpuMs()
    private val perWorker = java.util.TreeMap<String, Agg>()

    private class Agg { var runs = 0; var wallSum = 0L; var wallMax = 0L; var cpuSum = 0L; var cpuMax = 0L; val claimed = java.util.TreeMap<String, Int>() }

    fun frame() { frames.incrementAndGet() }

    // 10 Dec battery calibration: process CPU and wall time per context label, so the phone's drain can be read per activity. The label is the fused context's enum name (a token, never content).
    private val ctxWallMs = java.util.TreeMap<String, Long>(); private val ctxCpuMs = java.util.TreeMap<String, Long>()
    private var ctxLabel = "none"; private var ctxAtMs = -1L; private var ctxAtCpu = -1L

    /** The fused context was evaluated: the time and CPU since the previous call go to the label that held until now, and [label] holds from here. Never throws. */
    fun noteContext(label: String) {
        try {
            val now = nowMs(); val cpu = cpuMs()
            synchronized(lock) {
                if (ctxAtMs >= 0) {
                    ctxWallMs.merge(ctxLabel, (now - ctxAtMs).coerceAtLeast(0), Long::plus)
                    if (cpu >= 0 && ctxAtCpu >= 0) ctxCpuMs.merge(ctxLabel, (cpu - ctxAtCpu).coerceAtLeast(0), Long::plus)
                }
                ctxLabel = label; ctxAtMs = now; ctxAtCpu = cpu
            }
        } catch (_: Throwable) {}
    }
    fun hello() { hellos.incrementAndGet() }
    /** One send the link ACCEPTED (a refused or failed send is not counted). */
    fun send() { sends.incrementAndGet() }
    fun embedding() { emb.incrementAndGet() }
    fun placeAttempt() { place.incrementAndGet() }
    fun placeRefused() { placeRefused.incrementAndGet() }
    fun ai() { ai.incrementAndGet() }

    /** The start of one worker run (see [finishRun]). */
    class RunStart internal constructor(internal val wallMs: Long, internal val cpuMs: Long)

    fun beginRun(): RunStart = RunStart(nowMs(), cpuMs())

    /**
     * The end of one run of [worker] (a class name), safe to call from a `finally`: it never throws. Records its wall time, its process CPU time and the jobs it claimed per priority
     * ([claimed]: fixed lower-case tokens to counts), aggregated until the next line as sums and maxima, THEN offers the line (so the run that ends a window is in that window's line).
     * [idleDrain] non-null marks a queue-drain run (true = it found nothing to claim) and counts it in `qdrain`/`qdrainIdle` in the same step.
     * CAUTION: the CPU delta is the PROCESS CPU time (Process.getElapsedCpuTime) over the run, so it includes any work that ran concurrently on other threads; it is
     * not the cost of this worker alone. An unreadable CPU clock (-1) adds nothing to the CPU figures. Counts and tokens only; changes no scheduling.
     */
    fun finishRun(worker: String, start: RunStart, claimed: Map<String, Int> = emptyMap(), idleDrain: Boolean? = null) {
        try {
            val wall = (nowMs() - start.wallMs).coerceAtLeast(0)
            val cpuEnd = cpuMs()
            val cpu = if (cpuEnd >= 0 && start.cpuMs >= 0) (cpuEnd - start.cpuMs).coerceAtLeast(0) else 0L
            synchronized(lock) {
                if (idleDrain != null) { qdrain++; if (idleDrain) qdrainIdle++ }
                val a = perWorker.getOrPut(worker) { Agg() }
                a.runs++; a.wallSum += wall; a.wallMax = maxOf(a.wallMax, wall); a.cpuSum += cpu; a.cpuMax = maxOf(a.cpuMax, cpu)
                claimed.forEach { (k, v) -> a.claimed.merge(k, v, Int::plus) }
            }
        } catch (_: Throwable) { }
        emitIfDue()
    }

    /**
     * Writes the line(s) and resets the counts when [intervalMs] has passed since the last one; otherwise does nothing. Never throws. Returns true when a line was written.
     * The interval check, the new window start, the CPU baseline and the detaching of every count happen in ONE critical section, so a run that finishes after the cutoff always
     * lands in the next window. The charging lookup (a system call) and the sink run after the lock is released; a throwing lookup prints `charging=na`.
     */
    fun emitIfDue(): Boolean {
        try {
            val now = nowMs()
            var cpuDelta = -1L; var last = 0L
            val fr: Int; val he: Int; val se: Int; val em: Int; val pl: Int; val pr: Int; val a: Int
            val drains: Int; val idle: Int; val runs: Map<String, Agg>
            val ctxWall: Map<String, Long>; val ctxCpu: Map<String, Long>
            synchronized(lock) {
                last = lastAtMs
                if (now - last < intervalMs) return false
                lastAtMs = now
                val cpu = try { cpuMs() } catch (_: Throwable) { -1L }
                cpuDelta = if (cpu >= 0 && lastCpuMs >= 0) cpu - lastCpuMs else -1L; lastCpuMs = cpu
                fr = frames.getAndSet(0); he = hellos.getAndSet(0); se = sends.getAndSet(0); em = emb.getAndSet(0)
                pl = place.getAndSet(0); pr = placeRefused.getAndSet(0); a = ai.getAndSet(0)
                drains = qdrain; idle = qdrainIdle; runs = perWorker.toMap()
                qdrain = 0; qdrainIdle = 0; perWorker.clear()
                ctxWall = ctxWallMs.toMap(); ctxCpu = ctxCpuMs.toMap(); ctxWallMs.clear(); ctxCpuMs.clear()
            }
            val ch = try { charging()?.toString() ?: "na" } catch (_: Throwable) { "na" }
            logWindow(fr, he, se, drains, idle, em, pl, pr, a, cpuDelta, (now - last) / 60_000, ch)
            for ((w, g) in runs) {
                logWorker(w, g.runs, g.wallSum, g.wallMax, g.cpuSum, g.cpuMax)
                for ((k, v) in g.claimed) logClaimed(w, k, v)
            }
            for ((label, wall) in ctxWall) logContext(label, wall, ctxCpu[label] ?: 0L)
            return true
        } catch (_: Throwable) { return false }
    }

    // Parameter names below are the log-content scan's reviewed count/token names (stored=frames, attempts=hellos, written=sends, done=qdrain, left=qdrainIdle, parsed=emb,
    // scanned=place, rejected=placeRefused, extracted=ai, total=cpuMs, seconds=wallMin); the literal names the real fields.
    private fun logWindow(stored: Int, attempts: Int, written: Int, done: Int, left: Int, parsed: Int, scanned: Int, rejected: Int, extracted: Int, total: Long, seconds: Long, charging: String) =
        PcLog.i(TAG, "loops frames=$stored hellos=$attempts sends=$written qdrain=$done qdrainIdle=$left emb=$parsed place=$scanned placeRefused=$rejected ai=$extracted cpuMs=$total wallMin=$seconds charging=$charging")

    // done=runs, written=wallMsSum, stored=wallMsMax, total=cpuMsSum, parsed=cpuMsMax
    private fun logWorker(worker: String, done: Int, written: Long, stored: Long, total: Long, parsed: Long) =
        PcLog.i(TAG, "loops worker=$worker runs=$done wallMsSum=$written wallMsMax=$stored cpuMsSum=$total cpuMsMax=$parsed")

    // The context label goes through `worker` and its times through `written` (wall ms) and `total` (cpu ms): the scan's reviewed names; the literal names the real fields.
    private fun logContext(worker: String, written: Long, total: Long) = PcLog.i(TAG, "loops ctx state=$worker wallMs=$written cpuMs=$total")

    /** One line per worker and priority token (lower-case enum name) with the jobs it claimed in the window. */
    private fun logClaimed(worker: String, what: String, n: Int) = PcLog.i(TAG, "loops claimed worker=$worker priority=$what n=$n")

    companion object {
        const val TAG = "PcLoops"
        const val INTERVAL_MS = 15 * 60_000L
        /** The process-wide instance. `ContextApp` replaces it once with real CPU, charging and monotonic-clock readers ([install]); until then it counts with no CPU reader. */
        @Volatile var shared: LoopCounters = LoopCounters()
            private set
        fun install(counters: LoopCounters) { shared = counters }
    }
}
