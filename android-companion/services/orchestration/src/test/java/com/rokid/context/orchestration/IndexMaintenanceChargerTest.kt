package com.rokid.context.orchestration

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.embed.LocalModelPausedException
import com.rokid.context.ai.local.NativeCallAdmission
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.SpaceFlags
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.EmbeddingSpaceEntity
import com.rokid.context.memory.db.FrameVectorEntity
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.orchestration.IndexMaintenance.Outcome
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** D7c C7: the text re-embedding runs only on a charger: admitted before any probe, checked before EACH embed and inside the engine, finished vectors committed, own wait, no side effect on ordinary work. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class IndexMaintenanceChargerTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    private val spaces = EmbeddingSpaces(db.embeddingDao()).also { it.recallSince = { 0L } }
    private val fp = "nomic-embed-text-v1.5|onnx-q8@e9b6763|wp512|mean|ln|d=256|l2+nomic-embed-vision-v1.5|cls|l2|d=768|l2"
    @After fun close() = db.close()

    private var charger = true
    private var boundCalls = 0
    private var canaryCalls = 0
    private val embedded = mutableListOf<String>()
    private var afterEmbed: (String) -> Unit = {}
    private var engineChecks = false
    private var failWith: Exception? = null

    private val fake = object : IndexEmbedders {
        val embedder = object : Embedder {
            override val fingerprint = fp
            override suspend fun embedDocuments(texts: List<String>): List<FloatArray> {
                if (engineChecks) currentCoroutineContext()[NativeCallAdmission]?.require() // what the ONNX engine does inside its lock
                failWith?.let { throw it }
                texts.forEach { embedded += it; afterEmbed(it) }
                return texts.map { floatArrayOf(1f, 0f) }
            }
            override suspend fun embedDocumentsUncached(texts: List<String>): List<FloatArray> { canaryCalls++; return texts.map { floatArrayOf(1f, 0f) } }
            override suspend fun embedQuery(text: String) = floatArrayOf(1f, 0f)
        }
        override suspend fun bound(): BoundEmbedder { boundCalls++; return BoundEmbedder(embedder, "{\"fp\":\"x\"}", 2) }
        override suspend fun forSpace(space: EmbeddingSpaceEntity): Embedder? = embedder
        override suspend fun engineReady(space: EmbeddingSpaceEntity) = pairReady
    }
    private var pairReady = true
    private val clock = object : IndexClock {
        var at = 10 * 24 * 3_600_000L
        override fun lastCanaryAt() = at
        override fun markCanary(at: Long) { this.at = at }
        override fun rebuildPending() = false
        override fun setRebuildPending(pending: Boolean) = Unit
        override fun consumedRebuild(): String? = null
        override fun consumeRebuild(token: String) = Unit
        override fun lastDiscard(): DiscardRecord? = null
        override fun recordDiscard(record: DiscardRecord?) = Unit
    }
    private fun maintenance(maxPerRun: Int = 256) = IndexMaintenance(spaces, fake, clock, { 10 * 24 * 3_600_000L }, batch = 16, maxPerRun = maxPerRun, migrationAllowed = { charger })

    private suspend fun mem(id: String) = db.memoryDao().insert(MemoryEntity(id, null, "text $id", "note", "", MemoryTier.SHORT, 0.8, ReviewState.OK, false, 1, false, ""))
    private suspend fun seed(flag: Boolean = true, n: Int = 5) {
        val config = if (flag) SpaceFlags.withReembedding("{\"fp\":\"x\"}", true) else "{\"fp\":\"x\"}"
        db.openHelper.writableDatabase.execSQL("INSERT INTO embedding_space (id, fingerprint, configJson, dim, state, canaryJson, createdAt) VALUES ('A', '$fp', '$config', 2, 'ACTIVE', '[]', 1)")
        (1..n).forEach { mem("m$it") }
        db.frameVectorDao().upsert(listOf(FrameVectorEntity("expired", "A", com.rokid.context.memory.retrieval.VectorCodec.encode(floatArrayOf(5f, 0f)))))
    }

    @Test fun aClosedGateAtEntryRunsNoProbeNoCanaryNoEmbedAndSaysWaiting() = runBlocking {
        seed(); charger = false
        assertEquals(Outcome.WAIT_CHARGER, maintenance().run())
        assertEquals("not even the binding probe", 0, boundCalls); assertEquals(0, canaryCalls); assertTrue(embedded.isEmpty())
        assertEquals(0, db.embeddingDao().vectorCount("A")); assertTrue(spaces.searchSuspended())
        assertTrue(spaces.reembedLine()!!.endsWith("- waiting for charger"))
    }

    /** Round-2 P2: a closed admission that is a pause or a Delete all (not power) ends quietly: no wait status, no charger-wait outcome. */
    @Test fun aClosedAdmissionThatIsAPauseOrAWipeWritesNoWaitStatusAndIsNotAChargerWait() = runBlocking {
        seed()
        val m = IndexMaintenance(spaces, fake, clock, { 10 * 24 * 3_600_000L }, batch = 16, migrationAllowed = { false }, migrationBlocked = { true })
        assertEquals(Outcome.IDLE, m.run())
        assertFalse(spaces.reembedWaiting()); assertEquals(0, boundCalls); assertTrue(embedded.isEmpty())
        // the same mid-run (the engine refuses after the loop check passed)
        engineChecks = true; var asked = 0
        val mid = IndexMaintenance(spaces, fake, clock, { 10 * 24 * 3_600_000L }, batch = 16, migrationAllowed = { asked++; asked <= 2 }, migrationBlocked = { true })
        assertEquals(Outcome.IDLE, mid.run()); assertFalse(spaces.reembedWaiting())
    }

    @Test fun unplugMidRunCheckpointsFinishedVectorsAndReplugResumesWithoutRedoingAnyText() = runBlocking {
        seed()
        afterEmbed = { if (embedded.size == 2) charger = false } // unplugged right after the second text
        assertEquals(Outcome.WAIT_CHARGER, maintenance().run())
        assertEquals("the two finished texts are committed (a batch of 16 would have lost them)", 2, db.embeddingDao().vectorCount("A"))
        assertEquals(2, embedded.size); assertTrue(spaces.searchSuspended())
        assertTrue(spaces.reembedLine()!!.endsWith("- waiting for charger"))
        charger = true; afterEmbed = {}
        assertEquals(Outcome.DONE, maintenance().run())
        assertEquals("every text embedded exactly once over both runs", 5, embedded.size); assertEquals(5, embedded.toSet().size)
        assertFalse("search is back", spaces.searchSuspended())
        assertEquals("image vectors untouched", 1, db.frameVectorDao().forSpace("A", 10, 0).size)
    }

    @Test fun anUnplugBetweenTheLoopCheckAndTheNativeCallIsCaughtInsideTheEngine() = runBlocking {
        seed(); engineChecks = true
        // the loop check passes, then the charger goes before the engine's own check: the same admission, asked again at the call
        var asked = 0
        val m = IndexMaintenance(spaces, fake, clock, { 10 * 24 * 3_600_000L }, batch = 16, migrationAllowed = { asked++; asked <= 1 + 1 + 2 }) // entry, text 1 loop, text 1 engine, text 2 loop; refuses at text 2's engine check
        assertEquals(Outcome.WAIT_CHARGER, m.run())
        assertEquals("only the first text ran", 1, embedded.size); assertEquals(1, db.embeddingDao().vectorCount("A"))
    }

    @Test fun theOnDeviceBatteryGateFallingMidCallIsTheSameWaitNeverTheBatteryWait() = runBlocking {
        seed(); failWith = LocalModelPausedException()
        assertEquals(Outcome.WAIT_CHARGER, maintenance().run())
        assertTrue(spaces.reembedLine()!!.endsWith("- waiting for charger")); assertEquals(0, db.embeddingDao().vectorCount("A"))
    }

    /** Codex C3-C5 P2: missing engine files are a Repair state (no retries, flag kept), and the flag is never cleared while the pair does not verify. */
    @Test fun missingFilesPauseAsARepairStateAndTheFlagIsNeverClearedWithoutThePair() = runBlocking {
        seed(); failWith = com.rokid.context.ai.local.OnnxTextAssetsException("model", com.rokid.context.ai.local.OnnxTextAssetsException.Reason.MISSING)
        assertEquals(Outcome.IDLE, maintenance().run())
        assertTrue(spaces.reembedLine()!!.contains("need Repair")); assertTrue(spaces.searchSuspended())
        failWith = null
        // everything embeds, but the pair vanished after the last batch: the flag stays
        pairReady = false
        assertEquals(Outcome.IDLE, maintenance().run())
        assertEquals(5, db.embeddingDao().vectorCount("A")); assertTrue("search is not back with an engine that cannot embed a query", spaces.searchSuspended())
        assertTrue(spaces.reembedLine()!!.contains("need Repair"))
        pairReady = true // Repair published a verified pair (the worker is woken by the admission tick)
        assertEquals(Outcome.DONE, maintenance().run())
        assertFalse(spaces.searchSuspended()); assertFalse(spaces.reembedLine().orEmpty().contains("Repair"))
    }

    @Test fun anOpenGateRunsAndClearsTheWaitingNote() = runBlocking {
        seed(); spaces.setReembedWaiting(true)
        assertEquals(Outcome.MORE, maintenance(maxPerRun = 2).run())
        assertTrue(spaces.reembedLine()!!.endsWith("- running")); assertFalse(spaces.reembedWaiting())
        assertEquals(2, embedded.size)
    }

    @Test fun ordinaryIndexingKeepsItsOwnPowerPolicyWhateverTheMigrationGateSays() = runBlocking {
        seed(flag = false); charger = false
        assertEquals(Outcome.DONE, maintenance().run())
        assertEquals(5, db.embeddingDao().vectorCount("A")); assertFalse(spaces.searchSuspended())
    }
}
