package com.rokid.context.memory.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.rokid.context.memory.SpaceFlags
import kotlinx.coroutines.flow.Flow

/** One memory to embed: only what the embedder needs. */
data class EmbedInput(val id: String, val text: String)

/** One searchable vector with its rowid (the keyset cursor for [EmbeddingDao.livePage]). */
class VectorRow(val rowid: Long, val memoryId: String, val blob: ByteArray)

/**
 * Embedding generations (spec §4.6). "Current" = the newest ACTIVE or STALE space (STALE is never read). At most one
 * BUILDING. Eligible memories = every memory not INVALIDATED. Schema v1 unchanged.
 */
/** Why an IMAGE-capable swap may not proceed on its image evidence (see [EmbeddingDao.imageSwapHealth]). */
enum class ImageSwapHealth { OK, NO_VECTORS, SYSTEMIC }

const val SYSTEMIC_MIN_PHOTOS = 20

/** What [EmbeddingDao.putImageChecked] did with one image vector. */
enum class ImagePut { STORED, DROPPED, WIDTH_MISMATCH }

/** What [EmbeddingDao.respec] did. Anything but [DONE] changed nothing. */
enum class RespecOutcome { DONE,
    /** The row is gone, not serving, or no longer has the fingerprint the caller saw (compare-and-set). */
    CHANGED,
    /** A BUILDING space exists: the respec waits for it. */
    BUILDING_EXISTS,
    /** The target fingerprint belongs to an ACTIVE or BUILDING space: never merged away. */
    TARGET_OWNED }

/** One snapshot of the re-embedding progress: [done] of [total] eligible memories have a vector (both from the same transaction and the same eligibility predicate). */
class ReembedCounts(val done: Int, val total: Int)

/** Unrouted PENDING frames: the scene indexer owns them (it embeds them into every target when it routes them), so backfill and the swap count leave them out. */
/** A Forget-tombstoned photo is never backfilled: its vector must not come back (Forget fact keeps the frame row and meta). */
private const val NOT_FORGOTTEN = "AND NOT EXISTS (SELECT 1 FROM forget_tombstone t WHERE t.frameId = f.id) "

private const val INDEXER_OWNS = "AND NOT EXISTS (SELECT 1 FROM frame_meta m2 JOIN frame_state s ON s.frameId = m2.frameId WHERE m2.frameId = f.id AND m2.routedAt IS NULL AND s.state = 'PENDING')"

/**
 * Retention v3 DEMOTION: a SHORT fact (never a caption or a cluster summary) older than the Quick recall window has lost its text vector on purpose. It is not "missing": the backfill never re-embeds it, the coverage and
 * the space swap do not count it. A query rule, so there is no per-memory marker and the rule moves with the setting. `:recallSince` = now - the window; 0 = nothing is demoted (tests, a fresh install).
 */
private const val NOT_DEMOTED = "AND NOT (m.tier = 'SHORT' AND m.type NOT IN ('caption','cluster_summary') AND m.createdAt < :recallSince) "

@Dao
abstract class EmbeddingDao {
    @Query("SELECT * FROM embedding_space WHERE state IN ('ACTIVE','STALE') ORDER BY createdAt DESC LIMIT 1") abstract suspend fun current(): EmbeddingSpaceEntity?
    @Query("SELECT * FROM embedding_space WHERE state = 'BUILDING' LIMIT 1") abstract suspend fun building(): EmbeddingSpaceEntity?
    @Query("SELECT * FROM embedding_space WHERE id = :id") abstract suspend fun space(id: String): EmbeddingSpaceEntity?
    @Query("SELECT * FROM embedding_space ORDER BY createdAt ASC") abstract fun observeSpaces(): Flow<List<EmbeddingSpaceEntity>>
    @Query("SELECT COUNT(*) FROM memory_vector WHERE spaceId = :spaceId") abstract suspend fun vectorCount(spaceId: String): Int
    @Query("SELECT * FROM memory_vector WHERE spaceId = :spaceId") abstract suspend fun vectors(spaceId: String): List<MemoryVectorEntity>

