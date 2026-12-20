package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.FreshDataOpGateRule
import com.rokid.context.ai.detect.DetectionRefused
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceBox
import com.rokid.context.ai.detect.FaceEnrolment
import com.rokid.context.ai.detect.FaceThresholds
import com.rokid.context.ai.detect.FaceVault
import com.rokid.context.ai.detect.InMemoryFaceVault
import com.rokid.context.ai.detect.NormBox
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.orchestration.PipelineRecords
import com.rokid.context.orchestration.forget.OnDeviceModels
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.RosterRead
import com.rokid.context.work.mydetails.SecureFaceVault
import com.rokid.context.work.mydetails.SecureStore
import com.rokid.context.work.mydetails.StoreRead
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** v1.26: "Not them": the vault keeps the owner's negative examples, and a correction removes the false note and re-matches the library with them. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class NotThemTest {
    @get:Rule val gate = FreshDataOpGateRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val asha = EnrolledPerson("p1", "Asha", listOf(floatArrayOf(1f, 0f, 0f)), byteArrayOf(7, 8, 9), "sister")
    private val ravi = EnrolledPerson("p2", "Ravi", listOf(floatArrayOf(0f, 1f, 0f)), null)
    private val lookAlike = floatArrayOf(0.55f, 0f, 0.835f)

    @Before fun setUp() {
        FaceNames.kicker = {}
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)); FaceVaults.resetForTests()
        ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().clear().commit(); ctx.getSharedPreferences(OnDeviceModels.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        FaceNames.setSwitch(ctx, true); OnDeviceModels.setEnabled(ctx, true); FaceIndexes.modelsReady = { true }
        runBlocking { for ((i, id) in listOf("f1", "f2", "f3").withIndex()) PipelineRecords.appendFrame(ctx, FrameEntity(id, 1_000L * (i + 1), File(ctx.cacheDir, "$id.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath, "rokid_glasses", "frame")) }
    }
    @After fun tearDown() { FaceNames.kicker = { DetectionWorker.enqueueChain(it) }; FaceIndexes.installForTests(null); db.close(); MemoryGraph.resetForTests(null); FaceVaults.resetForTests() }

    private suspend fun faceTag(frame: String) = DetectionTagWriter.write(ctx, frame, DetectionTagWriter.SOURCE_FACE, listOfNotNull(DetectionTags.people(1)), MemoryWipe.generation.get(), model = "yunet")
    private suspend fun found(token: String) = db.memoryDao().tagged("PERSON", token, Long.MAX_VALUE, "￿", 50)
    private suspend fun framesOf(token: String) = found(token).mapNotNull { it.frameId }.sorted()
    private fun photo(vararg e: FloatArray) = IndexedPhoto(80, 40, e.map { IndexedFace(8f, 10f, 40f, 30f, 0.9f, it) })

    private class Cur : DetectionCursor {
        var cursor = 0L; var sig = ""; var last = ""
        override fun get() = cursor; override fun set(row: Long) { cursor = row }; override fun signature() = sig; override fun reset(signature: String) { sig = signature; cursor = 0 }
        override fun failed(frameId: String) = 1; override fun clearFailures(frameId: String) {}; override fun lastId() = last; override fun setLast(row: Long, id: String) { cursor = row; last = id }
    }
    private fun frames(): suspend (Long, Int) -> List<Pair<Long, FrameEntity>> = { after, n -> val rows = db.frameDao().afterRow(after, n); val by = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }; rows.mapNotNull { r -> by[r.id]?.let { r.rid to it } } }

    private suspend fun namesPass(index: FaceIndex, people: List<EnrolledPerson>) {
        val strict = DetectionPipeline({ _, _, _ -> throw AssertionError() }, { _, _, _ -> throw AssertionError() }, { emptyList() })
        val decode: (String) -> Rgb? = { throw AssertionError("an indexed photo is never decoded") }
        val times = StageTimes()
        DetectionRunner(ctx, frames(), decode, strict, { true }, Cur(), FaceNames.signature(people), done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) },
            namingOn = { true }, times = times, personPresent = { id -> !FaceNames.isRemoving(id) && people.any { it.id == id } },
            analyse = FaceNamesPass.analyser(index, { people }, decode, { throw AssertionError("no engine") }, times)).runOnce()
    }

    /** f1 is Asha for real; f2 is a look-alike; f3 is Ravi. */
    private suspend fun indexedPhotos(): FaceIndex {
        val index = FaceIndex(InMemorySecureStore()); val g = MemoryWipe.generation.get()
        for (f in listOf("f1", "f2", "f3")) faceTag(f)
        index.put("f1", photo(floatArrayOf(1f, 0f, 0f)), g); index.put("f2", photo(lookAlike), g); index.put("f3", photo(floatArrayOf(0f, 1f, 0f)), g)
        return index
    }

    /** A store whose reads of [name] suffix answer [answer]. */
    private fun reading(inner: SecureStore, suffix: String, answer: StoreRead) = object : SecureStore by inner {
        override suspend fun getChecked(name: String): StoreRead = if (name.endsWith(suffix)) answer else inner.getChecked(name)
    }

    // ---- the vault ----
    @Test fun negativesRoundTripAndLiveInTheSameEncryptedFolder() = runBlocking {
        val store = InMemorySecureStore(); val vault = SecureFaceVault(store); vault.save(asha)
        assertTrue(vault.addNegative("p1", lookAlike))
        val p = vault.people().single(); assertEquals(1, p.negatives.size); assertArrayEquals(lookAlike, p.negatives[0], 0f)
        assertTrue("the same store and folder as the templates", store.names("faces/p1/").contains("faces/p1/negatives"))
        assertEquals("a person without negatives has none", 0, SecureFaceVault(InMemorySecureStore()).also { it.save(ravi) }.people().single().negatives.size)
        assertEquals("never in a toString", false, p.toString().contains("0.55"))
    }

    @Test fun theCapIs32AndTheNewestWin() = runBlocking {
        val vault = SecureFaceVault(InMemorySecureStore()); vault.save(asha)
        for (i in 1..35) assertTrue(vault.addNegative("p1", floatArrayOf(i.toFloat(), 0f, 1f)))
        val n = vault.people().single().negatives
        assertEquals(32, FaceEnrolment.MAX_NEGATIVES); assertEquals(32, n.size)
        assertEquals("the oldest three went", 4f, n.first()[0], 0f); assertEquals(35f, n.last()[0], 0f)
        assertFalse("a set larger than the cap is refused whole", vault.setNegatives("p1", List(33) { floatArrayOf(1f, 0f, 0f) })); assertEquals(32, vault.people().single().negatives.size)
    }

    @Test fun theSameFaceTwiceTakesOneSlot() = runBlocking {
        val vault = SecureFaceVault(InMemorySecureStore()); vault.save(asha)
        assertTrue(vault.addNegative("p1", lookAlike)); assertTrue(vault.addNegative("p1", lookAlike.copyOf())); assertEquals(1, vault.people().single().negatives.size)
    }

    @Test fun aBadIdAnAbsentPersonOrABadEmbeddingGetsNothing() = runBlocking {
        val store = InMemorySecureStore(); val vault = SecureFaceVault(store); vault.save(asha)
        assertFalse(vault.addNegative("../x", lookAlike)); assertFalse(vault.addNegative("p9", lookAlike)); assertFalse(vault.addNegative("p1", floatArrayOf(Float.NaN, 0f)))
        assertFalse(vault.addNegative("p1", FloatArray(0))); assertEquals(emptyList<String>(), store.names("faces/p9")); assertFalse(store.names("faces/").any { it.endsWith("/negatives") })
    }

    @Test fun removeWipeAndTheLastPersonRemovalAllTakeTheNegativesWithThem() = runBlocking {
        val store = InMemorySecureStore(); val vault = SecureFaceVault(store); vault.save(asha); vault.save(ravi); vault.addNegative("p1", lookAlike); vault.addNegative("p2", lookAlike)
        vault.remove("p1"); assertEquals(emptyList<String>(), store.names("faces/p1/")); assertTrue("Ravi keeps his", store.names("faces/p2/").contains("faces/p2/negatives"))
        vault.remove("p2"); assertEquals("the last person: nothing left", emptyList<String>(), store.names("faces/"))
        vault.save(asha); vault.addNegative("p1", lookAlike); vault.wipe(); assertEquals(emptyList<String>(), store.names("faces/"))
    }

    @Test fun aRemoveWhoseDeleteFailsIsNeverReportedDoneWhileTheNegativesRemain() = runBlocking {
        val inner = InMemorySecureStore(); val vault = SecureFaceVault(inner); vault.save(asha); vault.addNegative("p1", lookAlike)
        val failing = SecureFaceVault(object : SecureStore by inner { override suspend fun delete(name: String) { if (name.endsWith("/negatives")) throw java.io.IOException("locked") else inner.delete(name) } })
        assertTrue("remove throws: the caller knows something is still on disk", runCatching { failing.remove("p1") }.isFailure)
        assertEquals("the meta went first: the person is not listed", 0, failing.people().size)
        assertTrue("the leftover is still there, for the retry", inner.names("faces/p1/").contains("faces/p1/negatives"))
        assertTrue(runCatching { failing.wipe() }.isFailure)
        vault.wipe(); assertEquals(emptyList<String>(), inner.names("faces/"))
    }

    @Test fun orphanedNegativesOfAHalfRemovedPersonAreSweptByACleanRead() = runBlocking {
        val inner = InMemorySecureStore(); val vault = SecureFaceVault(inner); vault.save(asha); vault.addNegative("p1", lookAlike)
        inner.delete("faces/p1/meta")
        assertEquals(RosterRead.Empty, vault.peopleChecked()); assertEquals(emptyList<String>(), inner.names("faces/"))
    }

    @Test fun anUnreadableNegativesEntryIsNeverNoNegativesAndNeverDeletesAnything() = runBlocking {
        val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha); good.addNegative("p1", lookAlike)
        val before = inner.names("faces/")
        val flaky = SecureFaceVault(reading(inner, "/negatives", StoreRead.Unreadable))
        assertEquals("the roster cannot be concluded", RosterRead.Unreadable, flaky.peopleChecked())
        assertFalse("a correction is not stored over what cannot be read", flaky.addNegative("p1", floatArrayOf(0f, 1f, 0f)))
        assertEquals(before, inner.names("faces/")); assertEquals(1, good.people().single().negatives.size)
        assertTrue("the names pass is BUSY, not 'no negatives'", runCatching { FaceNamesPass.peopleOrRefuse(flaky) }.exceptionOrNull().let { it is DetectionRefused && it.reason == DetectionRefused.Reason.BUSY })
    }

    @Test fun aDefinitelyCorruptNegativesEntryBlocksNobodyAndIsResetOnce() = runBlocking {
        val inner = InMemorySecureStore(); val vault = SecureFaceVault(inner); vault.save(asha); vault.addNegative("p1", lookAlike)
        inner.put("faces/p1/negatives", byteArrayOf(0, 0, 0, 5, 0, 0, 0, 3, 1))
        val r = vault.peopleChecked() as RosterRead.Roster
        assertEquals(listOf("p1"), r.people.map { it.id }); assertEquals("nobody is blocked", emptySet<String>(), r.unknown); assertEquals(0, r.people.single().negatives.size)
        assertEquals("the corrupt entry is deleted", false, inner.names("faces/p1/").contains("faces/p1/negatives"))
        assertEquals(setOf("p1"), vault.takeCorrectionsReset()); assertEquals("a one-time note", emptySet<String>(), vault.takeCorrectionsReset())
        assertEquals(1, FaceNamesPass.peopleOrRefuse(vault).size)
        assertTrue("a new correction now works", vault.addNegative("p1", floatArrayOf(0f, 1f, 0f)))
    }

    @Test fun aCorruptEntryThatCannotBeDeletedStaysListedAndIsNotReportedReset() = runBlocking {
        val inner = InMemorySecureStore(); val vault = SecureFaceVault(inner); vault.save(asha); vault.addNegative("p1", lookAlike)
        inner.put("faces/p1/negatives", byteArrayOf(1, 2, 3)); inner.failDeletes = true
        val r = vault.peopleChecked() as RosterRead.Roster; assertEquals(emptySet<String>(), r.unknown); assertEquals(0, r.people.single().negatives.size)
        assertEquals(emptySet<String>(), vault.takeCorrectionsReset()); assertTrue(inner.names("faces/p1/").contains("faces/p1/negatives"))
        inner.failDeletes = false; vault.peopleChecked(fresh = true); assertEquals(setOf("p1"), vault.takeCorrectionsReset())
    }

    @Test fun aRemoveBetweenTheCheckAndTheWriteLeavesNoOrphanedNegatives() = runBlocking {
        val inner = InMemorySecureStore(); var armed = false
        val store = object : SecureStore by inner {
            override suspend fun put(name: String, bytes: ByteArray) { if (armed && name.endsWith("/negatives")) for (n in inner.names("faces/")) inner.delete(n); inner.put(name, bytes) }
        }
        val vault = SecureFaceVault(store); vault.save(asha); armed = true
        assertFalse(vault.addNegative("p1", lookAlike)); assertEquals(emptyList<String>(), inner.names("faces/"))
    }

    @Test fun aFailedWriteKeepsTheOldNegatives() = runBlocking {
        val inner = InMemorySecureStore(); val vault = SecureFaceVault(inner); vault.save(asha); vault.addNegative("p1", lookAlike)
        inner.putsBeforeFailure = 0; assertFalse(vault.addNegative("p1", floatArrayOf(0f, 1f, 0f))); inner.putsBeforeFailure = null
        assertEquals(1, vault.people().single().negatives.size)
    }

    // ---- the names signature ----
    @Test fun theSignatureChangesWithTheCorrectionVersionAndNotForAPersonWithNone() {
        assertTrue(FaceNames.signature(listOf(asha), mapOf("p1" to 1L)) != FaceNames.signature(listOf(asha))); assertTrue(FaceNames.signature(listOf(asha), mapOf("p1" to 1L)) != FaceNames.signature(listOf(asha), mapOf("p1" to 2L)))
        assertEquals("no correction: as before this existed", FaceNames.signature(listOf(asha)), FaceNames.signature(listOf(asha), mapOf("p1" to 0L)))
    }

    // ---- notThem ----
    @Test fun notThemRemovesTheFalseNoteAndTheRematchKeepsTheTrueOnesAndOthersUntouched() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha); it.save(ravi) }
        namesPass(index, listOf(asha, ravi))
        assertEquals(listOf("f1", "f2"), framesOf("person:asha")); val raviNote = found("person:ravi").single().id

        assertEquals(FaceNames.NotThemOutcome.DONE, FaceNames.notThem(ctx, vault, "p1", "f2", index))
        assertEquals("all of Asha's notes were swept so the re-match can rewrite the true ones", 0, found("person:asha").size)
        assertEquals("Ravi's note is untouched", listOf(raviNote), found("person:ravi").map { it.id })
        assertEquals("no tombstone blocks writing them again", 0, db.forgetDao().allTombstones().size)
        assertFalse(FaceNames.isRemoving("p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        assertEquals("the names cursor restarts", "", ctx.getSharedPreferences(DetectionWorker.PROGRESS_PREFS, Context.MODE_PRIVATE).getString(DetectionWorker.NAMES_SIGNATURE, ""))
        val asha2 = vault.people().first { it.id == "p1" }; assertEquals(1, asha2.negatives.size); assertArrayEquals(lookAlike, asha2.negatives[0], 0f)

        namesPass(index, vault.people())
        assertEquals("the look-alike is not named again, the true photo is", listOf("f1"), framesOf("person:asha")); assertEquals(listOf(raviNote), found("person:ravi").map { it.id })
    }

    @Test fun theNegativeIsStoredBeforeAnythingIsDeletedAndAFailedStoreChangesNothing() = runBlocking {
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha) }
        namesPass(index, listOf(asha)); var notesAtStore = -1; var marked = false; var owed: Set<String> = emptySet()
        val vault = object : FaceVault by inner { override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean { notesAtStore = found("person:asha").size; marked = FaceNames.isRemoving(personId); owed = FaceNames.sweepPending(ctx); return false } }
        assertEquals(FaceNames.NotThemOutcome.FAILED, FaceNames.notThem(ctx, vault, "p1", "f2", index))
        assertEquals("nothing was deleted when the store ran", 2, notesAtStore); assertTrue(marked); assertEquals(setOf("p1"), owed)
        assertEquals(listOf("f1", "f2"), framesOf("person:asha")); assertFalse("the mark is cleared in finally", FaceNames.isRemoving("p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        assertEquals(0, inner.people().single().negatives.size)
    }

    @Test fun theRemovingMarkIsACountAndIsClearedEvenWhenTheStoreThrows() = runBlocking {
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha))
        val vault = object : FaceVault by inner { override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean = throw IllegalStateException("boom") }
        assertTrue(runCatching { FaceNames.notThem(ctx, vault, "p1", "f2", index) }.isFailure)
        assertFalse(FaceNames.isRemoving("p1"))
    }

    @Test fun anUnavailableIndexOrAnUnknownNoteChangesNothing() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha))
        assertEquals("a photo whose fingerprints are not stored", FaceNames.NotThemOutcome.NOT_FOUND, FaceNames.notThem(ctx, vault, "p1", "f9", index))
        assertEquals("a photo where this person has no note", FaceNames.NotThemOutcome.NOT_FOUND, FaceNames.notThem(ctx, vault, "p1", "f3", index))
        assertEquals("a person who is not enrolled", FaceNames.NotThemOutcome.NOT_FOUND, FaceNames.notThem(ctx, vault, "p9", "f2", index))
        val wipeOwed = FaceIndex(InMemorySecureStore(), wipeFlagLoad = { true })
        assertEquals("a wipe is owed: the index serves nothing", FaceNames.NotThemOutcome.NOT_FOUND, FaceNames.notThem(ctx, vault, "p1", "f2", wipeOwed))
        FaceNames.setSwitch(ctx, false)
        assertEquals("naming is off", FaceNames.NotThemOutcome.NOT_FOUND, FaceNames.notThem(ctx, vault, "p1", "f2", index))
        assertEquals(listOf("f1", "f2"), framesOf("person:asha")); assertEquals(0, vault.people().single().negatives.size); assertFalse(FaceNames.isRemoving("p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
    }

    @Test fun anUnreadableRosterOrUnreadableNegativesIsFailedAndNothingIsSwept() = runBlocking {
        val index = indexedPhotos(); val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha); namesPass(index, listOf(asha))
        val broken = SecureFaceVault(object : SecureStore by inner { override suspend fun listChecked(prefix: String): com.rokid.context.work.mydetails.ListResult = throw java.io.IOException("keystore") })
        assertEquals(FaceNames.NotThemOutcome.FAILED, FaceNames.notThem(ctx, broken, "p1", "f2", index))
        val noNeg = SecureFaceVault(reading(inner, "/negatives", StoreRead.Unreadable))
        assertEquals(FaceNames.NotThemOutcome.FAILED, FaceNames.notThem(ctx, noNeg, "p1", "f2", index))
        assertEquals(listOf("f1", "f2"), framesOf("person:asha")); assertEquals(0, good.people().single().negatives.size)
    }

    @Test fun theFaceOfTheNoteIsFoundByItsBoxElseByTheBestScoreForThePerson() = runBlocking {
        val g = MemoryWipe.generation.get(); val index = FaceIndex(InMemorySecureStore()); val vault = InMemoryFaceVault().also { it.save(asha) }
        val a = floatArrayOf(1f, 0f, 0f); val b = floatArrayOf(0.8f, 0.6f, 0f)     // two faces in one photo, both like Asha; a is the better one
        index.put("f1", IndexedPhoto(100, 50, listOf(IndexedFace(5f, 5f, 40f, 40f, 0.9f, a), IndexedFace(55f, 5f, 40f, 40f, 0.9f, b))), g)
        val boxB = NormBox.of(FaceBox(55f, 5f, 40f, 40f, 0.9f, FloatArray(0)), 100, 50)
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed("Asha", FaceThresholds.Tier.CONFIDENT, 0.7f, boxB)), g, model = "yunet+sface")
        assertEquals(FaceNames.NotThemOutcome.DONE, FaceNames.notThem(ctx, vault, "p1", "f1", index))
        assertArrayEquals("the note's box points at the second face", b, vault.people().single().negatives.single(), 0f)

        vault.setNegatives("p1", emptyList())
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed("Asha", FaceThresholds.Tier.CONFIDENT, 0.7f)), g, model = "yunet+sface")     // an older note without a box
        assertEquals(FaceNames.NotThemOutcome.DONE, FaceNames.notThem(ctx, vault, "p1", "f1", index))
        assertArrayEquals("no box: the face most like the person", a, vault.people().single().negatives.single(), 0f)
    }

    @Test fun resetCorrectionsClearsTheNegativesAndTheRematchNamesTheLookAlikeAgain() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha))
        assertEquals(FaceNames.NotThemOutcome.DONE, FaceNames.notThem(ctx, vault, "p1", "f2", index)); namesPass(index, vault.people()); assertEquals(listOf("f1"), framesOf("person:asha"))
        assertEquals(FaceNames.ReferenceOutcome.DONE, FaceNames.resetCorrections(ctx, vault, "p1"))
        assertEquals(0, vault.people().single().negatives.size); assertEquals(0, found("person:asha").size); assertFalse(FaceNames.isRemoving("p1"))
        namesPass(index, vault.people()); assertEquals(listOf("f1", "f2"), framesOf("person:asha"))
        assertEquals("nobody there", FaceNames.ReferenceOutcome.FAILED, FaceNames.resetCorrections(ctx, vault, "p9"))
    }
}
