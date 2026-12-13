package com.rokid.context.orchestration

import android.content.Context
import com.rokid.context.ai.embed.siglip.PhotoSearch
import com.rokid.context.ai.embed.siglip.PhotoSearchChoice
import com.rokid.context.ai.embed.siglip.SigLipBundle
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.MemoryGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What the Local models page shows and does for the "Photo search model" row (route-fed: the page never reads prefs or files itself). [selected] is the choice shown; [effective] is what photo search really uses
 * (SigLIP 2 only with all three files verified). [indexed] of [total] stored photos have a SigLIP 2 vector (0 of 0 while SigLIP 2 is not in use). [canFreeOld]: SigLIP 2 covers every stored photo, so the old Nomic photo
 * vectors of photos older than [PhotoSearchControl.FREE_AFTER_DAYS] days can be freed.
 */
data class PhotoSearchState(
    val selected: PhotoSearchChoice,
    val effective: PhotoSearchChoice,
    val filesPresent: Boolean,
    val filesVerified: Boolean,
    val indexed: Int = 0,
    val total: Int = 0,
    val canFreeOld: Boolean = false,
    /** False only for [None] (no photo-search control wired, or its state could not be read): the page then shows no row. */
    val available: Boolean = true,
) {
    /** "Photo index: N of M with SigLIP 2" while SigLIP 2 is in use, else null. */
    fun progressLine(): String? = if (effective == PhotoSearchChoice.SIGLIP2) "Photo index: ${"%,d".format(java.util.Locale.US, indexed)} of ${"%,d".format(java.util.Locale.US, total)} with SigLIP 2" else null

    companion object { val None = PhotoSearchState(PhotoSearchChoice.NOMIC, PhotoSearchChoice.NOMIC, filesPresent = false, filesVerified = false, available = false) }
}

interface PhotoSearchControl {
    suspend fun state(): PhotoSearchState
    /** Stores the choice and wakes the index; false when SigLIP 2 was asked for without its verified files (nothing changes). */
    suspend fun choose(choice: PhotoSearchChoice): Boolean
    /** Frees the old photo vectors SigLIP 2 already covers; returns how many rows went (0 when it is not allowed yet). */
    suspend fun freeOld(): Int

    object None : PhotoSearchControl {
        override suspend fun state() = PhotoSearchState.None
        override suspend fun choose(choice: PhotoSearchChoice) = false
        override suspend fun freeOld() = 0
    }

    companion object { const val FREE_AFTER_DAYS = 14 }
}

class AppPhotoSearchControl(
    private val app: Context,
    /** Wakes the photo index after a switch to SigLIP 2. */
    private val wake: () -> Unit = { PhotoSpaceWorker.enqueue(app) },
) : PhotoSearchControl {
    private val search get() = PhotoSearch.get(app)
    private val spaces: EmbeddingSpaces get() = MemoryGraph.get(app).spaces

    override suspend fun state(): PhotoSearchState = withContext(Dispatchers.IO) {
        val model = search.model
        val verified = model.verifyNow()
        val p = model.presence()
        val effective = model.effective()
        val cov = if (effective == PhotoSearchChoice.SIGLIP2) spaces.imageCoverage(SigLipBundle.PHOTO_SPACE_ID) else null
        PhotoSearchState(model.selected(), effective, p.vision && p.text && p.tokenizer, verified, cov?.have ?: 0, cov?.eligible ?: 0, canFreeOld = cov != null && cov.eligible > 0 && cov.complete)
    }

    override suspend fun choose(choice: PhotoSearchChoice): Boolean = withContext(Dispatchers.IO) {
        if (choice == PhotoSearchChoice.SIGLIP2 && !search.model.verifyNow()) return@withContext false
        search.model.set(choice)
        if (choice == PhotoSearchChoice.NOMIC) search.drop()
        else runCatching { wake() }
        true
    }

    override suspend fun freeOld(): Int = withContext(Dispatchers.IO) {
        val s = state()
        if (!s.canFreeOld) return@withContext 0
        val old = spaces.queryable()?.id ?: return@withContext 0
        spaces.freeCoveredImages(old, SigLipBundle.PHOTO_SPACE_ID, System.currentTimeMillis() - PhotoSearchControl.FREE_AFTER_DAYS * 86_400_000L)
    }
}
