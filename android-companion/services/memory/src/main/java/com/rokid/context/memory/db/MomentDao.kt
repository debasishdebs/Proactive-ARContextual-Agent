package com.rokid.context.memory.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/** Moment projection, tombstones, the cleanup outbox and the authoritative-store discovery queries of Moment Forget. Callers chunk every list at 500. */
@Dao
abstract class MomentDao : DerivedStaleDao() {
    /** The Moments that hold any of these memories (as a MEMORY or a SUMMARY part: derived tag memories are SUMMARY parts), each once, newest Moment first: the second half of a targeted tag search (structured tags, Phase A). */
    @Query("SELECT DISTINCT p.momentId FROM moment_part p WHERE p.kind IN ('MEMORY', 'SUMMARY') AND p.refId IN (:memoryIds) ORDER BY p.momentId DESC")
    abstract suspend fun momentIdsHolding(memoryIds: List<String>): List<String>

    // --- projection ---
    @Insert(onConflict = OnConflictStrategy.REPLACE) abstract suspend fun upsertMoment(m: MomentEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) abstract suspend fun insertParts(p: List<MomentPartEntity>)
    @Query("SELECT * FROM moment WHERE momentId = :id") abstract suspend fun moment(id: String): MomentEntity?
    @Query("SELECT * FROM moment ORDER BY momentId") abstract suspend fun allMoments(): List<MomentEntity>
    @Query("SELECT * FROM moment WHERE momentId >= :fromId AND momentId <= :toId ORDER BY momentId") abstract suspend fun momentsBetween(fromId: String, toId: String): List<MomentEntity>
    /** Retention repair: the stored Moments in `[fromId, toId]` that no Scene holds (a Scene gap), oldest first. */
    @Query("SELECT m.momentId FROM moment m WHERE m.momentId >= :fromId AND m.momentId <= :toId AND NOT EXISTS (SELECT 1 FROM scene_part p WHERE p.kind = 'MOMENT' AND p.refId = m.momentId) ORDER BY m.momentId")
    abstract suspend fun momentIdsWithoutScene(fromId: String, toId: String): List<String>
    @Query("SELECT * FROM moment_part WHERE momentId = :id ORDER BY kind, refId") abstract suspend fun parts(id: String): List<MomentPartEntity>
    @Query("SELECT * FROM moment_part WHERE momentId IN (:ids) ORDER BY momentId, kind, refId") abstract suspend fun partsOf(ids: List<String>): List<MomentPartEntity>
    @Query("SELECT momentId FROM moment WHERE momentId >= :fromId AND momentId <= :toId ORDER BY momentId") abstract suspend fun momentIdsBetween(fromId: String, toId: String): List<String>
    /** The refs among [refIds] that a stored Moment holds as a part of one of [kinds] (Codex v3 r1 P2-12: a held photo keeps its expiry evidence). */
    @Query("SELECT DISTINCT refId FROM moment_part WHERE kind IN (:kinds) AND refId IN (:refIds)") abstract suspend fun heldRefs(kinds: List<String>, refIds: List<String>): List<String>
    @Query("SELECT DISTINCT momentId FROM moment_part WHERE kind IN (:kinds) AND refId IN (:refIds)") abstract suspend fun momentIdsHolding(kinds: List<String>, refIds: List<String>): List<String>
    @Query("DELETE FROM moment_part WHERE momentId IN (:ids)") abstract suspend fun deleteParts(ids: List<String>)
    /** The text copy of a Moment that survives while a source it showed was hidden: gone until the next build rewrites it. */
    @Query("UPDATE moment SET text = NULL WHERE momentId IN (:ids)") abstract suspend fun blankText(ids: List<String>)
    @Query("DELETE FROM moment WHERE momentId IN (:ids)") abstract suspend fun deleteMoments(ids: List<String>)
    @Query("DELETE FROM moment_trace_dep WHERE momentId IN (:ids)") abstract suspend fun deleteTraceDeps(ids: List<String>)
    /** Reserved: no production writer in phase 1 (tests only). */
    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun insertTraceDeps(d: List<MomentTraceDepEntity>)
    @Query("SELECT COUNT(*) FROM moment_trace_dep") abstract suspend fun traceDepCount(): Int

    /** Replaces one Moment and all its parts in the caller's transaction. */
    @Transaction open suspend fun replace(m: MomentEntity, parts: List<MomentPartEntity>) {
        deleteParts(listOf(m.momentId))
        upsertMoment(m)
        insertParts(parts)
    }

