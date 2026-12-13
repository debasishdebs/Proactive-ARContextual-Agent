package com.rokid.context.work.frames.scene

import com.rokid.context.ai.embed.siglip.BudgetedSigLip

/**
 * The image space PHOTO SEARCH reads (words to photos, Ask's image gate, the nudge's photo query): SigLIP 2 while it is the active photo-search model ([siglip] non-null), else [inner], the text space's own
 * image tower (Nomic), exactly as before. The question is encoded by the same space's text tower, and only that space is scanned, so scores of two spaces are never compared. Writes (scene routing, queue
 * maintenance) keep [inner]'s targets: SigLIP vectors are written only by the photo-space indexer.
 */
class PhotoSearchSpaces(private val inner: ImageSpaces, private val siglip: () -> BudgetedSigLip?) : ImageSpaces {
    override suspend fun targets(): List<ImageSpaceTarget> = siglip()?.let { listOf(target(it)) } ?: inner.targets()

    override suspend fun targetsForWrite(): List<ImageSpaceTarget> = inner.targetsForWrite()

    companion object {
        /** The id the SigLIP vectors are stored under in `frame_vector` is the space fingerprint itself (it is not an `embedding_space` row). */
        fun target(s: BudgetedSigLip) = ImageSpaceTarget(s.spaceId, s.spaceId, s.dim, s::embedImages, s::embedText, active = true, embedQueriesFull = s::embedTexts)
    }
}
