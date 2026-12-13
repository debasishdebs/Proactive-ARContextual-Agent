package com.rokid.context.ai.embed.siglip

import com.rokid.context.ai.budget.BudgetedModel
import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.budget.ModelBudgets
import com.rokid.context.memory.ImageTextEmbedder

/**
 * The SigLIP 2 photo space under the shared model budget. Every native run holds a lease, so the two towers (both heavy: one at a time, beside nothing else heavy) never load together and an idle tower is unloaded:
 *  - vision (about 400 MB at a batch of 8): leased per call, kept until the budget's idle sweep, so a run of batches loads it once;
 *  - text (about 620 MB, the heavy one): created at the first query, released right after it (inside the lease), and [beforeText] runs first so the Nomic text session is freed before this tower loads: the
 *    two text towers are never resident together. A question that needs both encodes one, releases it, then the other (the Ask path awaits its memory-text search before the photo search).
 * A refused lease ([com.rokid.context.ai.budget.BudgetRefused]) or any tower failure reaches the caller, who treats it as "no score".
 */
class BudgetedSigLip(
    private val inner: SigLipTowers,
    private val budget: ModelBudget = ModelBudgets.shared,
    /** Runs inside the text lease, before the text tower loads: frees the other text embedder. */
    private val beforeText: suspend () -> Unit = {},
    val visionModel: BudgetedModel = ModelBudgets.Named(VISION_NAME, heavy = true, estimatedBytes = VISION_BYTES) { inner.releaseVision() },
    val textModel: BudgetedModel = ModelBudgets.Named(TEXT_NAME, heavy = true, estimatedBytes = TEXT_BYTES) { inner.releaseText() },
) : ImageTextEmbedder {
    override val spaceId: String get() = inner.spaceId
    override val dim: Int get() = inner.dim

    override suspend fun embedImage(bytes: ByteArray): FloatArray = embedImages(listOf(bytes)).single()

    /** One lease for the whole batch (one ORT run per photo inside). */
    suspend fun embedImages(images: List<ByteArray>): List<FloatArray> = budget.lease(visionModel) { inner.embedImages(images) }

    override suspend fun embedText(text: String): FloatArray = embedTexts(listOf(text)).single()

    override suspend fun embedTexts(texts: List<String>): List<FloatArray> = budget.lease(textModel) {
        beforeText()
        try { inner.embedTexts(texts) } finally { inner.releaseText() }
    }

    /** Frees the vision tower now (the end of an index run); the text tower is never freed from outside its own lease. */
    fun releaseVision() = inner.releaseVision()

    /** Frees both towers (a model switch, Delete all). */
    fun release() { inner.releaseVision(); inner.releaseText() }

    companion object {
        const val VISION_NAME = "siglip2-vision"
        const val TEXT_NAME = "siglip2-text"
        /** Measured on a Mac (design 2026-12-13): vision about 200 MB loaded, 390 MB peak per batch of 8; text 420 to 615 MB loaded. The phone numbers are not measured yet. */
        const val VISION_BYTES = 400_000_000L
        const val TEXT_BYTES = 620_000_000L
    }
}
