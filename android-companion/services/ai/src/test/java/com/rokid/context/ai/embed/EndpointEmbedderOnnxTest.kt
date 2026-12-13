package com.rokid.context.ai.embed

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.Capability
import com.rokid.context.ai.Endpoint
import com.rokid.context.ai.EndpointKind
import com.rokid.context.ai.local.HiddenStates
import com.rokid.context.ai.local.IdleScheduler
import com.rokid.context.ai.local.ModelFileVerifier
import com.rokid.context.ai.local.NomicBundle
import com.rokid.context.ai.local.NomicText
import com.rokid.context.ai.local.NomicTextSession
import com.rokid.context.ai.local.NomicVision
import com.rokid.context.ai.local.NomicWordPiece
import com.rokid.context.ai.local.OnnxTextAssets
import com.rokid.context.ai.local.OnnxTextAssetsException
import com.rokid.context.ai.local.OnnxTextEmbedder
import com.rokid.context.ai.local.OnnxTextEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import kotlin.math.sqrt

/** D7c C4: the ONNX engine inside [EndpointEmbedder]: engine selection, verification before the cache, pair-scoped cache, batch one, 768 query and 256 stored paths. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EndpointEmbedderOnnxTest {
    private lateinit var dir: File
    private lateinit var gguf: File
    private val modelBytes = ByteArray(2000) { (it * 5).toByte() }
    private val vocabBytes = ByteArray(200) { (it * 3).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private val tok = NomicWordPiece(mapOf("[PAD]" to 0, "[UNK]" to 9, "[CLS]" to 1, "[SEP]" to 2, "[MASK]" to 3, "a" to 4, "b" to 5, "c" to 6, "search" to 10, "_" to 11, "query" to 12, "document" to 13, ":" to 14))

    private class Session : NomicTextSession {
        val ids = ArrayList<List<Long>>()
        override fun run(ids: LongArray, mask: LongArray): HiddenStates {
            this.ids += ids.toList()
            return HiddenStates(longArrayOf(1, ids.size.toLong(), 768), FloatArray(ids.size * 768) { ((it % 768) + 1) * (1f + 0.01f * ids.size) })
        }
        override fun close() {}
    }
    private val session = Session()
    private var nativeCalls = 0
    private val client = EmbeddingClient(native = { _, t, _ -> nativeCalls++; t.map { FloatArray(768) { 1f } } })

    private fun assets() = OnnxTextAssets(modelBytes.size.toLong(), sha(modelBytes), vocabBytes.size.toLong(), sha(vocabBytes), Dispatchers.Unconfined, verifyFile = ModelFileVerifier::verify)
    private fun engine(a: OnnxTextAssets) = OnnxTextEngine(a) { m, v, aa -> OnnxTextEmbedder(m, v, assets = aa, sessionFactory = { _, _ -> session }, tokenizerLoader = { tok },
        scheduler = IdleScheduler { _, _ -> AutoCloseable { } }, dispatcher = Dispatchers.Unconfined) }

    @Before fun setUp() {
        dir = File.createTempFile("onnxembed", "").also { it.delete(); it.mkdirs() }
        gguf = File(dir, "nomic-embed-text-v1.5.Q8_0.gguf").also { it.writeBytes(byteArrayOf(1)) }
        writeModel(1_700_000_000_000); writeVocab(vocabBytes, 1_700_000_000_000)
    }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun writeModel(mtime: Long) { File(dir, OnnxTextAssets.MODEL_FILE).also { it.writeBytes(modelBytes); it.setLastModified(mtime) } }
    private fun writeVocab(b: ByteArray, mtime: Long) { File(dir, OnnxTextAssets.VOCAB_FILE).also { it.writeBytes(b); it.setLastModified(mtime) } }

    private val endpoint get() = Endpoint("l", "L", EndpointKind.LLAMACPP_LOCAL, gguf.path, null, listOf(NomicText.CATALOG_ID), setOf(Capability.EMBEDDINGS), 1)
    private fun onnxSpec() = EmbeddingSpec("l", EndpointKind.LLAMACPP_LOCAL, NomicBundle.textOnnxPath(gguf.path).path, null, NomicText.CATALOG_ID, null, null, 256, true,
        NomicText.DOC, NomicText.QUERY, 2_000, NomicVision.STORED_DIMS, NomicBundle.ONNX_ENGINE)
    private fun embedder(a: OnnxTextAssets, cache: DocVectorCache? = null) = EndpointEmbedder(onnxSpec(), endpoint, null, client, docCache = cache, textEngine = engine(a))

    private fun norm(v: FloatArray) = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()

    @Test fun anOnnxSpecEmbedsWithOnnxNeverWithLlama() = runBlocking {
        val e = embedder(assets())
        assertEquals(NomicBundle.fingerprint(NomicVision.STORED_DIMS, NomicBundle.ONNX_ENGINE), e.fingerprint)
        assertNotEquals(NomicBundle.fingerprint(), e.fingerprint)
        val v = e.embedDocuments(listOf("a")).single()
        assertEquals("stored path: 256, unit length", 256, v.size); assertEquals(1f, norm(v), 1e-4f)
        assertEquals(0, nativeCalls)
    }

    @Test fun theFull768QueryPathAndTheStored256PathBothWork() = runBlocking {
        val e = embedder(assets())
        val full = e.embedQueryFull("a"); val stored = e.embedQuery("a")
        assertEquals(768, full.size); assertEquals(1f, norm(full), 1e-4f)
        assertEquals(256, stored.size); assertEquals(1f, norm(stored), 1e-4f)
        val n = norm(full.copyOf(256))
        for (i in 0 until 256) assertEquals("the stored path is the first 256 of the same LayerNormed vector, re-normalised", full[i] / n, stored[i], 1e-5f)
        assertEquals(768, e.embedQueriesFull(listOf("a", "b")).first().size)
    }

    @Test fun queryAndDocumentPrefixesAreUnchanged() = runBlocking {
        val e = embedder(assets())
        e.embedQuery("a"); e.embedDocuments(listOf("a"))
        // [CLS] search _ query : a [SEP]  and  [CLS] search _ document : a [SEP]
        assertEquals(listOf(1L, 10L, 11L, 12L, 14L, 4L, 2L), session.ids[0])
        assertEquals(listOf(1L, 10L, 11L, 13L, 14L, 4L, 2L), session.ids[1])
    }

    @Test fun textsRunOneAtATimeUnpadded() = runBlocking {
        val e = embedder(assets())
        e.embedDocuments(listOf("a", "a b", "a b c"))
        assertEquals(listOf(7, 8, 9), session.ids.map { it.size })
    }

    @Test fun verificationRunsBeforeTheDocumentCacheAndTheCacheIsScopedToThePairGeneration() = runBlocking {
        val cache = DocVectorCache(); val a = assets()
        val e = embedder(a, cache)
        e.embedDocuments(listOf("a")); assertEquals(1, session.ids.size)
        e.embedDocuments(listOf("a")); assertEquals("same pair generation: served from the cache", 1, session.ids.size)
        // a same-size WRONG vocabulary arrives (new mtime): the pair no longer verifies, so NOTHING is served, not even a cached vector
        writeVocab(vocabBytes.copyOf().also { it[0] = (it[0] + 1).toByte() }, 1_700_000_900_000)
        try { e.embedDocuments(listOf("a")); fail("must refuse before the cache is asked") } catch (x: OnnxTextAssetsException) { assertEquals(OnnxTextAssetsException.Reason.WRONG_DIGEST, x.reason) }
        try { e.embedQuery("a"); fail() } catch (_: OnnxTextAssetsException) { }
        assertEquals("nothing was embedded or served", 1, session.ids.size)
        // the good vocabulary comes back as a new file (new mtime): a new generation, so the cached vector of the old one is not reused
        writeVocab(vocabBytes, 1_700_000_999_000)
        e.embedDocuments(listOf("a")); assertEquals("new pair generation: embedded again", 2, session.ids.size)
    }

    @Test fun aMissingPairRefusesWithATypedReason() = runBlocking {
        File(dir, OnnxTextAssets.VOCAB_FILE).delete()
        try { embedder(assets(), DocVectorCache()).embedDocuments(listOf("a")); fail() } catch (x: OnnxTextAssetsException) { assertEquals(OnnxTextAssetsException.Reason.MISSING, x.reason) }
        assertEquals(0, nativeCalls); assertTrue(session.ids.isEmpty())
    }

    @Test fun anOnnxSpecHasNoIdentityWithoutVerification() {
        assertEquals(null, EmbedIdentity.of(onnxSpec()))
    }
}