    /**
     * One keyset page of searchable vectors in [spaceId], by `memory_vector.rowid` after [afterRowid] (0 = first page),
     * so each page is an index range seek with no sort. Only vectors whose memory still exists, is OK and has at
     * least [minConfidence]: an INVALIDATED, under-review, forgotten or deleted memory's vector (memory_vector has no
     * foreign key) is never a hit.
     */
    @Query(LIVE_PAGE_SQL)
    abstract suspend fun livePage(spaceId: String, afterRowid: Long, minConfidence: Double, limit: Int): List<VectorRow>
    /** [livePage] over the memories created at or before [notAfterMs] (S34). */
    @Query(LIVE_PAGE_UNTIL_SQL)
    abstract suspend fun livePageUntil(spaceId: String, afterRowid: Long, minConfidence: Double, notAfterMs: Long, limit: Int): List<VectorRow>
    /** [livePage] over the memories whose event time is in `[fromMs, toMs)` and created at or before [notAfterMs] (Long.MAX_VALUE = none); applied before the top-k cut. */
    @Query(LIVE_PAGE_WINDOW_SQL)
    abstract suspend fun livePageWindow(spaceId: String, afterRowid: Long, minConfidence: Double, notAfterMs: Long, fromMs: Long, toMs: Long, limit: Int): List<VectorRow>
    /** Which of [ids] have a vector in [spaceId] (retrieval-quality R4: a memory with no vector yet is lexical-only, not a weak semantic match). */
    @Query("SELECT memoryId FROM memory_vector WHERE spaceId = :spaceId AND memoryId IN (:ids)")
    abstract suspend fun embeddedAmong(spaceId: String, ids: List<String>): List<String>
    @Query("SELECT COUNT(*) FROM memory WHERE id = :id AND reviewState != 'INVALIDATED'") protected abstract suspend fun liveMemory(id: String): Int
    /** 1 when the memory is demoted by the recall rule at [recallSince] (a SHORT fact, not a caption or cluster summary, created before it): its text vector must not be (re)written. */
    @Query("SELECT COUNT(*) FROM memory WHERE id = :id AND tier = 'SHORT' AND type NOT IN ('caption','cluster_summary') AND createdAt < :recallSince") protected abstract suspend fun pastRecall(id: String, recallSince: Long): Int
    @Upsert abstract suspend fun putVector(v: MemoryVectorEntity)

    @Query(
        "SELECT m.id AS id, m.text AS text FROM memory m WHERE m.reviewState != 'INVALIDATED' " + NOT_DEMOTED + "AND NOT EXISTS " +
            "(SELECT 1 FROM memory_vector v WHERE v.memoryId = m.id AND v.spaceId = :spaceId) ORDER BY m.createdAt DESC LIMIT :limit",
    )
    abstract suspend fun missing(spaceId: String, limit: Int, recallSince: Long): List<EmbedInput>

    @Query(
        "SELECT COUNT(*) FROM memory m WHERE m.reviewState != 'INVALIDATED' " + NOT_DEMOTED + "AND NOT EXISTS " +
            "(SELECT 1 FROM memory_vector v WHERE v.memoryId = m.id AND v.spaceId = :spaceId)",
    )
    abstract suspend fun missingCount(spaceId: String, recallSince: Long): Int

    @Query("SELECT COUNT(*) FROM memory_vector v JOIN memory m ON m.id = v.memoryId WHERE v.spaceId = :spaceId AND m.reviewState != 'INVALIDATED'")
    abstract suspend fun coveredCount(spaceId: String): Int

    @Query("SELECT COUNT(*) FROM memory m WHERE m.reviewState != 'INVALIDATED' " + NOT_DEMOTED)
    abstract suspend fun eligibleCount(recallSince: Long): Int

    @Query("UPDATE embedding_space SET state = :state WHERE id = :id") abstract suspend fun setState(id: String, state: String)
    @Insert(onConflict = OnConflictStrategy.ABORT) protected abstract suspend fun insertSpace(s: EmbeddingSpaceEntity)
    @Query("DELETE FROM memory_vector WHERE spaceId = :spaceId") protected abstract suspend fun deleteVectors(spaceId: String)
    @Query("DELETE FROM embedding_space WHERE id = :id") protected abstract suspend fun deleteSpace(id: String)
    @Query("SELECT id FROM embedding_space WHERE fingerprint = :fp AND state IN ('RETIRED','STALE')") protected abstract suspend fun unusedWith(fp: String): List<String>
    @Query("SELECT id FROM embedding_space WHERE state IN ('ACTIVE','STALE') AND id != :keep") protected abstract suspend fun servingExcept(keep: String): List<String>

