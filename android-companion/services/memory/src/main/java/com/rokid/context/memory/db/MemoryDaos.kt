package com.rokid.context.memory.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface FrameDao {
    /** A frame's id with its insertion order: the detection worker reads by insertion order, so a frame whose capture time is older than the cursor (a late upload) or ties with it is still visited. */
    @Query("SELECT id FROM frame WHERE rowid = :row") suspend fun idAt(row: Long): String?
    class RowRef(val id: String, val rid: Long)
    @Query("SELECT id AS id, rowid AS rid FROM frame WHERE rowid > :afterRow ORDER BY rowid ASC LIMIT :limit") suspend fun afterRow(afterRow: Long, limit: Int): List<RowRef>

    /** Returns the new rowid, or -1 when a frame with this id already exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertIgnore(frame: FrameEntity): Long
    @Query("SELECT * FROM frame ORDER BY ts DESC LIMIT :limit") suspend fun recent(limit: Int): List<FrameEntity>
    @Query("SELECT * FROM frame ORDER BY ts ASC") suspend fun all(): List<FrameEntity>
    @Query("SELECT * FROM frame WHERE id IN (:ids) ORDER BY ts ASC") suspend fun byIds(ids: List<String>): List<FrameEntity>
    @Query("SELECT * FROM frame WHERE ts >= :fromMs AND ts < :toMs ORDER BY ts DESC") suspend fun between(fromMs: Long, toMs: Long): List<FrameEntity>
    @Query("DELETE FROM frame WHERE id IN (:ids)") suspend fun deleteByIds(ids: List<String>)
    /** Points a row at a surviving copy of its photo (a wire-id duplicate whose first file is gone). */
    @Query("UPDATE frame SET path = :path WHERE id = :id") suspend fun updatePath(id: String, path: String): Int
    @Query("SELECT COUNT(*) FROM frame") suspend fun count(): Int
    /** Ask's keyword channel: the newest frames whose place label holds [lowerWord] (already lowercase; a plain substring, `_` and `%` are not wildcards). */
    @Query("SELECT * FROM frame WHERE placeLabel IS NOT NULL AND instr(lower(placeLabel), :lowerWord) > 0 ORDER BY ts DESC LIMIT :limit") suspend fun byPlaceWord(lowerWord: String, limit: Int): List<FrameEntity>
    /** [byPlaceWord] for the frames taken in `[fromMs, toMs)`: the limit applies inside the window. */
    @Query("SELECT * FROM frame WHERE placeLabel IS NOT NULL AND instr(lower(placeLabel), :lowerWord) > 0 AND ts >= :fromMs AND ts < :toMs ORDER BY ts DESC LIMIT :limit") suspend fun byPlaceWordInWindow(lowerWord: String, fromMs: Long, toMs: Long, limit: Int): List<FrameEntity>
    /** How many frames sit at or before insertion position [row]: the detection progress ("N of M photos analysed") reads the shared cursor's position through it. */
    @Query("SELECT COUNT(*) FROM frame WHERE rowid <= :row") suspend fun countUpToRow(row: Long): Int
}

@Dao
interface MemoryDao {
    /** Upsert (update in place) so FTS content-sync UPDATE triggers fire; REPLACE would orphan the old FTS docid. */
    @Upsert suspend fun insert(memory: MemoryEntity)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertIgnore(memory: MemoryEntity): Long
    /**
     * Targeted search (structured tags, Phase A, design Revision 7): the VISIBLE memories of one tag type (`OCR_TEXT`, `VEHICLE`, `PERSON`) whose space-separated `tags` hold [token] as a WHOLE token (`person:priya`, `plate:23BH4235A`),
     * newest first, keyset-paged by `(createdAt, id)` (start with `beforeAt = Long.MAX_VALUE, beforeId = ""` upper bound sentinel `"\uFFFF"`). `instr` on the padded column, not LIKE, so `_` and `%` in a token are not wildcards.
     * The same visibility rule as export ([ProvenanceSql.LIVE_DERIVED]): forgotten, invalidated, hidden, orphaned and stale-derived memories are never returned.
     */
    @Query(
        "SELECT m.* FROM memory m WHERE m.type = :type AND instr(' ' || m.tags || ' ', ' ' || :token || ' ') > 0 AND ${ProvenanceSql.LIVE_DERIVED} " +
            "AND (m.createdAt < :beforeAt OR (m.createdAt = :beforeAt AND m.id < :beforeId)) ORDER BY m.createdAt DESC, m.id DESC LIMIT :limit",
    )
    suspend fun tagged(type: String, token: String, beforeAt: Long, beforeId: String, limit: Int): List<MemoryEntity>

    /** [tagged] for the photos taken in `[fromMs, toMs)` (the PHOTO's time, not the note's): the limit applies INSIDE the window, so newer matches cannot hide the ones of the asked date. */
    @Query(
        "SELECT m.* FROM memory m JOIN frame f ON f.id = m.frameId WHERE m.type = :type AND instr(' ' || m.tags || ' ', ' ' || :token || ' ') > 0 AND ${ProvenanceSql.LIVE_DERIVED} " +
            "AND m.createdAt < :beforeAt AND f.ts >= :fromMs AND f.ts < :toMs ORDER BY f.ts DESC, m.id DESC LIMIT :limit",
    )
    suspend fun taggedInWindow(type: String, token: String, beforeAt: Long, fromMs: Long, toMs: Long, limit: Int): List<MemoryEntity>

