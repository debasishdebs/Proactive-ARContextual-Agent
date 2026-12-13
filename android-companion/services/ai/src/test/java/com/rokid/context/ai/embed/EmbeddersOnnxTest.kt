package com.rokid.context.ai.embed

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.EndpointKind
import com.rokid.context.ai.EndpointRepository
import com.rokid.context.ai.InMemoryKeyVault
import com.rokid.context.ai.Role
import com.rokid.context.ai.RoleBinding
import com.rokid.context.ai.RoleBindingRepository
import com.rokid.context.ai.UrlNormalizer
import com.rokid.context.ai.local.ModelFileVerifier
import com.rokid.context.ai.local.NomicBundle
import com.rokid.context.ai.local.NomicText
import com.rokid.context.ai.local.OnnxTextAssets
import com.rokid.context.ai.local.OnnxTextEngine
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.EmbeddingSpaceEntity
import com.rokid.context.memory.db.SpaceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

/** D7c C4: which text engine the binding and a stored space row get; ONNX space rows are refused by s62's own matching. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EmbeddersOnnxTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    private val endpoints = EndpointRepository(db.endpointDao(), InMemoryKeyVault())
    private val bindings = RoleBindingRepository(db.roleBindingDao(), endpoints)
    private val dir = File.createTempFile("embonnx", "").also { it.delete(); it.mkdirs() }
    private val gguf = File(dir, "nomic-embed-text-v1.5.Q8_0.gguf").also { it.writeBytes(byteArrayOf(1)) }
    private val modelBytes = ByteArray(300) { it.toByte() }; private val vocabBytes = ByteArray(40) { (it + 1).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private val engine = OnnxTextEngine(OnnxTextAssets(modelBytes.size.toLong(), sha(modelBytes), vocabBytes.size.toLong(), sha(vocabBytes), Dispatchers.Unconfined, verifyFile = ModelFileVerifier::verify))
    private var row: EmbeddingSpaceEntity? = null
    private val client = EmbeddingClient(native = { _, t, _ -> t.map { FloatArray(768) { i -> i + 1f } } })
    private val embedders = Embedders(endpoints, bindings, client, docVectors = DocVectorCache(), currentSpace = { row }, textEngine = engine)
    @After fun close() { db.close(); dir.deleteRecursively() }

    private suspend fun bindNomic() {
        db.endpointDao().upsert(com.rokid.context.memory.db.EndpointEntity("local_nomic", "Nomic", "LLAMACPP_LOCAL", gguf.path, null, NomicText.CATALOG_ID, EndpointRepository.keyRef("local_nomic"), "EMBEDDINGS", 1))
        bindings.set(RoleBinding(Role.EMBED, "local_nomic", NomicText.CATALOG_ID)).getOrThrow()
    }
    private fun pair() { File(dir, OnnxTextAssets.MODEL_FILE).writeBytes(modelBytes); File(dir, OnnxTextAssets.VOCAB_FILE).writeBytes(vocabBytes) }
    private fun rowOf(spec: EmbeddingSpec) = EmbeddingSpaceEntity("space_1", NomicBundle.fingerprint(768, spec.textEngine), spec.configJson(), 256, SpaceState.ACTIVE, "[]", 1)
    private suspend fun llamaSpec() = embedders.onnxTarget()!!.spec.copy(baseUrl = gguf.path, textEngine = null) // a legacy llama row's spec
    private fun vision() { NomicBundle.visionPath(gguf.path).also { it.parentFile?.mkdirs() }.writeBytes(byteArrayOf(1)) }

    /** Codex C3-C5 P2: a NEW Nomic space needs the verified ONNX pair and the vision file; llama stays only for existing legacy rows. */
    @Test fun aFreshSpaceNeedsTheVerifiedPairAndTheVisionFileNeverLlama() = runBlocking {
        bindNomic()
        assertNull("no files: no binding yet, never a fresh llama index", embedders.forBinding())
        pair(); assertNull("the pair without the vision file", embedders.forBinding())
        vision(); assertEquals(NomicBundle.ONNX_ENGINE, embedders.forBinding()!!.spec.textEngine)
    }

    @Test fun aLegacyLlamaRowKeepsItsLegacyFingerprint() = runBlocking {
        bindNomic(); row = rowOf(llamaSpec())
        val e = embedders.forBinding()!!
        assertNull(e.spec.textEngine); assertEquals(NomicBundle.fingerprint(), e.fingerprint); assertEquals(gguf.path, e.spec.baseUrl)
    }

    @Test fun aLlamaRowStaysLlamaEvenWhenThePairExists() = runBlocking {
        bindNomic(); val llama = llamaSpec(); row = rowOf(llama); pair()
        val e = embedders.forBinding()!!
        assertNull("the row decides, nothing switches by itself", e.spec.textEngine)
        assertEquals(NomicBundle.fingerprint(), e.fingerprint)
    }

    @Test fun anOnnxRowIsServedByOnnxAndHasItsOwnFingerprint() = runBlocking {
        bindNomic(); pair()
        val onnx = embedders.onnxTarget()!!
        assertEquals(NomicBundle.ONNX_ENGINE, onnx.spec.textEngine)
        assertEquals(NomicBundle.textOnnxPath(gguf.path).path, onnx.spec.baseUrl)
        row = rowOf(onnx.spec)
        val bound = embedders.forBinding()!!
        assertEquals(onnx.fingerprint, bound.fingerprint); assertEquals(NomicBundle.fingerprint(768, NomicBundle.ONNX_ENGINE), bound.fingerprint)
        assertNotNull("D7c's forSpace accepts its own ONNX row", embedders.forSpace(row!!))
    }

    @Test fun anOnnxRowWithoutThePairStaysOnnxAndFailsClosed() = runBlocking {
        bindNomic(); val spec = embedders.onnxTarget()!!.spec; row = rowOf(spec)
        val bound = embedders.forBinding()!!
        assertEquals("never switches back to llama by itself", NomicBundle.ONNX_ENGINE, bound.spec.textEngine)
        try { bound.embedDocuments(listOf("x")); throw AssertionError("must refuse") } catch (e: com.rokid.context.ai.local.OnnxTextAssetsException) { assertEquals(com.rokid.context.ai.local.OnnxTextAssetsException.Reason.MISSING, e.reason) }
    }

    @Test fun noSpaceWithAVerifiedPairBuildsAnOnnxSpace() = runBlocking {
        bindNomic(); pair(); vision()
        assertEquals(NomicBundle.ONNX_ENGINE, embedders.forBinding()!!.spec.textEngine)
    }

    // ---- s62 compatibility: the logic of s62's forSpace (commit 8d985fba2, Embedders.kt) copied as a fixture ----

    private fun s62SameTarget(k1: EndpointKind, u1: String, k2: EndpointKind, u2: String): Boolean {
        fun norm(url: String, kind: EndpointKind) = UrlNormalizer.normalize(url, kind).getOrNull() ?: url.trim().trimEnd('/')
        return k1 == k2 && norm(u1, k1) == norm(u2, k2)
    }

    /** s62's EmbeddingSpec.fromConfig reads exactly the keys it knows and ignores the rest. */
    private fun s62FromConfig(json: String): Triple<String, String, String>? = runCatching {
        val o = Json.parseToJsonElement(json).jsonObject
        Triple((o["endpointId"] as JsonPrimitive).content, (o["kind"] as JsonPrimitive).content, (o["baseUrl"] as JsonPrimitive).content)
    }.getOrNull()

    @Test fun s62ParsesAnOnnxConfigButItsForSpaceMatchingRefusesIt() = runBlocking {
        bindNomic(); val e = endpoints.byId("local_nomic")!!
        val onnx = embedders.onnxTarget()!!.spec
        val (_, kind, baseUrl) = s62FromConfig(onnx.configJson())!!
        assertEquals("s62 parses the config (unknown keys ignored)", "LLAMACPP_LOCAL", kind)
        assertEquals("s62 forSpace -> null: its endpoint-vs-spec target comparison fails, so s62 never queries or fills ONNX vectors with llama", false,
            s62SameTarget(e.kind, e.baseUrl, EndpointKind.valueOf(kind), baseUrl))
        // the legacy row is still accepted by both
        val legacy = llamaSpec()
        assertTrue(s62SameTarget(e.kind, e.baseUrl, legacy.kind, legacy.baseUrl))
        assertTrue(NomicBundle.textOnnxPath(e.baseUrl).path != e.baseUrl)
    }
}