    /**
     * Writes one vector only while its space can still use it (BUILDING or ACTIVE); a late write to a discarded,
     * RETIRED or STALE space is dropped (returns false) so no orphan vectors appear. A vector whose size differs
     * from the space's `dim` is a caller bug and throws. A missing or INVALIDATED memory gets no vector (returns false): it would count towards coverage yet never be searchable.
     */
    @Transaction
    open suspend fun putChecked(v: MemoryVectorEntity, size: Int, recallSince: Long = 0L): Boolean {
        val s = space(v.spaceId)?.takeIf { it.state == SpaceState.BUILDING || it.state == SpaceState.ACTIVE } ?: return false
        // Phase 7 (fix round 1 I5): a vector computed before a Forget never lands for a deleted or INVALIDATED memory.
        if (liveMemory(v.memoryId) == 0) return false
        // Codex v3 r1 P2-10: the recall eligibility is re-checked in THIS transaction, so a vector selected before the demotion cannot be restored after it (recallSince 0 = no recall window)
        if (recallSince > 0L && pastRecall(v.memoryId, recallSince) != 0) return false
        require(size == s.dim) { "vector has $size dimensions, space expects ${s.dim}" }
        putVector(v)
        return true
    }

    /** Resumes a BUILDING space with the same fingerprint, else replaces any other BUILDING one (at most one). */
    @Transaction
    open suspend fun startBuilding(space: EmbeddingSpaceEntity, imageDims: Int? = null): EmbeddingSpaceEntity {
        building()?.let { b ->
            if (b.fingerprint == space.fingerprint) { imageDims?.let { purgeWrongWidthImages(b.id, it) }; return b } // resuming drops rows of a wrong width
            discard(b.id)
        }
        clearUnembeddable() // a new build: earlier decode failures (maybe a broken decoder's) are retried; resuming a build, above, keeps its marks
        unusedWith(space.fingerprint).forEach { discard(it) } // a STALE/RETIRED row would block the unique fingerprint
        insertSpace(space)
        return space
    }

    /** Developer reference photo: how many image vectors the photo [frameId] has (any space). 0 = not indexed yet. Read-only. */
    @Query("SELECT COUNT(*) FROM frame_vector WHERE frameId = :frameId") abstract suspend fun imageVectorCountOf(frameId: String): Int

    /** Stored photos with no image vector in [spaceId]; a photo marked `unembeddable` (failed to decode twice) is not counted: it never blocks a swap (Ruling 15). Unrouted PENDING frames are not counted either: the scene indexer owns them and writes their vectors into every target at routing time. */
    @Query(
        "SELECT COUNT(*) FROM frame f WHERE NOT EXISTS (SELECT 1 FROM frame_vector v WHERE v.frameId = f.id AND v.spaceId = :spaceId) " +
            "AND NOT EXISTS (SELECT 1 FROM frame_meta m WHERE m.frameId = f.id AND m.imageVectorSpace IN ('unembeddable','expired')) " + NOT_FORGOTTEN + INDEXER_OWNS,
    )
    abstract suspend fun missingImageCount(spaceId: String): Int

    /** The backfill's work list, newest first: exactly the photos [missingImageCount] counts. */
    @Query(
        "SELECT f.id FROM frame f WHERE NOT EXISTS (SELECT 1 FROM frame_vector v WHERE v.frameId = f.id AND v.spaceId = :spaceId) " +
            "AND NOT EXISTS (SELECT 1 FROM frame_meta m WHERE m.frameId = f.id AND m.imageVectorSpace IN ('unembeddable','expired')) " + NOT_FORGOTTEN + INDEXER_OWNS +
            " ORDER BY f.ts DESC, f.id LIMIT :limit",
    )
    abstract suspend fun missingImageIds(spaceId: String, limit: Int): List<String>

    /** `unembeddable` marks belong to a space build: a build for a new fingerprint starts without them (a fixed decoder gets a fresh chance). */
    @Query("UPDATE frame_meta SET imageVectorSpace = NULL WHERE imageVectorSpace = 'unembeddable'")
    abstract suspend fun clearUnembeddable(): Int

