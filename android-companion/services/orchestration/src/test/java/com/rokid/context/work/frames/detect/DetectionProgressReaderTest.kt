package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.orchestration.PipelineRecords
import com.rokid.context.orchestration.forget.OnDeviceModels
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

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DetectionProgressReaderTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val prefs get() = ctx.getSharedPreferences(DetectionWorker.PROGRESS_PREFS, Context.MODE_PRIVATE)

    @Before fun setUp() {
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)); FaceVaults.resetForTests()
        prefs.edit().clear().commit(); ctx.getSharedPreferences(OnDeviceModels.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { listOf("f1", "f2", "f3", "f4").forEachIndexed { i, id -> PipelineRecords.appendFrame(ctx, FrameEntity(id, 1_000L + i, File(ctx.cacheDir, "$id.jpg").apply { writeBytes(byteArrayOf(1)) }.absolutePath, "rokid_glasses", "frame")) } }
    }
    @After fun tearDown() { db.close(); MemoryGraph.resetForTests(null); FaceVaults.resetForTests() }

    @Test fun theCursorPositionIsHowManyPhotosAreAnalysed() = runBlocking {
        prefs.edit().putString("signature", DetectionScan.state(ctx).signature).putLong("lastRow", 3L).commit()
        val p = DetectionProgressReader.read(ctx)
        assertEquals(3, p.analysed); assertEquals(4, p.total)
    }

    @Test fun aCursorFromAnOlderSignatureCountsAsNothingBecauseTheScanStartsAgain() = runBlocking {
        prefs.edit().putString("signature", "old").putLong("lastRow", 3L).commit()
        assertEquals(0, DetectionProgressReader.read(ctx).analysed)
        assertEquals(0, DetectionProgressReader.read(ctx).let { prefs.edit().clear().commit(); it.analysed })
    }

    @Test fun modelsThatAreNotOnThePhoneAreNotReady() = runBlocking {
        val p = DetectionProgressReader.read(ctx)
        assertFalse(p.vehicles.ready); assertFalse(p.text.ready); assertFalse(p.faces.ready); assertFalse(p.enabled)
        OnDeviceModels.setEnabled(ctx, true); assertTrue(DetectionProgressReader.read(ctx).enabled)
    }

    @Test fun tagsFoundAreCountedPerKind() = runBlocking {
        val g = MemoryWipe.generation.get()
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOfNotNull(DetectionTags.ocr("B204", 0.8f), DetectionTags.ocr("WS412", 0.9f)), g, model = "ppocr-v3")
        DetectionTagWriter.write(ctx, "f2", DetectionTagWriter.SOURCE_FACE, listOfNotNull(DetectionTags.people(2)), g, model = "yunet")
        val p = DetectionProgressReader.read(ctx)
        assertEquals(2, p.text.tags); assertEquals(1, p.faces.tags); assertEquals(0, p.vehicles.tags)
    }

    @Test fun anEmptyLibraryReadsZeroOfZero() = runBlocking {
        db.openHelper.writableDatabase.execSQL("DELETE FROM frame")
        val p = DetectionProgressReader.read(ctx); assertEquals(0, p.total); assertEquals(0, p.analysed)
    }
}
