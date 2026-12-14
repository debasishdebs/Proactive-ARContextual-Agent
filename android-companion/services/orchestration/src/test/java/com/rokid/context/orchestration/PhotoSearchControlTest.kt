package com.rokid.context.orchestration

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.embed.siglip.InMemoryPhotoSearchStore
import com.rokid.context.ai.embed.siglip.PhotoSearch
import com.rokid.context.ai.embed.siglip.PhotoSearchChoice
import com.rokid.context.ai.embed.siglip.PhotoSearchModel
import com.rokid.context.ai.embed.siglip.SigLipBundle
import com.rokid.context.ai.embed.siglip.SigLipImageEmbedder
import com.rokid.context.ai.embed.siglip.SigLipTextEmbedder
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.FrameVectorEntity
import com.rokid.context.memory.retrieval.VectorCodec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/** The "Photo search model" row's data and actions: default, switch, progress, and the freeing of old photo vectors (only once SigLIP 2 covers every photo). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PhotoSearchControlTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var control: AppPhotoSearchControl
    private lateinit var model: PhotoSearchModel
    private var wakes = 0

    @Before fun setUp() {
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx))
        model = PhotoSearchModel(InMemoryPhotoSearchStore(), { tmp.root }, { _, _, _ -> true })
        PhotoSearch.resetForTests(PhotoSearch(model, { tmp.root }))
        control = AppPhotoSearchControl(ctx) { wakes++ }
    }
    @After fun tearDown() { PhotoSearch.resetForTests(null); MemoryGraph.get(ctx).db.close(); MemoryGraph.resetForTests(null) }

    private fun files() {
        for ((n, b) in listOf(SigLipBundle.VISION_FILE to SigLipImageEmbedder.MODEL_BYTES, SigLipBundle.TEXT_FILE to SigLipTextEmbedder.MODEL_BYTES, SigLipBundle.TOKENIZER_FILE to SigLipBundle.TOKENIZER_BYTES))
            RandomAccessFile(File(tmp.root, n), "rw").use { it.setLength(b) }
    }
    private suspend fun photo(id: String, ts: Long) {
        MemoryGraph.get(ctx).db.frameDao().insertIgnore(FrameEntity(id, ts, "/$id.jpg", "rokid_glasses"))
        MemoryGraph.get(ctx).db.frameMetaDao().upsert(com.rokid.context.memory.db.FrameMetaEntity(id, null, null, "STILL", false, null, null, null, 640, 0.9f, null, null, null, "s", 1))
    }
    private suspend fun vec(id: String, space: String) = MemoryGraph.get(ctx).db.frameVectorDao().upsert(listOf(FrameVectorEntity(id, space, VectorCodec.encode(floatArrayOf(1f, 0f)))))

    @Test fun withoutFilesTheRowSaysNomicAndTheSwitchIsRefused() = runBlocking {
        val s = control.state()
        assertEquals(PhotoSearchChoice.NOMIC, s.effective); assertFalse(s.filesPresent); assertFalse(s.filesVerified); assertNull(s.progressLine())
        assertFalse(control.choose(PhotoSearchChoice.SIGLIP2))
        assertEquals(PhotoSearchChoice.NOMIC, control.state().effective)
        assertTrue(control.choose(PhotoSearchChoice.NOMIC))
    }

    @Test fun withVerifiedFilesSigLipIsTheDefaultAndTheLineCountsTheIndex() = runBlocking {
        files(); photo("a", 1); photo("b", 2); vec("a", SigLipBundle.PHOTO_SPACE_ID)
        val s = control.state()
        assertEquals(PhotoSearchChoice.SIGLIP2, s.effective); assertTrue(s.filesPresent && s.filesVerified)
        assertEquals(1 to 2, s.indexed to s.total)
        assertEquals("Photo index: 1 of 2 with SigLIP 2", s.progressLine())
        assertTrue(control.choose(PhotoSearchChoice.NOMIC))
        val n = control.state()
        assertEquals(PhotoSearchChoice.NOMIC, n.effective); assertNull(n.progressLine()); assertEquals(PhotoSearchChoice.NOMIC, n.selected)
        assertTrue(control.choose(PhotoSearchChoice.SIGLIP2)); assertEquals(PhotoSearchChoice.SIGLIP2, control.state().effective)
        assertEquals("the photo index is woken by the switch to SigLIP 2 only", 1, wakes)
    }
}