    @Query("SELECT COUNT(*) FROM frame") protected abstract suspend fun storedPhotoCount(): Int
    @Query("SELECT COUNT(*) FROM frame f JOIN frame_meta m ON m.frameId = f.id WHERE m.imageVectorSpace = 'unembeddable'") abstract suspend fun unembeddablePhotoCount(): Int
    @Query("SELECT COUNT(*) FROM frame_vector v WHERE v.spaceId = :spaceId AND EXISTS (SELECT 1 FROM frame f WHERE f.id = v.frameId)") abstract suspend fun storedPhotoVectorCount(spaceId: String): Int

    /** Drops the image vectors of [spaceId] whose width is not [dims] (a rebuild must not keep rows a bad write left behind). Returns how many. */
    @Query("DELETE FROM frame_vector WHERE spaceId = :spaceId AND length(blob) != :dims * 4")
    abstract suspend fun purgeWrongWidthImages(spaceId: String, dims: Int): Int

    /**
     * Whether a swap into an IMAGE-capable space may proceed on its image evidence: a library with photos needs at least one image vector
     * in [spaceId] (every photo marked `unembeddable` is a broken decoder, not a library without images), and when more than half of at
     * least [SYSTEMIC_MIN_PHOTOS] photos are marked the backfill is treated as a systemic failure.
     */
    open suspend fun imageSwapHealth(spaceId: String): ImageSwapHealth {
        val photos = storedPhotoCount()
        if (photos == 0) return ImageSwapHealth.OK
        if (storedPhotoVectorCount(spaceId) == 0) return ImageSwapHealth.NO_VECTORS
        if (photos >= SYSTEMIC_MIN_PHOTOS && unembeddablePhotoCount() * 2 > photos) return ImageSwapHealth.SYSTEMIC
        return ImageSwapHealth.OK
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE) protected abstract suspend fun putFrameVector(v: FrameVectorEntity)
    @Query("SELECT COUNT(*) FROM frame WHERE id = :frameId") protected abstract suspend fun frameRows(frameId: String): Int
    @Insert(onConflict = OnConflictStrategy.IGNORE) protected abstract suspend fun insertMetaIfAbsent(m: FrameMetaEntity)
    @Query("UPDATE frame_meta SET imageVectorSpace = 'unembeddable' WHERE frameId = :frameId") protected abstract suspend fun setUnembeddable(frameId: String)
    /** Only a photo that holds no vector in any space: a pointer to a space with a valid vector is kept. */
    @Query("UPDATE frame_meta SET imageVectorSpace = 'unembeddable' WHERE frameId = :frameId AND NOT EXISTS (SELECT 1 FROM frame_vector v WHERE v.frameId = :frameId)") protected abstract suspend fun setUnembeddableIfUnset(frameId: String)

    /**
     * THE write point of image vectors (the scene indexer and the backfill both use it): a vector whose width differs from [expectedDims]
     * (what the embedder declares for this space) is never stored, so cosine never sees two widths in one space. Writes without
     * checking the space or the photo: callers that need those use [putImageChecked].
     */
    @Transaction
    open suspend fun putImageVector(frameId: String, spaceId: String, blob: ByteArray, expectedDims: Int): ImagePut {
        if (blob.size != expectedDims * 4) return ImagePut.WIDTH_MISMATCH
        putFrameVector(FrameVectorEntity(frameId, spaceId, blob))
        return ImagePut.STORED
    }

    /** [putImageVector] for a batch in one transaction; returns how many were stored (wrong widths are skipped, never stored). */
    @Transaction
    open suspend fun putImageVectors(rows: List<FrameVectorEntity>, expectedDims: Int): Int =
        rows.count { putImageVector(it.frameId, it.spaceId, it.blob, expectedDims) == ImagePut.STORED }

    @Query("SELECT COUNT(*) FROM frame_meta WHERE frameId = :frameId") protected abstract suspend fun metaRows(frameId: String): Int
    @Query("SELECT COUNT(*) FROM forget_tombstone WHERE frameId = :frameId") protected abstract suspend fun tombstoneRows(frameId: String): Int

    /**
     * [putImageVectors] for the scene indexer, in ONE transaction: a row is stored only while its `frame_meta` row exists and the frame has
     * no Forget tombstone, so a vector embedded before a Forget and written after it is dropped (a derivative of a forgotten photo must not
     * survive). D7c fence: the target space must still exist and be writable (BUILDING or ACTIVE) in this same transaction, so a write aimed at a space discarded or swapped meanwhile is dropped. Returns how many were stored.
     */
    @Transaction
    open suspend fun putImageVectorsForLiveFrames(rows: List<FrameVectorEntity>, expectedDims: Int): Int =
        rows.count { metaRows(it.frameId) > 0 && tombstoneRows(it.frameId) == 0 && writableSpaces(it.spaceId) > 0 && putImageVector(it.frameId, it.spaceId, it.blob, expectedDims) == ImagePut.STORED }

