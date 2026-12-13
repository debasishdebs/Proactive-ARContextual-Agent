package com.rokid.context.ai.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

/**
 * Exact-id parity with HF tokenizers 0.22.2 (goldens from `make_text_golden.py`). Runs on Robolectric (Android ICU/Character data) as the
 * repo has no connected-test setup for :services:ai text; the same classes are also on the androidTest classpath through the shared resources.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class NomicWordPieceTest {
    private fun res(name: String) = javaClass.classLoader!!.getResourceAsStream("nomic/$name") ?: error("missing $name")
    private val tok by lazy { NomicWordPiece.load(res("vocab.txt")) }

    @Test fun vocabIsThePinnedFile() {
        val bytes = res("vocab.txt").readBytes()
        assertEquals(231_508, bytes.size)
        assertEquals("07eced375cec144d27c900241f3e339478dec958f92fddbc551f295c992038a3", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
    }

    @Test fun goldensMatchExactly() {
        val root = Json.parseToJsonElement(res("text_tokenizer_golden.json").bufferedReader().readText()).jsonObject
        assertEquals("0.22.2", root.getValue("tokenizers_version").jsonPrimitive.content)
        assertEquals(512, root.getValue("truncation").jsonPrimitive.int)
        val cases = root.getValue("cases").jsonArray
        assertTrue(cases.size >= 60)
        for ((i, c) in cases.withIndex()) {
            val o = c as JsonObject
            val text = o.getValue("text").jsonPrimitive.content
            val want = (o.getValue("ids") as JsonArray).map { it.jsonPrimitive.int.toLong() }
            val got = tok.encode(text).toList()
            assertEquals("case $i len ${text.length}", want, got)
        }
    }

    @Test fun emptyIsClsSep() = assertEquals(listOf(101L, 102L), tok.encode("").toList())

    @Test fun neverLongerThan512() {
        assertEquals(512, tok.encode("the ".repeat(2000)).size)
    }

    @Test fun lonelySurrogateEqualsReplacementChar() {
        assertEquals(tok.encode("a � b").toList(), tok.encode("a \uD800 b").toList())
        assertEquals(tok.encode("a � b").toList(), tok.encode("a \uDC00 b").toList())
    }

    /**
     * Optional wide sweep (one code point per case over all planes). Known drift: ~367 code points assigned after the JDK 17 / Robolectric Unicode data
     * (Unicode 14/15 scripts, e.g. U+08D3, U+1E944) classify differently from the Rust crate; every other code point matches.
     * Optional wide sweep: NOMIC_SWEEP_FILE = json {"cases":[{"text","ids"}]} produced by the reference (not committed). */
    @Test fun optionalSweep() {
        val p = System.getenv("NOMIC_SWEEP_FILE")
        assumeTrue(p != null && File(p).isFile)
        val root = Json.parseToJsonElement(File(p!!).readText()).jsonObject
        var bad = 0
        val sample = StringBuilder()
        for (c in root.getValue("cases").jsonArray) {
            val o = c as JsonObject
            val text = o.getValue("text").jsonPrimitive.content
            val want = (o.getValue("ids") as JsonArray).map { it.jsonPrimitive.int.toLong() }
            if (tok.encode(text).toList() != want) { bad++; if (bad <= 2000) sample.append("%X".format(text.codePointAt(2))).append(" ") }
        }
        assertEquals("sweep mismatches: $sample", 0, bad)
    }
}
