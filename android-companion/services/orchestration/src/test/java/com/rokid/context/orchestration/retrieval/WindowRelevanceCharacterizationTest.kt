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
 * v1.6.1 (the "last 2 hours" Ask bug, owner ruling 13 Dec 2026): a window is relevant when a hit matches the question on ANY dimension (caption words, tags, memory type, synonyms, the registered vehicle, embedding),
 * so the parked-car mark ("gray Tata SUV at pillar E 91") keeps the 2-hour window instead of widening to the whole history. Before the fix this file pinned the bug itself: that memory was judged "not relevant".
 */
class WindowRelevanceCharacterizationTest {
    private fun hit(text: String, type: String = "note", tags: String = "") = ScoredMemory(MemoryEntity("m", null, text, type, tags, MemoryTier.SHORT, 0.9, ReviewState.OK, false, 1, false, text.lowercase()), 1.0, null, 1.0, 1.0)
    private fun lexical(vararg hits: ScoredMemory) = RetrievalResult(hits.toList(), RetrievalMode.LEXICAL, false)
    private val park = "where did I park my car in the last 2 hours"; private val phrase = "in the last 2 hours"

    @Test fun theDateOnlyPartOfAQuestionHasNoContentTermsSoAnyHitInTheWindowCounts() {
        assertTrue(WindowRelevance.contentTerms("what did I see in the last 2 hours", phrase).isEmpty())
        assertTrue(WindowRelevance.relevant("what did I see in the last 2 hours", phrase, lexical(hit("a red mug"))))
    }

    @Test fun theParkedCarMarkAnswersInOtherWordsAndKeepsTheWindow() {
        assertEquals(listOf("park", "car"), WindowRelevance.contentTerms(park, phrase))
        assertTrue("the SUV at a pillar is a parked car", WindowRelevance.relevant(park, phrase, lexical(hit("gray Tata SUV at pillar E 91"))))
        assertTrue("the question's own words still work", WindowRelevance.relevant(park, phrase, lexical(hit("I parked the car at pillar E 91"))))
    }

    @Test fun anUnrelatedMemoryStillDoesNotKeepTheWindow() {
        assertFalse(WindowRelevance.relevant(park, phrase, lexical(hit("a red mug on the desk"))))
        assertFalse(WindowRelevance.relevant("what milk did I see yesterday", null, lexical(hit("gray Tata SUV at pillar E 91"))))
    }

    @Test fun theTagAndTypeDimensionsMatchEvenWhenTheCaptionDoesNot() {
        val car = hit("Photo note", "VEHICLE", "src:detector cls:car conf:0.80")
        assertTrue("object class tag", WindowRelevance.relevant("was there a car", null, lexical(car)))
        val plate = hit("Text in the photo: B204", "OCR_TEXT", "src:ocr text:b204")
        assertTrue("OCR text token", WindowRelevance.relevant("what was the flat number b204", null, lexical(plate)))
    }

    @Test fun myCarMatchesOnlyAVehicleTheOwnerRegistered() {
        val mine = hit("Your Tata Nexon (23BH4235A) is in the photo", "VEHICLE", "src:detector cls:car verdict:verified plate:23bh4235a")
        val other = hit("Photo note", "VEHICLE", "src:detector cls:truck conf:0.7")
        assertTrue(WindowRelevance.ownedVehicleAsked("where is my car"))
        assertFalse(WindowRelevance.ownedVehicleAsked("where is the car"))
        assertTrue(WindowRelevance.relevant("where is my vehicle", null, lexical(mine)))
        assertFalse("another vehicle is not mine", WindowRelevance.relevant("where is my vehicle", null, lexical(other).let { it.copy(hits = it.hits.map { h -> h.copy(memory = h.memory.copy(text = "grey photo")) }) }))
    }
}
