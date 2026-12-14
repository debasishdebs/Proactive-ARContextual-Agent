package com.rokid.context.memory.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction

/**
 * The optional saved location of one Moment (v18 build spec section 2). Never exported, logged, prompted or asked. No FK and no trigger: deletion is by the Forget choke points (WP2).
 * [anchorKind] is `FRAME` (`frame_meta.frameId`) or `MARK` (`canvas_label.labelId`, never a `:i` row). [source] is `ZONE_STREAM`, `PLACE_GUIDE`, `LAST_KNOWN` or `MEDIA_BACKFILL`.
 * [speedClass] (`STATIONARY`, `WALKING`, `VEHICLE`, `UNKNOWN`) and [method] (`INTERPOLATED`, `NEAREST`) are null on live rows. [fixAgeMs] is the gap |fix - capture|.
 */
@Entity(tableName = "moment_location", indices = [Index("atMs"), Index("anchorId")])
data class MomentLocationEntity(
    @PrimaryKey val momentId: String,
    val atMs: Long,
    val anchorKind: String,
    val anchorId: String,
    val lat: Double,
    val lon: Double,
    val accuracyM: Double,
    val fixAgeMs: Long,
    val source: String,
    val speedClass: String?,
    val method: String?,
    val savedAt: Long,
)

/** An anchor the recorder may attach a location to: a photo (`frame_meta.frameId`) or a mark (`canvas_label.labelId`) and its capture time. */
data class MomentAnchor(val anchorId: String, val atMs: Long)

/** One saved location as the map density layer reads it: a position and a time, nothing that names the Moment (map zones P3, read only). */
data class MomentPoint(val lat: Double, val lon: Double, val atMs: Long)

/** One saved location with the Moment it belongs to, for the Activity map view (read only; the caller must never log it). */
data class LocatedMoment(val momentId: String, val lat: Double, val lon: Double, val atMs: Long)

/** The same, tagged with the Scene whose member Moment it is (rows come in member order: partTimeMs, refId). */
data class SceneLocatedMoment(val sceneId: String, val momentId: String, val lat: Double, val lon: Double, val atMs: Long)

/**
 * One LIVE saved location for the visited-places list: [markLabelId] = the id of a mark of the user's (tap or voice, not the tap that only started an Ask) that is this Moment's anchor or sits on its photo, else null.
 * The caller must never log it.
 */
data class VisitedLocated(val momentId: String, val atMs: Long, val lat: Double, val lon: Double, val anchorKind: String, val anchorId: String, val markLabelId: String?)

@Dao
abstract class MomentLocationDao : AskCiteRedactDao() {
    @Query("SELECT * FROM moment_location WHERE momentId IN (:ids)") protected abstract suspend fun ofChunk(ids: List<String>): List<MomentLocationEntity>
    @Query("SELECT COUNT(*) FROM moment_location") abstract suspend fun count(): Int

    // --- map zones P3 (density layer): read only, no schema change. The caller aggregates in memory; nothing is cached. ---
    /** Saved positions inside the box and the time range (both inclusive), oldest first, at most [limit]. */
    @Query("SELECT lat AS lat, lon AS lon, atMs AS atMs FROM moment_location WHERE atMs BETWEEN :from AND :to AND lat BETWEEN :south AND :north AND lon BETWEEN :west AND :east ORDER BY atMs LIMIT :limit")
    abstract suspend fun pointsIn(south: Double, west: Double, north: Double, east: Double, from: Long, to: Long, limit: Int): List<MomentPoint>
    // --- Activity map view (read only, no schema change). ---
    /** Every saved location with its Moment id whose time is in [from]..[to] (inclusive), oldest first, at most [limit]. */
    @Query("SELECT momentId AS momentId, lat AS lat, lon AS lon, atMs AS atMs FROM moment_location WHERE atMs BETWEEN :from AND :to ORDER BY atMs, momentId LIMIT :limit")
    abstract suspend fun located(from: Long, to: Long, limit: Int): List<LocatedMoment>
    /** The saved locations of the member Moments of the Scenes starting in [from] until [to] (exclusive), per Scene in member order; Moments without a location are simply absent. */
    @Query("SELECT p.sceneId AS sceneId, p.refId AS momentId, l.lat AS lat, l.lon AS lon, l.atMs AS atMs FROM scene s JOIN scene_part p ON p.sceneId = s.sceneId AND p.kind = 'MOMENT' JOIN moment_location l ON l.momentId = p.refId WHERE s.startMs >= :from AND s.startMs < :to ORDER BY s.startMs, p.sceneId, p.partTimeMs, p.refId LIMIT :limit")
    abstract suspend fun sceneLocated(from: Long, to: Long, limit: Int): List<SceneLocatedMoment>
    /**
     * "Which places did I visit": the saved locations in [from] until [to] (exclusive), oldest first, at most [limit]. Live only: a Moment a Forget tombstoned, a photo anchor whose `frame_meta` row is gone or whose photo is tombstoned,
     * and a mark anchor whose mark is gone are left out even if a location row is still there. Read only.
     */
    @Query("SELECT l.momentId AS momentId, l.atMs AS atMs, l.lat AS lat, l.lon AS lon, l.anchorKind AS anchorKind, l.anchorId AS anchorId, " +
        "(SELECT MIN(c.labelId) FROM canvas_label c WHERE c.kind = 'MOMENT' AND c.labelId NOT LIKE '%:i' AND c.source <> 'ask_tap' AND (c.labelId = l.anchorId OR c.frameId = l.anchorId)) AS markLabelId " +
        "FROM moment_location l WHERE l.atMs >= :from AND l.atMs < :to AND l.momentId NOT IN (SELECT momentId FROM moment_tombstone) AND " +
        "((l.anchorKind = 'FRAME' AND EXISTS(SELECT 1 FROM frame_meta f WHERE f.frameId = l.anchorId) AND l.anchorId NOT IN (SELECT frameId FROM forget_tombstone)) OR " +
        "(l.anchorKind = 'MARK' AND EXISTS(SELECT 1 FROM canvas_label k WHERE k.labelId = l.anchorId AND k.kind = 'MOMENT'))) ORDER BY l.atMs, l.momentId LIMIT :limit")
    abstract suspend fun visitedLocated(from: Long, to: Long, limit: Int): List<VisitedLocated>
    @Query("SELECT MIN(atMs) FROM moment_location") abstract suspend fun firstAt(): Long?
    @Query("SELECT MAX(atMs) FROM moment_location") abstract suspend fun lastAt(): Long?

