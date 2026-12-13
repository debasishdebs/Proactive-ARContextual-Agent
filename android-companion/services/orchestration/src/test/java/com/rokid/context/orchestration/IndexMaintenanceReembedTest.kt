package com.rokid.context.orchestration

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.embed.Canaries
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.IndexTransitions
import com.rokid.context.memory.SpaceFlags
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.EmbeddingSpaceEntity
import com.rokid.context.memory.db.FrameVectorEntity
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.memory.db.SpaceState
import com.rokid.context.orchestration.IndexMaintenance.Outcome
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** D7c C5 (Codex P1-1): a space whose text vectors are being rebuilt is never rebuilt, discarded or marked STALE by the generic Rebuild / canary handling; its image vectors survive. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class IndexMaintenanceReembedTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    private val spaces = EmbeddingSpaces(db.embeddingDao())
    private val fp = "nomic-embed-text-v1.5|onnx-q8@e9b6763|wp512|mean|ln|d=256|l2+nomic-embed-vision-v1.5|cls|l2|d=768|l2"
    @After fun close() = db.close()

    private var drift = false; private var canaryCalls = 0; private var lockedDuringEmbed = false; private var failEmbeds = false
    private val fake = object : IndexEmbedders {
        fun embedder(f: String = fp) = object : Embedder {
            override val fingerprint = f
            override suspend fun embedDocuments(texts: List<String>): List<FloatArray> {
                if (failEmbeds) throw java.io.IOException("onnx unavailable")
                lockedDuringEmbed = lockedDuringEmbed || IndexTransitions.isLocked()
                return texts.map { floatArrayOf(1f, 0f) }
            }
            override suspend fun embedDocumentsUncached(texts: List<String>): List<FloatArray> { if (texts == Canaries.TEXTS) canaryCalls++; return texts.map { floatArrayOf(if (drift) 0f else 1f, if (drift) 1f else 0f) } }
            override suspend fun embedQuery(text: String) = floatArrayOf(1f, 0f)
        }
        override suspend fun bound() = BoundEmbedder(embedder(), "{\"fp\":\"x\"}", 2)
        override suspend fun forSpace(space: EmbeddingSpaceEntity): Embedder? = embedder(space.fingerprint)
    }
    private val clock = object : IndexClock {
        var at = 0L; var pending = false; var token: String? = null; var discard: DiscardRecord? = null; var pendingTok: String? = null
        override fun pendingRebuildToken() = pendingTok
        override fun setPendingRebuildToken(token: String?) { pendingTok = token }
        override fun lastCanaryAt() = at
        override fun markCanary(at: Long) { this.at = at }
        override fun rebuildPending() = pending
        override fun setRebuildPending(pending: Boolean) { this.pending = pending }
        override fun consumedRebuild() = token
        override fun consumeRebuild(token: String) { this.token = token }
        override fun lastDiscard() = discard
        override fun recordDiscard(record: DiscardRecord?) { discard = record }
    }
    private fun maintenance(maxPerRun: Int = 256) = IndexMaintenance(spaces, fake, clock, { 10 * 24 * 3_600_000L }, batch = 2, maxPerRun = maxPerRun)
    private suspend fun mem(id: String) = db.memoryDao().insert(MemoryEntity(id, null, "text $id", "note", "", MemoryTier.SHORT, 0.8, ReviewState.OK, false, 1, false, ""))
    private fun blob(v: Float) = com.rokid.context.memory.retrieval.VectorCodec.encode(floatArrayOf(v, 0f))

    /** The flagged serving space with image vectors (one of an EXPIRED photo: no frame row, nothing to re-embed from) and a stored canary set that no longer matches the model. */
    private suspend fun seed(flag: Boolean = true) {
        val config = if (flag) SpaceFlags.withReembedding("{\"fp\":\"x\"}", true) else "{\"fp\":\"x\"}"
        db.openHelper.writableDatabase.execSQL("INSERT INTO embedding_space (id, fingerprint, configJson, dim, state, canaryJson, createdAt) VALUES ('A', '$fp', '$config', 2, 'ACTIVE', '[]', 1)")
        listOf("m1", "m2", "m3").forEach { mem(it) }
        db.frameVectorDao().upsert(listOf(FrameVectorEntity("expired", "A", blob(5f)), FrameVectorEntity("other", "A", blob(6f))))
    }
    private suspend fun images() = db.frameVectorDao().forSpace("A", 100, 0).associate { it.frameId to it.blob.toList() }

    @Test fun aPendingRebuildOnEntryNeitherMarksTheSpaceStaleNorDiscardsItsImages() = runBlocking {
        seed(); val before = images(); clock.pending = true; clock.pendingTok = "p1"
        assertEquals(Outcome.DONE, maintenance().run())
        assertEquals("same id, same fingerprint, ACTIVE (never STALE, never a new build)", SpaceState.ACTIVE, db.embeddingDao().space("A")!!.state)
        assertNull(db.embeddingDao().building()); assertEquals(1, db.embeddingDao().observeSpaces().first().size)
        assertEquals("image vectors byte-identical", before, images())
        assertFalse("the deferred Rebuild is satisfied by the re-embed and consumed", clock.pending); assertEquals("p1", clock.token); assertNull(clock.pendingTok)
        assertEquals("every memory got its vector in the same space", 3, db.embeddingDao().vectorCount("A"))
        assertFalse("search is back", spaces.searchSuspended())
        // Codex P1-3: the NEXT normal wake must not mark the row STALE nor discard it with its image vectors (an expired photo's bytes are compared)
        clock.at = 10 * 24 * 3_600_000L
        maintenance().run()
        assertEquals(SpaceState.ACTIVE, db.embeddingDao().space("A")!!.state); assertEquals("A", db.embeddingDao().current()!!.id); assertNull(db.embeddingDao().building())
        assertEquals("expired-photo vector bytes identical after the next wake", before, images())
    }

    @Test fun aChangedBindingCannotBypassTheMigrationAndAnUnavailableEngineJustPauses() = runBlocking {
        seed(); val before = images()
        val other = object : IndexEmbedders by fake {
            override suspend fun bound() = BoundEmbedder(fake.embedder("some-other-model"), "{}", 2) // the binding now names another model
        }
        val m = IndexMaintenance(spaces, other, clock, { 10 * 24 * 3_600_000L }, batch = 2)
        assertEquals(Outcome.DONE, m.run())
        assertEquals("the flagged row was re-embedded in place, no build, no retire", 3, db.embeddingDao().vectorCount("A")); assertNull(db.embeddingDao().building())
        assertEquals(before, images())
        spaces.respec("A", fp, fp + "2", SpaceFlags.withReembedding("{\"fp\":\"x\"}", true), "[]", 2)
        val gone = object : IndexEmbedders by fake { override suspend fun forSpace(space: EmbeddingSpaceEntity): Embedder? = null }
        assertEquals("an unavailable target pauses", Outcome.IDLE, IndexMaintenance(spaces, gone, clock, { 10 * 24 * 3_600_000L }).run())
        assertTrue(spaces.searchSuspended()); assertEquals(before, images())
    }

    @Test fun aRequestedRebuildIsKeptPendingNotApplied() = runBlocking {
        seed()
        maintenance(maxPerRun = 1).run(rebuild = true, rebuildToken = "t1")
        assertTrue("kept pending while the re-embed is unfinished", clock.pending); assertEquals("t1", clock.pendingTok); assertNull(clock.token)
        assertEquals(SpaceState.ACTIVE, db.embeddingDao().space("A")!!.state); assertEquals(2, images().size)
    }

    @Test fun aDriftedDailyCanaryIsNotCheckedWhileTheFlagIsSet() = runBlocking {
        seed(); drift = true; clock.at = 0 // overdue
        maintenance().run()
        assertEquals("no canary check ran", 0, canaryCalls)
        assertEquals(SpaceState.ACTIVE, db.embeddingDao().space("A")!!.state); assertEquals(2, images().size)
    }

    @Test fun anUnavailableEngineRetriesOnTheSameSpaceIdAndKeepsTheFlag() = runBlocking {
        seed(); failEmbeds = true; val before = images()
        try { maintenance().run(); throw AssertionError("must propagate for the worker's backoff") } catch (_: java.io.IOException) { }
        assertTrue(spaces.searchSuspended()); assertEquals("A", db.embeddingDao().current()!!.id); assertEquals(before, images()); assertNull(db.embeddingDao().building())
        failEmbeds = false
        assertEquals(Outcome.DONE, maintenance().run()); assertFalse(spaces.searchSuspended())
    }

    @Test fun aRunThatDoesNotFinishReturnsMoreAndKeepsTheFlag() = runBlocking {
        seed()
        assertEquals(Outcome.MORE, maintenance(maxPerRun = 2).run())
        assertEquals(2, db.embeddingDao().vectorCount("A")); assertTrue(spaces.searchSuspended())
        assertEquals(Outcome.DONE, maintenance(maxPerRun = 2).run()); assertFalse(spaces.searchSuspended())
        assertTrue("completion marks a canary check", clock.at > 0)
    }

    @Test fun everyRunHoldsTheProcessWideMaintenanceLock() = runBlocking {
        seed(); maintenance().run()
        assertTrue(lockedDuringEmbed); assertFalse(IndexTransitions.isLocked())
    }

    @Test fun aStrayBuildingRowOfAnotherModelIsDiscardedInTheReembeddingRunAndInTheNormalRun() = runBlocking {
        seed()
        db.openHelper.writableDatabase.execSQL("INSERT INTO embedding_space (id, fingerprint, configJson, dim, state, canaryJson, createdAt) VALUES ('S62', 'llama-fp', '{}', 2, 'BUILDING', '[]', 2)")
        maintenance(maxPerRun = 1).run()
        assertNull(db.embeddingDao().space("S62"))
        // after the flag is cleared (normal path) a stray BUILDING row is discarded too
        maintenance().run()
        db.openHelper.writableDatabase.execSQL("INSERT INTO embedding_space (id, fingerprint, configJson, dim, state, canaryJson, createdAt) VALUES ('S63', 'llama-fp2', '{}', 2, 'BUILDING', '[]', 3)")
        clock.at = 10 * 24 * 3_600_000L // canary not due
        maintenance().run()
        assertNull(db.embeddingDao().space("S63")); assertNotNull(db.embeddingDao().space("A"))
    }
}