    /**
     * Sets the sensor rows of one Moment to [rows] (empty = none). Returns false and writes nothing when the Moment does not exist or the rows are already exactly these; otherwise the old
     * rows are replaced and, in the SAME transaction, the derived fields of the Moment and of its Scenes are hidden and its input revision moves (INVALIDATED, names only). [hide] false is for a
     * Moment that is being created in this very transaction (it has no derived field to hide and its BUILT row is its first input revision).
     */
    @Transaction open suspend fun replaceSensor(momentId: String, rows: List<MomentSensorEntity>, now: Long, step: String, hide: Boolean = true): Boolean {
        require(rows.all { it.momentId == momentId }) { "sensor rows of another Moment" }
        if (momentExists(momentId) == 0) return false
        val old = sensorOf(listOf(momentId))
        if (old == rows.sortedBy { it.phoneSecond }) return false
        deleteSensorOf(listOf(momentId)); insertSensor(rows)
        if (hide) hideAfterSensorChange(listOf(momentId), now, step)
        return true
    }

    /**
     * Removes [ids] and everything that hangs on them (parts, trace deps), and shrinks every Scene that held one of them (its derived fields are hidden in this same transaction).
     * [step] is the audit step name of that shrink: `forget` (the default: Forget and the source cleanup) or `build` (the builder dropped a Moment that no longer qualifies).
     */
    @Transaction open suspend fun remove(ids: List<String>, step: String = "forget") {
        ids.chunked(CHUNK).forEach { deleteParts(it); deleteTraceDeps(it); deleteSensorOf(it); deleteMoments(it); deleteObjectRows(it) }
        if (ids.isNotEmpty()) shrinkScenesHolding(ids, step)
    }
    // The audit and the derived fields of a Moment go WITH the Moment, on every path that removes one (Forget cascade, source cleanup, builder removal).
    @Query("DELETE FROM object_audit WHERE objectKind = 'MOMENT' AND objectId IN (:ids)") protected abstract suspend fun deleteAuditRows(ids: List<String>)
    @Query("DELETE FROM object_derived WHERE objectKind = 'MOMENT' AND objectId IN (:ids)") protected abstract suspend fun deleteDerivedRowsOnly(ids: List<String>)
    private suspend fun deleteDerivedRows(ids: List<String>) { deleteDerivedRowsOnly(ids); deleteGoneDerivedAttribution() }
    /** `forgetV2`: the derived fields (SUMMARY, CAPTION, EMBEDDING) of Moments that SURVIVE a Forget but showed a forgotten source are erased, not only hidden; the derive pass writes them again. */
    @Transaction open suspend fun eraseDerived(ids: Collection<String>) = ids.toList().chunked(CHUNK).forEach { deleteDerivedRows(it) }
    private suspend fun deleteObjectRows(ids: List<String>) { deleteAuditRows(ids); deleteDerivedRows(ids) }

    /**
     * Source-to-projection cleanup: removes every stored Moment that holds one of these deleted (or invalidated) sources, so a projection never keeps a reference to something Forget
     * removed. The projection is rebuildable, so removing the whole Moment (not one part) also drops its now-stale content hash. Returns the Moment ids removed.
     */
    @Transaction open suspend fun dropHolding(frameIds: Collection<String>, memoryIds: Collection<String>, labelIds: Collection<String> = emptyList()): List<String> {
        val ids = LinkedHashSet<String>()
        frameIds.toList().chunked(CHUNK).forEach { c -> ids += momentIdsHolding(listOf(MomentPartKind.FRAME, MomentPartKind.CITE), c + c.map { "frame:$it" }) }
        memoryIds.toList().chunked(CHUNK).forEach { c -> ids += momentIdsHolding(listOf(MomentPartKind.MEMORY, MomentPartKind.SUMMARY), c) }
        labelIds.toList().chunked(CHUNK).forEach { c -> ids += momentIdsHolding(listOf(MomentPartKind.MARK), c) }
        remove(ids.toList())
        return ids.toList()
    }

