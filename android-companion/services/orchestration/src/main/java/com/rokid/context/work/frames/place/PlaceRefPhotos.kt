package com.rokid.context.work.frames.place

import android.content.Context
import com.rokid.context.memory.ImageTextEmbedder
import com.rokid.context.memory.place.PlacePack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Why one run of [PlacePhotoEmbedder] ended. Only the last two are final for now; the others are waits (the work is resumable: the rows are the state). */
enum class EmbedEnd { DONE, OFF, HOT, NO_SPACE }

/**
 * B2 (design 4.3, owner D4): embeds the stored thumbnails of seeded places with the SAME image embedder and vector space the Moments use (the ACTIVE space), one image at a time, in batches of [batch] with a short pause.
 * Gates, asked before EVERY image: the Developer switch [enabled] and [coolEnough] (thermal below MODERATE). No charging rule: it runs right after the photos are downloaded and resumes later when the phone has cooled down.
 * Resumable: the queue is [PlacePack.needsEmbed] (a thumbnail without a vector of the active space), so a vector-space change re-embeds from the STORED thumbnail, and a place whose vector is not ready simply has no WEB reference (the matcher copes).
 * Nothing here is logged except counts (see the worker); the picture and the vector never leave the phone.
 */
class PlacePhotoEmbedder(
    private val pack: PlacePack,
    private val embedder: suspend () -> ImageTextEmbedder?,
    private val coolEnough: () -> Boolean,
    private val enabled: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val batch: Int = BATCH,
    private val batchPauseMs: Long = BATCH_PAUSE_MS,
    /** D7c: the physical image space of the moment of a write (resolved under the place write lock); a worker that started before a re-key then still stores under the current key. */
    private val currentSpace: (suspend () -> String?)? = null,
) {
    var embedded = 0; private set
    var failed = 0; private set

    suspend fun run(): EmbedEnd {
        var e = embedder() ?: return EmbedEnd.NO_SPACE
        val bad = HashSet<String>()
        var inBatch = 0
        while (true) {
            gate()?.let { return it }
            // Codex P2-1: a respec during the run moves the physical fingerprint; a vector written under the old key is normalised to the new one, so the old-key queue would list the same thumbnail again for ever. Re-resolve the target; if it is not the current space yet, wait (the next run resolves it).
            val cur = currentSpace?.invoke()
            if (cur != null && cur != e.spaceId) {
                val n = embedder() ?: return EmbedEnd.NO_SPACE
                if (n.spaceId != cur) return EmbedEnd.NO_SPACE
                e = n; bad.clear()
            }
            val ids = pack.needsEmbed(e.spaceId, batch + bad.size).filter { it !in bad }.take(1)
            if (ids.isEmpty()) return EmbedEnd.DONE
            val row = pack.imagesOf(ids).firstOrNull()
            val jpeg = row?.jpeg
            if (jpeg == null) { bad += ids[0]; continue }
            try {
                val v = e.embedImage(jpeg)
                if (v.isEmpty() || v.size != e.dim || v.any { it.isNaN() }) { bad += ids[0]; failed++ }
                else if (pack.markEmbedded(ids[0], e.spaceId, v, VEC_VERSION, clock(), currentSpace)) embedded++ else bad += ids[0]
            } catch (c: CancellationException) { throw c
            } catch (x: Exception) { bad += ids[0]; failed++ }
            if (++inBatch >= batch) { inBatch = 0; pause(batchPauseMs) }
        }
    }

    private fun gate(): EmbedEnd? = when {
        !enabled() -> EmbedEnd.OFF
        !coolEnough() -> EmbedEnd.HOT
        else -> null
    }

    companion object {
        const val BATCH = 25
        const val BATCH_PAUSE_MS = 2_000L
        /** The stored `vecVersion` of a place photo vector. */
        const val VEC_VERSION = 1
    }
}

/** The glue the workers use: the active image space's name and embedder, and the two phone facts. */
object PlaceRefPhotos {
    private fun spaces(app: Context) = com.rokid.context.work.frames.scene.SpaceImageSpaces(com.rokid.context.memory.MemoryGraph.get(app).spaces, com.rokid.context.ai.AiGraph.get(app).embedders)

    /** The ACTIVE image space's id as the matcher reads it (the fingerprint), or null while none is ready. */
    suspend fun activeSpace(app: Context): String? = runCatching { spaces(app).targets().firstOrNull { it.active }?.fingerprint }.getOrNull()

    /**
     * D7c (Codex P1-3): the PHYSICAL identity of the active image space for queue maintenance (fetch and embed queues, the re-key): it does not depend on whether semantic search is suspended, so a suspension never makes
     * the fetcher treat vectors that are compatible as "of another space" (and refetch over them).
     */
    suspend fun physicalSpace(app: Context): String? = runCatching { spaces(app).targetsForWrite().firstOrNull { it.active }?.fingerprint }.getOrNull()

    /**
     * Moves the stored reference-photo vectors of a text-engine change to the active fingerprint (same vision half; idempotent). Called after the respec commit and at the start of every place worker, so a death between
     * the commit and this call is repaired by the next worker. Never throws.
     */
    suspend fun rekey(app: Context, pack: PlacePack): Int = runCatching {
        val active = physicalSpace(app) ?: return@runCatching 0
        if (!active.startsWith("nomic-embed-text-v1.5|")) return@runCatching 0
        val vision = active.substringAfter('+', "")
        if (vision.isEmpty()) 0 else pack.rekeyImages(active, vision)
    }.getOrDefault(0)

    /**
     * The embedder of the reference-photo QUEUE ([PlacePhotoEmbedder] only embeds IMAGES): a WRITE path, so it uses the write targets and keeps filling place photo vectors while semantic search is suspended
     * (D7c). Every place READ goes through [com.rokid.context.work.frames.scene.ImageSpaces.targets], which is empty during the suspension.
     */
    suspend fun embedder(app: Context): ImageTextEmbedder? = runCatching { spaces(app).targetsForWrite().firstOrNull { it.active }?.let { ImageSpaceTargetImageText(it) } }.getOrNull()

    /** Thermal status below MODERATE (the Moments' own rule for image vectors, [com.rokid.context.work.budget.BackgroundWork.IMAGE_VECTORS]). */
    fun coolEnough(app: Context): Boolean = runCatching { com.rokid.context.work.frames.KeyframeGraph.get(app).power.mayRunBackground(com.rokid.context.work.budget.BackgroundWork.IMAGE_VECTORS) }.getOrDefault(false)

    fun embedder(app: Context, pack: PlacePack) = PlacePhotoEmbedder(
        pack, { embedder(app) }, { coolEnough(app) }, { com.rokid.context.orchestration.forget.DeveloperFlags.placeRefPhotos(app) },
        currentSpace = { physicalSpace(app) },
    )
}
