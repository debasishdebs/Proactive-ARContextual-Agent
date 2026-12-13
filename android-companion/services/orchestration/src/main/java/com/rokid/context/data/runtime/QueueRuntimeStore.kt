package com.rokid.context.data.runtime

import android.content.Context
import android.util.Base64
import com.rokid.context.domain.queue.QueuePriority
import com.rokid.context.orchestration.MemoryWipe
import java.io.File
import java.util.UUID

data class QueueJobRecord(
    val id: String,
    val queue: QueuePriority,
    val state: String,
    val payload: String,
    val personaSnapshot: String,
    val enqueuedAtEpochMs: Long,
    val originalEnqueuedAtEpochMs: Long,
    val attemptCount: Int,
    val notBeforeEpochMs: Long,
    val ttlExpiryEpochMs: Long,
    val lastError: String,
)

data class QueueRuntimeSnapshot(
    val pendingByQueue: Map<QueuePriority, Int>,
    val runningByQueue: Map<QueuePriority, Int>,
    val deferredByQueue: Map<QueuePriority, Int>,
    val failedByQueue: Map<QueuePriority, Int>,
    val totalPending: Int,
    val totalDeferred: Int,
)

object QueueRuntimeStore {
    const val STATE_ENQUEUED = "ENQUEUED"
    const val STATE_RUNNING = "RUNNING"
    const val STATE_SUCCEEDED = "SUCCEEDED"
    const val STATE_DEFERRED = "DEFERRED"
    const val STATE_FAILED = "FAILED"
    const val STATE_EXPIRED = "EXPIRED"

    private const val FILE_NAME = "queue_runtime.log"
    private val lock = Any()

    internal fun resetPruneGateForTest() { lastPruneElapsedMs = null; lastRepairFailElapsedMs = null }
    internal fun pruneGateForTest(): Long? = lastPruneElapsedMs

    /** Finished rows older than this are dropped by the hourly maintenance (the Queues screen shows far fewer). */
    const val TERMINAL_RETENTION_MS = 3L * 24L * 60L * 60L * 1000L
    private const val PRUNE_INTERVAL_MS = 60L * 60L * 1000L
    /** [android.os.SystemClock.elapsedRealtime] of the last successful pass (the wall clock can jump); null = none yet. */
    @Volatile private var lastPruneElapsedMs: Long? = null
    /** Codex P3: when a snapshot's repair rewrite last failed (monotonic). A torn line or an expired row must not retry a failing rewrite on every heartbeat: the same one-hour back-off as the prune. */
    @Volatile private var lastRepairFailElapsedMs: Long? = null

    /**
     * 9 Dec: the profile of a day with frames flowing put 91 % of the app's CPU into `queueDepth -> snapshot -> readStored -> parse`: every hub broadcast read and parsed the whole queue file (5,526 rows, 1.3 MB) just to count
     * waiting jobs, and every claim or outcome did the same before rewriting it. The parsed rows are now kept with the file's length and modified time: a read that finds the file as this store left it reuses them. Every write
     * path of this store ([writeAll], [append], [clearAll]) refreshes or drops the cache; a change from outside (length or modified time differ) is re-parsed. All access is under [lock].
     */
    private class Parsed(val path: String, val length: Long, val modified: Long, val rows: List<QueueJobRecord>, val damaged: Boolean)
    private var parsed: Parsed? = null
    /** Test seam: how many full parses of the file happened. */
    @Volatile internal var parseCountForTest = 0
        private set
    internal fun resetParsedCacheForTest() { synchronized(lock) { parsed = null; parseCountForTest = 0 } }
    /** Test seam for the rare out-of-band change: forget what was parsed. */
    internal fun invalidateParsedForTest() { synchronized(lock) { parsed = null } }

    fun enqueue(
        context: Context,
        queue: QueuePriority,
        payload: String,
        personaSnapshot: String,
        ttlHours: Int = 24,
        enqueueAtEpochMs: Long = System.currentTimeMillis(),
        notBeforeEpochMs: Long = enqueueAtEpochMs,
    ): QueueJobRecord {
        synchronized(lock) {
            val file = file(context)
            val now = enqueueAtEpochMs
            val ttlMs = ttlHours.coerceAtLeast(1) * 60L * 60L * 1000L
            val record = QueueJobRecord(
                id = "${queue.name.lowercase()}-${UUID.randomUUID()}",
                queue = queue,
                state = STATE_ENQUEUED,
                payload = payload,
                personaSnapshot = personaSnapshot,
                enqueuedAtEpochMs = now,
                originalEnqueuedAtEpochMs = now,
                attemptCount = 0,
                notBeforeEpochMs = notBeforeEpochMs,
                ttlExpiryEpochMs = now + ttlMs,
                lastError = "",
            )
            append(file, record)
            return record
        }
    }

