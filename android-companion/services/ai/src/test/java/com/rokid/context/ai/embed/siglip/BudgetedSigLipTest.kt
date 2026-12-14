package com.rokid.context.ai.embed.siglip

import com.rokid.context.ai.budget.BudgetRefused
import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.budget.ModelBudgets
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The SigLIP 2 towers and the Nomic text session as the shared model budget COUNTS them: resident from their first use, vision kept 10 minutes, text 60 s, an idle one evicted for a heavy lease (an offline VLM),
 * a running one never evicted, and the text tower warmed in the background.
 */
class BudgetedSigLipTest {
    private class Towers(val log: MutableList<String>, var textDelayMs: Long = 0) : SigLipTowers {
        override val spaceId = "fake-space"; override val dim = 4
        var visionLoaded = false; var textLoaded = false
        override suspend fun embedImage(bytes: ByteArray) = embedImages(listOf(bytes)).single()
        override suspend fun embedImages(images: List<ByteArray>): List<FloatArray> { visionLoaded = true; log += "vision.run"; return images.map { FloatArray(4) { 1f } } }
        override suspend fun embedText(text: String) = embedTexts(listOf(text)).single()
        override suspend fun embedTexts(texts: List<String>): List<FloatArray> { if (!textLoaded) delay(textDelayMs); textLoaded = true; log += "text.run"; return texts.map { FloatArray(4) { 1f } } }
        override fun releaseVision() { visionLoaded = false; log += "vision.release" }
        override fun releaseText() { textLoaded = false; log += "text.release" }
    }

    private val log = ArrayList<String>()
    private val towers = Towers(log)
    private var now = 0L
    private val budget = ModelBudget({ now }, 60_000, 1_500_000_000L, waitTimeoutMs = 300)
    private var nomicLoaded = false
    private val nomic = ModelBudgets.Named("nomic-text", heavy = false, estimatedBytes = 280_000_000L, idleMs = 10 * 60_000L) { nomicLoaded = false; log += "nomic.unload" }
    private suspend fun useNomic() { budget.lease(nomic) { nomicLoaded = true } }

    @Test fun aRequestQueuedForTheLeaseWhenTheModelIsRetiredNeverLoadsTheTower() = runBlocking {
        val tight = ModelBudget({ now }, 60_000, 700_000_000L, waitTimeoutMs = 5_000)
        val s = BudgetedSigLip(towers, tight)
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val holder = async { tight.lease(ModelBudgets.Named("holder", heavy = false, estimatedBytes = 400_000_000L)) { release.await() } }
        delay(100)
        val queued = async { try { s.embedImages(listOf(ByteArray(1))); "ran" } catch (e: IllegalStateException) { "refused" } } // 400 MB more does not fit beside the holder: it waits
        delay(100)
        s.retire(); release.complete(Unit); holder.await()
        assertEquals("refused", queued.await())
        assertFalse("a retired tower is never loaded", towers.visionLoaded)
    }

    @Test fun aRetiredWaiterEvictsNothingAndReservesNothing() = runBlocking {
        val tight = ModelBudget({ now }, 60_000, 700_000_000L, waitTimeoutMs = 5_000)
        var idleLoaded = false
        val idle = ModelBudgets.Named("idle", heavy = false, estimatedBytes = 400_000_000L) { idleLoaded = false }
        tight.lease(idle) { idleLoaded = true }
        val vision = ModelBudgets.Named("v", heavy = true, estimatedBytes = 400_000_000L) { towers.releaseVision() }
        val s = BudgetedSigLip(towers, tight, vision)
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val holder = async { tight.lease(ModelBudgets.Named("holder", heavy = true, estimatedBytes = 50_000_000L)) { release.await() } }
        delay(100)
        val queued = async { try { s.embedImages(listOf(ByteArray(1))); "ran" } catch (e: IllegalStateException) { "refused" } }
        delay(100)
        s.retire(); release.complete(Unit); holder.await()
        assertEquals("refused", queued.await())
        assertTrue("the live model was not evicted for a retired request", idleLoaded)
        assertFalse("nothing reserved for the retired tower", tight.residentNames().contains("v"))
    }

    @Test fun theBudgetCountsEveryLoadedEmbedderAsResident() = runBlocking {
        val s = BudgetedSigLip(towers, budget)
        useNomic(); s.embedImages(listOf(ByteArray(1))); s.embedText("a red door")
        assertEquals(280_000_000L + 400_000_000L + 620_000_000L, budget.residentBytes())
        assertEquals(setOf("nomic-text", BudgetedSigLip.VISION_NAME, BudgetedSigLip.TEXT_NAME), budget.residentNames().toSet())
        assertTrue("the text tower stays loaded after the question (released by the idle sweep)", towers.textLoaded)
    }

    @Test fun theTextTowerGoesAfterAMinuteIdleAndTheVisionTowerAndNomicStayTenMinutes() = runBlocking {
        val s = BudgetedSigLip(towers, budget)
        useNomic(); s.embedImages(listOf(ByteArray(1))); s.embedText("q")
        now = 59_000; budget.sweepIdle(); assertTrue(towers.textLoaded)
        now = 61_000; budget.sweepIdle()
        assertFalse(towers.textLoaded); assertTrue(towers.visionLoaded); assertTrue(nomicLoaded)
        assertEquals(680_000_000L, budget.residentBytes())
        now = 9 * 60_000; budget.sweepIdle(); assertTrue(towers.visionLoaded)
        now = 11 * 60_000; budget.sweepIdle()
        assertFalse(towers.visionLoaded); assertFalse(nomicLoaded); assertEquals(0L, budget.residentBytes())
    }