    /** Removes every stored Moment whose second lies in `[fromMs, toMs]` (a Forget of that time). Returns the Moment ids removed. */
    @Transaction open suspend fun dropBetween(fromMs: Long, toMs: Long): List<String> {
        if (toMs < 0) return emptyList()
        val lo = com.rokid.context.memory.moment.MomentId.format(Math.floorDiv(maxOf(fromMs, 0L), 1000L).coerceAtMost(com.rokid.context.memory.moment.MomentId.MAX_SECOND))
        val hi = com.rokid.context.memory.moment.MomentId.format(Math.floorDiv(toMs, 1000L).coerceAtMost(com.rokid.context.memory.moment.MomentId.MAX_SECOND))
        val ids = momentIdsBetween(lo, hi)
        remove(ids)
        return ids
    }

    // --- Pin to Moment (slice 1.4.2): read-only lookups of PHOTO Moments, newest first; a Moment counts only while a photo of it still exists and its second is not tombstoned ---
    @Query("SELECT m.momentId AS momentId, MIN(f.path) AS path, MIN(p.partTimeMs) AS atMs FROM moment m JOIN moment_part p ON p.momentId = m.momentId AND p.kind = 'FRAME' JOIN frame f ON f.id = p.refId WHERE m.momentId NOT IN (SELECT momentId FROM moment_tombstone) GROUP BY m.momentId ORDER BY m.momentId DESC LIMIT :limit")
    abstract suspend fun recentPhotoMoments(limit: Int): List<PhotoMomentRow>
    /** Slice 1.4.2: the photo Moments whose second lies in `[fromId, toId]` (a day), newest first, keyset-paged (`beforeId` = the last id of the previous page, never an offset); tombstoned seconds and Moments without a stored photo are never listed. */
    @Query("SELECT m.momentId AS momentId, MIN(f.path) AS path, MIN(p.partTimeMs) AS atMs FROM moment m JOIN moment_part p ON p.momentId = m.momentId AND p.kind = 'FRAME' JOIN frame f ON f.id = p.refId WHERE m.momentId >= :fromId AND m.momentId <= :toId AND (:beforeId IS NULL OR m.momentId < :beforeId) AND m.momentId NOT IN (SELECT momentId FROM moment_tombstone) GROUP BY m.momentId ORDER BY m.momentId DESC LIMIT :limit")
    abstract suspend fun photoMomentsBetween(fromId: String, toId: String, limit: Int, beforeId: String? = null): List<PhotoMomentRow>

    /**
     * Which of the Moment ids [ids] still have a stored photo: judged on the AUTHORITATIVE `frame` rows of that Moment second (the Moment second is the frame row's time), not on the rebuildable projection, so a
     * Moment row dropped and rebuilt (a forgotten fact) never counts as gone, and a tombstoned second never counts as alive. The path is the first photo's (the thumbnail source).
     */
    @Transaction open suspend fun photoMomentsOf(ids: List<String>): List<PhotoMomentRow> = ids.distinct().mapNotNull { id ->
        val sec = com.rokid.context.memory.moment.MomentId.parse(id) ?: return@mapNotNull null
        if (tombstonedAmong(listOf(id)).isNotEmpty()) return@mapNotNull null
        firstFrameBetween(sec * 1000, sec * 1000 + 999)?.let { PhotoMomentRow(id, it.path, it.ts) }
    }
    /** Retention v3 (r2-9): how many expiry markers (`rx:t:<capture ms>:<frameId>`, `ExpiryMarks`) lie in `[fromKey, toKey)`. */
    @Query("SELECT COUNT(*) FROM canvas_meta WHERE `key` >= :fromKey AND `key` < :toKey") protected abstract suspend fun expiredMarksBetween(fromKey: String, toKey: String): Int

