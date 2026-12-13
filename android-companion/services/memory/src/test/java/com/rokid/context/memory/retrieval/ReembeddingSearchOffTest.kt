package com.rokid.context.memory.retrieval

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.InMemoryReembedWait
import com.rokid.context.memory.MemoryRepository
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ReviewState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** D7c C6: while the text vectors are re-embedded, EVERY text-semantic read returns the typed rebuilding reason (keyword results instead), and works again when the flag clears. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ReembeddingSearchOffTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    private val memories = MemoryRepository(db.memoryDao())
    private val wait = InMemoryReembedWait()
    private val spaces = EmbeddingSpaces(db.embeddingDao(), reembedWait = wait).also { it.recallSince = { 0L } }
    private var queries = 0
    private var duringInference: (suspend () -> Unit)? = null
    private val embedder = object : Embedder {
        override val fingerprint = "fp"
        override suspend fun embedDocuments(texts: List<String>) = texts.map { floatArrayOf(1f, 0f) }
        override suspend fun embedQuery(text: String): FloatArray { queries++; duringInference?.invoke(); return floatArrayOf(1f, 0f) }
    }
    private val semantic = SemanticRetriever(spaces, BruteForceVectorIndex(db.embeddingDao())) { embedder }
    private val retriever = MemoryRetriever(LexicalRetriever(db.retrievalDao()), semantic, db.memoryViewDao())
    private val now = 100 * 86_400_000L
    @After fun close() = db.close()

    private suspend fun mem(id: String, text: String) = memories.add(MemoryEntity(id, null, text, "note", "", MemoryTier.SHORT, 0.8, ReviewState.OK, false, now, false, ""))

    private suspend fun serving(): String {
        mem("milk", "milk carton"); mem("keys", "house keys")
        val s = spaces.startBuilding("fp", "{}", 2, "[]", 1)
        spaces.put("milk", s.id, floatArrayOf(1f, 0f)); spaces.put("keys", s.id, floatArrayOf(0f, 1f))
        assertTrue(spaces.swapIfComplete(s.id))
        return s.id
    }

    @Test fun textSearchReturnsTheTypedReasonAndKeywordHitsWhileTheFlagIsSetAndWorksAgainAfter() = runBlocking {
        val id = serving()
        assertFalse(retriever.retrieve("milk", RetrievalSettings(mode = RetrievalMode.HYBRID), now).semanticUnavailable)
        assertEquals(com.rokid.context.memory.db.RespecOutcome.DONE, spaces.respec(id, "fp", "fp2", "{}", "[]", 2))
        queries = 0
        for (mode in listOf(RetrievalMode.HYBRID, RetrievalMode.SEMANTIC)) {
            val r = retriever.retrieve("milk", RetrievalSettings(mode = mode), now)
            assertTrue(r.semanticUnavailable); assertEquals(SemanticOff.INDEX_REEMBEDDING, r.semanticOff); assertEquals(RetrievalMode.LEXICAL, r.modeUsed)
            assertEquals("keyword results meanwhile", listOf("milk"), r.hits.map { it.memory.id })
        }
        assertEquals("the engine is not even asked", 0, queries)
        assertNull(semantic.search("milk", 5)); assertNull(semantic.embeddedAmong(id, listOf("milk")))
        // the rebuild finishes
        listOf("milk", "keys").forEach { spaces.put(it, id, floatArrayOf(1f, 0f)) }
        assertTrue(spaces.completeReembedding(spaces.current()!!))
        val ok = retriever.retrieve("milk", RetrievalSettings(mode = RetrievalMode.HYBRID), now)
        assertFalse(ok.semanticUnavailable); assertNull(ok.semanticOff); assertEquals(1, queries)
    }

    @Test fun aQueryInFlightAcrossTheRespecCommitPublishesNothing() = runBlocking {
        val id = serving()
        duringInference = { spaces.respec(id, "fp", "fp2", "{}", "[]", 2) } // the commit lands after the old embedder was captured, before the scan
        val r = semantic.searchOrOff("milk", 5)
        assertNull("no hits from the new (empty) rows", r.hits); assertEquals(SemanticOff.INDEX_REEMBEDDING, r.off)
    }

    @Test fun aSwapOfTheModelDuringInferenceAlsoPublishesNothing() = runBlocking {
        val id = serving()
        duringInference = { spaces.markStale(id) }
        val r = semantic.searchOrOff("milk", 5)
        assertNull(r.hits); assertEquals(SemanticOff.MODEL_CHANGED, r.off)
    }

    @Test fun theProgressLineTextAndTheWaitingFlag() = runBlocking {
        val id = serving()
        assertNull("no re-embedding, no line", spaces.reembedLine())
        spaces.respec(id, "fp", "fp2", "{}", "[]", 2)
        spaces.put("milk", id, floatArrayOf(1f, 0f))
        assertEquals("Rebuilding the search index: embedding memories 1 of 2 (50 %) - running", spaces.reembedLine())
        spaces.setReembedWaiting(true)
        assertEquals("Rebuilding the search index: embedding memories 1 of 2 (50 %) - waiting for charger", spaces.reembedLine())
        assertTrue(spaces.reembedWaiting())
    }
}
