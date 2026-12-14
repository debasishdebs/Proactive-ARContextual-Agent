package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceBox
import com.rokid.context.ai.detect.FaceResult
import com.rokid.context.ai.detect.FaceThresholds
import com.rokid.context.ai.detect.InMemoryFaceVault
import com.rokid.context.ai.detect.OcrLine
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.SearchNormalizer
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

/** v1.4.1: the opt-in, the per-person tag source, Forget of a person and Delete all, through the real writer, Forget and wipe paths. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FaceNamesTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val asha = EnrolledPerson("p1", "Asha", listOf(floatArrayOf(1f, 0f)), null)
    private val ravi = EnrolledPerson("p2", "Ravi", listOf(floatArrayOf(0f, 1f)), null)

    @Before fun setUp() {
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)); FaceVaults.resetForTests()
        ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().clear().commit(); ctx.getSharedPreferences(OnDeviceModels.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { PipelineRecords.appendFrame(ctx, FrameEntity("f1", 1_000, File(ctx.cacheDir, "f1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath, "rokid_glasses", "frame")) }
    }
    @After fun tearDown() { db.close(); MemoryGraph.resetForTests(null); FaceVaults.resetForTests() }

    private suspend fun found(token: String) = db.memoryDao().tagged("PERSON", token, Long.MAX_VALUE, "￿", 50)
    private suspend fun write(p: EnrolledPerson, tier: FaceThresholds.Tier = FaceThresholds.Tier.CONFIDENT) =
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource(p.id), listOfNotNull(DetectionTags.personNamed(p.name, tier, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface")
    private suspend fun writeCount() = DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_FACE, listOfNotNull(DetectionTags.people(2)), MemoryWipe.generation.get(), model = "yunet")

    @Test fun theSwitchIsOffByDefaultAndEffectiveOnlyWithTheMasterSwitch() {
        assertFalse(FaceNames.switchOn(ctx)); assertFalse(FaceNames.enabled(ctx))
        FaceNames.setSwitch(ctx, true); assertTrue(FaceNames.switchOn(ctx)); assertFalse("the master switch is still off", FaceNames.enabled(ctx))
        OnDeviceModels.setEnabled(ctx, true); assertTrue(FaceNames.enabled(ctx))
        FaceNames.setSwitch(ctx, false); assertFalse("off stops naming at once", FaceNames.enabled(ctx))
    }

    @Test fun theScanSignatureChangesWithThePeopleAndNeverHoldsANameOrATemplate() {
        assertEquals("n0", FaceNames.signature(emptyList()))
        val one = FaceNames.signature(listOf(asha)); val two = FaceNames.signature(listOf(asha, ravi))
        assertTrue(one != "n0" && one != two); assertEquals(two, FaceNames.signature(listOf(ravi, asha)))
        assertFalse(one.contains("Asha"))
    }

    @Test fun aPersonEnrolledLaterStillGetsTheirNoteOnAPhotoAnotherPersonIsAlreadyOn() = runBlocking {
        assertEquals(1, write(asha)); assertEquals("write-once per person", 0, write(asha))
        assertEquals(1, write(ravi))
        assertEquals(listOf("Asha is in the photo"), found("person:asha").map { it.text }); assertEquals(listOf("Ravi is in the photo"), found("person:ravi").map { it.text })
    }

    @Test fun aPossibleMatchIsWordedPossiblyAndIsNotHighTier() = runBlocking {
        write(asha, FaceThresholds.Tier.POSSIBLE)
        val m = found("person:asha").single(); assertEquals("Possibly Asha is in the photo", m.text); assertEquals(com.rokid.context.memory.db.MemoryTier.SHORT, m.tier); assertEquals("f1", m.frameId); assertEquals(false, m.derived)
    }

    @Test fun aNamedPhotoIsFoundByTheNameAsAWordAndAsAToken() = runBlocking {
        write(asha); write(ravi)
        assertEquals(listOf("Asha is in the photo"), db.memoryDao().search(SearchNormalizer.toMatchQuery("Asha")!!, 10).map { it.text })
        assertEquals(1, found(DetectionTags.token("person", "ASHA")).size)
        assertEquals(0, found("person:ash").size)
    }

    @Test fun removingAPersonDeletesTheirVaultEntryAndEveryNoteThatNamesThemThroughForget() = runBlocking {
        val vault = InMemoryFaceVault(); vault.save(asha); vault.save(ravi)
        write(asha); write(ravi); writeCount()
        assertEquals(3, db.memoryDao().all().size)
        assertTrue(FaceNames.removePerson(ctx, vault, asha))
        assertEquals(listOf("p2"), vault.people().map { it.id })
        assertEquals(0, found("person:asha").size); assertEquals("no note names her anywhere", 0, db.memoryDao().all().count { "Asha" in it.text || "asha" in it.tags })
        assertEquals("Ravi's note and the count stay", 2, db.memoryDao().all().size); assertEquals(1, found("person:ravi").size)
        assertTrue("the photo is not locked: its other tags can still be written", DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.SOURCE_OCR, listOfNotNull(DetectionTags.ocr("B204", 0.8f)), MemoryWipe.generation.get(), model = "ppocr-v3") == 1)
        assertEquals("a later enrolment under the same name gets the note back", 1, write(asha))
    }

    @Test fun removingSomeoneWithNoNotesIsFine() = runBlocking {
        val vault = InMemoryFaceVault(); vault.save(asha)
        assertTrue(FaceNames.removePerson(ctx, vault, asha)); assertEquals(0, vault.people().size)
    }

    @Test fun deleteAllWipesTheVaultAndTheNames() = runBlocking {
        FaceVaults.install(InMemoryFaceVault().also { it.save(asha) })
        write(asha)
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
        FaceNames.setSwitch(ctx, true)
        MemoryWipe.deleteAll(ctx)
        assertEquals(0, FaceVaults.get().people().size); assertEquals(0, db.memoryDao().all().size)
        assertTrue("the switch is a setting and stays", FaceNames.switchOn(ctx))
    }

    /** The runner writes a name per person; a person removed meanwhile never keeps a note. */
    @Test fun theRunnerWritesNamesPerPersonAndSkipsAPersonRemovedMeanwhile() = runBlocking {
        val face = FaceResult(FaceBox(0f, 0f, 80f, 80f, 0.9f, FloatArray(10)), floatArrayOf(1f, 0f)); val face2 = FaceResult(FaceBox(100f, 0f, 80f, 80f, 0.9f, FloatArray(10)), floatArrayOf(0f, 1f))
        val pipeline = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList<OcrLine>() }, { emptyList() }, people = { listOf(asha, ravi) }, nameFaces = { true }, faceTemplates = { _, _, _ -> listOf(face, face2) })
        var cursor = 0L; var sig = ""; var last = ""
        val cur = object : DetectionCursor {
            override fun get() = cursor; override fun set(row: Long) { cursor = row }; override fun signature() = sig; override fun reset(signature: String) { sig = signature; cursor = 0 }
            override fun failed(frameId: String) = 1; override fun clearFailures(frameId: String) {}; override fun lastId() = last; override fun setLast(row: Long, id: String) { cursor = row; last = id }
        }
        val runner = DetectionRunner(ctx, { after, n -> val rows = db.frameDao().afterRow(after, n); val by = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }; rows.mapNotNull { r -> by[r.id]?.let { r.rid to it } } },
            { Rgb(ByteArray(10 * 10 * 3), 10, 10) }, pipeline, { true }, cur, "s", personPresent = { it == "p1" })
        runner.runOnce()
        assertEquals(1, found("person:asha").size); assertEquals("Ravi was removed: no note", 0, found("person:ravi").size)
        assertEquals("the count tag is still written", 1, db.memoryDao().tagged("PERSON", "count:2", Long.MAX_VALUE, "￿", 5).size)
    }

    // ---- v1.12: the face box, a person's photos, the upgrade of old tags ----
    private val box = com.rokid.context.ai.detect.NormBox(0.1f, 0.2f, 0.3f, 0.4f)
    private suspend fun addFrame(id: String, ts: Long) = PipelineRecords.appendFrame(ctx, FrameEntity(id, ts, File(ctx.cacheDir, "$id.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath, "rokid_glasses", "frame"))
    private suspend fun writeOn(frame: String, p: EnrolledPerson, withBox: Boolean, createdAt: Long = System.currentTimeMillis()) =
        DetectionTagWriter.write(ctx, frame, DetectionTagWriter.faceNameSource(p.id), listOfNotNull(DetectionTags.personNamed(p.name, FaceThresholds.Tier.CONFIDENT, 0.7f, if (withBox) box else null)), MemoryWipe.generation.get(), model = "yunet+sface", createdAt = createdAt)

    @Test fun theBoxIsStoredWithTheTagAndReadBack() = runBlocking {
        writeOn("f1", asha, withBox = true)
        val m = found("person:asha").single()
        val b = com.rokid.context.ai.detect.NormBox.parse(m.tags)!!; assertEquals(0.1f, b.x, 1e-6f); assertEquals(0.4f, b.h, 1e-6f)
        assertTrue("person:asha" in m.tags.split(' '))
    }

    @Test fun aPersonsPhotosAreTheirsOnlyNewestFirst() = runBlocking {
        addFrame("f2", 2_000); addFrame("f3", 3_000)
        writeOn("f1", asha, true, createdAt = 10); writeOn("f3", asha, true, createdAt = 30); writeOn("f2", ravi, true, createdAt = 20)
        assertEquals(listOf("asha~f3", "asha~f1"), FaceNames.photosOf(ctx, asha))
        assertEquals(listOf("ravi~f2"), FaceNames.photosOf(ctx, ravi))
        assertEquals("asha" to "f3", PersonPhotoIds.decode("asha~f3")); assertEquals("" to "f9", PersonPhotoIds.decode("f9"))
    }

    @Test fun aPhotoNamingTwoPeopleIsInBothListsAndPossiblyNotesCount() = runBlocking {
        writeOn("f1", asha, true); writeOn("f1", ravi, true)
        assertEquals(listOf("asha~f1"), FaceNames.photosOf(ctx, asha)); assertEquals(listOf("ravi~f1"), FaceNames.photosOf(ctx, ravi))
    }

    @Test fun removingThePersonEmptiesTheirListAndKeepsOthers() = runBlocking {
        val vault = InMemoryFaceVault(); vault.save(asha); vault.save(ravi)
        writeOn("f1", asha, true); writeOn("f1", ravi, true)
        assertTrue(FaceNames.removePerson(ctx, vault, asha))
        assertEquals(emptyList<String>(), FaceNames.photosOf(ctx, asha)); assertEquals(listOf("ravi~f1"), FaceNames.photosOf(ctx, ravi))
    }

    @Test fun forgettingThePhotoTakesTheBoxWithIt() = runBlocking {
        writeOn("f1", asha, true)
        val service = com.rokid.context.memory.forget.ForgetService(db, com.rokid.context.memory.ProposalRepository(db.proposalDao(), db.actionDao(), db)) { 5_000 }
        service.forgetMoment("f1")
        assertEquals(emptyList<String>(), FaceNames.photosOf(ctx, asha)); assertEquals(0, db.memoryDao().all().count { "box:" in it.tags })
    }

    @Test fun deleteAllRemovesTheBoxedNotesToo() = runBlocking {
        writeOn("f1", asha, true)
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
        MemoryWipe.deleteAll(ctx)
        assertEquals(0, db.memoryDao().all().size)
    }

    @Test fun theScanSignatureCarriesTheBoxVersionSoOldTagsAreScannedAgain() {
        assertTrue(FaceNames.signature(listOf(asha)).endsWith("b1")); assertEquals("n0", FaceNames.signature(emptyList()))
    }

    @Test fun aNameTagWithoutABoxIsReplacedOnceByTheBoxedOneAndABoxedOneIsLeftAlone() = runBlocking {
        writeOn("f1", asha, withBox = false, createdAt = 10)
        assertEquals("write-once keeps the old note", 0, writeOn("f1", asha, withBox = true))
        assertEquals(null, com.rokid.context.ai.detect.NormBox.parse(found("person:asha").single().tags))
        assertTrue(DetectionTagWriter.dropUnboxedNames(ctx, "f1", DetectionTagWriter.faceNameSource("p1")))
        assertEquals(1, writeOn("f1", asha, withBox = true))
        val m = found("person:asha").single(); assertTrue(com.rokid.context.ai.detect.NormBox.parse(m.tags) != null)
        // a second pass changes nothing: the boxed note is neither dropped nor rewritten
        assertTrue(DetectionTagWriter.dropUnboxedNames(ctx, "f1", DetectionTagWriter.faceNameSource("p1"))); assertEquals(0, writeOn("f1", asha, withBox = true))
        assertEquals(m.id, found("person:asha").single().id)
    }

    @Test fun anOldTierWordedNoteIsReplacedNotDuplicated() = runBlocking {
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed("Asha", FaceThresholds.Tier.POSSIBLE, 0.46f)), MemoryWipe.generation.get(), model = "yunet+sface")
        DetectionTagWriter.dropUnboxedNames(ctx, "f1", DetectionTagWriter.faceNameSource("p1")); writeOn("f1", asha, true)
        assertEquals(listOf("Asha is in the photo"), found("person:asha").map { it.text })
    }

    @Test fun theRunnerUpgradesAnOldNoteThroughTheScan() = runBlocking {
        writeOn("f1", asha, withBox = false)
        val face = FaceResult(FaceBox(8f, 10f, 40f, 40f, 0.9f, FloatArray(10)), floatArrayOf(1f, 0f))
        val pipeline = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList<OcrLine>() }, { emptyList() }, people = { listOf(asha) }, nameFaces = { true }, faceTemplates = { _, _, _ -> listOf(face) })
        var cursor = 0L; var sig = ""; var last = ""
        val cur = object : DetectionCursor {
            override fun get() = cursor; override fun set(row: Long) { cursor = row }; override fun signature() = sig; override fun reset(signature: String) { sig = signature; cursor = 0 }
            override fun failed(frameId: String) = 1; override fun clearFailures(frameId: String) {}; override fun lastId() = last; override fun setLast(row: Long, id: String) { cursor = row; last = id }
        }
        DetectionRunner(ctx, { after, n -> val rows = db.frameDao().afterRow(after, n); val by = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }; rows.mapNotNull { r -> by[r.id]?.let { r.rid to it } } },
            { Rgb(ByteArray(80 * 40 * 3), 80, 40) }, pipeline, { true }, cur, "s").runOnce()
        val b = com.rokid.context.ai.detect.NormBox.parse(found("person:asha").single().tags)!!
        assertEquals(0.1f, b.x, 1e-4f); assertEquals(0.25f, b.y, 1e-4f); assertEquals(0.5f, b.w, 1e-4f); assertEquals("clamped at the bottom edge", 0.75f, b.h, 1e-4f)
    }
}
