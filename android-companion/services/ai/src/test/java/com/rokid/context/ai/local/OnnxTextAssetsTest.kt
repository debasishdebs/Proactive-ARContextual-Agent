package com.rokid.context.ai.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class OnnxTextAssetsTest {
    private lateinit var dir: File
    private lateinit var model: File
    private lateinit var vocab: File

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private val modelBytes = ByteArray(5000) { (it * 7).toByte() }
    private val vocabBytes = ByteArray(300) { (it * 3).toByte() }
    private var hashes = 0

    @Before fun setUp() {
        dir = File.createTempFile("onnxassets", "").also { it.delete(); it.mkdirs() }
        model = File(dir, "m.onnx").also { it.writeBytes(modelBytes); it.setLastModified(1_700_000_000_000) }
        vocab = File(dir, "v.txt").also { it.writeBytes(vocabBytes); it.setLastModified(1_700_000_000_000) }
        hashes = 0
    }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun verifier() = OnnxTextAssets(
        modelBytes.size.toLong(), sha(modelBytes), vocabBytes.size.toLong(), sha(vocabBytes), Dispatchers.Unconfined,
        verifyFile = { f, n, d -> hashes++; ModelFileVerifier.verify(f, n, d) },
    )

    private fun reason(v: OnnxTextAssets): OnnxTextAssetsException.Reason? = runBlocking { try { v.verify(model, vocab); null } catch (e: OnnxTextAssetsException) { e.reason } }

    @Test fun acceptsTheExactFilesAndCachesPerSizeAndMtime() = runBlocking {
        val v = verifier()
        v.verify(model, vocab); assertEquals(2, hashes)
        v.verify(model, vocab); assertEquals("cached: no re-hash", 2, hashes)
    }

    /** Codex C3-C5 P2: the generation names exactly the stamps that were hashed: a model replaced while the vocab is being verified is no verdict. */
    @Test fun aModelReplacedDuringVocabVerificationIsNotAVerifiedGeneration() {
        val v = OnnxTextAssets(
            modelBytes.size.toLong(), sha(modelBytes), vocabBytes.size.toLong(), sha(vocabBytes), Dispatchers.Unconfined,
            verifyFile = { f, n, d -> val ok = ModelFileVerifier.verify(f, n, d); if (f == vocab) model.setLastModified(1_800_000_000_000); ok }, // the model changes under us while the vocab is hashed
        )
        assertEquals(OnnxTextAssetsException.Reason.CHANGED, reason(v))
        assertEquals("a second look (stable files) verifies", null, reason(verifier()))
    }

    @Test fun rejectsWrongLength() {
        model.writeBytes(modelBytes.copyOf(4999))
        assertEquals(OnnxTextAssetsException.Reason.WRONG_LENGTH, reason(verifier()))
        assertEquals("length is checked before any hashing", 0, hashes)
    }

    @Test fun rejectsWrongDigestSameLength() {
        val altered = modelBytes.copyOf().also { it[100] = (it[100] + 1).toByte() }
        model.writeBytes(altered)
        assertEquals(OnnxTextAssetsException.Reason.WRONG_DIGEST, reason(verifier()))
        val vocabAltered = vocabBytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        model.writeBytes(modelBytes); vocab.writeBytes(vocabAltered)
        assertEquals(OnnxTextAssetsException.Reason.WRONG_DIGEST, reason(verifier()))
    }

    @Test fun sameSizeReplacementWithNewMtimeIsRehashed() = runBlocking {
        val v = verifier()
        v.verify(model, vocab); val h = hashes
        model.writeBytes(modelBytes.copyOf().also { it[7] = (it[7] + 1).toByte() }); model.setLastModified(1_700_000_099_000)
        try { v.verify(model, vocab); fail() } catch (e: OnnxTextAssetsException) { assertEquals(OnnxTextAssetsException.Reason.WRONG_DIGEST, e.reason) }
        assertTrue(hashes > h)
    }

    @Test fun invalidResultIsCachedToo() {
        val v = verifier()
        model.writeBytes(modelBytes.copyOf().also { it[1] = 99 }); model.setLastModified(1_700_000_001_000)
        reason(v); val h = hashes; reason(v)
        assertEquals(h, hashes)
    }

    @Test fun missingFile() {
        model.delete()
        assertEquals(OnnxTextAssetsException.Reason.MISSING, reason(verifier()))
    }

    @Test fun pinnedConstantsMatchTheDesignNote() {
        assertEquals(137_296_292L, OnnxTextAssets.MODEL_BYTES)
        assertEquals(231_508L, OnnxTextAssets.VOCAB_BYTES)
        assertEquals(64, OnnxTextAssets.MODEL_SHA256.length)
        assertEquals("07eced375cec144d27c900241f3e339478dec958f92fddbc551f295c992038a3", OnnxTextAssets.VOCAB_SHA256)
    }
}
