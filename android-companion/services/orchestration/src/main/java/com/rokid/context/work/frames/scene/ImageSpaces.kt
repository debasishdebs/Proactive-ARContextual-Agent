package com.rokid.context.work.frames.scene

import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.Modality
import com.rokid.context.memory.SpaceEmbedderProvider
import com.rokid.context.memory.db.EmbeddingSpaceEntity
import kotlinx.coroutines.CancellationException
import com.rokid.context.orchestration.IndexConfigException

/**
 * A space that can hold image vectors: the ACTIVE one, plus the BUILDING one during a re-index (both are written; only the
 * [active] one is read for routing). [imageDims] is the stored image vector width, as the embedder declares it.
 */
class ImageSpaceTarget(
    val spaceId: String,
    val fingerprint: String,
    val imageDims: Int,
    val embedImages: suspend (List<ByteArray>) -> List<FloatArray>,
    val embedQueryFull: suspend (String) -> FloatArray,
    val active: Boolean = true,
    /** Several query texts in one call (Place Guide shadow scoring); defaults to one [embedQueryFull] per text. */
    val embedQueriesFull: suspend (List<String>) -> List<FloatArray> = { ts -> ts.map { embedQueryFull(it) } },
)

/** The spaces to write image vectors into, [active?, building?]; only spaces whose embedder has [Modality.IMAGE]. */
fun interface ImageSpaces {
    suspend fun targets(): List<ImageSpaceTarget>

    /**
     * D7c: the spaces image vectors are WRITTEN into and whose physical identity queue maintenance (place photo re-key, fetch and embed queues) needs. Equal to [targets] today; while semantic search is suspended
     * during the text re-embedding, [targets] (the READ targets) will return no active space but this keeps answering, so writes and queue maintenance never lose the physical identity.
     */
    suspend fun targetsForWrite(): List<ImageSpaceTarget> = targets()
}

/** Real one: [EmbeddingSpaces.queryable]/[EmbeddingSpaces.building] with [SpaceEmbedderProvider.forSpace]; the width is probed once per space. */
class SpaceImageSpaces(private val spaces: EmbeddingSpaces, private val provider: SpaceEmbedderProvider) : ImageSpaces {
    /** The READ targets: none while the text vectors are being rebuilt (D7c: ALL semantic search is off); never an in-flight caller's old embedder either, since every caller asks again per call. */
    override suspend fun targets(): List<ImageSpaceTarget> = if (spaces.searchSuspended()) emptyList() else targetsForWrite()

    /** The WRITE targets (image vectors of photos captured meanwhile, scene admission, queue maintenance): unaffected by the suspension; the vision half of the space does not change. */
    override suspend fun targetsForWrite(): List<ImageSpaceTarget> =
        listOfNotNull(target(spaces.queryable(), active = true), target(spaces.building(), active = false))

    private suspend fun target(space: EmbeddingSpaceEntity?, active: Boolean): ImageSpaceTarget? {
        space ?: return null
        val e = try { provider.forSpace(space) } catch (c: CancellationException) { throw c } catch (_: Exception) { null } ?: return null
        if (Modality.IMAGE !in e.modalities) return null
        // One width source: what the embedder declares. No probe and no text-width fallback (the text dim can be shorter than the image width).
        val d = e.imageDims ?: throw IndexConfigException("image embedder must declare imageDims")
        // D7c (Codex P2 "gate live callers"): a text embedded through a target captured BEFORE a respec commit is dropped, never scored against the new rows: the flag is re-read after the inference.
        val query: suspend (String) -> FloatArray = { t -> e.embedQueryFull(t).also { if (spaces.searchSuspended()) throw SearchSuspendedException() } }
        val queries: suspend (List<String>) -> List<FloatArray> = { ts -> e.embedQueriesFull(ts).also { if (spaces.searchSuspended()) throw SearchSuspendedException() } }
        return ImageSpaceTarget(space.id, space.fingerprint, d, e::embedImages, query, active, queries)
    }
}

/** A text embedded for a semantic read finished while the text vectors were being rebuilt (D7c): the result is not used. Callers treat it like any embed failure ("no score"). */
class SearchSuspendedException : RuntimeException("semantic search is suspended")
