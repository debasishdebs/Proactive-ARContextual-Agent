package com.rokid.context.ai.embed.siglip

import com.rokid.context.ai.budget.BudgetedModel
import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.budget.ModelBudgets
import com.rokid.context.memory.ImageTextEmbedder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The SigLIP 2 photo space under the shared model budget, which COUNTS both towers as resident while they are loaded (a lease marks the model resident; it stays until the budget unloads it):
 *  - vision (about 400 MB at a batch of 8): resident while capture runs, unloaded after [VISION_IDLE_MS] (10 min) without work. Capture is almost continuous, so it is normally loaded;
 *  - text (about 620 MB, the heavy one): created at the first photo question (or by [warm]), unloaded [TEXT_IDLE_MS] (60 s) after its last use.
 * Both are light budget models (the budget counts their bytes; an idle one is evicted to make room for a heavy lease such as an offline VLM before that lease is refused, and a tower that is running is never evicted).
 * A refused lease ([com.rokid.context.ai.budget.BudgetRefused]) or any tower failure reaches the caller, who treats it as "no score".
 */
class BudgetedSigLip(
    private val inner: SigLipTowers,
    private val budget: ModelBudget = ModelBudgets.shared,
    val visionModel: BudgetedModel = ModelBudgets.Named(VISION_NAME, heavy = false, estimatedBytes = VISION_BYTES, idleMs = VISION_IDLE_MS) { inner.releaseVision() },
    val textModel: BudgetedModel = ModelBudgets.Named(TEXT_NAME, heavy = false, estimatedBytes = TEXT_BYTES, idleMs = TEXT_IDLE_MS) { inner.releaseText() },
) : ImageTextEmbedder {
    override val spaceId: String get() = inner.spaceId
    override val dim: Int get() = inner.dim

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var warming: Deferred<Unit>? = null
    @Volatile private var retired = false

    override suspend fun embedImage(bytes: ByteArray): FloatArray = embedImages(listOf(bytes)).single()

    /** One lease for the whole batch (one ORT run per photo inside). */
    suspend fun embedImages(images: List<ByteArray>): List<FloatArray> = budget.lease(visionModel.also { check(!retired) { RETIRED } }, { check(!retired) { RETIRED } }) { check(!retired) { RETIRED }; inner.embedImages(images) }   // checked again once the lease is held: a request queued behind the budget must not load a tower retired meanwhile

    override suspend fun embedText(text: String): FloatArray = embedTexts(listOf(text)).single()

    override suspend fun embedTexts(texts: List<String>): List<FloatArray> = budget.lease(textModel.also { check(!retired) { RETIRED } }, { check(!retired) { RETIRED } }) { check(!retired) { RETIRED }; inner.embedTexts(texts) }

    /** Starts loading the text tower in the background (the Ask box was opened or typed in), through the same lease. A warm-up already running is not started twice; any failure is dropped. */
    fun warm() {
        if (warming?.isActive == true) return
        warming = scope.async { try { embedTexts(listOf(WARM_TEXT)); Unit } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { Unit } }
    }

    /** True while a [warm] is still loading the tower. */
    fun warmingNow(): Boolean = warming?.isActive == true

    /** Waits for a warm-up in flight, at most [timeoutMs]; returns at once when none is running. */
    suspend fun awaitWarm(timeoutMs: Long) { warming?.takeIf { it.isActive }?.let { withTimeoutOrNull(timeoutMs) { it.await() } } }

    /**
     * The photo model was switched away from SigLIP 2: no new work starts (it throws), a tower in use is unloaded when its lease ends (a running batch completes on a live session), an idle one now. The budget does
     * the unloading, so nothing is closed under a running call. The returned job ends when both are unloaded.
     */
    fun retire(): kotlinx.coroutines.Job {
        retired = true; warming?.cancel()
        return scope.launch { budget.unloadWhenIdle(visionModel); budget.unloadWhenIdle(textModel) }
    }

    companion object {
        const val VISION_NAME = "siglip2-vision"
        const val TEXT_NAME = "siglip2-text"
        /** Measured on a Mac (design 2026-12-13): vision about 200 MB loaded, 390 MB peak per batch of 8; text 420 to 615 MB loaded. The phone numbers are not measured yet. */
        const val VISION_BYTES = 400_000_000L
        const val TEXT_BYTES = 620_000_000L
        const val VISION_IDLE_MS = 10 * 60_000L
        const val TEXT_IDLE_MS = 60_000L
        private const val WARM_TEXT = "a"
        private const val RETIRED = "photo search moved to another model"
    }
}