    @Test fun aHeavyLeaseEvictsIdleEmbeddersToFitInsteadOfBeingRefused() = runBlocking {
        val s = BudgetedSigLip(towers, budget)
        now = 1; useNomic(); now = 2; s.embedImages(listOf(ByteArray(1))); now = 3; s.embedText("q") // 1.3 GB resident
        val vlm = ModelBudgets.Named("vlm", heavy = true, estimatedBytes = 900_000_000L)
        now = 10_000
        assertEquals("ran", budget.lease(vlm) { "ran" })
        assertFalse("the least recently used embedder went first", nomicLoaded)
        assertFalse(towers.visionLoaded)
        assertTrue(budget.residentBytes() <= 1_500_000_000L)
        assertTrue(budget.residentNames().contains("vlm"))
    }

    @Test fun anEmbedderThatIsRunningIsNeverEvictedForAHeavyLease() = runBlocking {
        val s = BudgetedSigLip(towers, budget)
        useNomic(); s.embedImages(listOf(ByteArray(1)))
        val slow = Towers(log, textDelayMs = 1_000); val busy = BudgetedSigLip(slow, budget, ModelBudgets.Named("v2", false, 1L), ModelBudgets.Named("t2", false, 620_000_000L) { slow.releaseText() })
        val running = async { busy.embedText("long") } // holds its lease for a second
        delay(100)
        val vlm = ModelBudgets.Named("vlm", heavy = true, estimatedBytes = 900_000_000L)
        try { budget.lease(vlm) { }; throw AssertionError("expected a refusal") } catch (_: BudgetRefused) { }
        running.await()
        assertTrue("the running tower kept its memory until its work ended", slow.textLoaded)
    }

    @Test fun aTowerTooBigForTheBudgetIsRefusedNotLoaded() = runBlocking {
        val s = BudgetedSigLip(towers, ModelBudget({ 0L }, 60_000, 500_000_000L, waitTimeoutMs = 200))
        try { s.embedText("q"); throw AssertionError("expected a refusal") } catch (_: BudgetRefused) { }
        assertFalse(towers.textLoaded)
    }

    @Test fun theEstimatesIdleTimesAndWeightClassAreTheDecidedOnes() {
        val s = BudgetedSigLip(towers, budget)
        assertEquals(400_000_000L, s.visionModel.estimatedBytes); assertEquals(620_000_000L, s.textModel.estimatedBytes)
        assertEquals(10 * 60_000L, s.visionModel.idleMs); assertEquals(60_000L, s.textModel.idleMs)
        assertFalse(s.visionModel.heavy || s.textModel.heavy)
    }

    // ---- warm-up ----

    @Test fun warmLoadsTheTextTowerThroughTheLeaseAndTheFirstSearchWaitsForIt() = runBlocking {
        val slow = Towers(log, textDelayMs = 300); val s = BudgetedSigLip(slow, budget)
        assertFalse(s.warmingNow())
        s.warm(); s.warm() // a second call while one runs starts nothing
        assertTrue(s.warmingNow())
        s.awaitWarm(timeoutMs = 3_000)
        assertFalse(s.warmingNow()); assertTrue(slow.textLoaded)
        assertEquals("one warm-up, not two", 1, log.count { it == "text.run" })
        assertTrue(BudgetedSigLip.TEXT_NAME in budget.residentNames())
        s.awaitWarm(10) // nothing in flight: returns at once
    }

    @Test fun aWarmUpThatTakesLongerThanTheWaitIsStillWaitedForOnlyThatLong() = runBlocking<Unit> {
        val slow = Towers(log, textDelayMs = 2_000); val s = BudgetedSigLip(slow, ModelBudget({ now }, 60_000, 1_500_000_000L, waitTimeoutMs = 5_000))
        s.warm()
        val t0 = System.nanoTime(); s.awaitWarm(timeoutMs = 200)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_500); assertTrue(s.warmingNow())
        s.retire()
    }

    @Test fun withNomicChosenOrNoFilesNothingIsWarmed() {
        val store = InMemoryPhotoSearchStore(PhotoSearchChoice.NOMIC); var opened = 0
        val search = PhotoSearch(PhotoSearchModel(store, { java.io.File("/nonexistent") }), { java.io.File("/nonexistent") }, open = { opened++; null })
        search.warm()
        assertFalse(search.warmingNow()); assertEquals(0, opened)
    }

    // ---- switching away while a batch runs ----

    @Test fun retiringWhileABatchRunsDefersTheCloseUntilItsLeaseEndsAndBlocksNewWork() = runBlocking {
        val slowVision = object : SigLipTowers by towers {
            override suspend fun embedImages(images: List<ByteArray>): List<FloatArray> { towers.visionLoaded = true; delay(300); check(towers.visionLoaded) { "closed under a running batch" }; log += "batch.done"; return images.map { FloatArray(4) } }
        }
        val s = BudgetedSigLip(slowVision, budget)
        val batch = async { s.embedImages(listOf(ByteArray(1))) }
        delay(100)
        val job = s.retire()
        delay(50)
        assertFalse("not closed while the lease is held", log.contains("vision.release"))
        assertEquals(1, batch.await().size) // the batch completed normally on a live session
        job.join()
        assertEquals(listOf("batch.done", "vision.release"), log.filter { it.startsWith("batch") || it.startsWith("vision.release") })
        try { s.embedImages(listOf(ByteArray(1))); throw AssertionError("expected no new work") } catch (_: IllegalStateException) { }
        try { s.embedText("q"); throw AssertionError("expected no new work") } catch (_: IllegalStateException) { }
        assertFalse(towers.visionLoaded)
    }
}