    /** [putImageVector], only into a BUILDING or ACTIVE space and only for a photo that still exists and is not tombstoned (a late write after expiry or Forget is dropped). */
    @Transaction
    open suspend fun putImageChecked(frameId: String, spaceId: String, blob: ByteArray, expectedDims: Int): ImagePut {
        space(spaceId)?.takeIf { it.state == SpaceState.BUILDING || it.state == SpaceState.ACTIVE } ?: return ImagePut.DROPPED
        if (frameRows(frameId) == 0 || tombstoneRows(frameId) > 0) return ImagePut.DROPPED
        return putImageVector(frameId, spaceId, blob, expectedDims)
    }

    /**
     * [putImageVector] for the PHOTO-SEARCH space (SigLIP 2), which has no `embedding_space` row (it is not a text space and never becomes `current()`): the same live-photo fence as [putImageChecked]
     * (the photo exists WITH its `frame_meta` row, which every recall scan requires, and has no Forget tombstone, so a vector embedded before a Forget and written after it is dropped), minus the space-row check.
     */
    @Transaction
    open suspend fun putPhotoSpaceVector(frameId: String, spaceId: String, blob: ByteArray, expectedDims: Int): ImagePut {
        if (frameRows(frameId) == 0 || metaRows(frameId) == 0 || tombstoneRows(frameId) > 0) return ImagePut.DROPPED
        return putImageVector(frameId, spaceId, blob, expectedDims)
    }

    /** The photo-space eligibility rule, shared by the work list, the count, the progress and the write: a stored photo WITH a `frame_meta` row (the recall scans join it, so a legacy photo without one could never be returned). */
    @Query(
        "SELECT COUNT(*) FROM frame f WHERE NOT EXISTS (SELECT 1 FROM frame_vector v WHERE v.frameId = f.id AND v.spaceId = :spaceId) AND EXISTS (SELECT 1 FROM frame_meta m0 WHERE m0.frameId = f.id) " +
            "AND NOT EXISTS (SELECT 1 FROM frame_meta m WHERE m.frameId = f.id AND m.imageVectorSpace IN ('unembeddable','expired')) " + NOT_FORGOTTEN + INDEXER_OWNS,
    )
    abstract suspend fun missingPhotoSpaceCount(spaceId: String): Int

    @Query(
        "SELECT f.id FROM frame f WHERE NOT EXISTS (SELECT 1 FROM frame_vector v WHERE v.frameId = f.id AND v.spaceId = :spaceId) AND EXISTS (SELECT 1 FROM frame_meta m0 WHERE m0.frameId = f.id) " +
            "AND NOT EXISTS (SELECT 1 FROM frame_meta m WHERE m.frameId = f.id AND m.imageVectorSpace IN ('unembeddable','expired')) " + NOT_FORGOTTEN + INDEXER_OWNS +
            " ORDER BY f.ts DESC, f.id LIMIT :limit",
    )
    abstract suspend fun missingPhotoSpaceIds(spaceId: String, limit: Int): List<String>

    @Query("SELECT COUNT(*) FROM frame_vector v WHERE v.spaceId = :spaceId AND EXISTS (SELECT 1 FROM frame f WHERE f.id = v.frameId) AND EXISTS (SELECT 1 FROM frame_meta m WHERE m.frameId = v.frameId)")
    abstract suspend fun storedPhotoSpaceVectorCount(spaceId: String): Int

    /** Marks a photo that cannot be decoded; a legacy frame without a `frame_meta` row gets a minimal one. */
    @Transaction
    open suspend fun markUnembeddable(frameId: String, at: Long, keepValidSpace: Boolean = false) {
        if (frameRows(frameId) == 0) return // the photo expired meanwhile: no orphan meta row
        insertMetaIfAbsent(FrameMetaEntity(frameId, null, null, "UNKNOWN", false, null, null, null, null, null, null, null, null, null, at, at))
        if (keepValidSpace) setUnembeddableIfUnset(frameId) else setUnembeddable(frameId)
    }

