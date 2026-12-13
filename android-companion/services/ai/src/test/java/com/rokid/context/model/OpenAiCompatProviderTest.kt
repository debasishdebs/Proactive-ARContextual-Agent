package com.rokid.context.model

import com.rokid.context.ai.ProviderHttpException
import com.rokid.context.ai.ProviderResponseException
import com.rokid.context.model.provider.OpenAiCompatProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import com.rokid.context.ai.Http
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiCompatProviderTest {
    // A key is never sent over http (KeyTransport.requireSecure), so the fixture serves https and trusts its own certificate.
    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
    private val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
    private val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
    private val client = Http.modelClient().newBuilder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build()
    private val server = MockWebServer().apply { useHttps(serverTls.sslSocketFactory(), false); start() }
    @After fun stop() = server.shutdown()
    private fun url() = server.url("/").toString().trimEnd('/')
    private val ok = """{"choices":[{"message":{"content":"{\"answer\":\"hi\"}"}}],"usage":{"prompt_tokens":12,"completion_tokens":5}}"""

    @Test fun strictJsonSchemaTemperatureAndTokensAreSentAndUsageRead() = runTest {
        server.enqueue(MockResponse().setBody(ok))
        val schema = JsonObject(mapOf("type" to JsonPrimitive("object")))
        val reply = OpenAiCompatProvider(url(), "k", "gpt", style = OpenAiCompatProvider.ApiStyle.AZURE, client = client)
            .complete(ModelRequest("q", temperature = 0.7, maxTokens = 64, format = WireFormat.JsonSchema("ANSWER", schema)))
        assertEquals("{\"answer\":\"hi\"}", reply.text)
        assertEquals(12, reply.promptTokens); assertEquals(5, reply.completionTokens)
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("0.7", body["temperature"]!!.jsonPrimitive.content)
        assertEquals("64", body["max_completion_tokens"]!!.jsonPrimitive.content)
        val rf = body["response_format"]!!.jsonObject
        assertEquals("json_schema", rf["type"]!!.jsonPrimitive.content)
        assertEquals("true", rf["json_schema"]!!.jsonObject["strict"]!!.jsonPrimitive.content)
        assertEquals(schema, rf["json_schema"]!!.jsonObject["schema"])
    }

    @Test fun defaultsWhenTheBindingSetsNothingAndNoResponseFormat() = runTest {
        server.enqueue(MockResponse().setBody(ok))
        OpenAiCompatProvider(url(), "k", "m", style = OpenAiCompatProvider.ApiStyle.OPENAI, client = client).complete(ModelRequest("q"))
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("0.2", body["temperature"]!!.jsonPrimitive.content)
        assertEquals(ModelRequest.DEFAULT_MAX_TOKENS.toString(), body["max_completion_tokens"]!!.jsonPrimitive.content)
        assertEquals("m", body["model"]!!.jsonPrimitive.content)
        assertFalse("response_format" in body)
    }

    /** OBS-R3-1: finish_reason "length" is reported, so RoleRunner can retry with a larger cap. */
    @Test fun aReplyStoppedAtTheTokenCapIsMarkedTruncated() = runTest {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":""},"finish_reason":"length"}]}"""))
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"{}"},"finish_reason":"stop"}]}"""))
        val p = OpenAiCompatProvider(url(), "k", "m", client = client)
        val cut = p.complete(ModelRequest("q"))
        assertEquals("", cut.text); assertTrue(cut.truncated)
        assertFalse(p.complete(ModelRequest("q")).truncated)
    }

    /** OBS-R3-1: a refusal has `content: null`; it was read as the text "null" (valid JSON, wrong type). */
    @Test fun aNullContentRefusalIsEmptyTextNotTheWordNull() = runTest {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":null,"refusal":"I can't help with that"},"finish_reason":"stop"}]}"""))
        val reply = OpenAiCompatProvider(url(), "k", "m", client = client).complete(ModelRequest("q"))
        assertEquals("", reply.text)
    }

    @Test fun nonSuccessIsTypedWithItsCode() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setBody("slow"))
        val e = runCatching { OpenAiCompatProvider(url(), "k", "m", client = client).complete(ModelRequest("q")) }.exceptionOrNull()
        assertTrue(e is ProviderHttpException); assertEquals(429, (e as ProviderHttpException).code)
    }

    @Test fun anUnusable2xxReplyIsAProviderResponseExceptionNeverARawParseError() = runTest {
        for (body in listOf("not json at all", "[1,2]", """{"choices":[{"message":{"content":{"a":1}}}]}""", """{"choices":[{"message":{}}]}""", """{"choices":[{"message":{"content":[]}}]}""")) {
            server.enqueue(MockResponse().setBody(body))
            val e = runCatching { OpenAiCompatProvider(url(), "k", "m", client = client).complete(ModelRequest("q")) }.exceptionOrNull()
            assertTrue("$body -> $e", e is ProviderResponseException)
        }
    }

    @Test fun redirectsAreNotFollowed() = runTest {
        val other = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/x").toString()))
            val e = runCatching { OpenAiCompatProvider(url(), "k", "m", client = client).complete(ModelRequest("q")) }.exceptionOrNull() as ProviderHttpException
            assertEquals(302, e.code); assertEquals(0, other.requestCount)
        } finally { other.shutdown() }
    }

    /** Phase 5 T2 carry: a server that reports no usage still answers; the counts are just unknown. */
    @Test fun aReplyWithoutUsageHasNoTokenCounts() = runTest {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"hi"}}]}"""))
        val r = OpenAiCompatProvider(url(), "k", "m", style = OpenAiCompatProvider.ApiStyle.OPENAI, client = client).complete(ModelRequest("q"))
        assertEquals("hi", r.text); assertEquals(null, r.promptTokens); assertEquals(null, r.completionTokens)
    }

    private val temperature400 = """{"error":{"message":"Unsupported value: 'temperature' does not support 0.2 with this model. Only the default (1) value is supported.","type":"invalid_request_error","param":"temperature","code":"unsupported_value"}}"""
    private fun bodyOf(r: okhttp3.mockwebserver.RecordedRequest) = Json.parseToJsonElement(r.body.readUtf8()).jsonObject

    /** One request per call: the first 400 for the temperature is reported (the router sends the call again through its own gate) and remembered per deployment. */
    @Test fun aTemperatureRejectionIsReportedAndRememberedPerDeploymentWithoutAnInternalResend() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody(temperature400))
        server.enqueue(MockResponse().setBody(ok))
        val e = runCatching { OpenAiCompatProvider(url(), "k", "default-temperature-only-1", client = client).complete(ModelRequest("q")) }.exceptionOrNull()
        assertTrue(e is ProviderHttpException); assertTrue((e as ProviderHttpException).temperatureRejected)
        assertEquals("no resend inside the provider", 1, server.requestCount)
        assertTrue("temperature" in bodyOf(server.takeRequest()))
        // a NEW provider instance (the cache is per deployment, not per object) leaves the field out; another deployment still sends it
        assertEquals("{\"answer\":\"hi\"}", OpenAiCompatProvider(url(), "k", "default-temperature-only-1", client = client).complete(ModelRequest("q")).text)
        assertFalse("temperature" in bodyOf(server.takeRequest()))
        server.enqueue(MockResponse().setBody(ok))
        OpenAiCompatProvider(url(), "k", "another-deployment-1", client = client).complete(ModelRequest("q"))
        assertTrue("temperature" in bodyOf(server.takeRequest()))
        // the request already left the field out: a repeat of the same 400 is NOT a reason to send the call again
        server.enqueue(MockResponse().setResponseCode(400).setBody(temperature400))
        val again = runCatching { OpenAiCompatProvider(url(), "k", "default-temperature-only-1", client = client).complete(ModelRequest("q")) }.exceptionOrNull() as ProviderHttpException
        assertFalse(again.temperatureRejected)
        assertFalse("temperature" in bodyOf(server.takeRequest()))
    }

    /** Only the structured temperature rejection is remembered: any other 400 stays a real rejection and the next call still sends the field. */
    @Test fun anotherBadRequestIsNeitherFlaggedNorRemembered() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"content_filter","message":"blocked"}}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"unsupported_value","param":"response_format","message":"the temperature of this schema is unsupported"}}"""))
        server.enqueue(MockResponse().setBody(ok))
        val p = OpenAiCompatProvider(url(), "k", "default-temperature-only-2", client = client)
        val e1 = runCatching { p.complete(ModelRequest("q")) }.exceptionOrNull() as ProviderHttpException
        val e2 = runCatching { p.complete(ModelRequest("q")) }.exceptionOrNull() as ProviderHttpException
        assertFalse(e1.temperatureRejected); assertFalse(e2.temperatureRejected)
        p.complete(ModelRequest("q"))
        repeat(3) { assertTrue("temperature" in bodyOf(server.takeRequest())) }
    }
}
