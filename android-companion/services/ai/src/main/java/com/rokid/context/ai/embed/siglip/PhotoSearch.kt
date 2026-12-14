package com.rokid.context.ai.embed.siglip

import android.content.Context
import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.budget.ModelBudgets
import java.io.File

/**
 * The photo-search space of this process: which model is active ([PhotoSearchModel]) and, when it is SigLIP 2, the budgeted embedder over the three files. Photo vectors and the question's image search
 * both go through [active]; null means "Nomic, exactly as before". The embedder is opened once per set of files and dropped when they change.
 */
class PhotoSearch(
    val model: PhotoSearchModel,
    private val modelsDir: () -> File,
    private val budget: ModelBudget = ModelBudgets.shared,
    private val open: (File) -> SigLipTowers? = SigLipBundle::open,
) {
    private var cached: Pair<File, BudgetedSigLip>? = null

    /** The SigLIP photo space while it is the effective choice, else null (Nomic). Cheap: no hashing, no model load. */
    @Synchronized fun active(): BudgetedSigLip? {
        if (model.effective() != PhotoSearchChoice.SIGLIP2) { dropLocked(); return null }
        val dir = modelsDir()
        cached?.takeIf { it.first == dir }?.let { return it.second }
        dropLocked()
        val towers = open(dir) ?: return null
        return BudgetedSigLip(towers, budget).also { cached = dir to it }
    }

    /** Starts loading the SigLIP text tower in the background so the first photo question does not pay for it. No-op while Nomic is the choice or the files are absent. */
    fun warm() { active()?.warm() }

    /** True while a warm-up is still loading the text tower: the first image search then waits for it ([com.rokid.context.ai.embed.siglip.PhotoSearch]'s caller picks the longer budget). */
    fun warmingNow(): Boolean = active()?.warmingNow() == true

    fun activeSpaceId(): String? = active()?.spaceId

    /** Frees the towers and forgets the embedder (a switch to Nomic, Delete all, a changed file). */
    @Synchronized fun drop() = dropLocked()

    private fun dropLocked() { cached?.second?.release(); cached = null }

    companion object {
        @Volatile private var instance: PhotoSearch? = null
        fun get(context: Context): PhotoSearch = instance ?: synchronized(this) {
            instance ?: run {
                val app = context.applicationContext
                val dir = { File(app.filesDir, "models") }
                PhotoSearch(PhotoSearchModel(PrefsPhotoSearchStore(app), dir), dir)
            }.also { instance = it }
        }
        fun resetForTests(search: PhotoSearch?) { synchronized(this) { instance = search } }
    }
}