    /**
     * The Moment ids of [ids] that are still alive for a PIN: a stored photo of the second ([photoMomentsOf]) OR a photo of that second that retention EXPIRED (the durable marker). A photo the user forgot has no marker (a
     * Forget clears it in its own transaction), so a Forget still ends the link; expiry alone never does.
     */
    @Transaction open suspend fun momentsAliveOrExpired(ids: List<String>): Set<String> {
        val live = photoMomentsOf(ids).map { it.momentId }.toSet()
        val rest = ids.distinct().filter { it !in live }
        val tomb = if (rest.isEmpty()) emptySet() else tombstonedAmong(rest).toSet()
        val expired = rest.filter { it !in tomb }.filter { id ->
            val sec = com.rokid.context.memory.moment.MomentId.parse(id) ?: return@filter false
            expiredMarksBetween(com.rokid.context.memory.forget.ExpiryMarks.tKey(sec * 1000, ""), com.rokid.context.memory.forget.ExpiryMarks.tKey(sec * 1000 + 1000, "")) > 0
        }
        return live + expired
    }
    /** Slice 1.4.4 B1: the FIRST photo frame of Moment [id] (the one [photoMomentsOf] shows as the thumbnail), or null when the Moment id is invalid, its second is tombstoned or no photo of it is left. Read-only. */
    @Transaction open suspend fun photoFrameOf(id: String): FrameEntity? {
        val sec = com.rokid.context.memory.moment.MomentId.parse(id) ?: return null
        if (tombstonedAmong(listOf(id)).isNotEmpty()) return null
        return firstFrameBetween(sec * 1000, sec * 1000 + 999)
    }
    @Query("SELECT ts FROM frame WHERE id = :id") abstract suspend fun frameTs(id: String): Long?
    @Query("SELECT COUNT(*) FROM frame WHERE ts >= :fromMs AND ts <= :toMs AND id != :exceptId") abstract suspend fun framesBetweenExcept(fromMs: Long, toMs: Long, exceptId: String): Int
    @Query("SELECT * FROM frame WHERE ts >= :fromMs AND ts <= :toMs ORDER BY ts, id LIMIT 1") protected abstract suspend fun firstFrameBetween(fromMs: Long, toMs: Long): FrameEntity?

    // --- tombstones ---
    /** Upsert: a repeated Forget REFRESHES `createdAt` (the newest wins), because the recency window of unknown-capture-time frames is measured from it. */
    @Transaction open suspend fun insertTombstones(t: List<MomentTombstoneEntity>) = t.forEach { upsertTombstone(it.momentId, it.createdAt) }
    @Query("INSERT INTO moment_tombstone (momentId, createdAt) VALUES (:id, :at) ON CONFLICT(momentId) DO UPDATE SET createdAt = MAX(createdAt, excluded.createdAt)") protected abstract suspend fun upsertTombstone(id: String, at: Long)
    @Query("SELECT momentId FROM moment_tombstone WHERE momentId IN (:ids)") abstract suspend fun tombstonedAmong(ids: List<String>): List<String>
    @Query("SELECT COUNT(*) FROM moment_tombstone WHERE createdAt >= :since") abstract suspend fun tombstonesSince(since: Long): Int
    /** Frames among [ids] with no capture time on `frame_meta` (no usable capture evidence: file or receipt time only). */
    @Query("SELECT f.id FROM frame f LEFT JOIN frame_meta m ON m.frameId = f.id WHERE f.id IN (:ids) AND m.capturedAtMs IS NULL") abstract suspend fun framesWithoutCaptureTime(ids: List<String>): List<String>
    @Query("SELECT COUNT(*) FROM moment_tombstone") abstract suspend fun tombstoneCount(): Int

    // --- cleanup outbox ---
    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun insertOutbox(rows: List<CleanupOutboxEntity>): List<Long>
    @Query("SELECT * FROM cleanup_outbox WHERE ackedAt IS NULL ORDER BY id") abstract suspend fun pendingOutbox(): List<CleanupOutboxEntity>
    @Query("SELECT COUNT(*) FROM cleanup_outbox") abstract suspend fun outboxCount(): Int
    /** The drainer's bounded read: at most [limit] pending rows, phone files first then oldest, skipping [excludeIds] (rows still inside their backoff; callers pass at most 500). Never the whole table. */
    @Query("SELECT * FROM cleanup_outbox WHERE ackedAt IS NULL AND id NOT IN (:excludeIds) ORDER BY (target != 'PHONE_FILE'), id LIMIT :limit") abstract suspend fun dueOutbox(limit: Int, excludeIds: List<Long>): List<CleanupOutboxEntity>
    @Query("SELECT COUNT(*) FROM cleanup_outbox WHERE ackedAt IS NULL") abstract suspend fun pendingOutboxCount(): Int
    @Query("SELECT id FROM cleanup_outbox WHERE id IN (:ids)") abstract suspend fun outboxIdsAmong(ids: List<Long>): List<Long>
    /** Keeps the newest [keep] pending rows of [target] and deletes the older ones; returns how many went. */
    @Query("DELETE FROM cleanup_outbox WHERE target = :target AND ackedAt IS NULL AND id IN (SELECT id FROM cleanup_outbox WHERE target = :target AND ackedAt IS NULL ORDER BY id DESC LIMIT -1 OFFSET :keep)") abstract suspend fun trimOutbox(target: String, keep: Int): Int
    /** The drainer's confirm: the row goes only after the deletion is confirmed (a row left behind by a crash is simply drained again). */
    @Query("DELETE FROM cleanup_outbox WHERE id = :id") abstract suspend fun removeOutbox(id: Long): Int
    @Query("UPDATE cleanup_outbox SET ackedAt = :now WHERE id = :id AND ackedAt IS NULL") abstract suspend fun ack(id: Long, now: Long): Int

