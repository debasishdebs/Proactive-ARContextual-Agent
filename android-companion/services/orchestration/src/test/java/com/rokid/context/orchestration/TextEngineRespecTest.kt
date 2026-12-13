package com.rokid.context.orchestration

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.local.ModelFileVerifier
import com.rokid.context.ai.local.OnnxTextAssets
import com.rokid.context.ai.local.TextEngineFiles
import com.rokid.context.ai.local.TextEngineStatus
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.IndexTransitions
import com.rokid.context.memory.SpaceFlags
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameVectorEntity
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ReviewState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

/** D7c C5: the respec runner (preconditions, lock, post-commit), the button decision and its enablement rules. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TextEngineRespecTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    private val spaces = EmbeddingSpaces(db.embeddingDao())
    private val dir = File.createTempFile("respecfiles", "").also { it.delete(); File(it, "incoming").mkdirs() }
    private val modelBytes = ByteArray(400) { it.toByte() }; private val vocabBytes = ByteArray(60) { (it + 3).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private val files = TextEngineFiles(dir, OnnxTextAssets(modelBytes.size.toLong(), sha(modelBytes), vocabBytes.size.toLong(), sha(vocabBytes), Dispatchers.Unconfined, verifyFile = ModelFileVerifier::verify))
    @After fun close() { db.close(); dir.deleteRecursively() }

    private val old = "nomic-embed-text-v1.5|mean|ln|d=256|l2+nomic-embed-vision-v1.5|cls|l2|d=768|l2"
    private val new = "nomic-embed-text-v1.5|onnx-q8@e9b6763|wp512|mean|ln|d=256|l2+nomic-embed-vision-v1.5|cls|l2|d=768|l2"
    private val oldConfig = """{"endpointId":"l","kind":"LLAMACPP_LOCAL","baseUrl":"/m/n.gguf","apiVersion":null,"model":"nomic-embed-v1.5","revision":null,"dimensions":null,"dim":256,"l2":true,"docPrefix":"search_document: ","queryPrefix":"search_query: ","maxInputChars":2000,"imageDim":768}"""
    private val newConfig = oldConfig.replace("/m/n.gguf", "/m/o.onnx").dropLast(1) + ""","textEngine":"onnx-q8@e9b6763"}"""
    private var targetEndpoint = "l"; private var targetCalls = 0; private var lockedInTarget = false; private var embedGate: CompletableDeferred<Unit>? = null
    private val target: suspend () -> RespecTarget? = {
        targetCalls++
        val e = object : Embedder {
            override val fingerprint = new
            override suspend fun embedDocuments(texts: List<String>) = texts.map { floatArrayOf(1f, 0f) }
            override suspend fun embedDocumentsUncached(texts: List<String>): List<FloatArray> { lockedInTarget = IndexTransitions.isLocked(); embedGate?.await(); return texts.map { floatArrayOf(1f, 0f) } }
            override suspend fun embedQuery(text: String) = floatArrayOf(1f, 0f)
        }
        RespecTarget(e, newConfig, targetEndpoint, "nomic-embed-v1.5", 768)
    }
    private val committed = mutableListOf<RespecDone>()
    private fun respec() = TextEngineRespec(spaces, files, target) { committed += it }

    private fun pair() { File(dir, OnnxTextAssets.MODEL_FILE).writeBytes(modelBytes); File(dir, OnnxTextAssets.VOCAB_FILE).writeBytes(vocabBytes) }
    private suspend fun seed() {
        db.openHelper.writableDatabase.execSQL("INSERT INTO embedding_space (id, fingerprint, configJson, dim, state, canaryJson, createdAt) VALUES ('A', '$old', '${oldConfig.replace("'", "''")}', 256, 'ACTIVE', '[]', 1)")
        db.memoryDao().insert(MemoryEntity("m1", null, "t", "note", "", MemoryTier.SHORT, 0.8, ReviewState.OK, false, 1, false, ""))
        db.embeddingDao().putVector(com.rokid.context.memory.db.MemoryVectorEntity("m1", "A", ByteArray(8)))
        db.frameVectorDao().upsert(listOf(FrameVectorEntity("expired", "A", ByteArray(12) { 9 })))
    }

    @Test fun withoutTheVerifiedPairNothingChanges() = runBlocking {
        seed()
        assertEquals(RespecStatus.FILES_MISSING, respec().run())
        File(dir, OnnxTextAssets.MODEL_FILE).writeBytes(modelBytes.copyOf(399)); File(dir, OnnxTextAssets.VOCAB_FILE).writeBytes(vocabBytes)
        assertEquals(RespecStatus.FILES_MISSING, respec().run())
        assertEquals(old, db.embeddingDao().space("A")!!.fingerprint); assertEquals(1, db.embeddingDao().vectorCount("A")); assertTrue(committed.isEmpty())
    }

    @Test fun thePairPushedOverAdbIsImportedAndTheRespecRunsOnceUnderTheLock() = runBlocking {
        seed()
        File(dir, "incoming/${OnnxTextAssets.MODEL_FILE}").writeBytes(modelBytes); File(dir, "incoming/${OnnxTextAssets.VOCAB_FILE}").writeBytes(vocabBytes)
        assertEquals(RespecStatus.DONE, respec().run())
        assertTrue("the canaries were computed under the process-wide lock", lockedInTarget); assertFalse(IndexTransitions.isLocked())
        val row = db.embeddingDao().space("A")!!
        assertEquals(new, row.fingerprint); assertTrue(SpaceFlags.reembedding(row.configJson)); assertEquals(0, db.embeddingDao().vectorCount("A"))
        assertEquals(1, db.frameVectorDao().forSpace("A", 10, 0).size)
        assertEquals(listOf("A"), committed.map { it.spaceId }); assertEquals(old, committed.single().oldFingerprint); assertEquals(new, committed.single().newFingerprint)
        assertEquals("pressing it again does nothing", RespecStatus.ALREADY_DONE, respec().run()); assertEquals(1, committed.size)
    }

    @Test fun otherBindingsAndABuildingRowAreNotApplicable() = runBlocking {
        seed(); pair()
        targetEndpoint = "someone-else"
        assertEquals(RespecStatus.NOT_APPLICABLE, respec().run())
        targetEndpoint = "l"
        db.openHelper.writableDatabase.execSQL("INSERT INTO embedding_space (id, fingerprint, configJson, dim, state, canaryJson, createdAt) VALUES ('B', 'x', '{}', 2, 'BUILDING', '[]', 2)")
        assertEquals(RespecStatus.BUILDING, respec().run())
        assertEquals(old, db.embeddingDao().space("A")!!.fingerprint)
    }

    /** Codex C3-C5 P2: a deterministic barrier through the REAL IndexMaintenance.run (no manual mutex holder, no sleeping): the respec is parked on the lock while the run embeds, and starts only when the run ends. */
    @Test fun theRespecWaitsForARunningMaintenanceAndNeverInterleaves() = runBlocking {
        seed(); pair()
        db.memoryDao().insert(MemoryEntity("m2", null, "t2", "note", "", MemoryTier.SHORT, 0.8, ReviewState.OK, false, 1, false, "")) // missing a vector: the run embeds
        val inEmbed = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val emb = object : Embedder {
            override val fingerprint = old
            override suspend fun embedDocuments(texts: List<String>): List<FloatArray> { inEmbed.complete(Unit); release.await(); return texts.map { FloatArray(256) { 1f } } }
            override suspend fun embedQuery(text: String) = floatArrayOf(1f, 0f)
        }
        val embedders = object : IndexEmbedders {
            override suspend fun bound() = BoundEmbedder(emb, oldConfig, 256)
            override suspend fun forSpace(space: com.rokid.context.memory.db.EmbeddingSpaceEntity): Embedder? = emb
        }
        val clock = object : IndexClock {
            override fun lastCanaryAt() = Long.MAX_VALUE / 2
            override fun markCanary(at: Long) = Unit
            override fun rebuildPending() = false
            override fun setRebuildPending(pending: Boolean) = Unit
            override fun consumedRebuild(): String? = null
            override fun consumeRebuild(token: String) = Unit
            override fun lastDiscard(): DiscardRecord? = null
            override fun recordDiscard(record: DiscardRecord?) = Unit
        }
        val run = async(Dispatchers.Default) { IndexMaintenance(spaces, embedders, clock, { 1L }).run() }
        inEmbed.await() // the real run holds the lock and is inside its embed call
        assertTrue(IndexTransitions.isLocked())
        val r = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { respec().run() } // runs up to its first suspension: the lock acquisition
        assertEquals("parked on the lock: its target was never asked", 0, targetCalls); assertFalse(r.isCompleted)
        release.complete(Unit); run.await()
        assertEquals(RespecStatus.DONE, r.await()); assertEquals(1, targetCalls)
    }

    // ---- the button ----

    @Test fun theButtonIsEnabledOnlyWhenTheFingerprintsDifferAndThePairVerifies() = runBlocking {
        pair(); val ready = files.status()
        assertTrue(ready is TextEngineStatus.Ready)
        assertTrue(TextEngineButton.decide(old, new, ready, false, 59_000) is TextEngineButtonState.Enabled)
        assertEquals(59_000, (TextEngineButton.decide(old, new, ready, false, 59_000) as TextEngineButtonState.Enabled).pendingMemories)
        assertEquals(TextEngineButtonState.Reason.FILES_MISSING, (TextEngineButton.decide(old, new, TextEngineStatus.Missing, false, 5) as TextEngineButtonState.Disabled).reason)
        assertEquals(TextEngineButtonState.Reason.FILES_INVALID, (TextEngineButton.decide(old, new, TextEngineStatus.Invalid("vocab", com.rokid.context.ai.local.OnnxTextAssetsException.Reason.WRONG_DIGEST), false, 5) as TextEngineButtonState.Disabled).reason)
        assertEquals("already done wins over everything", TextEngineButtonState.Reason.ALREADY_DONE, (TextEngineButton.decide(new, new, TextEngineStatus.Missing, false, 5) as TextEngineButtonState.Disabled).reason)
        assertEquals(TextEngineButtonState.Reason.BUILDING, (TextEngineButton.decide(old, new, ready, true, 5) as TextEngineButtonState.Disabled).reason)
        assertTrue(TextEngineButton.decide(null, new, ready, false, 0) is TextEngineButtonState.Hidden); assertTrue(TextEngineButton.decide(old, null, ready, false, 0) is TextEngineButtonState.Hidden)
        assertEquals(1, TextEngineButton.minutes(0)); assertEquals(50, TextEngineButton.minutes(59_000))
    }

    /** Codex C3-C5 P2: a refused adb import shows its own reason on the ONNX row, and Repair clears the refused candidates. */
    @Test fun aRefusedPushShowsItsReasonAndRepairClearsIt() = runBlocking {
        seed()
        File(dir, "incoming/${OnnxTextAssets.MODEL_FILE}").writeBytes(modelBytes.copyOf(399)); File(dir, "incoming/${OnnxTextAssets.VOCAB_FILE}").writeBytes(vocabBytes)
        assertEquals(TextEngineButtonState.Reason.IMPORT_REFUSED, (TextEngineButton.state(spaces, files, target) as TextEngineButtonState.Disabled).reason)
        files.removeEngineFiles()
        assertFalse(File(dir, "incoming/${OnnxTextAssets.MODEL_FILE}").exists()); assertEquals(null, com.rokid.context.ai.local.TextEngineAdmission.refusal)
        assertEquals(TextEngineButtonState.Reason.FILES_MISSING, (TextEngineButton.state(spaces, files, target) as TextEngineButtonState.Disabled).reason)
    }

    @Test fun theLiveStateReadsTheFilesAndTheRowAndIsDisabledAfterTheRespec() = runBlocking {
        seed()
        val t: suspend () -> RespecTarget? = target
        assertEquals(TextEngineButtonState.Reason.FILES_MISSING, (TextEngineButton.state(spaces, files, t) as TextEngineButtonState.Disabled).reason)
        pair()
        assertEquals(1, (TextEngineButton.state(spaces, files, t) as TextEngineButtonState.Enabled).pendingMemories)
        respec().run()
        assertEquals(TextEngineButtonState.Reason.ALREADY_DONE, (TextEngineButton.state(spaces, files, t) as TextEngineButtonState.Disabled).reason)
    }
}
