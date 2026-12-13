package com.rokid.context.ai.embed

import com.rokid.context.ai.EndpointKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Test

class EmbeddingSpecTest {
    private val s = EmbeddingSpec("ep1", EndpointKind.OLLAMA, "http://box.local:11434", null, "nomic-embed-text", "sha256:abc", null, 768, true,
        "search_document: ", "search_query: ", 2_000)

    @Test fun fingerprintIgnoresTheEndpointIdButNotTheConfig() {
        assertEquals(s.fingerprint, s.copy(endpointId = "renamed").fingerprint)
        listOf(s.copy(model = "bge-m3"), s.copy(revision = "sha256:def"), s.copy(dim = 1024), s.copy(queryPrefix = ""), s.copy(l2 = false),
            s.copy(baseUrl = "http://other.local:11434"), s.copy(maxInputChars = 512), s.copy(dimensions = 256))
            .forEach { assertNotEquals(it.toString(), s.fingerprint, it.fingerprint) }
        assertEquals(64, s.fingerprint.length)
    }

    @Test fun configRoundTrips() {
        assertEquals(s, EmbeddingSpec.fromConfig(s.configJson()))
        assertEquals(null, EmbeddingSpec.fromConfig("{not json"))
    }

    @Test fun prefixRulesForKnownFamilies() {
        assertEquals("search_document: " to "search_query: ", PrefixRules.forModel("nomic-embed-text:latest"))
        assertEquals("passage: " to "query: ", PrefixRules.forModel("intfloat/multilingual-e5-large"))
        assertEquals("" to "", PrefixRules.forModel("bge-m3"))
    }

    // ---- D7c C4: the text engine key is written only when set; every legacy string stays byte-identical ----

    private val legacyNomic = EmbeddingSpec("l", EndpointKind.LLAMACPP_LOCAL, "/data/models/n.gguf", null, "nomic-embed-v1.5", null, null, 256, true, "search_document: ", "search_query: ", 2_000, imageDim = 768)

    @Test fun legacyIdentityJsonAndFingerprintsAreByteIdentical() {
        // literal strings and digests computed independently of this code (python: sorted keys, compact json, sha256)
        assertEquals(
            """{"apiVersion":null,"baseUrl":"/data/models/n.gguf","dim":256,"dimensions":null,"docPrefix":"search_document: ","imageDim":768,"kind":"LLAMACPP_LOCAL","l2":true,"maxInputChars":2000,"model":"nomic-embed-v1.5","queryPrefix":"search_query: ","revision":null}""",
            legacyNomic.identityJson(),
        )
        assertEquals("a5d1fc27c02eedd345fdd29c5a534bd1d638e6e859c1a3a0be7bec99cf6ec0c5", legacyNomic.fingerprint)
        assertEquals("e30fb451cdb24efa5c90677182bfe1be8f65513476a719d4612c96e65b6cfebf", s.fingerprint)
        assertFalse("textEngine" in legacyNomic.identityJson()); assertFalse("textEngine" in legacyNomic.configJson())
        assertEquals("nomic-embed-text-v1.5|mean|ln|d=256|l2+nomic-embed-vision-v1.5|cls|l2|d=768|l2", com.rokid.context.ai.local.NomicBundle.fingerprint())
    }

    @Test fun theEngineKeyIsWrittenOnlyWhenSetAndChangesTheIdentity() {
        val onnx = legacyNomic.copy(textEngine = com.rokid.context.ai.local.NomicBundle.ONNX_ENGINE)
        assertTrue("\"textEngine\":\"onnx-q8@e9b6763\"" in onnx.identityJson())
        assertNotEquals(legacyNomic.fingerprint, onnx.fingerprint)
        assertEquals(onnx, EmbeddingSpec.fromConfig(onnx.configJson()))
        assertNull(EmbeddingSpec.fromConfig(legacyNomic.configJson())!!.textEngine)
        // a config of an older build (no key) is llama
        assertNull(EmbeddingSpec.fromConfig("""{"apiVersion":null,"baseUrl":"/m/n.gguf","dim":256,"dimensions":null,"docPrefix":"search_document: ","kind":"LLAMACPP_LOCAL","l2":true,"maxInputChars":2000,"model":"nomic-embed-v1.5","queryPrefix":"search_query: ","revision":null,"endpointId":"l"}""")!!.textEngine)
    }
}