    // --- discovery in the AUTHORITATIVE stores (never the projection) ---
    @Query("SELECT id FROM frame WHERE ts >= :fromMs AND ts <= :toMs") abstract suspend fun frameIdsBetween(fromMs: Long, toMs: Long): List<String>
    /** Photos retention already expired (no `frame` row) still have their capture time on `frame_meta`. */
    @Query("SELECT frameId FROM frame_meta WHERE capturedAtMs IS NOT NULL AND capturedAtMs >= :fromMs AND capturedAtMs <= :toMs") abstract suspend fun metaFrameIdsBetween(fromMs: Long, toMs: Long): List<String>
    @Query("SELECT id FROM memory WHERE createdAt >= :fromMs AND createdAt <= :toMs") abstract suspend fun memoryIdsCreatedBetween(fromMs: Long, toMs: Long): List<String>
    @Query("SELECT id FROM memory WHERE frameId IN (:frameIds) UNION SELECT memoryId FROM frame_source WHERE frameId IN (:frameIds) AND role != 'CARRIED'") abstract suspend fun memoryIdsOfFrames(frameIds: List<String>): List<String>
    @Query("SELECT frameId, wireFrameId FROM frame_meta WHERE frameId IN (:frameIds) AND wireFrameId IS NOT NULL") abstract suspend fun wireIds(frameIds: List<String>): List<WireIdRow>
    /** Every time a photo is known by: the capture time of `frame_meta` (survives retention's frame expiry) and the row time of `frame`. A photo may have either or both. */
    @Query("SELECT frameId, capturedAtMs AS ms FROM frame_meta WHERE frameId IN (:frameIds) AND capturedAtMs IS NOT NULL UNION ALL SELECT id AS frameId, ts AS ms FROM frame WHERE id IN (:frameIds)")
    abstract suspend fun captureTimes(frameIds: List<String>): List<FrameTimeRow>
    @Query("SELECT path FROM frame WHERE id IN (:frameIds) AND path != ''") abstract suspend fun framePaths(frameIds: List<String>): List<String>
    /** Marks (and their intent rows) LINKED to these photos, whatever their own time: the photo's Forget deletes them (`deleteLabelsForFrames`). */
    @Query("SELECT labelId FROM canvas_label WHERE frameId IN (:frameIds)") abstract suspend fun labelIdsLinkedToFrames(frameIds: List<String>): List<String>
    @Query("SELECT labelId FROM canvas_label WHERE atMs >= :fromMs AND atMs <= :toMs ORDER BY labelId") abstract suspend fun labelIdsBetween(fromMs: Long, toMs: Long): List<String>
    @Query("DELETE FROM canvas_label WHERE labelId IN (:ids)") protected abstract suspend fun deleteLabelRows(ids: List<String>)
    @Query("DELETE FROM canvas_meta WHERE `key` IN (:keys)") protected abstract suspend fun deleteMetaKeys(keys: List<String>)
    /** Deletes marks (callers chunk at 500) together with their durable photo-pause claims (`canvas_meta mark_claim:<labelId>`), so no claim outlives its mark. */
    @Transaction open suspend fun deleteLabels(ids: List<String>) { redactAsksCiting(VisitedCites.MARK, ids); deleteLabelRows(ids); deleteMetaKeys(ids.map { "mark_claim:$it" }) }
    @Query("SELECT labelId FROM canvas_label WHERE labelId IN (:ids)") abstract suspend fun labelIdsAmong(ids: List<String>): List<String>
    /** Those of [ids] that are LIVE photos with a capture time: the frame row exists, it is not tombstoned and `frame_meta.capturedAtMs` is set (the two required parts of a valid Moment). */
    @Query("SELECT f.id FROM frame f JOIN frame_meta m ON m.frameId = f.id WHERE f.id IN (:ids) AND m.capturedAtMs IS NOT NULL AND f.id NOT IN (SELECT frameId FROM forget_tombstone)")
    abstract suspend fun liveCapturedFrameIds(ids: List<String>): List<String>