    // --- the live recorder (WP4): candidates and the in-transaction guards. Read-only; no coordinates leave these rows. ---
    /** Photos captured at or after [from] (phone clock). A frame without `capturedAtMs` is never a candidate, nor is a Developer reference photo (source `rokid_reference`: a web or file photo that was not captured here, so the phone's position is never attached to it). */
    @Query("SELECT frameId AS anchorId, capturedAtMs AS atMs FROM frame_meta WHERE capturedAtMs IS NOT NULL AND capturedAtMs >= :from AND frameId NOT IN (SELECT id FROM frame WHERE source = 'rokid_reference') ORDER BY capturedAtMs, frameId")
    abstract suspend fun framesSince(from: Long): List<MomentAnchor>
    /** Marks (kind MOMENT, never the `:i` intent row of a mark) at or after [from]. */
    @Query("SELECT labelId AS anchorId, atMs AS atMs FROM canvas_label WHERE kind = 'MOMENT' AND labelId NOT LIKE '%:i' AND atMs >= :from ORDER BY atMs, labelId")
    abstract suspend fun marksSince(from: Long): List<MomentAnchor>
    @Query("SELECT COUNT(*) FROM frame_meta WHERE frameId = :id") abstract suspend fun frameAnchorExists(id: String): Int
    @Query("SELECT COUNT(*) FROM canvas_label WHERE labelId = :id AND kind = 'MOMENT'") abstract suspend fun markAnchorExists(id: String): Int
    @Query("SELECT COUNT(*) FROM forget_tombstone WHERE frameId = :id") abstract suspend fun frameTombstoned(id: String): Int
    @Query("SELECT COUNT(*) FROM moment_tombstone WHERE momentId = :id") abstract suspend fun momentTombstoned(id: String): Int

    /** INSERT OR IGNORE: the first writer wins and a backfill never overwrites a row. Returns the new rowid, or -1 when the row was already there. */
    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun insertIfAbsent(row: MomentLocationEntity): Long

    @Query("SELECT momentId FROM moment_location WHERE anchorId IN (:ids)") protected abstract suspend fun momentIdsOfAnchors(ids: List<String>): List<String>
    @Query("SELECT momentId FROM moment_location WHERE atMs BETWEEN :from AND :to") protected abstract suspend fun momentIdsBetween(from: Long, to: Long): List<String>
    @Query("SELECT momentId FROM moment_location") protected abstract suspend fun allMomentIds(): List<String>
    @Query("DELETE FROM moment_location WHERE anchorId IN (:ids)") protected abstract suspend fun deleteAnchorChunk(ids: List<String>): Int
    @Query("DELETE FROM moment_location WHERE momentId IN (:ids)") protected abstract suspend fun deleteMomentChunk(ids: List<String>): Int

    /** Inclusive on both ends, on [MomentLocationEntity.atMs]. */
    @Query("DELETE FROM moment_location WHERE atMs BETWEEN :from AND :to") protected abstract suspend fun deleteBetweenRow(from: Long, to: Long): Int
    /** A removed location redacts the visited-places answers that rest on it (v1.11), in the same transaction. */
    @Transaction open suspend fun deleteBetween(from: Long, to: Long): Int { redactAsksCiting(VisitedCites.LOC, momentIdsBetween(from, to)); return deleteBetweenRow(from, to) }
    @Query("DELETE FROM moment_location") protected abstract suspend fun deleteAllMomentLocationsRow(): Int
    @Transaction open suspend fun deleteAllMomentLocations(): Int { redactAsksCiting(VisitedCites.LOC, allMomentIds()); return deleteAllMomentLocationsRow() }

    @Transaction open suspend fun of(ids: Collection<String>): List<MomentLocationEntity> = ids.distinct().chunked(CHUNK).flatMap { ofChunk(it) }
    @Transaction open suspend fun deleteForAnchors(ids: Collection<String>): Int = ids.distinct().chunked(CHUNK).sumOf { c -> redactAsksCiting(VisitedCites.LOC, momentIdsOfAnchors(c)); deleteAnchorChunk(c) }
    @Transaction open suspend fun deleteForMoments(ids: Collection<String>): Int = ids.distinct().chunked(CHUNK).sumOf { c -> redactAsksCiting(VisitedCites.LOC, c); deleteMomentChunk(c) }

    private companion object { const val CHUNK = 500 }
}
