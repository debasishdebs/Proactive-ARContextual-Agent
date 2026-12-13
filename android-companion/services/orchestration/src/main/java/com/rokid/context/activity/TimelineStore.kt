package com.rokid.context.activity

import com.rokid.context.core.log.PcLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.LocalDate

/**
 * The activity training timeline on disk (design 2026-12-08, AL1-AL7): append-only NDJSON, one file per LOCAL day
 * (`<dir>/YYYY-MM-DD.ndjson`), no Room, no timer of its own.
 *
 * Write path: [add] puts one finished line in a bounded memory buffer (a short lock, no disk: the hub's main dispatcher and the frame ingest call it). The buffer is
 * written as ONE append (one open, one write, one close) by a single IO drain (P2-a) that those triggers REQUEST: the buffer holds [FLUSH_LINES] lines, [tick] finds
 * the oldest line [FLUSH_AGE_MS] old (the hub's existing 10 s tick calls it), [requestFlush] (hub stop) and a day change. The fsync of a closed day and the
 * retention scan run in that drain too. [flush] is the BLOCKING variant for readers and tests (never call it from the main thread). A crash loses at most that window; a torn last line is repaired on the first write of a process (the batch
 * starts on a new line) and skipped by the reader. Errors are counted, never thrown. Every buffered line carries the Delete-all
 * generation it was added under; a line of an older generation is discarded at flush, so a wipe racing a flush writes nothing.
 *
 * Content is the caller's responsibility: lines come from [com.rokid.context.core.model.activity.TimelineEncoder] (allow-listed keys and values).
 */