    @Query("SELECT id FROM embedding_space WHERE state = 'RETIRED'") abstract suspend fun retiredIds(): List<String>
    @Query("DELETE FROM frame_vector WHERE spaceId = :spaceId") protected abstract suspend fun deleteFrameVectors(spaceId: String)

    /** Photos already deleted whose image vector sits in [spaceId]: they can't be rebuilt in a new space (spec §F.2). */
    @Query("SELECT COUNT(DISTINCT v.frameId) FROM frame_vector v WHERE v.spaceId = :spaceId AND NOT EXISTS (SELECT 1 FROM frame f WHERE f.id = v.frameId)")
    abstract suspend fun deletedPhotoCount(spaceId: String): Int

    /** Of those, the ones that stay findable by text: an own caption, a surviving frame_source memory, or a cluster summary. */
    @Query(
        "SELECT COUNT(DISTINCT v.frameId) FROM frame_vector v WHERE v.spaceId = :spaceId AND NOT EXISTS (SELECT 1 FROM frame f WHERE f.id = v.frameId) AND (" +
            "EXISTS (SELECT 1 FROM memory m WHERE m.frameId = v.frameId AND m.reviewState != 'INVALIDATED') OR " +
            "EXISTS (SELECT 1 FROM frame_source s JOIN memory m ON m.id = s.memoryId WHERE s.frameId = v.frameId AND s.role != 'CARRIED' AND m.reviewState != 'INVALIDATED') OR " +
            "EXISTS (SELECT 1 FROM frame_meta fm JOIN frame_cluster c ON c.clusterId = fm.clusterId JOIN memory m ON m.id = c.memoryId " +
            "WHERE fm.frameId = v.frameId AND m.reviewState != 'INVALIDATED'))",
    )
    abstract suspend fun deletedPhotoReducedCount(spaceId: String): Int

    /**
     * spec §4.6 / §F.2: only at 100 % coverage of live memories (and, with [requireImageCoverage], of the frames that still
     * have a stored photo and are not `unembeddable`: required per space, iff the building embedder declares IMAGE). The old serving spaces become RETIRED but KEEP their
     * `memory_vector` and `frame_vector` rows for the 7-day rollback, all in one transaction. Returns the ids retired
     * (the caller stamps `retiredAt`), or null when the swap is refused.
     */
    @Transaction
    open suspend fun swapRetiring(buildingId: String, requireImageCoverage: Boolean = false, recallSince: Long = 0L): List<String>? {
        val b = space(buildingId)?.takeIf { it.state == SpaceState.BUILDING } ?: return null
        if (missingCount(buildingId, recallSince) > 0) return null
        if (requireImageCoverage && (missingImageCount(buildingId) > 0 || imageSwapHealth(buildingId) != ImageSwapHealth.OK)) return null
        // Every other ACTIVE/STALE row goes, not just the newest: exactly one ACTIVE afterwards, never two.
        val old = servingExcept(b.id)
        old.forEach { setState(it, SpaceState.RETIRED.name) }
        setState(b.id, SpaceState.ACTIVE.name)
        return old
    }

    open suspend fun swap(buildingId: String, requireImageCoverage: Boolean = false): Boolean = swapRetiring(buildingId, requireImageCoverage) != null

    /** A RETIRED space becomes ACTIVE again and whatever served meanwhile becomes RETIRED (kept). Returns those ids, or null if [retiredId] isn't RETIRED. */
    @Transaction
    open suspend fun rollback(retiredId: String): List<String>? {
        space(retiredId)?.takeIf { it.state == SpaceState.RETIRED } ?: return null
        val current = servingExcept(retiredId)
        current.forEach { setState(it, SpaceState.RETIRED.name) }
        setState(retiredId, SpaceState.ACTIVE.name)
        return current
    }

    /** Drops the vectors (memory and image) of the RETIRED spaces in [expiredIds]; the space rows stay. */
    @Transaction
    open suspend fun purgeVectors(expiredIds: List<String>) {
        expiredIds.forEach { id -> if (space(id)?.state == SpaceState.RETIRED) { deleteVectors(id); deleteFrameVectors(id) } }
    }

    @Transaction
    open suspend fun discard(spaceId: String) { deleteVectors(spaceId); deleteFrameVectors(spaceId); deleteSpace(spaceId) }

