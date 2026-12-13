package com.rokid.context.ai.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.sqrt

/**
 * Real ONNX Runtime against the laptop reference vector (synthetic sentence). Skipped unless NOMIC_TEXT_ONNX points at the private
 * model_quantized.onnx (NEVER in the repo) AND a desktop ONNX Runtime is on the test classpath (ORT_DESKTOP_JAR, see build.gradle.kts).
 */
class OnnxTextEmbedderRealOrtTest {
    @Test fun matchesTheLaptopReference() = runBlocking {
        val model = System.getenv("NOMIC_TEXT_ONNX")?.let(::File)?.takeIf { it.isFile }
        assumeTrue("NOMIC_TEXT_ONNX not set: skipped", model != null)
        val vocabStream = javaClass.classLoader!!.getResourceAsStream("nomic/vocab.txt")!!
        val vocab = File.createTempFile("vocab", ".txt").also { it.deleteOnExit(); it.writeBytes(vocabStream.readBytes()) }
        val ref = Json.parseToJsonElement(javaClass.classLoader!!.getResourceAsStream("nomic/text_reference.json")!!.bufferedReader().readText()).jsonObject
        val want = ref.getValue("pooled").jsonArray.map { it.jsonPrimitive.double }
        val text = ref.getValue("text").jsonPrimitive.content
        val e = OnnxTextEmbedder(model!!, vocab, threads = 2)
        try {
            val got = try { e.raw(listOf(text)).single() } catch (x: Throwable) {
                if (x is UnsatisfiedLinkError || x is NoClassDefFoundError || x is ExceptionInInitializerError || x is OnnxTextUnavailableException) assumeNoException("no desktop ONNX Runtime", x)
                throw x
            }
            assertEquals(768, got.size)
            var dot = 0.0; var a = 0.0; var b = 0.0
            for (i in 0 until 768) { dot += got[i] * want[i]; a += got[i].toDouble() * got[i]; b += want[i] * want[i] }
            val cos = dot / (sqrt(a) * sqrt(b))
            println("NOMIC_TEXT_REAL_ORT cos=$cos")
            assertTrue("cos $cos", cos >= 0.9999)
        } finally { e.close() }
    }
}
