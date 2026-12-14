package com.rokid.context.orchestration

import com.rokid.context.work.frames.recall.PhotoHit
import com.rokid.context.work.frames.recall.PhotoSource
import org.junit.Assert.assertEquals
import org.junit.Test

/** v1.9: the attach rule (minimum score, margin to the top hit) belongs to the ACTIVE photo space, in one place. */
class AskPhotoPolicyTest {
    private fun hit(id: String, score: Double) = PhotoHit(id, PhotoSource.IMAGE, score, 1L, 1L, true, false, null, null, null)

    @Test fun aHitIsJudgedByTheSpaceThatProducedItNotByTheModelActiveNow() {
        val nomicHit = hit("n", 0.15).copy(spaceId = "space_nomic")
        assertEquals("a Nomic score of 0.15 fails Nomic's 0.22 even when SigLIP is active by the time the hits are filtered", emptyList<String>(), AskPhotoPolicy.select(listOf(nomicHit), siglipActive = true).map { it.frameId })
        val sigHit = hit("s", 0.15).copy(spaceId = "siglip2-b16-224@x|d=768")
        assertEquals(listOf("s"), AskPhotoPolicy.select(listOf(sigHit), siglipActive = false).map { it.frameId })
    }

    @Test fun theSameHitsGiveDifferentSelectionsUnderTheTwoSpaces() {
        val hits = listOf(hit("a", 0.12), hit("b", 0.105), hit("c", 0.09))
        assertEquals("SigLIP: min 0.10, margin 0.02: a and b", listOf("a", "b"), AskPhotoPolicy.select(hits, siglipActive = true).map { it.frameId })
        assertEquals("Nomic: nothing reaches 0.22", emptyList<String>(), AskPhotoPolicy.select(hits, siglipActive = false).map { it.frameId })
        assertEquals(listOf("a"), AskPhotoPolicy.select(listOf(hit("a", 0.12), hit("b", 0.09)), true).map { it.frameId }) // below 0.10
        assertEquals(listOf("a"), AskPhotoPolicy.select(listOf(hit("a", 0.20), hit("b", 0.17)), true).map { it.frameId }) // outside the 0.02 margin
        assertEquals(listOf("a", "b"), AskPhotoPolicy.select(listOf(hit("a", 0.5), hit("b", 0.46), hit("c", 0.30)), false).map { it.frameId }) // Nomic unchanged
    }

    @Test fun nomicKeepsItsValuesAndSigLipTakesAtMostTwo() {
        assertEquals(0.22 to 0.05, AskPhotoPolicy.attachRule(false))
        assertEquals(0.10 to 0.02, AskPhotoPolicy.attachRule(true))
        assertEquals(2, AskPhotoPolicy.select(listOf(hit("a", 0.15), hit("b", 0.15), hit("c", 0.15)), true).size)
    }

    @Test fun aWarmUpInFlightGetsTheLongerBudgetAndNothingElseDoes() {
        assertEquals(1_200L, AskPhotoPolicy.scanBudgetMs(false)); assertEquals(1_500L, AskPhotoPolicy.timeoutMs(false))
        assertEquals(4_000L, AskPhotoPolicy.scanBudgetMs(true)); assertEquals(4_300L, AskPhotoPolicy.timeoutMs(true))
    }
}