    /**
     * Settings → Memory › Delete all: every job goes, payloads included (they carry fact and user text). The Delete-all
     * generation moves under the same lock, so [claim] stamps every job with the generation of its own side of the wipe.
     */
    fun clearAll(context: Context) {
        synchronized(lock) {
            file(context).delete()
            stagingFile(context).delete()      // an orphaned staged copy goes too (it carries the same text)
            parsed = null
            MemoryWipe.generation.incrementAndGet()
        }
    }

    /** A claimed job and the Delete-all generation read under the same lock as the claim. */
    data class Claimed(val job: QueueJobRecord, val generation: Long)

    /** [claimNextReady] stamped with the generation its writes must still match (PipelineRecords.appendFact). */
    fun claim(context: Context, nowEpochMs: Long = System.currentTimeMillis()): Claimed? = synchronized(lock) {
        val generation = MemoryWipe.generation.get()
        claimNextReady(context, nowEpochMs)?.let { Claimed(it, generation) }
    }

    /**
     * [enqueue] for a producer whose payload carries memory text: [generation] is what it read before reading that
     * memory. Null (nothing queued) when a Delete all ran since, checked under the lock [clearAll] takes.
     */
    fun enqueueIfCurrent(
        context: Context,
        generation: Long,
        queue: QueuePriority,
        payload: String,
        personaSnapshot: String,
        ttlHours: Int = 24,
    ): QueueJobRecord? = synchronized(lock) {
        if (com.rokid.context.provenance.ProvenanceGate.isWiped(generation)) null else enqueue(context, queue, payload, personaSnapshot, ttlHours)
    }

    fun claimNextReady(context: Context, nowEpochMs: Long = System.currentTimeMillis()): QueueJobRecord? {
        synchronized(lock) {
            val all = readAll(context)
            if (all.isEmpty()) return null

            val paused = !AppConfigStore.isPipelineEnabled(context)
            val normalized = all.map { normalizeState(it, nowEpochMs, paused) }
                .map {
                    if (it.state == STATE_DEFERRED && it.notBeforeEpochMs <= nowEpochMs) {
                        it.copy(state = STATE_ENQUEUED, lastError = "")
                    } else {
                        it
                    }
                }
                .toMutableList()

            val candidate = QueuePriority.arbitrate(normalized.map { it.queue })
                .asSequence()
                .flatMap { priority ->
                    normalized
                        .asSequence()
                        .filter { it.queue == priority }
                        .filter { it.state == STATE_ENQUEUED }
                        .filter { it.notBeforeEpochMs <= nowEpochMs }
                        .sortedBy { it.enqueuedAtEpochMs }
                }
                .firstOrNull()

            if (candidate == null) {
                // Nothing to run: rewrite only when normalizing changed a row (an idle drain must not touch the file).
                if (normalized != all) writeAll(context, normalized)
                return null
            }

            val idx = normalized.indexOfFirst { it.id == candidate.id }
            if (idx >= 0) {
                normalized[idx] = candidate.copy(state = STATE_RUNNING)
                writeAll(context, normalized)
                return normalized[idx]
            }
            return null
        }
    }

    fun markSucceeded(context: Context, id: String) = mutate(context, id) {
        copy(state = STATE_SUCCEEDED, lastError = "")
    }

    fun markFailed(context: Context, id: String, error: String) = mutate(context, id) {
        copy(state = STATE_FAILED, lastError = sanitize(error))
    }

    fun markDeferred(
        context: Context,
        id: String,
        error: String,
        backoffMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
    ) = mutate(context, id) {
        copy(
            state = STATE_DEFERRED,
            attemptCount = attemptCount + 1,
            notBeforeEpochMs = nowEpochMs + backoffMs.coerceAtLeast(15_000L),
            lastError = sanitize(error),
        )
    }

    /**
     * Not an attempt (Phase 2 carry): battery/policy deferrals and WorkManager cancellations keep [QueueJobRecord.attemptCount],
     * so only real RETRY outcomes count towards RetryPolicy.MAX_ATTEMPTS; the 24 h TTL still applies.
     */
    fun markPostponed(context: Context, id: String, note: String, delayMs: Long, nowEpochMs: Long = System.currentTimeMillis()) = mutate(context, id) {
        copy(state = STATE_DEFERRED, notBeforeEpochMs = nowEpochMs + delayMs.coerceAtLeast(15_000L), lastError = sanitize(note))
    }

