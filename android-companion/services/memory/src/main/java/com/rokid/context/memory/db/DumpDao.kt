package com.rokid.context.memory.db

import androidx.room.Dao
import androidx.room.Query

/** Moment id and its mark (a MARK part of a Moment). */
/** The stored size of one vector blob (review2 P2-c: sizes are read BEFORE any blob is loaded or base64-encoded for the activity export). */
data class DumpVecSize(val owner: String, val spaceId: String, val n: Int)

data class DumpMarkMoment(val refId: String, val momentId: String)

/**
 * Developer dump API (design 2026-11-26): READ-ONLY queries only (no insert, update or delete, so a test can pin that). Every query leaves out what Forget removed: a tombstoned Moment (`moment_tombstone`) and a
 * tombstoned photo (`forget_tombstone`) never come back, and a memory of a tombstoned photo is left out. No schema change: these are new SELECTs over existing tables.
 */
@Dao
abstract class DumpDao {
    // --- counts and ranges (manifest) ---
    @Query("SELECT COUNT(*) FROM moment WHERE momentId NOT IN (SELECT momentId FROM moment_tombstone)") abstract suspend fun momentCount(): Int
    @Query("SELECT MIN(momentId) FROM moment WHERE momentId NOT IN (SELECT momentId FROM moment_tombstone)") abstract suspend fun firstMomentId(): String?
    @Query("SELECT MAX(momentId) FROM moment WHERE momentId NOT IN (SELECT momentId FROM moment_tombstone)") abstract suspend fun lastMomentId(): String?
    @Query("SELECT COUNT(*) FROM scene") abstract suspend fun sceneCount(): Int
    @Query("SELECT COUNT(*) FROM canvas_label WHERE kind = 'MOMENT' AND labelId NOT LIKE '%:i'") abstract suspend fun markCount(): Int
    @Query("SELECT COUNT(DISTINCT p.refId) FROM moment_part p JOIN frame f ON f.id = p.refId WHERE p.kind = 'FRAME' AND p.momentId NOT IN (SELECT momentId FROM moment_tombstone) AND p.refId NOT IN (SELECT frameId FROM forget_tombstone)")
    abstract suspend fun momentFrameCount(): Int
    @Query("SELECT COUNT(*) FROM memory_vector v JOIN memory m ON m.id = v.memoryId WHERE v.spaceId = :spaceId AND (m.frameId IS NULL OR m.frameId NOT IN (SELECT frameId FROM forget_tombstone))")
    abstract suspend fun memoryVectorCount(spaceId: String): Int
    @Query("SELECT COUNT(*) FROM frame_vector v JOIN frame_meta m ON m.frameId = v.frameId WHERE v.spaceId = :spaceId AND v.frameId NOT IN (SELECT frameId FROM forget_tombstone)")
    abstract suspend fun frameVectorCount(spaceId: String): Int
    @Query("SELECT DISTINCT spaceId FROM memory_vector ORDER BY spaceId") abstract suspend fun memoryVectorSpaces(): List<String>
    @Query("SELECT DISTINCT spaceId FROM frame_vector ORDER BY spaceId") abstract suspend fun frameVectorSpaces(): List<String>
    @Query("SELECT * FROM embedding_space ORDER BY createdAt") abstract suspend fun spaces(): List<EmbeddingSpaceEntity>

    // --- Moments ---
    @Query("SELECT * FROM moment WHERE momentId >= :fromId AND momentId <= :toId AND momentId > :afterId AND momentId NOT IN (SELECT momentId FROM moment_tombstone) ORDER BY momentId LIMIT :limit")
    abstract suspend fun momentsPage(fromId: String, toId: String, afterId: String, limit: Int): List<MomentEntity>
    @Query("SELECT * FROM moment WHERE momentId >= :fromId AND momentId <= :toId AND momentId < :beforeId AND momentId NOT IN (SELECT momentId FROM moment_tombstone) ORDER BY momentId DESC LIMIT :limit")
    abstract suspend fun momentsPageDesc(fromId: String, toId: String, beforeId: String, limit: Int): List<MomentEntity>
    @Query("SELECT * FROM moment_part WHERE momentId IN (:ids) ORDER BY momentId, kind, refId") abstract suspend fun partsOfMoments(ids: List<String>): List<MomentPartEntity>
    @Query("SELECT * FROM memory WHERE id IN (:ids) AND (frameId IS NULL OR frameId NOT IN (SELECT frameId FROM forget_tombstone)) ORDER BY id") abstract suspend fun memoriesByIds(ids: List<String>): List<MemoryEntity>
    @Query("SELECT * FROM frame WHERE id IN (:ids) AND id NOT IN (SELECT frameId FROM forget_tombstone) ORDER BY id") abstract suspend fun framesByIds(ids: List<String>): List<FrameEntity>
    @Query("SELECT * FROM frame_meta WHERE frameId IN (:ids) ORDER BY frameId") abstract suspend fun frameMetaByIds(ids: List<String>): List<FrameMetaEntity>
    @Query("SELECT * FROM object_derived WHERE objectKind = :kind AND objectId IN (:ids) ORDER BY objectId, field") abstract suspend fun derivedOf(kind: String, ids: List<String>): List<ObjectDerivedEntity>
    @Query("SELECT * FROM place_card_log WHERE frameId IN (:frameIds) ORDER BY at, id") abstract suspend fun cardLogOfFrames(frameIds: List<String>): List<PlaceCardLogEntity>
    @Query("SELECT * FROM scene_part WHERE kind = 'MOMENT' AND refId IN (:momentIds)") abstract suspend fun scenePartsHolding(momentIds: List<String>): List<ScenePartEntity>
    @Query("SELECT * FROM frame_cluster WHERE clusterId IN (:ids) ORDER BY clusterId") abstract suspend fun clustersByIds(ids: List<String>): List<FrameClusterEntity>

