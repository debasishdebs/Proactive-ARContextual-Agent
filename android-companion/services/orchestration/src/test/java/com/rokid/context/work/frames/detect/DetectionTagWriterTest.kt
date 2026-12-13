package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.PlateMatch
import com.rokid.context.ai.detect.VehicleBox
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.AttributionKind
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.ForgetTombstoneEntity
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.orchestration.MemoryWipe
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Structured tags, Phase A: tags are written as fenced memories linked to their frame and found again by type + whole token. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DetectionTagWriterTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val nexon = DetectionTags.Owned("Tata Nexon", "23BH4235A")
    private val car = VehicleBox(0f, 0f, 100f, 100f, 0.79f, 2)

    @Before fun setUp() {
 MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)); runBlocking { com.rokid.context.orchestration.PipelineRecords.appendFrame(ctx, FrameEntity("f1", 1_000, java.io.File(ctx.cacheDir, "f1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath, "rokid_glasses", "frame")) } }
    @After fun tearDown() { db.close(); MemoryGraph.resetForTests(null) }

    private suspend fun found(type: String, token: String) = db.memoryDao().tagged(type, token, Long.MAX_VALUE, "￿", 20)

    @Test fun aVerifiedPlateIsWrittenAndFoundByItsToken() = runBlocking {
        val tag = DetectionTags.vehicle(car, PlateMatch.Verdict.VERIFIED, nexon)
        assertEquals(1, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_DETECTOR, listOf(tag), MemoryWipe.generation.get(), model = "yolox-tiny"))
        val m = found("VEHICLE", DetectionTags.token("plate", "23BH4235A")).single()
        assertEquals("Your Tata Nexon (23BH4235A) is in the photo", m.text); assertEquals("f1", m.frameId); assertEquals(false, m.derived)
        assertTrue(db.modelAttributionDao().get(AttributionKind.MEMORY, m.id) != null)
    }

    @Test fun ocrTextIsFoundByAWholeWordTokenAndTheFlatNumberIsHighTier() = runBlocking {
        val flat = DetectionTags.ocr("B204", 0.8f)!!; val desk = DetectionTags.ocr("WS412", 0.85f)!!
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(flat, desk), MemoryWipe.generation.get(), model = "ppocr-v3")
        assertEquals(listOf("Text in the photo: B204"), found("OCR_TEXT", "text:b204").map { it.text })
        assertEquals(listOf("Text in the photo: WS412"), found("OCR_TEXT", "text:ws412").map { it.text })
        assertEquals(emptyList<String>(), found("OCR_TEXT", "text:a8").map { it.text })     // not a prefix match
    }

    @Test fun writingTheSameResultAgainLeavesOneRow() = runBlocking {
        val tag = DetectionTags.ocr("B204", 0.8f)!!
        repeat(2) { DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(tag), MemoryWipe.generation.get(), model = "ppocr-v3") }
        assertEquals(1, found("OCR_TEXT", "text:b204").size)
    }

    @Test fun aForgottenFrameGetsNoTags() = runBlocking {
        db.forgetDao().insertTombstone(ForgetTombstoneEntity("f1", 1))
        assertEquals(0, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("B204", 0.8f)!!), MemoryWipe.generation.get(), model = "ppocr-v3"))
        assertEquals(emptyList<String>(), found("OCR_TEXT", "text:b204").map { it.id })
    }

    @Test fun workBegunBeforeDeleteAllNeverLandsAfterIt() = runBlocking {
        val before = MemoryWipe.generation.get()
        MemoryWipe.generation.incrementAndGet()                 // Delete all ran while the detector was reading the photo
        assertEquals(0, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("B204", 0.8f)!!), before, model = "ppocr-v3"))
        assertEquals(emptyList<String>(), found("OCR_TEXT", "text:b204").map { it.id })
    }

    @Test fun anUnverifiedCarIsNotClaimedAsTheOwners() = runBlocking {
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_DETECTOR, listOf(DetectionTags.vehicle(car, PlateMatch.Verdict.UNVERIFIED, nexon)), MemoryWipe.generation.get(), model = "yolox-tiny")
        assertEquals(emptyList<String>(), found("VEHICLE", DetectionTags.token("plate", "23BH4235A")).map { it.id })
        assertEquals(listOf("A car is in the photo"), found("VEHICLE", "cls:car").map { it.text })
    }

    @Test fun distinctReadsWithTheSameJavaHashDoNotOverwriteEachOther() = runBlocking {
        val a = DetectionTags.ocr("Aa", 0.9f)!!; val b = DetectionTags.ocr("BB", 0.9f)!!   // "Aa".hashCode() == "BB".hashCode()
        assertEquals(2, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(a, b), MemoryWipe.generation.get(), model = "ppocr-v3"))
        assertEquals(1, found("OCR_TEXT", "text:aa").size); assertEquals(1, found("OCR_TEXT", "text:bb").size)
    }

    @Test fun aRetryNeverResetsAReviewFlag() = runBlocking {
        val tag = DetectionTags.ocr("B204", 0.8f)!!
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(tag), MemoryWipe.generation.get(), model = "ppocr-v3", createdAt = 100)
        val id = DetectionTagWriter.memoryId("f1", DetectionTagWriter.SOURCE_OCR, tag)
        db.openHelper.writableDatabase.execSQL("UPDATE memory SET reviewFlaggedAt = 55 WHERE id = ?", arrayOf(id))
        assertEquals(0, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(tag), MemoryWipe.generation.get(), model = "ppocr-v3", createdAt = 999))
        val m = found("OCR_TEXT", "text:b204").single(); assertEquals(55L, m.reviewFlaggedAt); assertEquals(100L, m.createdAt)
    }

    @Test fun aMultiWordSignIsFoundByTheSameTokenTheWriterStored() = runBlocking {
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("ROLL OF HONOUR", 0.9f)!!), MemoryWipe.generation.get(), model = "ppocr-v3")
        assertEquals(1, found("OCR_TEXT", DetectionTags.token("text", "ROLL OF HONOUR")).size)
        assertEquals("non-Latin text keeps its own token", "text:東京", DetectionTags.token("text", "東京"))
    }

    @Test fun aFrameThatIsGoneIsNotTaggedEvenWithAnUnchangedGeneration() = runBlocking {
        db.openHelper.writableDatabase.execSQL("DELETE FROM frame WHERE id = 'f1'")     // Delete all removed the frame after the caller captured the generation
        assertEquals(0, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("B204", 0.8f)!!), MemoryWipe.generation.get(), model = "ppocr-v3"))
        assertEquals(0, db.memoryDao().recent(10).size)
    }

    @Test fun theHighTierFlagBecomesTheMemoryTier() = runBlocking {
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("B204", 0.8f)!!), MemoryWipe.generation.get(), model = "ppocr-v3")
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_DETECTOR, listOf(DetectionTags.vehicle(car, PlateMatch.Verdict.UNVERIFIED, nexon)), MemoryWipe.generation.get(), model = "yolox-tiny")
        assertEquals(com.rokid.context.memory.db.MemoryTier.MEDIUM, found("OCR_TEXT", "text:b204").single().tier)
        assertEquals(com.rokid.context.memory.db.MemoryTier.SHORT, found("VEHICLE", "cls:car").single().tier)
    }

    /** Review: the whole (frame, source) result is one transaction and write-once: a second, different reading of the same frame never adds a conflicting row. */
    @Test fun aSecondDifferentReadingOfTheSameFrameAddsNothing() = runBlocking {
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("B204", 0.8f)!!), MemoryWipe.generation.get(), model = "ppocr-v3")
        assertEquals(0, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("A8O1", 0.8f)!!), MemoryWipe.generation.get(), model = "ppocr-v3"))
        assertEquals(1, db.memoryDao().recent(10).size)
    }

    @Test fun aRefusalMidResultRollsBackTheWholeResult() = runBlocking {
        val before = MemoryWipe.generation.get()
        MemoryWipe.generation.incrementAndGet()
        assertEquals(0, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("B204", 0.8f)!!, DetectionTags.ocr("WS412", 0.8f)!!), before, model = "ppocr-v3"))
        assertEquals(0, db.memoryDao().recent(10).size)
    }

    @Test fun anotherFramesRowsWithASharedPrefixDoNotSuppressThisFrame() = runBlocking {
        runBlocking { com.rokid.context.orchestration.PipelineRecords.appendFrame(ctx, FrameEntity("f1_alt", 2_000, java.io.File(ctx.cacheDir, "f1_alt.jpg").apply { writeBytes(byteArrayOf(1, 2)) }.absolutePath, "rokid_glasses", "frame")) }
        DetectionTagWriter.write(ctx, "f1_alt", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("WS412", 0.85f)!!), MemoryWipe.generation.get(), model = "ppocr-v3")
        assertEquals(1, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("B204", 0.8f)!!), MemoryWipe.generation.get(), model = "ppocr-v3"))
    }

    private suspend fun tagged3() {
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOf(DetectionTags.ocr("B204", 0.8f)!!), MemoryWipe.generation.get(), model = "ppocr-v3")
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_PLATE, listOf(DetectionTags.vehicle(car, PlateMatch.Verdict.VERIFIED, nexon)), MemoryWipe.generation.get(), model = "plate-rule")
        assertEquals(2, db.memoryDao().all().count { it.frameId == "f1" })
    }

    /** Forget of the photo (the real ForgetService path) removes its detection tags, with their attribution, so no plate or text outlives the photo. */
    @Test fun forgettingThePhotoRemovesItsDetectionTags() = runBlocking {
        tagged3()
        val service = com.rokid.context.memory.forget.ForgetService(db, com.rokid.context.memory.ProposalRepository(db.proposalDao(), db.actionDao(), db)) { 5_000 }
        service.forgetMoment("f1")
        assertEquals(emptyList<String>(), found("OCR_TEXT", "text:b204").map { it.id })
        assertEquals(emptyList<String>(), found("VEHICLE", DetectionTags.token("plate", "23BH4235A")).map { it.id })
        assertEquals("no tag text is left anywhere in the memory table", 0, db.memoryDao().all().count { "B204" in it.text || "23BH4235A" in it.text })
    }

    /** Delete all (the real MemoryWipe path) removes every tag memory. */
    @Test fun deleteAllRemovesEveryDetectionTag() = runBlocking {
        tagged3()
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(ctx)   // the wipe cancels scheduled work
        MemoryWipe.deleteAll(ctx)
        assertEquals(0, db.memoryDao().all().size)
        assertEquals(emptyList<String>(), found("OCR_TEXT", "text:b204").map { it.id })
    }
}