    /**
     * Carry C1, called on resume: every live row's TTL moves out by the paused time it lived through,
     * `min(byMs, now − enqueued)`, so a job queued during the pause gets back only its own share.
     */
    fun extendTtl(context: Context, byMs: Long, nowEpochMs: Long = System.currentTimeMillis()) {
        if (byMs <= 0L) return
        synchronized(lock) {
            val rows = readAll(context)
            if (rows.isEmpty()) return
            writeAll(
                context,
                rows.map { r ->
                    if (isTerminal(r)) r else r.copy(ttlExpiryEpochMs = r.ttlExpiryEpochMs + byMs.coerceAtMost((nowEpochMs - r.originalEnqueuedAtEpochMs).coerceAtLeast(0L)))
                },
            )
        }
    }

    /** Fix M2, called when a pause starts: rows already past their TTL expire now, before expiry is frozen. */
    fun expireOverdue(context: Context, nowEpochMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val rows = readAll(context)
            val normalized = rows.map { normalizeState(it, nowEpochMs, paused = false) }
            if (normalized != rows) writeAll(context, normalized)
        }
    }

    /** Rows of [queue] that are not finished yet (queued, running or deferred). */
    fun live(context: Context, queue: QueuePriority): List<QueueJobRecord> {
        synchronized(lock) {
            return readAll(context).filter { it.queue == queue && !isTerminal(it) }
        }
    }

    /**
     * Drops finished (SUCCEEDED, FAILED, EXPIRED) rows older than [TERMINAL_RETENTION_MS]; every live row stays. A row's age
     * is its newest stamp (enqueue, TTL expiry, not-before), so a finished row is never judged younger than it is old.
     * Runs at most once per hour per process (hence the file stays O(recent) and each claim stays cheap); never from [claim].
     * [force] ignores the hourly gate. Returns how many rows went.
     */
    fun pruneTerminal(
        context: Context,
        nowEpochMs: Long = System.currentTimeMillis(),
        force: Boolean = false,
        elapsedMs: Long = android.os.SystemClock.elapsedRealtime(),
    ): Int = synchronized(lock) {
        val last = lastPruneElapsedMs
        if (!force && last != null && elapsedMs - last in 0 until PRUNE_INTERVAL_MS) return 0
        val (rows, damaged) = readStored(context)
        val cutoff = nowEpochMs - TERMINAL_RETENTION_MS
        val kept = rows.filterNot { isTerminal(it) && maxOf(it.enqueuedAtEpochMs, it.ttlExpiryEpochMs, it.notBeforeEpochMs) < cutoff }
        val dropped = rows.size - kept.size
        if (dropped > 0 || damaged) writeAll(context, kept)
        lastPruneElapsedMs = elapsedMs   // only after the read and any write succeeded: a failure retries on the next call
        dropped
    }

    fun snapshot(context: Context, nowEpochMs: Long = System.currentTimeMillis(), elapsedMs: Long = android.os.SystemClock.elapsedRealtime()): QueueRuntimeSnapshot {
        synchronized(lock) {
            // Codex P2-2: maintenance must never throw into the hub heartbeat (a low-space staging or rename failure used to abort broadcast()). A failed prune backs off for the normal hour, independent of the heartbeat.
            try { pruneTerminal(context, nowEpochMs, elapsedMs = elapsedMs) } catch (c: java.io.IOException) { lastPruneElapsedMs = elapsedMs } catch (c: RuntimeException) { lastPruneElapsedMs = elapsedMs }
            val paused = !AppConfigStore.isPipelineEnabled(context)
            val (raw, damaged) = readStored(context)
            val rows = raw.map { normalizeState(it, nowEpochMs, paused) }
            // A snapshot is a read: rewrite the file only when a TTL expiry changed a row, or the file needs repair
            // (an unterminated last line or an unreadable line would swallow the next appended row). A failed repair keeps the counts (the next call retries).
            // A failed repair keeps the counts and backs off for the normal hour (monotonic), like the prune: the rewrite is not retried on every heartbeat.
            val failedAt = lastRepairFailElapsedMs
            if ((rows != raw || damaged) && (failedAt == null || elapsedMs - failedAt !in 0 until PRUNE_INTERVAL_MS)) {
                try { writeAll(context, rows); lastRepairFailElapsedMs = null } catch (c: java.io.IOException) { lastRepairFailElapsedMs = elapsedMs } catch (c: RuntimeException) { lastRepairFailElapsedMs = elapsedMs }
            }

            val pendingByQueue = QueuePriority.entries.associateWith { q ->
                rows.count { it.queue == q && (it.state == STATE_ENQUEUED || it.state == STATE_RUNNING) }
            }
            val runningByQueue = QueuePriority.entries.associateWith { q ->
                rows.count { it.queue == q && it.state == STATE_RUNNING }
            }
            val deferredByQueue = QueuePriority.entries.associateWith { q ->
                rows.count { it.queue == q && it.state == STATE_DEFERRED }
            }
            val failedByQueue = QueuePriority.entries.associateWith { q ->
                rows.count { it.queue == q && it.state == STATE_FAILED }
            }

            return QueueRuntimeSnapshot(
                pendingByQueue = pendingByQueue,
                runningByQueue = runningByQueue,
                deferredByQueue = deferredByQueue,
                failedByQueue = failedByQueue,
                totalPending = pendingByQueue.values.sum(),
                totalDeferred = deferredByQueue.values.sum(),
            )
        }
    }

    fun recent(context: Context, limit: Int = 80): List<QueueJobRecord> {
        synchronized(lock) {
            return readAll(context)
                .sortedByDescending { it.enqueuedAtEpochMs }
                .take(limit.coerceAtLeast(1))
        }
    }

    /**
     * Forget (Phase 7 Stream F, fix round 1 I4): finished rows keep their payload in the queue log; blank every one that
     * can hold memory or user text (explicit writes, Ask questions, a v1 reprocess `source_context`). Live rows stay.
     * Returns how many rows were blanked.
     */
    fun scrubTerminalText(context: Context): Int = synchronized(lock) {
        val rows = readAll(context)
        var n = 0
        val out = rows.map { r ->
            if (!isTerminal(r)) return@map r
            val kind = QueuePayloads.string(QueuePayloads.parse(r.payload), "kind")
            val holdsText = kind == "write_explicit" || kind == "read_context" || r.payload.contains("\"source_context\"") || r.queue == QueuePriority.READ
            if (!holdsText || r.payload == scrubbed(kind)) r else { n++; r.copy(payload = scrubbed(kind)) }
        }
        if (n > 0) writeAll(context, out)
        n
    }

    private fun scrubbed(kind: String) = """{"kind":"${kind.filter { it.isLetterOrDigit() || it == '_' }}","scrubbed":true}"""

    fun purgeSynthetic(context: Context) {
        synchronized(lock) {
            val kept = readAll(context).filter { it.payload.contains("\"source\":\"rokid", ignoreCase = true) || it.queue != QueuePriority.FRAME_INGEST }
            writeAll(context, kept)
        }
    }

    private fun mutate(
        context: Context,
        id: String,
        update: QueueJobRecord.() -> QueueJobRecord,
    ) {
        synchronized(lock) {
            val rows = readAll(context).toMutableList()
            val idx = rows.indexOfFirst { it.id == id }
            // T21 review m11: a late outcome never revives a row that TTL-expired while it ran. (Only the drain marks
            // rows, and only rows it claimed, so this is the one state an outcome can race with.)
            if (idx < 0 || rows[idx].state == STATE_EXPIRED) return
            rows[idx] = rows[idx].update()
            writeAll(context, rows)
        }
    }

    private fun isTerminal(record: QueueJobRecord) =
        record.state == STATE_SUCCEEDED || record.state == STATE_FAILED || record.state == STATE_EXPIRED

    /** While paused nothing expires (carry C1); the paused time is given back on resume by [extendTtl]. */
    private fun normalizeState(record: QueueJobRecord, nowEpochMs: Long, paused: Boolean): QueueJobRecord {
        if (paused || isTerminal(record)) {
            return record
        }
        return if (nowEpochMs >= record.ttlExpiryEpochMs) {
            record.copy(state = STATE_EXPIRED, lastError = "TTL expired")
        } else {
            record
        }
    }

    private fun readAll(context: Context): List<QueueJobRecord> = readStored(context).first

    /** The parsed rows and whether the file needs repair (torn last line or unreadable lines), from ONE read. */
    private fun readStored(context: Context): Pair<List<QueueJobRecord>, Boolean> {
        val file = file(context)
        if (!file.exists()) { parsed = null; return emptyList<QueueJobRecord>() to false }
        val length = file.length(); val modified = file.lastModified()
        val path = file.absolutePath
        parsed?.let { if (it.path == path && it.length == length && it.modified == modified) return it.rows to it.damaged }
        parsed = null // a miss: nothing stale may survive a failed read
        val text = file.readText()
        if (text.isEmpty()) { parsed = null; return emptyList<QueueJobRecord>() to false }
        val lines = text.lines().let { if (it.last().isEmpty()) it.dropLast(1) else it }
        val rows = lines.mapNotNull { parse(it) }
        val damaged = !text.endsWith("\n") || rows.size != lines.size
        parseCountForTest++
        parsed = Parsed(path, length, modified, rows, damaged)
        return rows to damaged
    }

    private fun writeAll(context: Context, rows: List<QueueJobRecord>) {
        val file = file(context)
        file.parentFile?.mkdirs()
        // ONE write of the whole text, staged in the app's no-backup directory (the platform excludes it from cloud
        // backup and device transfer, so the staged copy can never leave the device) and renamed over the live file:
        // a kill or I/O failure keeps the old queue intact. It used to truncate and then open the file once per row.
        val tmp = stagingFile(context)
        parsed = null // dropped before any I/O: only a completed write publishes a cache again
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(rows.joinToString("") { line(it) }.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) throw java.io.IOException("queue rename failed")
            parsed = Parsed(file.absolutePath, file.length(), file.lastModified(), rows.toList(), false) // exactly what is on disk now: clean, newline-terminated
        } catch (t: Throwable) {
            tmp.delete()          // the live file was never touched
            parsed = null         // do not trust a cache after a failed write
            throw t
        }
    }

    /**
     * Codex P2-6: a process death between the staged write and the rename leaves `queue_runtime.stage` (queue payloads: fact and user text) behind. Called once at every start, under the queue lock (no rewrite can be mid-way
     * then); returns whether an orphan was removed. ROLLBACK NOTE: s62 (the previous build) neither reads nor deletes this file, not even in its Delete all, so the APK-only rollback procedure to s62 must delete
     * `noBackupFilesDir/queue_runtime.stage` after force-stop (the install checklist carries it).
     */
    fun removeOrphanedStage(context: Context): Boolean = synchronized(lock) { val f = stagingFile(context); f.isFile && f.delete() }

    private fun stagingFile(context: Context): File = File(context.noBackupFilesDir, "queue_runtime.stage")

    private fun append(file: File, row: QueueJobRecord) {
        file.parentFile?.mkdirs()
        if (!file.exists()) file.createNewFile()
        val before = parsed
        parsed = null // dropped before any I/O: a failed append cannot leave the old rows installed
        val tailClean = file.length() == 0L || endsWithNewline(file)
        val validBefore = before != null && tailClean && !before.damaged && before.path == file.absolutePath && before.length == file.length() && before.modified == file.lastModified()
        // A torn last line (killed mid-append) must not swallow this row: end it first; the next snapshot repairs it.
        if (!tailClean) file.appendText("\n")
        file.appendText(line(row))
        if (validBefore) parsed = Parsed(file.absolutePath, file.length(), file.lastModified(), before!!.rows + row, false)
    }

    private fun endsWithNewline(file: File): Boolean =
        java.io.RandomAccessFile(file, "r").use { f -> f.seek(f.length() - 1); f.read() == '\n'.code }

    /** One row as a stored line (with its newline). */
    private fun line(row: QueueJobRecord): String {
        val payload = encode(row.payload)
        val persona = encode(row.personaSnapshot)
        val error = encode(row.lastError)
        return listOf(
            row.id,
            row.queue.name,
            row.state,
            row.enqueuedAtEpochMs.toString(),
            row.originalEnqueuedAtEpochMs.toString(),
            row.attemptCount.toString(),
            row.notBeforeEpochMs.toString(),
            row.ttlExpiryEpochMs.toString(),
            persona,
            payload,
            error,
        ).joinToString("\t") + "\n"
    }

    private fun parse(line: String): QueueJobRecord? {
        val parts = line.split("\t")
        if (parts.size < 11) return null
        return QueueJobRecord(
            id = parts[0],
            queue = runCatching { QueuePriority.valueOf(parts[1]) }.getOrNull() ?: return null,
            state = parts[2],
            enqueuedAtEpochMs = parts[3].toLongOrNull() ?: return null,
            originalEnqueuedAtEpochMs = parts[4].toLongOrNull() ?: return null,
            attemptCount = parts[5].toIntOrNull() ?: 0,
            notBeforeEpochMs = parts[6].toLongOrNull() ?: 0L,
            ttlExpiryEpochMs = parts[7].toLongOrNull() ?: 0L,
            personaSnapshot = decode(parts[8]),
            payload = decode(parts[9]),
            lastError = decode(parts[10]),
        )
    }

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    private fun encode(value: String): String {
        return Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    private fun decode(value: String): String {
        return runCatching {
            String(Base64.decode(value, Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrElse { "" }
    }

    private fun sanitize(value: String): String = value.replace("\n", " ").replace("\t", " ").take(220)
}
