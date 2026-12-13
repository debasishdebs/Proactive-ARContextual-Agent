package com.rokid.context.orchestration.retrieval

import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.memory.retrieval.RetrievalMode
import com.rokid.context.memory.retrieval.RetrievalResult
import com.rokid.context.memory.retrieval.ScoredMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.6.3 (the "last 2 hours" Ask bug), CHARACTERIZATION ONLY: these tests pin what the relevance rule does today so a fix is a deliberate, reviewed change. The owner's report: a question with a short window ("last 2 hours")
 * returned memories from outside it. The mechanism, shown here: the window's memories are judged by CONTENT TERMS of the question; a memory that answers the question in other words (the parked-car mark says "gray Tata SUV,
 * pillar E 91", the question says "park my car") holds no content term, so the window is called "not relevant" and the retrieval widens to the day and then to everything, dropping the 2-hour constraint. Proposed fixes (need
 * the owner's ruling): (a) an explicit window shorter than a day never widens past DAY and says so; (b) marks inside the window always count as relevant; (c) expand "park/parked/car" to the vocabulary of the stored text.
 */
class WindowRelevanceCharacterizationTest {
    private fun hit(text: String) = ScoredMemory(MemoryEntity("m", null, text, "note", "", MemoryTier.SHORT, 0.9, ReviewState.OK, false, 1, false, text.lowercase()), 1.0, null, 1.0, 1.0)
    private fun lexical(vararg texts: String) = RetrievalResult(texts.map(::hit), RetrievalMode.LEXICAL, false)

    @Test fun theDateOnlyPartOfAQuestionHasNoContentTermsSoAnyHitInTheWindowCounts() {
        assertTrue(WindowRelevance.contentTerms("what did I see in the last 2 hours", "in the last 2 hours").isEmpty())
        assertTrue(WindowRelevance.relevant("what did I see in the last 2 hours", "in the last 2 hours", lexical("a red mug")))
    }

    @Test fun aMemoryThatAnswersInOtherWordsIsNotRelevantSoTheWindowWidens() {
        val terms = WindowRelevance.contentTerms("where did I park my car in the last 2 hours", "in the last 2 hours")
        assertEquals(listOf("park", "car"), terms)
        assertFalse("today: the parked-car memory holds neither 'park' nor 'car', so the 2-hour window is judged empty and the search widens", WindowRelevance.relevant("where did I park my car in the last 2 hours", "in the last 2 hours", lexical("gray Tata SUV at pillar E 91")))
        assertTrue("a memory that uses the question's own words keeps the window", WindowRelevance.relevant("where did I park my car in the last 2 hours", "in the last 2 hours", lexical("I parked the car at pillar E 91")))
    }

    /** v1.6.3: the decision that fixes it (a marked moment inside the window keeps the window); marks never rescue an EMPTY window. */
    @Test fun aMarkInTheWindowKeepsItWhenThereAreHitsButNeverWhenThereAreNone() = kotlinx.coroutines.runBlocking {
        assertTrue(com.rokid.context.orchestration.RagCore.keepWindow(false, hasHits = true) { true })
        assertFalse("no mark: the old behaviour (widen)", com.rokid.context.orchestration.RagCore.keepWindow(false, hasHits = true) { false })
        assertFalse("an empty window widens even with a mark", com.rokid.context.orchestration.RagCore.keepWindow(false, hasHits = false) { true })
        assertTrue("relevant by words: unchanged", com.rokid.context.orchestration.RagCore.keepWindow(true, hasHits = true) { error("not asked") })
    }
}
