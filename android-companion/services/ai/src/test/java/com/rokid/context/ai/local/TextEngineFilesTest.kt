package com.rokid.context.ai.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TextEngineFilesTest {
    private lateinit var dir: File
    private val modelBytes = ByteArray(5000) { (it * 7).toByte() }
    private val vocabBytes = ByteArray(300) { (it * 3).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private var hashes = 0

    @Before fun setUp() { dir = File.createTempFile("textengine", "").also { it.delete(); File(it, "incoming").mkdirs() }; hashes = 0 }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun assets() = OnnxTextAssets(modelBytes.size.toLong(), sha(modelBytes), vocabBytes.size.toLong(), sha(vocabBytes), Dispatchers.Unconfined,
        verifyFile = { f, n, d -> hashes++; ModelFileVerifier.verify(f, n, d) })

    private fun files(a: OnnxTextAssets = assets(), move: (File, File) -> Unit = { f, t -> Files.move(f.toPath(), t.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }) = TextEngineFiles(dir, a, move)
    private fun push(name: String, bytes: ByteArray, mtime: Long = 1_700_000_000_000) = File(dir, "incoming/$name").also { it.writeBytes(bytes); it.setLastModified(mtime) }
    private fun pushPair() { push(OnnxTextAssets.MODEL_FILE, modelBytes); push(OnnxTextAssets.VOCAB_FILE, vocabBytes) }

    @Test fun aValidPairIsPromotedAndReady() = runBlocking {
        pushPair(); val f = files()
        assertEquals(TextEngineStatus.Missing, f.status())
        assertTrue(f.importIncoming() === ImportResult.Published)
        assertTrue(f.status() is TextEngineStatus.Ready)
        assertFalse(File(dir, "incoming/${OnnxTextAssets.MODEL_FILE}").exists()); assertFalse(File(dir, OnnxTextAssets.MODEL_FILE + ".staged").exists())
        assertEquals("the verdict follows the renamed bytes: each file hashed once, not again after publication", 2, hashes)
    }

    @Test fun nothingIncomingDoesNothing() = runBlocking { assertTrue(files().importIncoming() === ImportResult.NothingIncoming) }

    @Test fun aCorruptFileIsRefusedStaysPutAndNothingIsPublished() = runBlocking {
        pushPair(); push(OnnxTextAssets.MODEL_FILE, modelBytes.copyOf(4999))
        val f = files(); val r = f.importIncoming()
        assertTrue(r is ImportResult.Refused && r.file == "model" && r.reason == OnnxTextAssetsException.Reason.WRONG_LENGTH)
        assertTrue(File(dir, "incoming/${OnnxTextAssets.MODEL_FILE}").exists()); assertTrue(File(dir, "incoming/${OnnxTextAssets.VOCAB_FILE}").exists())
        assertFalse(File(dir, OnnxTextAssets.VOCAB_FILE).exists()); assertEquals(TextEngineStatus.Missing, f.status())
    }

    @Test fun aSameSizeWrongVocabIsRefusedAndAnExistingGoodPairIsKept() = runBlocking {
        pushPair(); val f = files(); f.importIncoming()
        val wrong = vocabBytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        push(OnnxTextAssets.VOCAB_FILE, wrong, mtime = 1_700_000_999_000)
        val r = f.importIncoming()
        assertTrue(r is ImportResult.Refused && r.file == "vocab" && r.reason == OnnxTextAssetsException.Reason.WRONG_DIGEST)
        assertTrue("the published pair is untouched", f.status() is TextEngineStatus.Ready)
        assertTrue(File(dir, "incoming/${OnnxTextAssets.VOCAB_FILE}").exists())
        // a same-size replacement written straight over the published file is a new generation: re-hashed, refused
        File(dir, OnnxTextAssets.VOCAB_FILE).also { it.writeBytes(wrong); it.setLastModified(1_700_000_777_000) }
        val st = f.status()
        assertTrue(st is TextEngineStatus.Invalid && st.file == "vocab")
    }

    @Test fun anInterruptionBetweenThePromotionsIsFinishedByTheNextRun() = runBlocking {
        pushPair()
        var moves = 0
        val crashing = files(move = { from, to -> moves++; if (moves == 4) throw java.io.IOException("simulated death") else Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) })
        // moves: 1 stage model, 2 stage vocab, 3 publish vocab, 4 publish model (dies)
        try { crashing.importIncoming() } catch (_: java.io.IOException) { }
        assertTrue(File(dir, OnnxTextAssets.VOCAB_FILE).exists()); assertFalse(File(dir, OnnxTextAssets.MODEL_FILE).exists())
        assertTrue(File(dir, OnnxTextAssets.MODEL_FILE + ".staged").exists())
        assertEquals("the pair is not Ready while half published", TextEngineStatus.Missing, files().status())
        val resumed = files()
        assertTrue(resumed.importIncoming() === ImportResult.Published)
        assertTrue(resumed.status() is TextEngineStatus.Ready)
        assertFalse(File(dir, OnnxTextAssets.MODEL_FILE + ".staged").exists())
    }

    @Test fun aFileThatChangesWhileItIsHashedHasNoVerdict() = runBlocking {
        val m = File(dir, "m.onnx").also { it.writeBytes(modelBytes); it.setLastModified(1_700_000_000_000) }
        val v = File(dir, "v.txt").also { it.writeBytes(vocabBytes); it.setLastModified(1_700_000_000_000) }
        val a = OnnxTextAssets(modelBytes.size.toLong(), sha(modelBytes), vocabBytes.size.toLong(), sha(vocabBytes), Dispatchers.Unconfined,
            verifyFile = { f, n, d -> val ok = ModelFileVerifier.verify(f, n, d); f.setLastModified(1_700_000_555_000); ok }) // a writer touched it during the hash
        val e = try { a.verify(m, v); null } catch (x: OnnxTextAssetsException) { x }
        assertEquals(OnnxTextAssetsException.Reason.CHANGED, e?.reason)
    }

    @Test fun repairRemovesOnlyTheEngineFilesNeverTheGgufAnchor() = runBlocking {
        pushPair(); val f = files(); f.importIncoming()
        val gguf = File(dir, "nomic-embed-text-v1.5.Q8_0.gguf").also { it.writeBytes(byteArrayOf(1)) }
        val vision = File(dir, NomicBundle.VISION_FILE).also { it.writeBytes(byteArrayOf(2)) }
        File(dir, OnnxTextAssets.MODEL_FILE + ".part").writeBytes(byteArrayOf(3))
        f.removeEngineFiles()
        assertFalse(File(dir, OnnxTextAssets.MODEL_FILE).exists()); assertFalse(File(dir, OnnxTextAssets.VOCAB_FILE).exists()); assertFalse(File(dir, OnnxTextAssets.MODEL_FILE + ".part").exists())
        assertTrue(gguf.exists()); assertTrue(vision.exists())
    }

    @Test fun anExistingCacheHitAfterPublicationDoesNotRehash() = runBlocking {
        pushPair(); val f = files(); f.importIncoming(); val before = hashes
        f.status(); f.status()
        assertEquals(before, hashes)
    }

    /** Codex P2-3: a generation published BEFORE the collector attached is still delivered at subscription (no blind drop(1)). */
    @Test fun anAlreadyPublishedGenerationReachesALateSubscriber() = runBlocking {
        TextEngineAdmission.notifyChanged()
        val seen = kotlinx.coroutines.withTimeout(5_000) { TextEngineAdmission.wakes.first() }
        assertTrue(seen > 0)
    }

    /** Round-2 P2: concurrent publishers never overwrite each other's increment. */
    @Test fun concurrentPublishersDoNotLoseAnIncrement() = runBlocking {
        val before = TextEngineAdmission.changes.value
        val n = 8; val each = 500
        kotlinx.coroutines.coroutineScope { repeat(n) { this.launch(kotlinx.coroutines.Dispatchers.Default) { repeat(each) { TextEngineAdmission.notifyChanged() } } } }
        assertEquals(before + n * each, TextEngineAdmission.changes.value)
    }
}