    /**
     * Memories with a photo provenance whose every source frame is gone (no `frame` row and no `frame_meta` row: a retention-expired photo keeps its `frame_meta`, so its memories are NOT orphans): the complement of the orphan clause of the memory export (`ExportDao.memoryPage`). A memory with no photo
     * provenance (typed, voice, a derived one with no frame source) is never an orphan. Any review state.
     */
    @Query("SELECT m.id FROM memory m WHERE ${MemoryOrphan.SQL} ORDER BY m.id")
    abstract suspend fun orphanMemoryIds(): List<String>

    /** Distinct seconds that hold a live (not tombstoned) frame, for a window rebuild. */
    @Query("SELECT DISTINCT ts / 1000 FROM frame WHERE ts >= :fromMs AND ts <= :toMs AND ts >= 0 AND id NOT IN (SELECT frameId FROM forget_tombstone) ORDER BY 1") abstract suspend fun liveFrameSeconds(fromMs: Long, toMs: Long): List<Long>
    /** Distinct seconds that hold a mark (a `canvas_label` row), for a window rebuild and the one-time catch-up: a mark makes a Moment by itself. */
    @Query("SELECT DISTINCT atMs / 1000 FROM canvas_label WHERE atMs >= :fromMs AND atMs <= :toMs AND atMs >= 0 ORDER BY 1") abstract suspend fun labelSeconds(fromMs: Long, toMs: Long): List<Long>

    /**
     * The marks of a time range, newest first, for the Activity tab (read-only): the mark's own code and time, and the Moment that holds it with its type and no-photo reason (null columns = no
     * Moment holds it yet). Only MOMENT rows: an INTENT row is the word that goes with a mark, not a mark.
     */
    @Query(
        "SELECT l.labelId AS labelId, l.source AS code, l.atMs AS atMs, p.momentId AS momentId, m.momentType AS momentType, m.noPhotoReason AS noPhotoReason, m.errorReason AS errorReason, l.photo AS photo, l.provenance AS provenance, l.frameId AS frameId, " +
            "(SELECT q.refId FROM moment_part q JOIN memory y ON y.id = q.refId WHERE q.momentId = p.momentId AND q.kind = 'MEMORY' AND y.reviewState != 'INVALIDATED' ORDER BY q.partTimeMs, q.refId LIMIT 1) AS memoryId " +
            "FROM canvas_label l LEFT JOIN moment_part p ON p.kind = 'MARK' AND p.refId = l.labelId LEFT JOIN moment m ON m.momentId = p.momentId " +
            "WHERE l.kind = 'MOMENT' AND l.atMs >= :fromMs AND l.atMs <= :toMs ORDER BY l.atMs DESC, l.labelId",
    )
    abstract fun marksIn(fromMs: Long, toMs: Long): kotlinx.coroutines.flow.Flow<List<MarkRow>>

    /** Keyset page of marks (A1): the [marksIn] row and filter, `[fromMs, toMs)`, newest first then `labelId ASC` (today's tie order), rows strictly after the cursor `(cKey, cId)` (first page: `(toMs, "")`), at most [n]. */
    @Query(
        "SELECT l.labelId AS labelId, l.source AS code, l.atMs AS atMs, p.momentId AS momentId, m.momentType AS momentType, m.noPhotoReason AS noPhotoReason, m.errorReason AS errorReason, l.photo AS photo, l.provenance AS provenance, l.frameId AS frameId, " +
            "(SELECT q.refId FROM moment_part q JOIN memory y ON y.id = q.refId WHERE q.momentId = p.momentId AND q.kind = 'MEMORY' AND y.reviewState != 'INVALIDATED' ORDER BY q.partTimeMs, q.refId LIMIT 1) AS memoryId " +
            "FROM canvas_label l LEFT JOIN moment_part p ON p.kind = 'MARK' AND p.refId = l.labelId LEFT JOIN moment m ON m.momentId = p.momentId " +
            "WHERE l.kind = 'MOMENT' AND l.atMs >= :fromMs AND l.atMs < :toMs AND l.atMs <= :cKey AND (l.atMs < :cKey OR (l.atMs = :cKey AND l.labelId > :cId)) ORDER BY l.atMs DESC, l.labelId ASC LIMIT :n",
    )
    abstract suspend fun marksPage(fromMs: Long, toMs: Long, cKey: Long, cId: String, n: Int): List<MarkRow>

