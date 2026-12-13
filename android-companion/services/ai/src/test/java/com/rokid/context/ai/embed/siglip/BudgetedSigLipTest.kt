package com.rokid.context.ai.embed.siglip

import com.rokid.context.ai.budget.ModelBudget
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** The SigLIP 2 towers under the shared model budget: both heavy (one at a time), the text tower released right after a question, the Nomic text session freed before it loads. */
class BudgetedSigLipTest {
    /** Fake towers that know when each one is "loaded" and how many native runs overlap. */
    private class Towers(val log: MutableList<String>) : SigLipTowers {
        override val spaceId = "fake-space"; override val dim = 4
        var visionLoaded = false; var textLoaded = false
        val running = AtomicInteger(); var maxRunning = 0
        var onTextRun: () -> Unit = {}
        private suspend fun <T> native(tower: String, block: () -> T): T {
            val n = running.incrementAndGet(); maxRunning = maxOf(maxRunning, n)
            try { delay(20); return block() } finally { running.decrementAndGet() }
        }
        override suspend fun embedImage(bytes: ByteArray) = embedImages(listOf(bytes)).single()
        override suspend fun embedImages(images: List<ByteArray>): List<FloatArray> = native("vision") { visionLoaded = true; log += "vision.run"; images.map { FloatArray(4) { 1f } } }
        override suspend fun embedText(text: String) = embedTexts(listOf(text)).single()
        override suspend fun embedTexts(texts: List<String>): List<FloatArray> = native("text") { textLoaded = true; onTextRun(); log += "text.run"; texts.map { FloatArray(4) { 1f } } }
        override fun releaseVision() { visionLoaded = false; log += "vision.release" }
        override fun releaseText() { textLoaded = false; log += "text.release" }
    }

    private val log = ArrayList<String>()
    private val towers = Towers(log)
    private val budget = ModelBudget({ 0L }, 60_000, 1_500_000_000L, waitTimeoutMs = 5_000)

    @Test fun theTextTowerIsReleasedRightAfterAQuestionAndTheNomicTextIsFreedBeforeItLoads() = runBlocking {
        val s = BudgetedSigLip(towers, budget, beforeText = { log += "nomic.unload" })
        s.embedText("a red door")
        assertEquals(listOf("nomic.unload", "text.run", "text.release"), log)
        assertFalse(towers.textLoaded)
    }

    @Test fun theTwoTextTowersAreNeverResidentTogetherAcrossAnAsk() = runBlocking {
        var nomicLoaded = false; var overlap = false
        val s = BudgetedSigLip(towers, budget, beforeText = { nomicLoaded = false })
        towers.onTextRun = { if (nomicLoaded) overlap = true }
        // the Ask path: the memory-text query (Nomic) first, then the image query (SigLIP text), then the next memory-text query
        nomicLoaded = true
        s.embedText("where are my keys")
        assertFalse("SigLIP text ran while the Nomic text session was resident", overlap)
        assertFalse(towers.textLoaded)
        nomicLoaded = true // Nomic loads again for the next memory query: the SigLIP tower is already gone
        assertFalse(towers.textLoaded)
    }

    @Test fun visionAndTextNeverRunAtTheSameTime() = runBlocking {
        val s = BudgetedSigLip(towers, budget)
        listOf(async { s.embedImages(listOf(ByteArray(1))) }, async { s.embedText("q") }, async { s.embedImages(listOf(ByteArray(1))) }, async { s.embedTexts(listOf("a", "b")) }).awaitAll()
        assertEquals("both towers are heavy: the budget runs one at a time", 1, towers.maxRunning)
    }

    @Test fun theVisionTowerStaysForTheNextBatchAndTheBudgetUnloadsItWhenIdle() = runBlocking {
        var now = 0L
        val b = ModelBudget({ now }, 60_000, 1_500_000_000L)
        val s = BudgetedSigLip(towers, b)
        s.embedImages(listOf(ByteArray(1))); s.embedImages(listOf(ByteArray(1)))
        assertTrue(towers.visionLoaded)
        assertEquals(listOf(BudgetedSigLip.VISION_NAME), b.residentNames())
        now = 61_000; b.sweepIdle()
        assertFalse(towers.visionLoaded); assertEquals(emptyList<String>(), b.residentNames())
    }

    @Test fun theEstimatesAreTheMeasuredOnesAndBothAreHeavy() {
        val s = BudgetedSigLip(towers, budget)
        assertEquals(400_000_000L, s.visionModel.estimatedBytes); assertEquals(620_000_000L, s.textModel.estimatedBytes)
        assertTrue(s.visionModel.heavy && s.textModel.heavy)
    }

    @Test fun aModelTooBigForTheBudgetIsRefusedNotLoaded() = runBlocking {
        val tiny = ModelBudget({ 0L }, 60_000, 500_000_000L, waitTimeoutMs = 200)
        val s = BudgetedSigLip(towers, tiny)
        try { s.embedText("q"); throw AssertionError("expected a refusal") } catch (_: com.rokid.context.ai.budget.BudgetRefused) { }
        assertFalse(towers.textLoaded)
    }
}
