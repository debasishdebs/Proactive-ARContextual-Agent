package com.rokid.context.phone.vision

import com.rokid.context.ai.budget.BudgetRefused
import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.budget.ModelBudgets
import com.rokid.context.core.model.vision.CaptionRefusal
import com.rokid.context.core.model.vision.CaptionRefused
import com.rokid.context.core.model.vision.OfflineCaptioner

/** The offline captioner under the shared model budget: each caption holds a lease for its native work; a refusal by the budget is [CaptionRefusal.BUSY] (nothing ran). */
class BudgetedCaptioner(
    private val inner: OfflineCaptioner,
    private val budget: ModelBudget = ModelBudgets.shared,
    private val model: ModelBudgets.Named = ModelBudgets.Named("smolvlm2-captioner", heavy = true, estimatedBytes = 900_000_000L) { inner.release() },
) : OfflineCaptioner {
    override suspend fun caption(jpegPath: String): Result<String> =
        try { budget.lease(model) { inner.caption(jpegPath) } } catch (e: BudgetRefused) { Result.failure(CaptionRefused(CaptionRefusal.BUSY)) }

    override suspend fun release() { inner.release() }
}