    /** Ids only (activity multi-select, ruling P2): the labels [marksPage] lists in `[fromMs, toMs)` (same `kind = 'MOMENT'` filter), newest first, at most [n]. */
    @Query("SELECT labelId FROM canvas_label WHERE kind = 'MOMENT' AND atMs >= :fromMs AND atMs < :toMs ORDER BY atMs DESC, labelId ASC LIMIT :n")
    abstract suspend fun markIdsIn(fromMs: Long, toMs: Long, n: Int): List<String>

    /** The marks named by [ids] (any day): replaces a scan of every mark. Callers chunk [ids]. */
    @Query(
        "SELECT l.labelId AS labelId, l.source AS code, l.atMs AS atMs, p.momentId AS momentId, m.momentType AS momentType, m.noPhotoReason AS noPhotoReason, m.errorReason AS errorReason, l.photo AS photo, l.provenance AS provenance, l.frameId AS frameId, " +
            "(SELECT q.refId FROM moment_part q JOIN memory y ON y.id = q.refId WHERE q.momentId = p.momentId AND q.kind = 'MEMORY' AND y.reviewState != 'INVALIDATED' ORDER BY q.partTimeMs, q.refId LIMIT 1) AS memoryId " +
            "FROM canvas_label l LEFT JOIN moment_part p ON p.kind = 'MARK' AND p.refId = l.labelId LEFT JOIN moment m ON m.momentId = p.momentId " +
            "WHERE l.kind = 'MOMENT' AND l.labelId IN (:ids) ORDER BY l.atMs DESC, l.labelId ASC",
    )
    abstract suspend fun marksByIds(ids: List<String>): List<MarkRow>

    /** One mark observed (null while unknown or once forgotten). */
    @Query(
        "SELECT l.labelId AS labelId, l.source AS code, l.atMs AS atMs, p.momentId AS momentId, m.momentType AS momentType, m.noPhotoReason AS noPhotoReason, m.errorReason AS errorReason, l.photo AS photo, l.provenance AS provenance, l.frameId AS frameId, " +
            "(SELECT q.refId FROM moment_part q JOIN memory y ON y.id = q.refId WHERE q.momentId = p.momentId AND q.kind = 'MEMORY' AND y.reviewState != 'INVALIDATED' ORDER BY q.partTimeMs, q.refId LIMIT 1) AS memoryId " +
            "FROM canvas_label l LEFT JOIN moment_part p ON p.kind = 'MARK' AND p.refId = l.labelId LEFT JOIN moment m ON m.momentId = p.momentId " +
            "WHERE l.kind = 'MOMENT' AND l.labelId = :id",
    )
    abstract fun observeMark(id: String): kotlinx.coroutines.flow.Flow<MarkRow?>

    data class MarkRow(
        val labelId: String, val code: String, val atMs: Long, val momentId: String?,
        val momentType: com.rokid.context.memory.moment.MomentType?, val noPhotoReason: com.rokid.context.memory.moment.NoPhotoReason?,
        /** The explicit reason of a fallback MARK Moment (slice C), a fixed token; null for a Moment with a photo or no Moment. */
        val errorReason: String? = null,
        /** The mark's own photo state token (`pending`, `ok` or the reason); null for a mark from before v15. */
        val photo: String? = null,
        /** The mark's provenance token (`clock:...`, with `;call` when a phone call was active as it was made); empty from a row without one. */
        val provenance: String = "",
        /** The mark's linked photo (`canvas_label.frameId`); null when it has none. */
        val frameId: String? = null,
        /** A memory (caption) of the Moment that holds the mark, for the memory detail screen; null when the Moment holds none. */
        val memoryId: String? = null,
    )

    @Query("SELECT m.id FROM memory m WHERE m.derived = 1 AND m.id IN (:ids)") abstract suspend fun derivedAmong(ids: List<String>): List<String>

    data class WireIdRow(val frameId: String, val wireFrameId: String)
    data class FrameTimeRow(val frameId: String, val ms: Long)

    private companion object { const val CHUNK = 500 }
}

/** A photo Moment as the pin screen lists it: its id, the (encrypted) photo file path for the thumbnail and the capture time of its first photo. No text. */
data class PhotoMomentRow(val momentId: String, val path: String, val atMs: Long)
