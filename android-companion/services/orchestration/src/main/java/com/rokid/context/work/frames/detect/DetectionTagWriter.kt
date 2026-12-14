package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.room.withTransaction
import com.rokid.context.ai.detect.DetectionTag
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ModelAttribution
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.orchestration.PipelineRecords

/**
 * Writes what the detectors, the plate rule and OCR found in ONE photo as tag memories (structured tags, Phase A, design Revision 7): `memory.type` is the tag type (`OCR_TEXT`, `VEHICLE`, `PERSON`), `memory.tags` holds the
 * lowercase `key:value` tokens a targeted search matches (see `MemoryDao.tagged`), the memory is linked to its frame, and it is written by [PipelineRecords.appendFact], so it is FENCED like every fact derived from a photo:
 * the wipe generation captured BEFORE the photo was read, the frame's tombstone and Forget lock, all checked in the same Room transaction as the insert; Forget, provenance, vectors, FTS, export and the dump API then treat it as
 * any other memory. Write-once: the id is deterministic, so processing the same frame again with the same result replaces the row in place and leaves the others alone; a re-run with a different producer revision is a later,
 * separately designed reconciliation. Nothing here logs text, names or plates.
 */
object DetectionTagWriter {
    /** The producers; `source` is part of the memory id and of the model attribution. */
    const val SOURCE_OCR = "ocr"
    const val SOURCE_DETECTOR = "detector"
    const val SOURCE_FACE = "face"
    /** Ownership results (VERIFIED / PROBABLE plate): a separate producer, so registering a vehicle LATER can still add them to photos whose generic vehicle tag was written earlier (the writer is write-once per source). */
    const val SOURCE_PLATE = "plate"
    /** Named people (v1.4.1), one producer PER PERSON ([faceNameSource]): enrolling someone later can still add their tag to a photo that already holds another person's (the writer is write-once per source). */
    const val SOURCE_FACE_NAME = "facename"
    fun faceNameSource(personId: String) = "$SOURCE_FACE_NAME-$personId"

    /** The id prefix keeps the pipeline convention (`rokid_`, not `rokid_review_`) so the existing sweeps and inventories know the row. */
    fun memoryId(frameId: String, source: String, tag: DetectionTag): String = "rokid_tag_${source}_${frameId}_" + digest(tag.type + "|" + tag.text)

    /** What [addBoxInPlace] did: [UPDATED] a row gained its box, [NOTHING] no row needed one, [FENCED] the photo was forgotten or Delete all ran (nothing to do, not an error), [FAILED] the store refused (try the frame again). */
    enum class Upgrade { UPDATED, NOTHING, FENCED, FAILED }