class TimelineStore(
    val dir: File,
    private val generation: () -> Long,
    /** WALL time: day names, retention and the wipe time only. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** MONOTONIC milliseconds (elapsed realtime): the 60 s flush age. A wall-clock step or time-zone change never moves it. */
    private val mono: () -> Long = ::monoNow,
    /** The first line of a new day file (a `meta` record) for the given record time and offset; null = none. */
    meta: (ts: Long, tzMin: Int) -> String? = { _, _ -> null },
    private val retentionDays: Int = RETENTION_DAYS,
    private val capBytes: Long = CAP_BYTES,
    private val maxBuffer: Int = MAX_BUFFER,
    private val flushLines: Int = FLUSH_LINES,
    /** The one append of a batch; replaceable by a test. */
    private val append: (File, ByteArray) -> Unit = ::appendBytes,
    /** Where the drain runs; production = one low-priority daemon thread, a test may pass `Executor { it.run() }` for a synchronous drain. */
    private val executor: java.util.concurrent.Executor = DRAIN,
) {
    /** Settable once the recorder exists (it knows the app version and the hashes). */
    @Volatile var metaLine: (ts: Long, tzMin: Int) -> String? = meta

    private class Line(val day: String, val ts: Long, val tz: Int, val text: String, val gen: Long, /** monotonic ms at admission */ val addedAt: Long)

    /**
     * What a producer must read BEFORE it assembles a record (P1-2): the Delete-all generation and the store's wipe epoch. [add] refuses a record whose stamp is no longer current, so a record assembled from
     * pre-wipe evidence (a stalled phone-signal read, a retained evidence map) can never be admitted after the wipe, whatever the interleaving.
     */
    class Stamp internal constructor(val gen: Long, val epoch: Long, /** wall time of the last wipe (0 = none), read in the same critical section as [epoch] */ val wipedAt: Long = 0L)

    /** Producer side: the buffer, [lastDay], the stamp state. Held for microseconds, never across disk work. */
    private val lock = Any()
    /** Disk side: one drain, the wipe and the retention at a time. Taken BEFORE [lock] when both are needed. */
    private val ioLock = Any()
    private val buffer = ArrayDeque<Line>()
    private val opened = HashSet<String>()      // ioLock
    private var lastDay: String? = null          // lock
    private var drainDay: String? = null         // ioLock
    private val drainScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    // counters; the manifest and the day log read them
    private val linesWritten = java.util.concurrent.atomic.AtomicLong()
    private val dayLines = java.util.concurrent.atomic.AtomicLong()
    private val droppedCount = java.util.concurrent.atomic.AtomicLong()
    private val writeFailCount = java.util.concurrent.atomic.AtomicLong()
    private val invalidCount = java.util.concurrent.atomic.AtomicLong()
    private val staleCount = java.util.concurrent.atomic.AtomicLong()
    private var epoch = 0L   // lock
    private var wipedAt = 0L // lock

    val writeFail: Long get() = writeFailCount.get()
    val dropped: Long get() = droppedCount.get()
    val invalid: Long get() = invalidCount.get()
    val written: Long get() = linesWritten.get()
    val buffered: Int get() = synchronized(lock) { buffer.size }
    /** Records refused at admission because a Delete all happened after they were started (P1-2). */
    val stale: Long get() = staleCount.get()
    /** Counts the wipes this store saw; a producer that cached derived state compares it with its [Stamp]. */
    val wipeEpoch: Long get() = synchronized(lock) { epoch }
    /** Wall time of the last wipe (0 = none): evidence older than it must not be written into a later record. */
    val wipedAtMs: Long get() = synchronized(lock) { wipedAt }

    /** Read this BEFORE assembling a record and pass it to [add]. */
    fun stamp(): Stamp = synchronized(lock) { Stamp(generation(), epoch, wipedAt) }

    /** Any thread (the main thread included): memory only. [line] has no newline. [stamp] = what [stamp] returned before the record was assembled; null = stamped now. */
    fun add(ts: Long, tzMin: Int, line: String, stamp: Stamp? = null) {
        var drain = false
        synchronized(lock) {
            if (stamp != null && (stamp.gen != generation() || stamp.epoch != epoch)) { staleCount.incrementAndGet(); return }
            val day = dayOf(ts, tzMin)
            val prev = lastDay
            if (prev != null && day != prev) drain = true
            lastDay = day
            buffer.addLast(Line(day, ts, tzMin, line, stamp?.gen ?: generation(), mono()))
            if (buffer.size > maxBuffer) { buffer.removeFirst(); droppedCount.incrementAndGet() }
            if (buffer.size >= flushLines) drain = true
        }
        if (drain) requestDrain()
    }

    /** The encoder refused a record (counted so a schema bug is visible in the manifest). */
    fun noteInvalid() { invalidCount.incrementAndGet() }

    /** The hub's 10 s tick: asks for a drain when the oldest line has waited [FLUSH_AGE_MS]. Cheap when nothing is waiting; never touches the disk itself. */
    fun tick() {
        val due = synchronized(lock) { buffer.firstOrNull()?.let { mono() - it.addedAt >= FLUSH_AGE_MS } ?: false }
        if (due) requestDrain()
    }

    /** Hub stop: asks for a drain and returns at once. */
    fun requestFlush() = requestDrain()

    /** Manifest read, a reader, a test: writes whatever is buffered NOW and returns when it is on disk. Blocking: not for the main thread. */
    fun flush() { drainNow() }

    /**
     * Delete all (P1-2): the buffer and the per-process file knowledge are dropped, the epoch is bumped and [deleteDir] removes the folder, with every drain and every [add] excluded for the
     * critical part (the drain is waited for first, so no write is in flight while the folder goes). Call it AFTER the Delete-all generation was bumped: a record stamped before the bump is refused by
     * [add] from then on, one admitted before it is in the buffer this call clears (or in a file this call deletes).
     */
    fun wipe(deleteDir: () -> Unit) {
        synchronized(ioLock) {
            synchronized(lock) {
                buffer.clear(); lastDay = null
                epoch++; wipedAt = clock()
            }
            opened.clear(); drainDay = null; dayLines.set(0)
            deleteDir()
        }
    }

    /** Test/legacy: only the memory buffer. */
    fun clearBuffer() { synchronized(ioLock) { synchronized(lock) { buffer.clear(); lastDay = null }; opened.clear() } }

    /** Start of a process (off the hot path): drops day files past the retention, then the oldest until the total fits the cap. Never today's file. */
    fun enforceRetention(today: String = dayOf(clock(), java.util.TimeZone.getDefault().getOffset(clock()) / 60_000)) {
        synchronized(ioLock) { retentionLocked(today) }
    }

    /** One `YYYY-MM-DD.ndjson` per day, oldest first. */
    fun dayFiles(): List<File> = (dir.listFiles() ?: emptyArray()).filter { it.isFile && DAY_FILE.matches(it.name) }.sortedBy { it.name }

    fun totalBytes(): Long = dayFiles().sumOf { it.length() }

    // ---- internals

    private fun requestDrain() {
        if (!drainScheduled.compareAndSet(false, true)) return
        try { executor.execute { drainScheduled.set(false); drainNow() } } catch (e: Exception) { drainScheduled.set(false); writeFailCount.incrementAndGet() }
    }

    /** One drain at a time ([ioLock]); the batch is taken from the buffer for a few microseconds, the disk work happens outside the producers' lock. */
    private fun drainNow() {
        synchronized(ioLock) {
            val batch = synchronized(lock) { if (buffer.isEmpty()) return; buffer.toList().also { buffer.clear() } }
            val gen = generation()
            val live = batch.filter { it.gen == gen } // Delete all happened since the line was added: it is not written
            if (live.isEmpty()) return
            try {
                for ((day, lines) in live.groupBy { it.day }.toSortedMap()) {
                    val prev = drainDay
                    if (prev != null && day != prev) rolloverDisk(prev, maxOf(day, prev))
                    drainDay = day
                    writeDay(day, lines)
                }
            } catch (e: Exception) {
                writeFailCount.incrementAndGet() // never into the caller
            }
        }
    }

    private fun rolloverDisk(closedDay: String, today: String) {
        try { FileOutputStream(File(dir, "$closedDay.ndjson"), true).use { it.fd.sync() } } catch (e: IOException) { /* best effort */ }
        val n = dayLines.getAndSet(0)
        val left = droppedCount.get(); val failed = writeFailCount.get()
        PcLog.i("PcTimeline", "timeline day closed lines=$n dropped=$left failed=$failed")
        retentionLocked(today)
    }

    private fun writeDay(day: String, lines: List<Line>) {
        val file = File(dir, "$day.ndjson")
        val sb = StringBuilder(lines.sumOf { it.text.length + 1 } + 256)
        try {
            if (opened.add(day)) {
                if (!dir.isDirectory) dir.mkdirs()
                val len = if (file.exists()) file.length() else 0L
                if (len > 0 && !endsWithNewline(file, len)) sb.append('\n') // a torn tail becomes its own bad line
                if (len == 0L) lines.first().let { f -> metaLine(f.ts, f.tz)?.let { sb.append(it).append('\n') } }
            }
            for (l in lines) sb.append(l.text).append('\n')
            append(file, sb.toString().toByteArray(Charsets.UTF_8))
            linesWritten.addAndGet(lines.size.toLong()); dayLines.addAndGet(lines.size.toLong())
        } catch (e: IOException) {
            writeFailCount.incrementAndGet()
            opened.remove(day) // look at the file again next time
        }
    }

    /** Accounting follows the disk: a file that could not be deleted stays in the total and in [opened] (P3). */
    private fun retentionLocked(today: String) {
        try {
            val limit = LocalDate.parse(today).minusDays(retentionDays.toLong()).toString()
            for (f in dayFiles()) if (f.name.substringBefore('.') < limit && f.name != "$today.ndjson") { if (f.delete()) opened.remove(f.name.substringBefore('.')) }
            val left = dayFiles()
            var total = left.sumOf { it.length() }
            for (f in left) {
                if (total <= capBytes) break
                if (f.name == "$today.ndjson") continue
                val len = f.length()
                if (f.delete()) { total -= len; opened.remove(f.name.substringBefore('.')) }
            }
        } catch (e: Exception) { /* retention is best effort */ }
    }

    companion object {
        const val DIR = "activity_timeline"

        /** The production folder: under `noBackupFilesDir`, which Android never backs up or transfers (BackupRulesTest scans this line). */
        fun dir(context: android.content.Context): File = File(context.noBackupFilesDir, DIR)

        /** The process-wide store (built with the hub); Delete all clears it. Null until the hub graph is built. */
        @Volatile var shared: TimelineStore? = null
        const val RETENTION_DAYS = 30
        const val CAP_BYTES = 50L * 1024 * 1024
        const val MAX_BUFFER = 512
        const val FLUSH_LINES = 64
        const val FLUSH_AGE_MS = 60_000L
        val DAY_FILE = Regex("^\\d{4}-\\d{2}-\\d{2}\\.ndjson$")

        /** The local day of [ts] under a fixed UTC offset in minutes. */
        fun dayOf(ts: Long, tzMin: Int): String = LocalDate.ofEpochDay(Math.floorDiv(ts + tzMin * 60_000L, 86_400_000L)).toString()

        /** Elapsed realtime (includes deep sleep); a plain JVM test without the Android stub falls back to the JVM monotonic clock. */
        fun monoNow(): Long = try { android.os.SystemClock.elapsedRealtime() } catch (e: Throwable) { System.nanoTime() / 1_000_000L }

        /** The one drain thread of the process: low priority, daemon (never keeps the process alive). */
        private val DRAIN: java.util.concurrent.Executor by lazy {
            java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pc-timeline-io").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
        }

        private fun appendBytes(file: File, bytes: ByteArray) { FileOutputStream(file, true).use { it.write(bytes) } }

        private fun endsWithNewline(file: File, len: Long): Boolean =
            java.io.RandomAccessFile(file, "r").use { it.seek(len - 1); it.read() == '\n'.code }
    }
}