    /** v1.6.3: the live memories (captions, detection tags) of the photos the image embedding matched, newest first. */
    @Query("SELECT m.* FROM memory m WHERE m.frameId IN (:frameIds) AND ${ProvenanceSql.LIVE_DERIVED} ORDER BY m.createdAt DESC, m.id DESC LIMIT :limit")
    suspend fun forFrames(frameIds: List<String>, limit: Int): List<MemoryEntity>

    @Query("SELECT COUNT(*) FROM memory WHERE id = :id") suspend fun exists(id: String): Int

    /** v1.12: appends a tag token to ONE memory in place (same id, text, provenance): only while it has no `box:` token yet, so it is idempotent. Returns the rows changed (0 or 1). */
    @Query("UPDATE memory SET tags = :tags, searchText = :searchText WHERE id = :id AND instr(' ' || tags || ' ', ' box:') = 0") suspend fun addBoxTag(id: String, tags: String, searchText: String): Int

    /** v1.20: how many photos carry a face tag (`rokid_tag_face_<frame>_...`, the count tag; the named-person tags use another source and are not counted): the names pass's "N of M photos with faces". */
    @Query("SELECT COUNT(DISTINCT frameId) FROM memory WHERE id LIKE 'rokid\\_tag\\_face\\_%' ESCAPE '\\'") suspend fun countFaceTagged(): Int
    /** The same, only for photos at or before insertion position [row] (the names pass's cursor). */
    @Query("SELECT COUNT(DISTINCT m.frameId) FROM memory m JOIN frame f ON f.id = m.frameId WHERE m.id LIKE 'rokid\\_tag\\_face\\_%' ESCAPE '\\' AND f.rowid <= :row") suspend fun countFaceTaggedUpToRow(row: Long): Int

    /** How many memories of one type exist (the tags found by a detector: `OCR_TEXT`, `VEHICLE`, `PERSON`). */
    @Query("SELECT COUNT(*) FROM memory WHERE type = :type") suspend fun countOfType(type: String): Int

    /** Rows whose id starts with [prefix] (no wildcard characters: a plain substring compare), for write-once checks. */
    @Query("SELECT COUNT(*) FROM memory WHERE substr(id, 1, length(:prefix)) = :prefix") suspend fun existsWithPrefix(prefix: String): Int

    /** Ids of the live PERSON notes whose id starts with [prefix] (a plain substring compare: `_` is no wildcard here), at most [limit]: a person's name notes are found by their OPAQUE id, never by the name slug two people can share. */
    @Query("SELECT m.id FROM memory m WHERE m.type = 'PERSON' AND substr(m.id, 1, length(:prefix)) = :prefix AND ${ProvenanceSql.LIVE_DERIVED} LIMIT :limit")
    suspend fun idsWithPrefix(prefix: String, limit: Int): List<String>

    /** Rows of ONE frame whose id starts with [prefix]: the frame is constrained too, so `f1_alt`'s rows never count for `f1`. */
    @Query("SELECT COUNT(*) FROM memory WHERE frameId = :frameId AND substr(id, 1, length(:prefix)) = :prefix") suspend fun existsFor(frameId: String, prefix: String): Int

    @Query("SELECT * FROM memory ORDER BY createdAt DESC LIMIT :limit") suspend fun recent(limit: Int): List<MemoryEntity>
    /** The newest [limit] memories created at or before [notAfterMs]: the bound comes before the limit (S34). */
    @Query("SELECT * FROM memory WHERE createdAt <= :notAfterMs ORDER BY createdAt DESC LIMIT :limit") suspend fun recentUntil(limit: Int, notAfterMs: Long): List<MemoryEntity>
    @Query("SELECT * FROM memory ORDER BY createdAt ASC") suspend fun all(): List<MemoryEntity>
    @Query("SELECT * FROM memory WHERE createdAt >= :fromMs AND createdAt < :toMs AND reviewState != 'INVALIDATED' ORDER BY createdAt DESC")
    suspend fun between(fromMs: Long, toMs: Long): List<MemoryEntity>
    @Query(
        "SELECT memory.* FROM memory JOIN memory_fts ON memory.rowid = memory_fts.rowid " +
            "WHERE memory_fts MATCH :matchQuery AND memory.reviewState != 'INVALIDATED' ORDER BY memory.createdAt DESC LIMIT :limit",
    )
    suspend fun search(matchQuery: String, limit: Int): List<MemoryEntity>
    @Query("DELETE FROM memory WHERE id IN (:ids)") suspend fun deleteByIds(ids: List<String>)
    /** v18 WP11a: the model attribution of memories goes with them ([MemoryRepository.deleteByIds] calls both). */
    @Query("DELETE FROM model_attribution WHERE kind = 'MEMORY' AND refId IN (:ids)") suspend fun deleteAttributionOf(ids: List<String>)
    /** [escapedPrefix] has `\\`, `%` and `_` escaped with `\\` (MemoryRepository.idsWithPrefix). */
    @Query("SELECT id FROM memory WHERE id LIKE :escapedPrefix || '%' ESCAPE '\\'") suspend fun idsLike(escapedPrefix: String): List<String>
    @Query("SELECT COUNT(*) FROM memory") suspend fun count(): Int
}

@Dao
interface TraceDao {
    @Upsert suspend fun upsert(trace: SummaryTraceEntity)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertIgnore(trace: SummaryTraceEntity): Long
    @Query("SELECT * FROM summary_trace ORDER BY updatedAt DESC LIMIT :limit") suspend fun recent(limit: Int): List<SummaryTraceEntity>
    @Query("DELETE FROM summary_trace WHERE summaryId IN (:ids)") suspend fun deleteByIds(ids: List<String>)
}