    // --- Scenes ---
    @Query("SELECT * FROM scene WHERE startMs >= :fromMs AND startMs <= :toMs AND (startMs > :afterKey OR (startMs = :afterKey AND sceneId > :afterId)) ORDER BY startMs, sceneId LIMIT :limit")
    abstract suspend fun scenesPage(fromMs: Long, toMs: Long, afterKey: Long, afterId: String, limit: Int): List<SceneEntity>

    @Query("SELECT * FROM scene WHERE startMs >= :fromMs AND startMs <= :toMs AND (startMs < :beforeKey OR (startMs = :beforeKey AND sceneId < :beforeId)) ORDER BY startMs DESC, sceneId DESC LIMIT :limit")
    abstract suspend fun scenesPageDesc(fromMs: Long, toMs: Long, beforeKey: Long, beforeId: String, limit: Int): List<SceneEntity>

    // --- Marks (kind MOMENT, never the `:i` intent row) ---
    @Query("SELECT * FROM canvas_label WHERE kind = 'MOMENT' AND labelId NOT LIKE '%:i' AND atMs >= :fromMs AND atMs <= :toMs AND (atMs > :afterKey OR (atMs = :afterKey AND labelId > :afterId)) ORDER BY atMs, labelId LIMIT :limit")
    abstract suspend fun marksPage(fromMs: Long, toMs: Long, afterKey: Long, afterId: String, limit: Int): List<CanvasLabelEntity>
    @Query("SELECT * FROM canvas_label WHERE kind = 'MOMENT' AND labelId NOT LIKE '%:i' AND atMs >= :fromMs AND atMs <= :toMs AND (atMs < :beforeKey OR (atMs = :beforeKey AND labelId < :beforeId)) ORDER BY atMs DESC, labelId DESC LIMIT :limit")
    abstract suspend fun marksPageDesc(fromMs: Long, toMs: Long, beforeKey: Long, beforeId: String, limit: Int): List<CanvasLabelEntity>
    @Query("SELECT * FROM canvas_label WHERE labelId IN (:ids) ORDER BY labelId") abstract suspend fun labelsByIds(ids: List<String>): List<CanvasLabelEntity>
    @Query("SELECT refId AS refId, momentId AS momentId FROM moment_part WHERE kind = 'MARK' AND refId IN (:labelIds) AND momentId NOT IN (SELECT momentId FROM moment_tombstone)")
    abstract suspend fun momentsOfMarks(labelIds: List<String>): List<DumpMarkMoment>
    // --- Place attempts (v19 `place_card_log` rows with their eval and label). A row whose photo was FORGOTTEN never comes back; an EXPIRED photo (photoGone = 1) keeps its row and loses the photo link. ---
    @Query("SELECT * FROM place_card_log WHERE at >= :fromMs AND at <= :toMs AND (at > :afterKey OR (at = :afterKey AND id > :afterId)) AND (frameId IS NULL OR photoGone = 1 OR frameId NOT IN (SELECT frameId FROM forget_tombstone)) ORDER BY at, id LIMIT :limit")
    abstract suspend fun attemptsPage(fromMs: Long, toMs: Long, afterKey: Long, afterId: String, limit: Int): List<PlaceCardLogEntity>
    @Query("SELECT * FROM place_card_log WHERE at >= :fromMs AND at <= :toMs AND (at < :beforeKey OR (at = :beforeKey AND id < :beforeId)) AND (frameId IS NULL OR photoGone = 1 OR frameId NOT IN (SELECT frameId FROM forget_tombstone)) ORDER BY at DESC, id DESC LIMIT :limit")
    abstract suspend fun attemptsPageDesc(fromMs: Long, toMs: Long, beforeKey: Long, beforeId: String, limit: Int): List<PlaceCardLogEntity>
    @Query("SELECT COUNT(*) FROM place_card_log WHERE frameId IS NULL OR photoGone = 1 OR frameId NOT IN (SELECT frameId FROM forget_tombstone)") abstract suspend fun attemptCount(): Int
    @Query("SELECT COUNT(*) FROM place_card_log WHERE label IS NOT NULL AND (frameId IS NULL OR photoGone = 1 OR frameId NOT IN (SELECT frameId FROM forget_tombstone))") abstract suspend fun attemptLabelledCount(): Int
    @Query("SELECT momentId FROM moment_tombstone WHERE momentId IN (:ids)") abstract suspend fun tombstonedMoments(ids: List<String>): List<String>

