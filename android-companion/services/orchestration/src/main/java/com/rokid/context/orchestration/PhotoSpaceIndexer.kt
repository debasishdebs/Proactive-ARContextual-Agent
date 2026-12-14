package com.rokid.context.orchestration

import com.rokid.context.core.log.PcLog
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.ImageDecodeException
import com.rokid.context.memory.db.ImagePut
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield

/**
 * Fills the photo-search space (SigLIP 2) with a vector for every stored photo, newest first: the photos taken since the last run (new photos) and, behind them, the old library (re-embedding in the
 * BACKGROUND). The work list is "stored photos with no vector in [spaceId]" ([EmbeddingSpaces.missingPhotoImages]), so the cursor IS the database: a run that stops (power rule, budget, process death) resumes at the next
 * photo without anything to persist, and a photo is never embedded twice. Vectors go into `frame_vector` under [spaceId] (the SigLIP fingerprint, no `embedding_space` row), so Forget and Delete all, which delete by photo,
 * remove them like the Nomic ones. The old (Nomic) vectors are never touched here and the two spaces are never compared.
 *
 * Each batch asks [bulkAllowed] first (charging or battery above the gate, thermal, power save: the same gate as the other background workers); one run does at most [maxPerRun] photos, in batches of [batch].
 * A photo is marked `unembeddable` only for a definite failure (it will not decode, or it could not be read on [IndexMaintenance.UNREADABLE_MARK_AFTER] attempts spaced apart); a model, budget or runtime failure
 * propagates and marks nothing. Counts only in the log, never a photo, path or caption.
 */
class PhotoSpaceIndexer(
    private val spaces: EmbeddingSpaces,
    private val spaceId: String,
    private val dims: Int,
    /** One lease and one ORT run per photo for a batch ([com.rokid.context.ai.embed.siglip.BudgetedSigLip.embedImages]). */
    private val embed: suspend (List<ByteArray>) -> List<FloatArray>,
    private val photos: suspend (List<String>) -> Map<String, PhotoRead>,
    private val bulkAllowed: () -> Boolean = { true },
    /** True once a Delete all, a pause or the end of the process asks the run to stop (checked before every batch). */
    private val stopped: () -> Boolean = { false },
    private val readAttempts: ReadAttempts = InMemoryReadAttempts(),
    private val now: () -> Long = System::currentTimeMillis,
    private val batch: Int = 8,
    private val maxPerRun: Int = 160,
) {
    /** DONE: nothing left to embed (photos skipped this run wait for the next one). MORE: the run's quota ended with photos left. PAUSED: a power rule or a stop closed the gate with photos left. */
    enum class Outcome { DONE, MORE, PAUSED }

    suspend fun run(): Outcome {
        var budget = maxPerRun
        val skip = HashSet<String>() // skipped this run: not re-listed, or they would starve the photos behind them
        var stored = 0
        while (budget > 0) {
            if (stopped() || !bulkAllowed()) { log(stored, "paused"); return Outcome.PAUSED }
            val want = minOf(batch, budget)
            val ids = nextIds(want, skip)
            if (ids.isEmpty()) { log(stored, "done"); return Outcome.DONE }
            yield()
            budget -= ids.size
            val reads = photos(ids)
            val readable = ids.filter { reads[it] is PhotoRead.Bytes }
            val vectors = HashMap<String, FloatArray>()
            val toMark = ArrayList<String>()
            val unreadableMark = HashSet<String>() // marked for failing to READ (maybe transient), not for failing to decode
            if (readable.isNotEmpty()) {
                val batchVectors = try { embed(readable.map { (reads.getValue(it) as PhotoRead.Bytes).data }) } catch (c: CancellationException) { throw c } catch (_: ImageDecodeException) { null }
                if (batchVectors != null && batchVectors.size == readable.size) readable.zip(batchVectors).forEach { (id, v) -> vectors[id] = v }
                else for (id in readable) { // one photo in the batch would not decode, or the count was wrong: each photo on its own tells which
                    val one = try { embed(listOf((reads.getValue(id) as PhotoRead.Bytes).data)).singleOrNull() } catch (c: CancellationException) { throw c } catch (_: ImageDecodeException) { toMark += id; continue }
                    if (one != null) vectors[id] = one
                }
            }
            for (id in ids) {
                val v = vectors[id]
                if (v == null) {
                    when (reads[id]) {
                        is PhotoRead.Bytes -> if (id !in toMark) skip += id
                        else -> if (readAttempts.record(id, now()) >= IndexMaintenance.UNREADABLE_MARK_AFTER) { unreadableMark += id; toMark += id } else skip += id
                    }
                    continue
                }
                when (spaces.putPhotoSpaceImage(id, spaceId, v, dims)) {
                    ImagePut.STORED -> { stored++; readAttempts.forget(id) }
                    ImagePut.WIDTH_MISMATCH -> skip += id // never stored, never marked
                    ImagePut.DROPPED -> Unit // forgotten or expired meanwhile: nothing to write
                }
            }
            toMark.forEach { spaces.markUnembeddable(it, keepValidSpace = it in unreadableMark); if (it !in unreadableMark) readAttempts.forget(it) } // an unreadable photo that kept its pointer (it holds a vector elsewhere) keeps its attempts: they back it off   // a read failure never overwrites the pointer to a space that holds a valid vector
        }
        log(stored, "quota")
        return if (nextIds(1, skip).isNotEmpty()) Outcome.MORE else Outcome.DONE
    }

    /** The next [want] photos to embed: not skipped this run and not backed off after failed reads (a persistently unreadable photo must not take every run's quota; it joins [skip], which costs no budget). */
    private suspend fun nextIds(want: Int, skip: MutableSet<String>): List<String> {
        var limit = want + skip.size
        while (true) {
            val listed = spaces.missingPhotoImages(spaceId, limit)
            val ids = ArrayList<String>()
            for (id in listed) {
                if (id in skip) continue
                if (readAttempts.blocked(id, now())) { skip += id; continue }
                ids += id
                if (ids.size == want) return ids
            }
            if (listed.size < limit) return ids   // the list ended
            limit = want + skip.size
        }
    }

    private fun log(stored: Int, why: String) = PcLog.i(TAG, "photo space run: $stored stored ($why)")

    private companion object { const val TAG = "PhotoSpaceIndexer" }
}
