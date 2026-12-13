package com.rokid.context.orchestration.retrieval

import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.memory.retrieval.ScoredMemory
import org.junit.Assert.assertEquals
import org.junit.Test

/** v1.6.3: the trim and rank step that follows the embedding recall gate. */
class AskRerankTest {
    private fun hit(id: String, text: String, score: Double, at: Long = 1, type: String = "note", tags: String = "", frame: String? = null) =
        ScoredMemory(MemoryEntity(id, frame, text, type, tags, MemoryTier.SHORT, 0.9, ReviewState.OK, false, at, false, text.lowercase()), null, null, score, score)
    private fun rank(hits: List<ScoredMemory>, q: String = "where did I park my car", frames: Set<String> = emptySet(), marks: List<Long> = emptyList(), k: Int = 8) =
        AskRerank.rank(hits, q, null, frames, marks, 45_000L, { it.memory.createdAt }, k).map { it.memory.id }

    @Test fun aKeywordOrSynonymMatchOutranksAHigherEmbeddingScore() {
        val near = hit("near", "a blue chair by the window", 0.80); val suv = hit("suv", "gray Tata SUV at pillar E 91", 0.55)
        assertEquals(listOf("suv", "near"), rank(listOf(near, suv)))
    }

    @Test fun aMarkedMomentComesBeforeBetterScoringOrdinaryOnes() {
        val core = hit("core", "gray Tata SUV at pillar E 91", 0.90, at = 10_000_000); val marked = hit("marked", "photo of a wall", 0.20, at = 5_000_000)
        assertEquals(listOf("marked", "core"), rank(listOf(core, marked), marks = listOf(5_010_000)))
    }

    @Test fun aPhotoTheImageEmbeddingMatchedLiftsItsMemoriesAboveAnUnrelatedOne() {
        val tag = hit("tag", "Photo note", 0.0, type = "VEHICLE", tags = "cls:car", frame = "f1"); val other = hit("other", "mug on the desk", 0.20)
        assertEquals(listOf("tag", "other"), rank(listOf(other, tag), q = "what was on the table", frames = setOf("f1")))
    }

    @Test fun myCarPrefersTheRegisteredVehicleAndIgnoresAStrangersVehicleTag() {
        val mine = hit("mine", "Your Tata Nexon (23BH4235A) is in the photo", 0.40, type = "VEHICLE", tags = "cls:car verdict:verified plate:23bh4235a")
        val other = hit("other", "Photo note", 0.60, type = "VEHICLE", tags = "cls:car conf:0.7")
        assertEquals(listOf("mine", "other"), rank(listOf(other, mine), q = "where is my car"))
    }

    @Test fun theListIsCutToKOnlyAfterRankingAndRepeatsAreDropped() {
        val hits = (1..12).map { hit("m$it", "unrelated $it", it / 20.0) } + hit("m1", "unrelated 1 again", 0.99)
        assertEquals(3, rank(hits, k = 3).size)
        assertEquals(1, rank(hits, k = 20).count { it == "m1" })
    }
}