    /**
     * The upgrade path for name tags written before they carried a face box (v1.12), IN PLACE: the person's rows of this (frame, source) that have no `box:` token get [boxToken] appended to their `tags`; nothing is
     * deleted and the id, text, tier, provenance and attribution stay, so a Moment, a saved answer or an edge that cites the note is untouched. It runs in one Room transaction under the same fence as [write]
     * (wipe [generation], the frame's tombstone, the photo present), so a Forget or Delete all racing it wins; a row removed meanwhile is simply not updated. Idempotent: a row with a box is never changed.
     */
    suspend fun addBoxInPlace(context: Context, frameId: String, source: String, boxToken: String, generation: Long): Upgrade {
        if (com.rokid.context.ai.detect.NormBox.parse(boxToken) == null) return Upgrade.NOTHING
        val g = com.rokid.context.memory.MemoryGraph.get(context)
        val prefix = "rokid_tag_${source}_${frameId}_"
        return try {
            g.db.withTransaction {
                if (g.db.memoryDao().existsFor(frameId, prefix) == 0) return@withTransaction Upgrade.NOTHING
                val old = g.db.memoryDao().forFrames(listOf(frameId), 500).filter { it.id.startsWith(prefix) && it.type == com.rokid.context.ai.detect.DetectionTags.PERSON && com.rokid.context.ai.detect.NormBox.parse(it.tags) == null && it.tags.split(' ').size < 5 }
                if (old.isEmpty()) return@withTransaction Upgrade.NOTHING
                val v = com.rokid.context.provenance.ProvenanceGate.forGraph(g).check(com.rokid.context.model.PayloadSources.stored(listOf(frameId), emptyList()), generation, requirePresent = true)
                if (v is com.rokid.context.provenance.ProvenanceGate.Verdict.Denied) return@withTransaction deniedAs(v)
                var changed = 0
                for (m in old) {
                    val tags = (m.tags + " " + boxToken).trim()
                    changed += g.db.memoryDao().addBoxTag(m.id, tags, com.rokid.context.memory.db.SearchNormalizer.normalize(m.text + " " + tags))
                }
                if (changed > 0) Upgrade.UPDATED else Upgrade.NOTHING
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Upgrade.FAILED }
    }

    /** A refusal is FENCED (Forget / Delete all won) unless the gate could not check at all (a transient read failure): that is FAILED, so the frame is tried again and not given up. */
    internal fun deniedAs(v: com.rokid.context.provenance.ProvenanceGate.Verdict.Denied): Upgrade =
        if (v.reason == com.rokid.context.provenance.ProvenanceGate.Reason.UNCHECKABLE) Upgrade.FAILED else Upgrade.FENCED

    /** 16 hex characters of SHA-256: collision-resistant identity within one frame and source (a 32-bit `hashCode` made "Aa" and "BB" the same memory). */
    private fun digest(s: String): String = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    /**
     * Returns how many NEW tag memories were written (0 when the fence refused: Delete all ran since [generation] was captured, or the frame was forgotten or is gone; existing rows are skipped). Capture [generation] with `MemoryWipe.generation.get()` BEFORE reading the photo.
     * [model]/[modelVersion] name the model that produced the tags (attribution row), never an input.
     */
    suspend fun write(
        context: Context, frameId: String, source: String, tags: List<DetectionTag>, generation: Long,
        model: String, modelVersion: String? = null, createdAt: Long = System.currentTimeMillis(),
        /** Asked INSIDE the write transaction, after Room let it in: false rolls the whole result back (naming switched off, or the person removed, while the write waited). */
        gate: suspend () -> Boolean = { true },
    ): Int {
        val g = com.rokid.context.memory.MemoryGraph.get(context)
        val unique = tags.distinctBy { it.type to it.text }
        if (unique.isEmpty()) return 0
        val prefix = "rokid_tag_${source}_${frameId}_"
        // ONE Room transaction for the whole (frame, source) result, write-once: when any row of this (frame, source) exists the call changes nothing (a retry, a partial earlier run or a competing writer can neither add a
        // conflicting reading nor reset a review flag), and when the fence refuses ANY tag the whole result rolls back, so a half result is never stored.
        var existing = false
        val written = try {
            g.db.withTransaction {
                if (g.db.memoryDao().existsFor(frameId, prefix) > 0) return@withTransaction EXISTING
                if (!gate()) throw Refused()
                for (tag in unique) {
                    val ok = PipelineRecords.appendFact(
                        context = context, id = memoryId(frameId, source, tag), frameId = frameId, text = tag.text, type = tag.type,
                        tags = tag.tags.split(' ').filter { it.isNotBlank() }, confidence = tag.confidence,
                        tier = if (tag.highTier) MemoryTier.MEDIUM else MemoryTier.SHORT, reviewState = ReviewState.OK, createdAt = createdAt,
                        generation = generation, derived = false, fenceFrameIds = listOf(frameId), imageDelivered = false, // a detection tag never counts as DESCRIBING its photo: only a caption does (a count of people must not make an uncaptioned photo eligible for expiry)

                        attribution = ModelAttribution.of(model, modelVersion = modelVersion), requirePhotoPresent = true,
                    )
                    if (!ok) throw Refused()
                }
                unique.size
            }.let { if (it == EXISTING) { existing = true; 0 } else it }
        } catch (_: Refused) { 0 }
        // a Moment built before these tags existed (yesterday's parking photo) must pick them up: the same request a committed frame makes (cadence alone only covers the last hour)
        // A Moment rebuild is requested only for a RECENT frame (the cadence window: the Moment is still being built, its photo cannot have expired). An old Moment is never rebuilt from here: the builder removes a stored Moment
        // that resolves nothing (a photo expired meanwhile), so its tags stay findable as memories and join the Moment on its next natural rebuild.
        if (written > 0 || existing) {
            val frame = g.db.frameDao().byIds(listOf(frameId)).firstOrNull()
            val captured = g.db.frameMetaDao().get(frameId)?.capturedAtMs
            if (frame != null && captured != null && System.currentTimeMillis() - frame.ts < RECENT_MS) com.rokid.context.canvas.moment.MomentTriggers.get(context).onFrameCommitted(frame.ts, captured)
        }
        return written
    }

    private class Refused : RuntimeException()
    private const val EXISTING = -1
    private const val RECENT_MS = 2L * 3600 * 1000
}