    // ---- D7c: in-place respec to the ONNX text engine ----
    @Query("SELECT * FROM embedding_space WHERE fingerprint = :fp AND id != :exceptId LIMIT 1") protected abstract suspend fun otherWithFingerprint(fp: String, exceptId: String): EmbeddingSpaceEntity?
    @Query("UPDATE embedding_space SET fingerprint = :fp, configJson = :cfg, canaryJson = :canary, state = 'ACTIVE' WHERE id = :id") protected abstract suspend fun updateRespec(id: String, fp: String, cfg: String, canary: String)
    @Query("UPDATE embedding_space SET configJson = :cfg WHERE id = :id") protected abstract suspend fun setConfig(id: String, cfg: String)
    @Query("SELECT COUNT(*) FROM embedding_space WHERE id = :id AND state IN ('BUILDING','ACTIVE')") protected abstract suspend fun writableSpaces(id: String): Int

    /** Copies the image vectors [from] a retired space to [to] where [to] has none for the frame and the frame is not FORGOTTEN (Forget-tombstoned without the `rx:f:` marker of ExpiryMarks: an expired photo keeps its tombstone AND its vector, which exists nowhere else). Returns the last rowid (the count is not needed). */
    @Query(
        "INSERT OR IGNORE INTO frame_vector (frameId, spaceId, blob) SELECT v.frameId, :to, v.blob FROM frame_vector v WHERE v.spaceId = :from AND length(v.blob) = :dims * 4 " +
            "AND (NOT EXISTS (SELECT 1 FROM forget_tombstone t WHERE t.frameId = v.frameId) OR EXISTS (SELECT 1 FROM canvas_meta m WHERE m.`key` = 'rx:f:' || v.frameId))",
    )
    protected abstract suspend fun copyFrameVectors(from: String, to: String, dims: Int): Long

    /** Centroid conflicts of a re-key `old -> new`: the new-keyed row (left by a retired build) goes when the old-keyed one is current for its scene's membership, or when it is itself stale. */
    @Query(
        "DELETE FROM scene_centroid WHERE space = :newFp AND EXISTS (SELECT 1 FROM scene_centroid o WHERE o.sceneId = scene_centroid.sceneId AND o.space = :oldFp) AND (" +
            "NOT EXISTS (SELECT 1 FROM scene s WHERE s.sceneId = scene_centroid.sceneId AND s.membershipRev = scene_centroid.membershipRev) OR " +
            "EXISTS (SELECT 1 FROM scene_centroid o2 JOIN scene s2 ON s2.sceneId = o2.sceneId WHERE o2.sceneId = scene_centroid.sceneId AND o2.space = :oldFp AND o2.membershipRev = s2.membershipRev))",
    )
    protected abstract suspend fun dropLosingNewCentroids(oldFp: String, newFp: String): Int
    /** What is left of the new-keyed rows beat their old-keyed twins (current while the twin is stale): the old twin goes. */
    @Query("DELETE FROM scene_centroid WHERE space = :oldFp AND EXISTS (SELECT 1 FROM scene_centroid t WHERE t.sceneId = scene_centroid.sceneId AND t.space = :newFp)")
    protected abstract suspend fun dropOldCentroidsWithTwin(oldFp: String, newFp: String): Int
    @Query("UPDATE scene_centroid SET space = :newFp WHERE space = :oldFp") protected abstract suspend fun rekeyCentroids(oldFp: String, newFp: String): Int

