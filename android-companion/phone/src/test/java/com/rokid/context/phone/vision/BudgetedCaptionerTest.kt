package com.rokid.context.phone.vision

import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.budget.ModelBudgets
import com.rokid.context.core.model.vision.CaptionRefusal
import com.rokid.context.core.model.vision.CaptionRefused
import com.rokid.context.core.model.vision.OfflineCaptioner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetedCaptionerTest {
    private class Inner : OfflineCaptioner {
        var calls = 0; var releases = 0
        override suspend fun caption(jpegPath: String): Result<String> { calls++; return Result.success("a fort") }
        override suspend fun release() { releases++ }
    }

    @Test fun aCaptionRunsUnderALeaseAndBudgetUnloadReleasesTheInnerModel() = runBlocking {
        val inner = Inner(); val budget = ModelBudget(System::currentTimeMillis, 0, 1_500_000_000L)
        val c = BudgetedCaptioner(inner, budget, ModelBudgets.Named("cap", true, 900_000_000L) { inner.release() })
        assertEquals("a fort", c.caption("/x.jpg").getOrNull())
        budget.trim(); assertEquals("the budget unload released the model", 1, inner.releases)
    }

    @Test fun aBusyBudgetRefusesWithBusyAndNothingRuns() = runBlocking {
        val inner = Inner(); val budget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L, waitTimeoutMs = 200)
        val other = ModelBudgets.Named("other", true, 600_000_000L)
        val hold = CompletableDeferred<Unit>()
        val j = launch(Dispatchers.Default) { budget.lease(other) { hold.await() } }
        Thread.sleep(100)
        val c = BudgetedCaptioner(inner, budget, ModelBudgets.Named("cap", true, 900_000_000L))
        val e = c.caption("/x.jpg").exceptionOrNull()
        assertTrue(e is CaptionRefused); assertEquals(CaptionRefusal.BUSY, (e as CaptionRefused).reason); assertEquals(0, inner.calls)
        hold.complete(Unit); j.join()
    }
}