    // --- Activity export (design 2026-12-08): SELECTs over existing tables, no schema change. Forget (tombstones) is applied by the caller or here. ---
    @Query("SELECT * FROM frame_meta WHERE wireFrameId IN (:wireIds)") abstract suspend fun frameMetaByWireIds(wireIds: List<String>): List<FrameMetaEntity>
    @Query("SELECT frameId FROM forget_tombstone WHERE frameId IN (:ids)") abstract suspend fun tombstonedFrames(ids: List<String>): List<String>
    /**
     * Tombstoned photos whose id ENDS with [suffix]. A production photo id is the archived file name `[<archiveMs>_]rokid_<rxMs>_<wireFrameId>.v2` (`RokidFrameInbox.frameIdOf`), so a Forget that deleted `frame_meta` (the only
     * wire-id to photo-id map) still leaves an identity the activity export can check: `_<wireFrameId>.v2`. Exact comparison (no LIKE: the `_` of a wire id would be a wildcard).
     */
    @Query("SELECT frameId FROM forget_tombstone WHERE length(frameId) >= length(:suffix) AND substr(frameId, -length(:suffix)) = :suffix LIMIT 50") abstract suspend fun tombstonedFramesEndingWith(suffix: String): List<String>
    /** Review2 P1-b: the newest forget time among tombstoned photos whose id is NOT a `.v2` receipt (a legacy id that carries no parseable wire id); null when there is none. */
    @Query("SELECT MAX(createdAt) FROM forget_tombstone WHERE substr(frameId, -3) != '.v2'") abstract suspend fun newestNonV2TombstoneAt(): Long?
    @Query("SELECT * FROM moment WHERE momentId IN (:ids) AND momentId NOT IN (SELECT momentId FROM moment_tombstone) ORDER BY momentId") abstract suspend fun momentsByIds(ids: List<String>): List<MomentEntity>
    @Query("SELECT * FROM scene WHERE sceneId IN (:ids) ORDER BY sceneId") abstract suspend fun scenesByIds(ids: List<String>): List<SceneEntity>
    @Query("SELECT * FROM canvas_label WHERE kind = 'MOMENT' AND labelId NOT LIKE '%:i' AND atMs >= :fromMs AND atMs <= :toMs ORDER BY atMs, labelId") abstract suspend fun marksBetween(fromMs: Long, toMs: Long): List<CanvasLabelEntity>
    @Query("SELECT * FROM frame_vector WHERE frameId IN (:frameIds) AND frameId NOT IN (SELECT frameId FROM forget_tombstone) ORDER BY frameId, spaceId") abstract suspend fun frameVectorsOf(frameIds: List<String>): List<FrameVectorEntity>
    @Query("SELECT frameId AS owner, spaceId AS spaceId, length(blob) AS n FROM frame_vector WHERE frameId IN (:frameIds) AND frameId NOT IN (SELECT frameId FROM forget_tombstone)") abstract suspend fun frameVectorSizes(frameIds: List<String>): List<DumpVecSize>
    @Query("SELECT memoryId AS owner, spaceId AS spaceId, length(blob) AS n FROM memory_vector WHERE memoryId IN (:memoryIds)") abstract suspend fun memoryVectorSizes(memoryIds: List<String>): List<DumpVecSize>
    @Query("SELECT * FROM memory_vector WHERE memoryId IN (:memoryIds) ORDER BY memoryId, spaceId") abstract suspend fun memoryVectorsOf(memoryIds: List<String>): List<MemoryVectorEntity>
}
