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
import kotlinx.coroutines.async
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

    @Test fun theNotesAreGoneBeforeTheVaultEntryIsRemoved() = runBlocking {
        val inner = InMemoryFaceVault(); inner.save(asha); write(asha)
        var notesLeftAtRemoval = -1
        val vault = object : com.rokid.context.ai.detect.FaceVault by inner {
            override suspend fun remove(personId: String) { notesLeftAtRemoval = found("person:asha").size; inner.remove(personId) }
        }
        assertTrue(FaceNames.removePerson(ctx, vault, asha))
        assertEquals("a cancelled or failed sweep must leave the person listed", 0, notesLeftAtRemoval)
    }

    @Test fun aPersonBeingRemovedIsBlockedFromNewNotesAndStaysUntilTheNotesAreGone() = runBlocking {
        val inner = InMemoryFaceVault(); inner.save(asha); write(asha)
        var blockedAtRemoval = false
        val vault = object : com.rokid.context.ai.detect.FaceVault by inner {
            override suspend fun remove(personId: String) { blockedAtRemoval = FaceNames.isRemoving(personId); inner.remove(personId) }
        }
        assertTrue(FaceNames.removePerson(ctx, vault, asha))
        assertTrue("marked as removing until the vault entry is gone", blockedAtRemoval); assertFalse(FaceNames.isRemoving(asha.id))
    }

    @Test fun aWriteThatPassedItsGateBeforeTheMarkCommitsBeforeTheSweepAndIsSwept() = runBlocking {
        val vault = InMemoryFaceVault(); vault.save(asha)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>(); val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val w = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
            FaceNames.nameWrite { DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed(asha.name, FaceThresholds.Tier.CONFIDENT, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface", gate = { entered.complete(Unit); release.await(); true }) }
        }
        entered.await()
        val rm = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async { FaceNames.removePerson(ctx, vault, asha) }
        kotlinx.coroutines.delay(300)
        assertEquals("removal waits for the in-flight write", 1, vault.people().size)
        release.complete(Unit); assertEquals(1, w.await()); assertTrue(rm.await())
        assertEquals("the note that committed meanwhile was swept", 0, found("person:asha").size); assertEquals(0, vault.people().size)
    }

    @Test fun aWriteWhoseGateSaysNoInsideTheTransactionStoresNothing() = runBlocking {
        val n = DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed(asha.name, FaceThresholds.Tier.CONFIDENT, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface", gate = { false })
        assertEquals(0, n); assertEquals(0, found("person:asha").size)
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

    private suspend fun frameIdsOf(p: EnrolledPerson) = FaceNames.photoRefs(db.memoryDao(), p).map { it.frameId }

    @Test fun aPersonsPhotosAreTheirsOnlyNewestFirstWithTheirBox() = runBlocking {
        addFrame("f2", 2_000); addFrame("f3", 3_000)
        writeOn("f1", asha, true, createdAt = 10); writeOn("f3", asha, true, createdAt = 30); writeOn("f2", ravi, true, createdAt = 20)
        val refs = FaceNames.photoRefs(db.memoryDao(), asha)
        assertEquals(listOf("f3", "f1"), refs.map { it.frameId }); assertEquals(0.3f, refs[0].box!!.w, 1e-6f)
        assertEquals(listOf("f2"), frameIdsOf(ravi))
    }

    @Test fun aPersonIsFoundByTheirOpaqueIdAtOpenTimeAndAnUnknownIdHasNothing() = runBlocking {
        FaceVaults.install(InMemoryFaceVault().also { it.save(asha) })
        writeOn("f1", asha, true)
        assertEquals(listOf("f1"), FaceNames.photosOfId(ctx, "p1").map { it.frameId })
        assertEquals(emptyList<String>(), FaceNames.photosOfId(ctx, "nobody").map { it.frameId })
    }

    @Test fun theListIdNeverCarriesTheNameOrASlug() {
        val id = PersonPhotoIds.of("c0ffee00-1111-4222-8333-444455556666")
        assertEquals("p~c0ffee00-1111-4222-8333-444455556666", id); assertEquals("c0ffee00-1111-4222-8333-444455556666", PersonPhotoIds.personId(id))
        assertEquals(null, PersonPhotoIds.personId("f9")); assertEquals(null, PersonPhotoIds.personId("p~"))
    }

    @Test fun aPhotoNamingTwoPeopleIsInBothLists() = runBlocking {
        writeOn("f1", asha, true); writeOn("f1", ravi, true)
        assertEquals(listOf("f1"), frameIdsOf(asha)); assertEquals(listOf("f1"), frameIdsOf(ravi))
    }

    @Test fun removingThePersonEmptiesTheirListAndKeepsOthers() = runBlocking {
        val vault = InMemoryFaceVault(); vault.save(asha); vault.save(ravi); FaceVaults.install(vault)
        writeOn("f1", asha, true); writeOn("f1", ravi, true)
        assertTrue(FaceNames.removePerson(ctx, vault, asha))
        assertEquals(emptyList<String>(), frameIdsOf(asha)); assertEquals(emptyList<String>(), FaceNames.photosOfId(ctx, "p1").map { it.frameId }); assertEquals(listOf("f1"), frameIdsOf(ravi))
    }

    @Test fun forgettingThePhotoTakesTheBoxWithIt() = runBlocking {
        writeOn("f1", asha, true)
        val service = com.rokid.context.memory.forget.ForgetService(db, com.rokid.context.memory.ProposalRepository(db.proposalDao(), db.actionDao(), db)) { 5_000 }
        service.forgetMoment("f1")
        assertEquals(emptyList<String>(), frameIdsOf(asha)); assertEquals(0, db.memoryDao().all().count { "box:" in it.tags })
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

    private val src1 get() = DetectionTagWriter.faceNameSource("p1")
    private val token = "box:0.1000,0.2000,0.3000,0.4000"

    @Test fun anOldNoteGainsItsBoxInPlaceSameRowSameTextNothingDeleted() = runBlocking {
        writeOn("f1", asha, withBox = false, createdAt = 10)
        val before = found("person:asha").single()
        assertEquals(DetectionTagWriter.Upgrade.UPDATED, DetectionTagWriter.addBoxInPlace(ctx, "f1", src1, token, MemoryWipe.generation.get()))
        val after = found("person:asha").single()
        assertEquals(before.id, after.id); assertEquals(before.text, after.text); assertEquals(before.createdAt, after.createdAt); assertEquals(before.tier, after.tier); assertEquals(before.frameId, after.frameId)
        assertEquals(before.tags + " " + token, after.tags)
        assertTrue("the attribution row is untouched", db.modelAttributionDao().get(com.rokid.context.memory.db.AttributionKind.MEMORY, after.id) != null)
        assertEquals("found by the word too", listOf(after.id), db.memoryDao().search(SearchNormalizer.toMatchQuery("Asha")!!, 10).map { it.id })
        assertEquals(1, db.memoryDao().all().size)
    }

    @Test fun theUpgradeIsIdempotentAndNeverTouchesABoxedRow() = runBlocking {
        writeOn("f1", asha, withBox = false)
        assertEquals(DetectionTagWriter.Upgrade.UPDATED, DetectionTagWriter.addBoxInPlace(ctx, "f1", src1, token, MemoryWipe.generation.get()))
        val once = found("person:asha").single().tags
        assertEquals(DetectionTagWriter.Upgrade.NOTHING, DetectionTagWriter.addBoxInPlace(ctx, "f1", src1, "box:0.9000,0.9000,0.0500,0.0500", MemoryWipe.generation.get()))
        assertEquals(once, found("person:asha").single().tags)
        writeOn("f2".also { runBlocking { addFrame(it, 2_000) } }, asha, withBox = true)
        assertEquals(DetectionTagWriter.Upgrade.NOTHING, DetectionTagWriter.addBoxInPlace(ctx, "f2", src1, token, MemoryWipe.generation.get()))
    }

    @Test fun aSavedAnswerAndAMomentThatCiteTheOldNoteSurviveTheUpgrade() = runBlocking {
        writeOn("f1", asha, withBox = false)
        val id = found("person:asha").single().id
        db.askDao().upsert(com.rokid.context.memory.db.AskEntity("a1", 1, "who", "Asha", "[\"$id\"]", null, "test", false))
        db.momentDao().replace(com.rokid.context.memory.db.MomentEntity("00000001", 1, 1, "h", 1, com.rokid.context.memory.moment.MomentType.FRAME), listOf(com.rokid.context.memory.db.MomentPartEntity("00000001", "MEMORY", id, "r", 1)))
        DetectionTagWriter.addBoxInPlace(ctx, "f1", src1, token, MemoryWipe.generation.get())
        val a = db.askDao().byId("a1")!!; assertFalse("the answer was not redacted", a.redacted); assertEquals("Asha", a.answer)
        assertTrue("the Moment is still there", db.momentDao().moment("00000001") != null)
        assertEquals(id, found("person:asha").single().id)
    }

    @Test fun aForgottenPhotoOrADeleteAllRacingTheUpgradeWinsAndNothingIsWritten() = runBlocking {
        writeOn("f1", asha, withBox = false)
        val gen = MemoryWipe.generation.get()
        MemoryWipe.generation.incrementAndGet()                                   // Delete all ran since this work started
        assertEquals(DetectionTagWriter.Upgrade.FENCED, DetectionTagWriter.addBoxInPlace(ctx, "f1", src1, token, gen))
        assertEquals(null, com.rokid.context.ai.detect.NormBox.parse(found("person:asha").single().tags))
        db.forgetDao().insertTombstone(com.rokid.context.memory.db.ForgetTombstoneEntity("f1", 1))
        assertEquals(DetectionTagWriter.Upgrade.FENCED, DetectionTagWriter.addBoxInPlace(ctx, "f1", src1, token, MemoryWipe.generation.get()))
    }

    @Test fun aRowRemovedBeforeTheUpgradeIsNotRecreatedByIt() = runBlocking {
        val vault = InMemoryFaceVault(); vault.save(asha)
        writeOn("f1", asha, withBox = false)
        FaceNames.removePerson(ctx, vault, asha)
        assertEquals(DetectionTagWriter.Upgrade.NOTHING, DetectionTagWriter.addBoxInPlace(ctx, "f1", src1, token, MemoryWipe.generation.get()))
        assertEquals(0, db.memoryDao().all().size)
    }

    @Test fun aMalformedBoxTokenChangesNothing() = runBlocking {
        writeOn("f1", asha, withBox = false)
        assertEquals(DetectionTagWriter.Upgrade.NOTHING, DetectionTagWriter.addBoxInPlace(ctx, "f1", src1, "box:oops", MemoryWipe.generation.get()))
    }

    private fun runner(pipeline: DetectionPipeline, cur: DetectionCursor, namingOn: () -> Boolean = { true }, addBox: (suspend (String, String, String, Long) -> DetectionTagWriter.Upgrade)? = null): DetectionRunner {
        val frames: suspend (Long, Int) -> List<Pair<Long, FrameEntity>> = { after, n -> val rows = db.frameDao().afterRow(after, n); val by = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }; rows.mapNotNull { r -> by[r.id]?.let { r.rid to it } } }
        return if (addBox == null) DetectionRunner(ctx, frames, { Rgb(ByteArray(80 * 40 * 3), 80, 40) }, pipeline, { true }, cur, "s", namingOn = namingOn)
        else DetectionRunner(ctx, frames, { Rgb(ByteArray(80 * 40 * 3), 80, 40) }, pipeline, { true }, cur, "s", namingOn = namingOn, addBox = addBox)
    }
    private class Cur : DetectionCursor {
        var cursor = 0L; var sig = ""; var last = ""
        override fun get() = cursor; override fun set(row: Long) { cursor = row }; override fun signature() = sig; override fun reset(signature: String) { sig = signature; cursor = 0 }
        override fun failed(frameId: String) = 1; override fun clearFailures(frameId: String) {}; override fun lastId() = last; override fun setLast(row: Long, id: String) { cursor = row; last = id }
    }
    private val face = FaceResult(FaceBox(8f, 10f, 40f, 30f, 0.9f, FloatArray(10)), floatArrayOf(1f, 0f))

    @Test fun aFailedUpgradeDoesNotAdvanceTheCursorAndTheFrameIsTriedAgain() = runBlocking {
        writeOn("f1", asha, withBox = false)
        val cur = Cur(); var fail = true; var calls = 0
        val p = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList<OcrLine>() }, { emptyList() }, people = { listOf(asha) }, nameFaces = { true }, faceTemplates = { _, _, _ -> listOf(face) })
        val r = runner(p, cur, addBox = { f, s, t, g -> calls++; if (fail) DetectionTagWriter.Upgrade.FAILED else DetectionTagWriter.addBoxInPlace(ctx, f, s, t, g) }).runOnce()
        assertEquals(DetectionRunner.Stop.BUSY, r.stop); assertEquals(0L, cur.cursor); assertEquals(0, r.processed)
        fail = false
        val r2 = runner(p, cur, addBox = { f, s, t, g -> calls++; DetectionTagWriter.addBoxInPlace(ctx, f, s, t, g) }).runOnce()
        assertEquals(1, r2.processed); assertTrue(com.rokid.context.ai.detect.NormBox.parse(found("person:asha").single().tags) != null)
    }

    @Test fun turningNamingOffMidRunStopsNamesAtOnce() = runBlocking {
        addFrame("f2", 2_000); addFrame("f3", 3_000)
        var on = true; var calls = 0
        val p = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList<OcrLine>() }, { emptyList() }, people = { listOf(asha) }, nameFaces = { on }, faceTemplates = { _, _, _ -> calls++; if (calls == 2) on = false; listOf(face) })
        runner(p, Cur(), namingOn = { on }).runOnce()
        assertEquals("only the photo analysed while naming was on is named", listOf("f1"), db.memoryDao().all().filter { it.tags.contains("person:asha") }.mapNotNull { it.frameId })
    }

    @Test fun turningNamingOffWhileThePersonCheckIsSuspendedWritesNothing() = runBlocking {
        var on = true
        val p = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList<OcrLine>() }, { emptyList() }, people = { listOf(asha) }, nameFaces = { true }, faceTemplates = { _, _, _ -> listOf(face) })
        val frames: suspend (Long, Int) -> List<Pair<Long, FrameEntity>> = { after, n -> val rows = db.frameDao().afterRow(after, n); val by = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }; rows.mapNotNull { r -> by[r.id]?.let { r.rid to it } } }
        DetectionRunner(ctx, frames, { Rgb(ByteArray(80 * 40 * 3), 80, 40) }, pipeline = p, allowed = { true }, cursor = Cur(), signature = "s", namingOn = { on }, personPresent = { on = false; true }).runOnce()
        assertEquals(0, db.memoryDao().all().count { it.tags.contains("person:asha") })
    }

    @Test fun anUncheckableProvenanceReadIsAFailedUpgradeNotAFencedOne() {
        val gate = com.rokid.context.provenance.ProvenanceGate.Verdict.Denied(com.rokid.context.provenance.ProvenanceGate.Reason.UNCHECKABLE)
        assertEquals(DetectionTagWriter.Upgrade.FAILED, DetectionTagWriter.deniedAs(gate))
        assertEquals(DetectionTagWriter.Upgrade.FENCED, DetectionTagWriter.deniedAs(com.rokid.context.provenance.ProvenanceGate.Verdict.Denied(com.rokid.context.provenance.ProvenanceGate.Reason.PHOTO_GONE)))
    }

    @Test fun theRunnerUpgradesAnOldNoteThroughTheScan() = runBlocking {
        writeOn("f1", asha, withBox = false)
        val oldId = found("person:asha").single().id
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
        assertEquals("the same row, upgraded in place", oldId, found("person:asha").single().id)
    }
}
