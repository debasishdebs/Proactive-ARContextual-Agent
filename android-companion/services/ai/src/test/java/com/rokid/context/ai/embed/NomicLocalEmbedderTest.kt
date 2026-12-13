package com.rokid.context.ai.embed

import com.rokid.context.ai.Capability
import com.rokid.context.ai.Endpoint
import com.rokid.context.ai.EndpointKind
import com.rokid.context.ai.local.NomicText
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** The on-device path: bge stays exactly as before; the Nomic catalog model always goes through LayerNorm. */
class NomicLocalEmbedderTest {
    private class Calls { val texts = mutableListOf<String>(); val normalize = mutableListOf<Boolean>() }

    private fun client(calls: Calls, raw: (String) -> FloatArray) = EmbeddingClient(native = { _, texts, normalize ->
        calls.normalize += normalize; calls.texts += texts; texts.map(raw)
    })

    private fun local(model: String) = Endpoint("l", "L", EndpointKind.LLAMACPP_LOCAL, "/m/$model.gguf", null, listOf(model), setOf(Capability.EMBEDDINGS), 1)

    @Test fun bgeBehaviourUnchanged() = runBlocking {
        val calls = Calls()
        val spec = EmbeddingSpec("l", EndpointKind.LLAMACPP_LOCAL, "/m/bge.gguf", null, "bge-small-en-v1.5-q8", null, null, 4, true, "", "", 2_000)
        val emb = EndpointEmbedder(spec, local("bge-small-en-v1.5-q8"), null, client(calls) { floatArrayOf(3f, 4f, 0f, 0f) })
        val v = emb.embedDocuments(listOf("milk")).single()
        assertArrayEquals(floatArrayOf(0.6f, 0.8f, 0f, 0f), v, 1e-6f)
        assertEquals(listOf("milk"), calls.texts) // no prefix
        assertEquals(listOf(true), calls.normalize) // native L2 stays on
        assertEquals(spec.fingerprint, emb.fingerprint) // same sha-256 space identity as before
        assertArrayEquals(v, emb.embedQueryFull("milk").let { it }, 1e-6f)
    }

    @Test fun nomicGoesThroughLayerNormAndShortens() = runBlocking {
        val calls = Calls()
        val raw = FloatArray(NomicText.FULL_DIMS) { (it % 7).toFloat() + 10f }
        val spec = EmbeddingSpec("l", EndpointKind.LLAMACPP_LOCAL, "/m/n.gguf", null, NomicText.CATALOG_ID, null, null, 256, true, NomicText.DOC, NomicText.QUERY, 2_000)
        val emb = EndpointEmbedder(spec, local(NomicText.CATALOG_ID), null, client(calls) { raw })
        val doc = emb.embedDocuments(listOf("milk")).single()
        assertEquals(listOf("search_document: milk"), calls.texts)
        assertEquals(listOf(false), calls.normalize)
        assertArrayEquals(NomicText.shorten(NomicText.layerNorm(raw), 256), doc, 1e-6f)
        assertEquals(256, doc.size)
        assertEquals(1.0, sqrt(doc.sumOf { (it * it).toDouble() }), 1e-5)
        assertEquals(com.rokid.context.ai.local.NomicBundle.fingerprint(), emb.fingerprint)
        val q = emb.embedQuery("milk"); assertEquals(256, q.size)
        assertEquals("search_query: milk", calls.texts.last())
        val full = emb.embedQueryFull("milk")
        assertEquals(768, full.size); assertArrayEquals(NomicText.shorten(NomicText.layerNorm(raw), 768), full, 1e-6f)
        assertTrue(emb.modalities == setOf(com.rokid.context.memory.Modality.TEXT))
    }

    @Test fun nomicBatchesQueriesInOneNativeCallWithTheSameVectors() = runBlocking {
        val calls = Calls(); var batches = 0
        val raw = FloatArray(NomicText.FULL_DIMS) { (it % 7).toFloat() + 10f }
        val c = EmbeddingClient(native = { _, texts, normalize -> batches++; calls.normalize += normalize; calls.texts += texts; texts.map { raw } })
        val spec = EmbeddingSpec("l", EndpointKind.LLAMACPP_LOCAL, "/m/n.gguf", null, NomicText.CATALOG_ID, null, null, 256, true, NomicText.DOC, NomicText.QUERY, 2_000)
        val emb = EndpointEmbedder(spec, local(NomicText.CATALOG_ID), null, c)
        val out = emb.embedQueriesFull(listOf("a", "b", "c"))
        assertEquals(1, batches); assertEquals(listOf("search_query: a", "search_query: b", "search_query: c"), calls.texts)
        assertEquals(3, out.size)
        out.forEach { assertArrayEquals(NomicText.shorten(NomicText.layerNorm(raw), 768), it, 1e-6f) }
    }

