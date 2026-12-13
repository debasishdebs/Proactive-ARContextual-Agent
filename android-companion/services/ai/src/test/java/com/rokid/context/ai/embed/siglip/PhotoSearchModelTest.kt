package com.rokid.context.ai.embed.siglip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/** The "Photo search model" choice: SigLIP 2 is the default only with its three files present AND verified; otherwise Nomic, exactly as before. */
class PhotoSearchModelTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A sparse file of exactly [bytes] (the real ones are 94, 283 and 4 MB). */
    private fun file(dir: File, name: String, bytes: Long) = File(dir, name).also { RandomAccessFile(it, "rw").use { f -> f.setLength(bytes) } }
    private fun withFiles(dir: File = tmp.root, vision: Boolean = true, text: Boolean = true, tokenizer: Boolean = true): File {
        if (vision) file(dir, SigLipBundle.VISION_FILE, SigLipImageEmbedder.MODEL_BYTES)
        if (text) file(dir, SigLipBundle.TEXT_FILE, SigLipTextEmbedder.MODEL_BYTES)
        if (tokenizer) file(dir, SigLipBundle.TOKENIZER_FILE, SigLipBundle.TOKENIZER_BYTES)
        return dir
    }
    private var sha = true
    private val hashed = ArrayList<String>()
    private fun model(store: PhotoSearchStore = InMemoryPhotoSearchStore()) = PhotoSearchModel(store, { tmp.root }, { f, _, _ -> hashed += f.name; sha })

    @Test fun nothingDownloadedMeansNomicAndNothingChanges() {
        val m = model()
        assertEquals(PhotoSearchChoice.NOMIC, m.selected()); assertEquals(PhotoSearchChoice.NOMIC, m.effective())
        assertFalse(m.verifyNow())
        assertEquals(PhotoSearchChoice.NOMIC, m.effective())
    }

    @Test fun threeVerifiedFilesMakeSigLipTheDefault() {
        withFiles(); val m = model()
        assertEquals("trusted only after a verification", PhotoSearchChoice.NOMIC, m.effective())
        assertTrue(m.verifyNow())
        assertEquals(PhotoSearchChoice.SIGLIP2, m.selected()); assertEquals(PhotoSearchChoice.SIGLIP2, m.effective())
        assertEquals(3, hashed.size)
        m.verifyNow(); assertEquals("a file already verified is not hashed again", 3, hashed.size)
    }

    @Test fun aFileThatFailsItsHashKeepsNomic() {
        withFiles(); sha = false; val m = model()
        assertFalse(m.verifyNow()); assertEquals(PhotoSearchChoice.NOMIC, m.effective())
        assertTrue(m.presence().usable)
    }

    @Test fun anyMissingOrWrongSizedFileKeepsNomic() {
        withFiles(text = false); assertFalse(model().verifyNow())
        file(tmp.root, SigLipBundle.TEXT_FILE, 5); assertFalse(model().verifyNow())
        file(tmp.root, SigLipBundle.TEXT_FILE, SigLipTextEmbedder.MODEL_BYTES)
        assertTrue(model().verifyNow())
        File(tmp.root, SigLipBundle.TOKENIZER_FILE).delete()
        assertFalse("the tokenizer is needed for the question", model().verifyNow())
    }

    @Test fun theOwnersChoiceWinsAndSigLipWithoutFilesFallsBackToNomic() {
        val store = InMemoryPhotoSearchStore(); withFiles(); val m = model(store); m.verifyNow()
        m.set(PhotoSearchChoice.NOMIC)
        assertEquals(PhotoSearchChoice.NOMIC, m.selected()); assertEquals(PhotoSearchChoice.NOMIC, m.effective())
        m.set(PhotoSearchChoice.SIGLIP2); assertEquals(PhotoSearchChoice.SIGLIP2, m.effective())
        File(tmp.root, SigLipBundle.VISION_FILE).delete()
        assertEquals("chosen, but its files are gone", PhotoSearchChoice.SIGLIP2, m.selected()); assertEquals(PhotoSearchChoice.NOMIC, m.effective())
    }

    @Test fun aReplacedFileLosesItsVerification() {
        withFiles(); val m = model(); m.verifyNow()
        File(tmp.root, SigLipBundle.TEXT_FILE).setLastModified(1234L)
        assertEquals(PhotoSearchChoice.NOMIC, m.effective())
        assertTrue(m.verifyNow()); assertEquals(PhotoSearchChoice.SIGLIP2, m.effective())
    }

    @Test fun theSpaceIdIsKnownBeforeAnyFileIsReadAndMatchesTheOpenedEmbedder() {
        withFiles()
        val e = SigLipBundle.open(tmp.root)
        assertNotNull(e)
        assertEquals(e!!.spaceId, SigLipBundle.PHOTO_SPACE_ID)
        assertEquals(768, e.dim)
        assertTrue(SigLipBundle.PHOTO_SPACE_ID.startsWith("siglip2-b16-224@") && SigLipBundle.PHOTO_SPACE_ID.endsWith("|d=768"))
    }

    @Test fun photoSearchOpensTheEmbedderOnlyWhileSigLipIsEffective() {
        withFiles(); val m = model(); var opened = 0
        val search = PhotoSearch(m, { tmp.root }, beforeText = {}, open = { opened++; SigLipBundle.open(it) })
        assertEquals(null, search.active()); assertEquals(0, opened)
        m.verifyNow()
        val a = search.active(); assertNotNull(a); assertEquals(SigLipBundle.PHOTO_SPACE_ID, search.activeSpaceId()); assertTrue(search.active() === a); assertEquals(1, opened)
        m.set(PhotoSearchChoice.NOMIC); assertEquals(null, search.active())
    }
}
