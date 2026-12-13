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
    private fun rank(hits: List<ScoredMemory>, q: String = "where did I park my car", frames: List<String> = emptyList(), marks: List<Long> = emptyList(), k: Int = 8) =
        AskRerank.rank(hits, q, null, frames, marks, 45_000L, { it.memory.createdAt }, k).map { it.memory.id }

    @Test fun aKeywordOrSynonymMatchOutranksAHigherEmbeddingScore() {
        val near = hit("near", "a blue chair by the window", 0.60); val suv = hit("suv", "gray Tata SUV at pillar E 91", 0.55); val far = hit("far", "a lamp", 0.10)
        assertEquals("the keyword match is within the bonus of the top score, so it wins", listOf("suv", "near", "far"), rank(listOf(near, suv, far)))
    }

    @Test fun aMarkedMomentComesBeforeBetterScoringOrdinaryOnes() {
        val core = hit("core", "gray Tata SUV at pillar E 91", 0.90, at = 10_000_000); val marked = hit("marked", "photo of a wall", 0.20, at = 5_000_000)
        assertEquals(listOf("marked", "core"), rank(listOf(core, marked), marks = listOf(5_010_000)))
    }

    @Test fun aPhotoTheImageEmbeddingMatchedLiftsItsMemoriesAboveAnUnrelatedOne() {
        val tag = hit("tag", "Photo note", 0.18, type = "VEHICLE", tags = "cls:car", frame = "f1"); val other = hit("other", "mug on the desk", 0.20); val floor = hit("floor", "a lamp", 0.0)
        assertEquals(listOf("tag", "other", "floor"), rank(listOf(other, tag, floor), q = "what was on the table", frames = listOf("f1")))
    }

    @Test fun myCarPrefersTheRegisteredVehicleAndIgnoresAStrangersVehicleTag() {
        val mine = hit("mine", "Your Tata Nexon (23BH4235A) is in the photo", 0.55, type = "VEHICLE", tags = "cls:car verdict:verified plate:23bh4235a")
        val other = hit("other", "Photo note", 0.60, type = "VEHICLE", tags = "cls:car conf:0.7"); val filler = hit("filler", "a lamp", 0.10)
        assertEquals(listOf("mine", "other"), rank(listOf(other, mine, filler), q = "where is my car").take(2))
    }

    @Test fun theListIsCutToKOnlyAfterRankingAndRepeatsAreDropped() {
        val hits = (1..12).map { hit("m$it", "unrelated $it", it / 20.0) } + hit("m1", "unrelated 1 again", 0.99)
        assertEquals(3, rank(hits, k = 3).size)
        assertEquals(1, rank(hits, k = 20).count { it == "m1" })
    }

    /** v1.6.4: the same candidates in the small cosine range of an image embedder (about 0.05 to 0.15) and in a 0 to 1 range rank identically. */
    @Test fun theOrderDoesNotDependOnTheScaleOfTheScores() {
        fun cands(k: Double) = listOf(hit("a", "mug", 0.05 * k), hit("b", "gray Tata SUV at pillar E 91", 0.13 * k), hit("c", "lamp", 0.15 * k), hit("d", "shelf", 0.07 * k))
        assertEquals(rank(cands(1.0)), rank(cands(100.0)))
        assertEquals("the keyword match wins even though its raw score is mid-range", "b", rank(cands(1.0)).first())
    }

    @Test fun theBetterRankedPhotoGetsTheBiggerBonus() {
        val first = hit("first", "Photo note", 0.0, frame = "f1"); val second = hit("second", "Photo note", 0.0, frame = "f2")
        assertEquals(listOf("first", "second"), rank(listOf(second, first), q = "what was on the table", frames = listOf("f1", "f2")))
    }
}