    private fun modelFile(): java.io.File = java.io.File.createTempFile("mdl", ".gguf").apply { writeText("a"); deleteOnExit() }
    private fun bgeSpec(path: String) = EmbeddingSpec("l", EndpointKind.LLAMACPP_LOCAL, path, null, "bge-small-en-v1.5-q8", null, null, 4, true, "", "", 2_000)
    private fun bgeLocal(path: String) = Endpoint("l", "L", EndpointKind.LLAMACPP_LOCAL, path, null, listOf("bge-small-en-v1.5-q8"), setOf(Capability.EMBEDDINGS), 1)
    private val raw = { t: String -> floatArrayOf(t.length.toFloat(), 4f, 0f, 0f) }

    /** D7a: the same text for the same identity is embedded once (twice in one call, again in a later call); the vectors are unchanged and every slot is its own array. */
    @Test fun documentTextIsEmbeddedAtMostOncePerSpace() = runBlocking {
        val f = modelFile(); val calls = Calls()
        val plain = EndpointEmbedder(bgeSpec(f.path), bgeLocal(f.path), null, client(Calls(), raw)).embedDocuments(listOf("milk", "eggs", "milk"))
        val emb = EndpointEmbedder(bgeSpec(f.path), bgeLocal(f.path), null, client(calls, raw), docCache = DocVectorCache())
        val first = emb.embedDocuments(listOf("milk", "eggs", "milk"))
        assertEquals(listOf("milk", "eggs"), calls.texts)
        val again = emb.embedDocuments(listOf("eggs", "bread", "milk"))
        assertEquals(listOf("milk", "eggs", "bread"), calls.texts)
        first.zip(plain).forEach { (a, b) -> assertArrayEquals(b, a, 0f) }
        assertArrayEquals(plain[1], again[0], 0f); assertArrayEquals(plain[0], again[2], 0f)
        assertTrue("slots are separate arrays", first[0] !== first[2])
        again[0][0] = 99f
        assertArrayEquals(plain[1], emb.embedDocuments(listOf("eggs")).single(), 0f)
    }

    /** D7a review P1: with the cache on, the uncached path sees a model that changed behind the same identity; documents may still come from the cache. */
    @Test fun uncachedDocumentsSeeAChangedModelThroughTheCache() = runBlocking {
        val f = modelFile(); var scale = 1f
        val c = EmbeddingClient(native = { _, texts, _ -> texts.map { floatArrayOf(3f * scale, 4f, 0f, 0f) } })
        val emb = EndpointEmbedder(bgeSpec(f.path), bgeLocal(f.path), null, c, docCache = DocVectorCache())
        val before = emb.embedDocuments(listOf("milk")).single()
        scale = -1f // the model silently changed
        assertArrayEquals(before, emb.embedDocuments(listOf("milk")).single(), 0f) // the remembered one
        assertEquals(-0.6f, emb.embedDocumentsUncached(listOf("milk")).single()[0], 1e-6f)
    }

    /** D7a review P2-a: a put from a call that started before Delete all (clear) is refused. */
    @Test fun anInFlightEmbedFinishingAfterAWipeStoresNothing() = runBlocking {
        val f = modelFile(); val cache = DocVectorCache(); val calls = Calls()
        lateinit var emb: EndpointEmbedder
        val c = EmbeddingClient(native = { _, texts, _ -> calls.texts += texts; cache.clear(); texts.map(raw) }) // the wipe lands while the model runs
        emb = EndpointEmbedder(bgeSpec(f.path), bgeLocal(f.path), null, c, docCache = cache)
        emb.embedDocuments(listOf("milk"))
        emb.embedDocuments(listOf("milk"))
        assertEquals(listOf("milk", "milk"), calls.texts) // nothing was remembered across the wipe
    }

    /** D7a review P2-b: replacing the model file at the same path (other stamp) never returns the old vectors; a remote binding without a revision is never reused. */
    @Test fun aReplacedModelFileOrAnUnversionedRemoteReusesNothing() = runBlocking {
        val f = modelFile(); val calls = Calls(); val cache = DocVectorCache()
        val emb = EndpointEmbedder(bgeSpec(f.path), bgeLocal(f.path), null, client(calls, raw), docCache = cache)
        emb.embedDocuments(listOf("milk"))
        f.writeText("a longer replacement"); f.setLastModified(f.lastModified() + 5_000)
        emb.embedDocuments(listOf("milk"))
        assertEquals(listOf("milk", "milk"), calls.texts)
        val remote = EmbeddingSpec("r", EndpointKind.OPENAI_COMPAT, "https://x", null, "m", null, null, 4, true, "", "", 2_000)
        assertEquals(null, EmbedIdentity.of(remote))
        assertTrue(EmbedIdentity.of(remote.copy(revision = "v1")) != null)
    }
}