    /**
     * THE one transaction of the text engine switch: compare-and-set on the fingerprint, the space row (fingerprint, config incl. the durable `reembedding` flag, canaries, ACTIVE; id and dim unchanged),
     * the delete of that space's TEXT vectors, and the re-key of its scene centroids. `frame_vector` rows of the space (same id) are NOT touched: same vision model, and an expired photo has no file to rebuild from.
     * A retired or stale row that already holds the target fingerprint (left by an older build's own swap) is resolved here: its still-present image vectors are kept for frames this space has none for,
     * its centroid twins are merged by scene membership revision, then the row goes (the fingerprint is unique). A live owner of the target refuses the respec.
     */
    @Transaction
    open suspend fun respec(spaceId: String, oldFingerprint: String, newFingerprint: String, newConfigJson: String, newCanaryJson: String, imageDims: Int): RespecOutcome {
        val s = space(spaceId) ?: return RespecOutcome.CHANGED
        if (s.fingerprint != oldFingerprint || (s.state != SpaceState.ACTIVE && s.state != SpaceState.STALE)) return RespecOutcome.CHANGED
        if (building() != null) return RespecOutcome.BUILDING_EXISTS
        val owner = otherWithFingerprint(newFingerprint, spaceId)
        if (owner != null) {
            if (owner.state == SpaceState.ACTIVE || owner.state == SpaceState.BUILDING) return RespecOutcome.TARGET_OWNED
            copyFrameVectors(owner.id, spaceId, imageDims)
            discard(owner.id)
        }
        dropLosingNewCentroids(oldFingerprint, newFingerprint)
        dropOldCentroidsWithTwin(oldFingerprint, newFingerprint)
        rekeyCentroids(oldFingerprint, newFingerprint)
        updateRespec(spaceId, newFingerprint, newConfigJson, newCanaryJson)
        deleteVectors(spaceId)
        return RespecOutcome.DONE
    }

    /**
     * Clears the durable `reembedding` flag (search is back) in ONE transaction that first re-checks the row identity (id, fingerprint, ACTIVE, flag set) and that nothing eligible is missing any more
     * (a memory written meanwhile keeps the flag). False = nothing changed.
     */
    @Transaction
    open suspend fun completeReembedding(spaceId: String, fingerprint: String, recallSince: Long): Boolean {
        val s = space(spaceId) ?: return false
        if (s.fingerprint != fingerprint || s.state != SpaceState.ACTIVE || !SpaceFlags.reembedding(s.configJson)) return false
        if (missing(spaceId, 1, recallSince).isNotEmpty()) return false
        setConfig(spaceId, SpaceFlags.withReembedding(s.configJson, false))
        return true
    }

    /** A BUILDING row with a fingerprint other than [keepFingerprint] (an older build's, left over a rollback) is discarded; the check and the discard are one transaction. */
    @Transaction
    open suspend fun discardBuildingNot(keepFingerprint: String): Boolean {
        val b = building() ?: return false
        if (b.fingerprint == keepFingerprint) return false
        discard(b.id)
        return true
    }

    /** Covered and eligible from ONE transaction and ONE eligibility predicate ([missingCount] and [eligibleCount] share NOT_DEMOTED), so done never exceeds total and never reads 100 % with eligible rows missing. */
    @Transaction
    open suspend fun reembedCounts(spaceId: String, recallSince: Long): ReembedCounts {
        val total = eligibleCount(recallSince)
        return ReembedCounts((total - missingCount(spaceId, recallSince)).coerceIn(0, total), total)
    }


    companion object {
        const val LIVE_PAGE_WINDOW_SQL = "SELECT v.rowid AS rowid, v.memoryId AS memoryId, v.blob AS blob FROM memory_vector v " +
            "JOIN memory m ON m.id = v.memoryId LEFT JOIN frame_meta fm ON fm.frameId = m.frameId WHERE v.spaceId = :spaceId AND v.rowid > :afterRowid AND m.reviewState = 'OK' " +
            "AND m.confidence >= :minConfidence AND m.createdAt <= :notAfterMs AND COALESCE(fm.capturedAtMs, m.createdAt) >= :fromMs " +
            "AND COALESCE(fm.capturedAtMs, m.createdAt) < :toMs ORDER BY v.rowid LIMIT :limit"
        const val LIVE_PAGE_SQL = "SELECT v.rowid AS rowid, v.memoryId AS memoryId, v.blob AS blob FROM memory_vector v " +
            "JOIN memory m ON m.id = v.memoryId WHERE v.spaceId = :spaceId AND v.rowid > :afterRowid AND m.reviewState = 'OK' " +
            "AND m.confidence >= :minConfidence ORDER BY v.rowid LIMIT :limit"
        const val LIVE_PAGE_UNTIL_SQL = "SELECT v.rowid AS rowid, v.memoryId AS memoryId, v.blob AS blob FROM memory_vector v " +
            "JOIN memory m ON m.id = v.memoryId WHERE v.spaceId = :spaceId AND v.rowid > :afterRowid AND m.reviewState = 'OK' " +
            "AND m.confidence >= :minConfidence AND m.createdAt <= :notAfterMs ORDER BY v.rowid LIMIT :limit"
    }
}
