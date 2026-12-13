package com.rokid.context.memory.db

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Structured tags, Phase A (design Revision 7): targeted search by tag type + whole token, through the memory and its Moment, with the export visibility rule. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TaggedSearchDaoTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    @After fun close() = db.close()

    private fun tag(id: String, type: String, tags: String, at: Long, state: ReviewState = ReviewState.OK) = MemoryEntity(
        id = id, frameId = null, text = "t $id", type = type, tags = tags, tier = MemoryTier.SHORT, confidence = 0.8,
        reviewState = state, trusted = false, createdAt = at, derived = false, searchText = SearchNormalizer.normalize("t $id $tags"),
    )
    private suspend fun page(type: String, token: String, limit: Int = 50) = db.memoryDao().tagged(type, token, Long.MAX_VALUE, "￿", limit).map { it.id }

    @Test fun findsByTypeAndWholeTokenNewestFirst() = runTest {
        db.memoryDao().insert(tag("a", "PERSON", "src:face person:priya conf:0.61", 10))
        db.memoryDao().insert(tag("b", "PERSON", "src:face person:priya conf:0.55", 30))
        db.memoryDao().insert(tag("c", "PERSON", "src:face person:priyax", 20))     // a longer token is not a match
        db.memoryDao().insert(tag("d", "VEHICLE", "src:detector plate:23BH4235A verdict:verified", 40))
        db.memoryDao().insert(tag("e", "OCR_TEXT", "src:ocr", 50))
        assertEquals(listOf("b", "a"), page("PERSON", "person:priya"))
        assertEquals(listOf("d"), page("VEHICLE", "plate:23BH4235A"))
        assertEquals("the type must match too", emptyList<String>(), page("PERSON", "plate:23BH4235A"))
    }

    @Test fun underscoreAndPercentAreNotWildcards() = runTest {
        db.memoryDao().insert(tag("a", "OCR_TEXT", "src:ocr text:ab_c", 1))
        db.memoryDao().insert(tag("b", "OCR_TEXT", "src:ocr text:abxc", 2))
        assertEquals(listOf("a"), page("OCR_TEXT", "text:ab_c")); assertEquals(emptyList<String>(), page("OCR_TEXT", "text:ab%"))
    }

    @Test fun invalidatedTagsAreNeverReturned() = runTest {
        db.memoryDao().insert(tag("ok", "PERSON", "person:priya", 1))
        db.memoryDao().insert(tag("gone", "PERSON", "person:priya", 2, ReviewState.INVALIDATED))
        assertEquals(listOf("ok"), page("PERSON", "person:priya"))
    }

    @Test fun keysetPagingWalksEveryRowOnce() = runTest {
        (1..7).forEach { db.memoryDao().insert(tag("m$it", "PERSON", "person:priya", (it / 2).toLong())) } // ties on createdAt are ordered by id
        val seen = mutableListOf<String>(); var at = Long.MAX_VALUE; var id = "￿"
        while (true) {
            val rows = db.memoryDao().tagged("PERSON", "person:priya", at, id, 3)
            if (rows.isEmpty()) break
            seen += rows.map { it.id }; at = rows.last().createdAt; id = rows.last().id
        }
        assertEquals(7, seen.size); assertEquals(seen.toSet().size, seen.size)
    }

    @Test fun momentsHoldingATagAreFoundOnceThroughMemoryOrSummaryParts() = runTest {
        db.memoryDao().insert(tag("t1", "PERSON", "person:priya", 1)); db.memoryDao().insert(tag("t2", "PERSON", "person:priya", 2))
        val dao = db.momentDao()
        dao.insertParts(listOf(MomentPartEntity("0000000a", MomentPartKind.SUMMARY, "t1", "r", 1), MomentPartEntity("0000000a", MomentPartKind.MEMORY, "t2", "r", 2), MomentPartEntity("0000000b", MomentPartKind.MEMORY, "t1", "r", 3)))
        assertEquals(listOf("0000000b", "0000000a"), dao.momentIdsHolding(listOf("t1", "t2")))
    }
}
