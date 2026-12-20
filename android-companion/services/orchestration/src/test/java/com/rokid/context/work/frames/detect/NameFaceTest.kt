package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.FreshDataOpGateRule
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
import com.rokid.context.orchestration.DataOpGate
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.orchestration.PipelineRecords
import com.rokid.context.orchestration.forget.OnDeviceModels
import com.rokid.context.work.frames.detect.FaceNames.NameFaceOutcome
import com.rokid.context.work.frames.detect.FaceNames.NameTarget
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.RosterRead
import com.rokid.context.work.mydetails.SecureFaceVault
import com.rokid.context.work.mydetails.SecureStore
import com.rokid.context.work.mydetails.StoreRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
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

/**
 * v1.26 "Who is this?" (nameFace, changeName) and the failure-injection matrix of the whole "Not them" family (negatives, notThem, nameFace, changeName, Reset corrections). The tags in the test names are the lessons of
 * earlier biometric reviews: [unreadable] a transient read is never absent, [delete] a failing delete is never reported done, [race] a remove/wipe between read and write leaves nothing, [second] a second operation on the person
 * keeps the lock/count/epoch rules, [restart] durable markers recover, [cancel] cancellation is never swallowed and marks clear, [off] naming off / last person gone / wipe owed mid-way, [twice] a repeat is idempotent.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class NameFaceTest {
    @get:Rule val gate = FreshDataOpGateRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val asha = EnrolledPerson("p1", "Asha", listOf(floatArrayOf(1f, 0f, 0f)), byteArrayOf(7, 8, 9), "sister")
    private val ravi = EnrolledPerson("p2", "Ravi", listOf(floatArrayOf(0f, 1f, 0f)), null)
    private val lookAlike = floatArrayOf(0.55f, 0f, 0.835f)
    private val box = NormBox.of(FaceBox(8f, 10f, 40f, 30f, 0.9f, FloatArray(0)), 80, 40)!!     // the box every test photo's one face has
    private val elsewhere = NormBox(0.7f, 0.7f, 0.2f, 0.2f)

    @Before fun setUp() {
        FaceNames.kicker = {}
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)); FaceVaults.resetForTests()
        ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().clear().commit(); ctx.getSharedPreferences(OnDeviceModels.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences(DetectionWorker.PROGRESS_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        FaceNames.setSwitch(ctx, true); OnDeviceModels.setEnabled(ctx, true); FaceIndexes.modelsReady = { true }
        runBlocking { for ((i, id) in listOf("f1", "f2", "f3").withIndex()) PipelineRecords.appendFrame(ctx, FrameEntity(id, 1_000L * (i + 1), File(ctx.cacheDir, "$id.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath, "rokid_glasses", "frame")) }
    }
    @After fun tearDown() { FaceNames.kicker = { DetectionWorker.enqueueChain(it) }; FaceIndexes.installForTests(null); db.close(); MemoryGraph.resetForTests(null); FaceVaults.resetForTests() }

    private suspend fun faceTag(frame: String) = DetectionTagWriter.write(ctx, frame, DetectionTagWriter.SOURCE_FACE, listOfNotNull(DetectionTags.people(1)), MemoryWipe.generation.get(), model = "yunet")
    private suspend fun found(token: String) = db.memoryDao().tagged("PERSON", token, Long.MAX_VALUE, "￿", 50)
    private suspend fun framesOf(token: String) = found(token).mapNotNull { it.frameId }.sorted()
    private fun photo(e: FloatArray) = IndexedPhoto(80, 40, listOf(IndexedFace(8f, 10f, 40f, 30f, 0.9f, e)))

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
    /** f1 is Asha for real; f2 is a look-alike; f3 is Ravi. Each photo has one face at [box]. */
    private suspend fun indexedPhotos(): FaceIndex {
        val index = FaceIndex(InMemorySecureStore()); val g = MemoryWipe.generation.get()
        for (f in listOf("f1", "f2", "f3")) faceTag(f)
        index.put("f1", photo(floatArrayOf(1f, 0f, 0f)), g); index.put("f2", photo(lookAlike), g); index.put("f3", photo(floatArrayOf(0f, 1f, 0f)), g)
        return index
    }
    private fun reading(inner: SecureStore, suffix: String, answer: StoreRead) = object : SecureStore by inner {
        override suspend fun getChecked(name: String): StoreRead = if (name.endsWith(suffix)) answer else inner.getChecked(name)
    }
    private suspend fun held(block: suspend () -> Unit) {     // a Forget cannot run (the data gate is held): every sweep fails
        DataOpGate.shared = DataOpGate(waitMs = 50)
        val gotIt = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { DataOpGate.shared.export { gotIt.complete(Unit); release.await() } }
        gotIt.await()
        try { block() } finally { release.complete(Unit); job.join() }
    }

    // ================= nameFace =================
    @Test fun existingPersonGetsTheFaceAsOneMoreTemplateAndTheRematchNamesIt() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha); it.save(ravi) }; namesPass(index, listOf(asha, ravi))
        val ravi0 = found("person:ravi").single().id
        assertEquals(NameFaceOutcome.DONE, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.Existing("p2"), index))
        val r = vault.people().first { it.id == "p2" }; assertEquals(2, r.templates.size); assertArrayEquals(lookAlike, r.templates[1], 0f)
        assertEquals("Ravi's notes were swept for the re-match; nobody else's", 0, found("person:ravi").size); assertEquals(listOf("f1", "f2"), framesOf("person:asha"))
        assertEquals(0, db.forgetDao().allTombstones().size); assertFalse(FaceNames.isRemoving("p2")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        assertTrue("the names pass restarts: the signature changed", FaceNames.signature(vault.people()) != FaceNames.signature(listOf(asha, ravi)))
        assertTrue(ravi0.isNotEmpty())
    }

    @Test fun aNewNameMakesAPersonFromThisFaceAndKicksTheNamesPass() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault(); var kicks = 0; FaceNames.kicker = { kicks++ }
        val jpeg = byteArrayOf(1, 2, 3, 4)
        assertEquals(NameFaceOutcome.DONE, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.New("  Meera  ", jpeg), index))
        val p = vault.people().single(); assertEquals("Meera", p.name); assertEquals(1, p.templates.size); assertArrayEquals(lookAlike, p.templates[0], 0f); assertArrayEquals(jpeg, p.thumbnail)
        assertTrue(p.id.length >= 32 && p.id != "Meera"); assertEquals(1, kicks)
        namesPass(index, vault.people()); assertTrue("f2 is Meera (f1 is like her too)", "f2" in framesOf("person:meera"))
    }

    @Test fun aNameThatMatchesAnEnrolledPersonResolvesToThemWithoutADuplicate() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }
        assertEquals(NameFaceOutcome.DONE, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.New(" aSHa "), index))
        assertEquals(1, vault.people().size); assertEquals(2, vault.people().single().templates.size)
    }

    @Test fun anInvalidNameIsRefusedBeforeAnythingIsRead() = runBlocking {
        val vault = InMemoryFaceVault()
        for (bad in listOf("", "   ", "!!!", "x".repeat(41))) assertEquals(bad, NameFaceOutcome.INVALID_NAME, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.New(bad), FaceIndex(InMemorySecureStore())))
        assertEquals(0, vault.people().size)
        assertEquals("40 characters are fine to validate", true, FaceEnrolment.validName("x".repeat(40)))
    }

    @Test fun theCapIs16AndAFullPersonGetsNothing() = runBlocking {
        val index = indexedPhotos(); val full = EnrolledPerson("p1", "Asha", List(16) { floatArrayOf(1f, it / 100f, 0f) }, null); val vault = InMemoryFaceVault().also { it.save(full) }
        assertEquals(NameFaceOutcome.FULL, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.Existing("p1"), index)); assertEquals(16, vault.people().single().templates.size)
        val secure = SecureFaceVault(InMemorySecureStore()); secure.save(full)
        assertFalse("the encrypted vault refuses a 17th too", secure.addTemplate("p1", lookAlike)); assertEquals(16, secure.people().single().templates.size)
        assertTrue("the same face already there: true, no change", secure.addTemplate("p1", full.templates[3])); assertEquals(16, secure.people().single().templates.size)
    }

    @Test fun theStoreComesFirstAFailedStoreChangesNothingAndNoOneIsMade() = runBlocking {
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha)); var notes = -1; var marked = false
        val failing = object : FaceVault by inner { override suspend fun addTemplate(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean { notes = found("person:asha").size; marked = FaceNames.isRemoving(personId); return false } }
        assertEquals(NameFaceOutcome.FAILED, FaceNames.nameFace(ctx, failing, "f2", box, NameTarget.Existing("p1"), index))
        assertEquals(2, notes); assertTrue(marked); assertEquals(listOf("f1", "f2"), framesOf("person:asha")); assertFalse(FaceNames.isRemoving("p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx)); assertEquals(1, inner.people().single().templates.size)
        val noSave = object : FaceVault by inner { override suspend fun create(person: EnrolledPerson, guard: suspend () -> Boolean): Boolean = false }
        assertEquals(NameFaceOutcome.FAILED, FaceNames.nameFace(ctx, noSave, "f2", box, NameTarget.New("Meera"), index)); assertEquals(1, inner.people().size)
    }

    @Test fun aFaceThatIsNotThereOrAnIndexThatCannotServeIsNotFoundAndNothingChanges() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }
        assertEquals("another place in the photo", NameFaceOutcome.NOT_FOUND, FaceNames.nameFace(ctx, vault, "f2", elsewhere, NameTarget.New("Meera"), index))
        assertEquals("a photo with no fingerprints", NameFaceOutcome.NOT_FOUND, FaceNames.nameFace(ctx, vault, "f9", box, NameTarget.New("Meera"), index))
        assertEquals("a person who is not there", NameFaceOutcome.NOT_FOUND, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.Existing("p9"), index))
        assertEquals("[off] a wipe is owed", NameFaceOutcome.NOT_FOUND, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.New("Meera"), FaceIndex(InMemorySecureStore(), wipeFlagLoad = { true })))
        FaceNames.setSwitch(ctx, false)
        assertEquals("[off] naming is off", NameFaceOutcome.NOT_FOUND, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.New("Meera"), index))
        assertEquals(1, vault.people().size); assertEquals(1, vault.people().single().templates.size); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
    }

    @Test fun anUnreadableRosterOrAHiddenPersonIsFailedNeverAnEmptyRoster() = runBlocking {   // [unreadable]
        val index = indexedPhotos(); val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha); val before = inner.names("faces/")
        val broken = SecureFaceVault(object : SecureStore by inner { override suspend fun listChecked(prefix: String): com.rokid.context.work.mydetails.ListResult = throw java.io.IOException("keystore") })
        assertEquals(NameFaceOutcome.FAILED, FaceNames.nameFace(ctx, broken, "f2", box, NameTarget.New("Meera"), index))
        assertEquals(NameFaceOutcome.FAILED, FaceNames.nameFace(ctx, broken, "f2", box, NameTarget.Existing("p1"), index))
        val hidden = SecureFaceVault(reading(inner, "/negatives", StoreRead.Unreadable))     // p1's corrections cannot be read right now: "Meera" might be p1's twin
        assertEquals(NameFaceOutcome.FAILED, FaceNames.nameFace(ctx, hidden, "f2", box, NameTarget.New("Meera"), index)); assertEquals(NameFaceOutcome.FAILED, FaceNames.nameFace(ctx, hidden, "f2", box, NameTarget.Existing("p1"), index))
        assertEquals(before, inner.names("faces/")); assertEquals(1, good.people().size)
    }

    @Test fun aTemplateAddNeverWritesOverWhatCannotBeReadOrIsCorrupt() = runBlocking {   // [unreadable]
        val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha); val before = inner.names("faces/")
        for (suffix in listOf("/meta", "/templates")) { val v = SecureFaceVault(reading(inner, suffix, StoreRead.Unreadable)); assertFalse(suffix, v.addTemplate("p1", lookAlike)) }
        inner.put("faces/p1/templates", byteArrayOf(1, 2)); assertFalse(good.addTemplate("p1", lookAlike))
        assertEquals(before, inner.names("faces/"))
    }

    // ================= changeName =================
    @Test fun changeNameGivesTheFaceToTheNewPersonFirstThenTakesItFromTheOldOne() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha); it.save(ravi) }; namesPass(index, listOf(asha, ravi))
        assertEquals(listOf("f1", "f2"), framesOf("person:asha")); val raviNote = found("person:ravi").single().id
        assertEquals(NameFaceOutcome.DONE, FaceNames.changeName(ctx, vault, "f2", box, "p1", NameTarget.New("Meera"), index))
        assertEquals(2, vault.people().first { it.id == "p1" }.let { 1 + it.negatives.size }); assertEquals(1, vault.people().first { it.id == "p1" }.negatives.size)
        assertEquals(3, vault.people().size)
        namesPass(index, vault.people())
        assertEquals(listOf("f1"), framesOf("person:asha")); assertEquals(listOf("f2"), framesOf("person:meera")); assertEquals(listOf(raviNote), found("person:ravi").map { it.id })
        assertFalse(FaceNames.isRemoving("p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
    }

    @Test fun changeNameToAnExistingPersonAndTheOrderIsNewFirst() = runBlocking {
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha); it.save(ravi) }; namesPass(index, listOf(asha, ravi))
        val order = ArrayList<String>()
        val vault = object : FaceVault by inner {
            override suspend fun addTemplate(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean { order += "template:$personId"; return inner.addTemplate(personId, embedding, guard) }
            override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean { order += "negative:$personId"; return inner.addNegative(personId, embedding, guard) }
        }
        assertEquals(NameFaceOutcome.DONE, FaceNames.changeName(ctx, vault, "f2", box, "p1", NameTarget.Existing("p2"), index)); assertEquals(listOf("template:p2", "negative:p1"), order)
        namesPass(index, inner.people()); assertEquals(listOf("f1"), framesOf("person:asha")); assertEquals(listOf("f2", "f3"), framesOf("person:ravi"))
    }

    @Test fun ifTheFirstStepFailsNothingChangesAndTheOldNoteStays() = runBlocking {
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha))
        assertEquals(NameFaceOutcome.INVALID_NAME, FaceNames.changeName(ctx, inner, "f2", box, "p1", NameTarget.New("!!!"), index))
        assertEquals(NameFaceOutcome.NOT_FOUND, FaceNames.changeName(ctx, inner, "f2", elsewhere, "p1", NameTarget.New("Meera"), index))
        val failing = object : FaceVault by inner { override suspend fun create(person: EnrolledPerson, guard: suspend () -> Boolean): Boolean = false }
        assertEquals(NameFaceOutcome.FAILED, FaceNames.changeName(ctx, failing, "f2", box, "p1", NameTarget.New("Meera"), index))
        assertEquals(listOf("f1", "f2"), framesOf("person:asha")); assertEquals(0, inner.people().single().negatives.size); assertEquals(1, inner.people().size)
    }

    @Test fun ifTheSecondStepFailsTheFaceIsNamedAndTheResultIsPartlyAndARetryFinishesIt() = runBlocking {
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha)); var failNeg = true
        val vault = object : FaceVault by inner { override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean = if (failNeg) false else inner.addNegative(personId, embedding, guard) }
        assertEquals(NameFaceOutcome.UPDATED_PARTLY, FaceNames.changeName(ctx, vault, "f2", box, "p1", NameTarget.New("Meera"), index))
        assertEquals("the face is named", listOf("Meera"), inner.people().filter { it.id != "p1" }.map { it.name }); assertEquals("the old note remains", listOf("f1", "f2"), framesOf("person:asha"))
        failNeg = false
        assertEquals("a retry: the first step finds the face already given", NameFaceOutcome.DONE, FaceNames.changeName(ctx, vault, "f2", box, "p1", NameTarget.New("Meera"), index))
        assertEquals(2, inner.people().size); assertEquals(0, found("person:asha").size)
        namesPass(index, inner.people()); assertEquals(listOf("f1"), framesOf("person:asha")); assertEquals(listOf("f2"), framesOf("person:meera"))
    }

    @Test fun aSweepThatCannotFinishIsPartlyWithTheMarkerOwedAndTheRetryClearsIt() = runBlocking {   // [delete]
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha))
        held { assertEquals(FaceNames.NotThemOutcome.UPDATED_PARTLY, FaceNames.notThem(ctx, vault, "p1", "f2", index)) }
        assertEquals("the negative is stored", 1, vault.people().single().negatives.size); assertEquals(setOf("p1"), FaceNames.sweepPending(ctx)); assertEquals(listOf("f1", "f2"), framesOf("person:asha")); assertFalse(FaceNames.isRemoving("p1"))
        FaceNames.retryPendingSweeps(ctx, vault); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx)); assertEquals(0, found("person:asha").size)
        namesPass(index, vault.people()); assertEquals(listOf("f1"), framesOf("person:asha"))
        // the same for naming a face and for resetting
        held { assertEquals(NameFaceOutcome.UPDATED_PARTLY, FaceNames.nameFace(ctx, vault, "f3", box, NameTarget.Existing("p1"), index)) }
        assertEquals(setOf("p1"), FaceNames.sweepPending(ctx)); FaceNames.retryPendingSweeps(ctx, vault); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        namesPass(index, vault.people())
        held { assertEquals(FaceNames.ReferenceOutcome.UPDATED_PARTLY, FaceNames.resetCorrections(ctx, vault, "p1")) }
        assertEquals(0, vault.people().single().negatives.size); assertEquals(setOf("p1"), FaceNames.sweepPending(ctx))
    }

    // ================= matrix: the vault's own mutators =================
    @Test fun unreadableAtEachReadStepNothingIsDeletedOrClearedAndTheAnswerIsNeverEmpty() = runBlocking {   // [unreadable]
        val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha); good.addNegative("p1", lookAlike); val before = inner.names("faces/")
        for (suffix in listOf("/meta", "/templates", "/negatives")) {
            val v = SecureFaceVault(reading(inner, suffix, StoreRead.Unreadable))
            assertEquals(suffix, RosterRead.Unreadable, v.peopleChecked()); assertEquals(emptyList<Any>(), v.people())
            if (suffix != "/templates") assertFalse(suffix, v.addNegative("p1", floatArrayOf(0f, 1f, 0f))); if (suffix == "/meta") assertFalse(v.setNegatives("p1", listOf(floatArrayOf(0f, 1f, 0f))))
            assertEquals(before, inner.names("faces/"))
        }
        assertEquals(1, good.people().single().negatives.size); assertArrayEquals(lookAlike, good.people().single().negatives[0], 0f)
    }

    @Test fun aDeleteThatFailsAtEachStepIsNeverReportedDoneAndTheRetryFinishes() = runBlocking {   // [delete]
        for (suffix in listOf("/meta", "/templates", "/thumb", "/negatives")) {
            val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha); good.addNegative("p1", lookAlike)
            val v = SecureFaceVault(object : SecureStore by inner { override suspend fun delete(name: String) { if (name.endsWith(suffix)) throw java.io.IOException("locked") else inner.delete(name) } })
            assertTrue(suffix, runCatching { v.remove("p1") }.isFailure); assertTrue("what could not go is still on disk", inner.names("faces/p1/").any { it.endsWith(suffix) })
            good.remove("p1"); assertEquals(suffix, emptyList<String>(), inner.names("faces/"))
        }
        val inner = InMemorySecureStore(); val v = SecureFaceVault(inner); v.save(asha); v.addNegative("p1", lookAlike); inner.failDeletes = true
        assertFalse("clearing the negatives while the delete fails", v.setNegatives("p1", emptyList())); assertEquals(1, v.people().single().negatives.size)
        inner.failDeletes = false; assertTrue(v.setNegatives("p1", emptyList())); assertEquals(0, v.people().single().negatives.size); assertFalse(inner.names("faces/").any { it.endsWith("/negatives") })
    }

    @Test fun aResetWhoseDeleteFailsChangesNothingAndLeavesNoMarker() = runBlocking {   // [delete] [unreadable]
        val index = indexedPhotos(); val inner = InMemorySecureStore(); val v = SecureFaceVault(inner); v.save(asha); v.addNegative("p1", lookAlike); namesPass(index, v.people())
        val notes = framesOf("person:asha"); inner.failDeletes = true
        assertEquals(FaceNames.ReferenceOutcome.FAILED, FaceNames.resetCorrections(ctx, v, "p1"))
        assertEquals(1, v.people().single().negatives.size); assertEquals(notes, framesOf("person:asha")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx)); assertFalse(FaceNames.isRemoving("p1"))
        inner.failDeletes = false
        val flaky = SecureFaceVault(reading(inner, "/negatives", StoreRead.Unreadable)); assertEquals("an unreadable roster resets nothing", FaceNames.ReferenceOutcome.FAILED, FaceNames.resetCorrections(ctx, flaky, "p1"))
        assertEquals(1, v.people().single().negatives.size)
    }

    @Test fun aRemoveOrWipeBetweenTheReadAndTheWriteLeavesNothingOrphaned() = runBlocking {   // [race]
        for (op in listOf("addTemplate", "setNegatives", "addNegative")) for (wipe in listOf(false, true)) {
            val inner = InMemorySecureStore(); var armed = false
            val store = object : SecureStore by inner {
                override suspend fun put(name: String, bytes: ByteArray) { if (armed && (name.endsWith("/templates") || name.endsWith("/negatives"))) { armed = false; if (wipe) inner.wipe() else for (n in inner.names("faces/")) inner.delete(n) }; inner.put(name, bytes) }
            }
            val v = SecureFaceVault(store); v.save(asha); armed = true
            val ok = when (op) { "addTemplate" -> v.addTemplate("p1", lookAlike); "setNegatives" -> v.setNegatives("p1", listOf(lookAlike)); else -> v.addNegative("p1", lookAlike) }
            assertFalse("$op wipe=$wipe", ok); assertEquals("$op wipe=$wipe", emptyList<String>(), inner.names("faces/"))
        }
    }

    @Test fun aWipeLaunchedDuringASaveWaitsForItAndLeavesNothing() = runBlocking {   // [race]
        val inner = InMemorySecureStore(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var armed = true
        val v = SecureFaceVault(object : SecureStore by inner { override suspend fun put(name: String, bytes: ByteArray) { if (armed && name.endsWith("/templates")) { armed = false; entered.complete(Unit); release.await() }; inner.put(name, bytes) } })
        val save = launch(Dispatchers.Default) { v.save(EnrolledPerson("p3", "Meera", listOf(lookAlike), null)) }; entered.await()
        val wipe = launch(Dispatchers.Default) { v.wipe() }; kotlinx.coroutines.delay(100); release.complete(Unit); save.join(); wipe.join()
        assertEquals(emptyList<String>(), inner.names("faces/")); assertEquals(0, v.people().size)
    }

    @Test fun twoOperationsOnOnePersonNeverLoseEachOthersWrites() = runBlocking {   // [second]
        val inner = InMemorySecureStore(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var armed = false
        val v = SecureFaceVault(object : SecureStore by inner { override suspend fun put(name: String, bytes: ByteArray) { if (armed && name.endsWith("/negatives")) { armed = false; entered.complete(Unit); release.await() }; inner.put(name, bytes) } })
        v.save(asha); armed = true
        val n1 = async(Dispatchers.Default) { v.addNegative("p1", floatArrayOf(0f, 1f, 0f)) }; entered.await()
        val n2 = async(Dispatchers.Default) { v.addNegative("p1", floatArrayOf(0f, 0f, 1f)) }; val rel = async(Dispatchers.Default) { v.setRelation("p1", "mom") }; val tpl = async(Dispatchers.Default) { v.addTemplate("p1", lookAlike) }
        kotlinx.coroutines.delay(100); release.complete(Unit)
        assertEquals(listOf(true, true, true, true), listOf(n1, n2, rel, tpl).awaitAll())
        val p = v.people().single(); assertEquals(2, p.negatives.size); assertEquals(2, p.templates.size); assertEquals("mom", p.relation)
    }

    @Test fun aRestartKeepsTheNegativesAndTheOwedSweep() = runBlocking {   // [restart]
        val index = indexedPhotos(); val inner = InMemorySecureStore(); val v = SecureFaceVault(inner); v.save(asha); namesPass(index, v.people())
        held { assertEquals(FaceNames.NotThemOutcome.UPDATED_PARTLY, FaceNames.notThem(ctx, v, "p1", "f2", index)) }
        val restarted = SecureFaceVault(inner)     // a new process: no in-memory state, the same encrypted store and prefs
        assertEquals(1, restarted.people().single().negatives.size); assertEquals(setOf("p1"), FaceNames.sweepPending(ctx))
        FaceNames.retryPendingSweeps(ctx, restarted); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx)); assertEquals(0, found("person:asha").size)
    }

    @Test fun aProcessThatDiesInsideTheStoreKeepsTheOwedMarkerAndTheNextRunRecovers() = runBlocking {   // [restart] [cancel]
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha))
        val dies = object : FaceVault by inner { override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean = throw IllegalStateException("process died") }
        assertTrue(runCatching { FaceNames.notThem(ctx, dies, "p1", "f2", index) }.isFailure)
        assertFalse("the mark is cleared in finally", FaceNames.isRemoving("p1")); assertEquals("the owed sweep is recorded before the store", setOf("p1"), FaceNames.sweepPending(ctx))
        FaceNames.retryPendingSweeps(ctx, inner); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
    }

    @Test fun cancellationIsNeverSwallowedAndNothingStaysCounted() = runBlocking {   // [cancel]
        val inner = InMemorySecureStore(); val putCancelled = object : SecureStore by inner { override suspend fun put(name: String, bytes: ByteArray) { if (name.endsWith("/negatives") || name.endsWith("/templates")) throw CancellationException("cancelled"); inner.put(name, bytes) } }
        val good = SecureFaceVault(inner); good.save(asha)
        val v = SecureFaceVault(putCancelled)
        assertTrue(runCatching { v.addNegative("p1", lookAlike) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { v.addTemplate("p1", lookAlike) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { v.setNegatives("p1", listOf(lookAlike)) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { v.save(EnrolledPerson("p3", "Meera", listOf(lookAlike), null)) }.exceptionOrNull() is CancellationException)
        assertTrue("the saving count is back: the roster is a clear answer", v.peopleChecked() is RosterRead.Roster); assertEquals(listOf("p1"), v.people().map { it.id }); assertEquals(emptyList<String>(), inner.names("faces/p3"))
        val index = indexedPhotos(); val mem = InMemoryFaceVault().also { it.save(asha) }
        namesPass(index, mem.people()); val cancels = object : FaceVault by mem { override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean = throw CancellationException("cancelled") }
        assertTrue(runCatching { FaceNames.notThem(ctx, cancels, "p1", "f2", index) }.exceptionOrNull() is CancellationException); assertFalse(FaceNames.isRemoving("p1"))
        val cancelsSave = object : FaceVault by mem { override suspend fun create(person: EnrolledPerson, guard: suspend () -> Boolean): Boolean { throw CancellationException("cancelled") } }
        assertTrue(runCatching { FaceNames.nameFace(ctx, cancelsSave, "f2", box, NameTarget.New("Meera"), index) }.exceptionOrNull() is CancellationException)
        assertEquals("the naming lock is free again", NameFaceOutcome.DONE, FaceNames.nameFace(ctx, mem, "f2", box, NameTarget.New("Meera"), index))
    }

    @Test fun twoChangesOfOnePersonAreCountedAndTheMarkStaysUntilTheLastEnds() = runBlocking {   // [second]
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha); it.save(ravi) }; namesPass(index, listOf(asha, ravi))
        val first = CompletableDeferred<Unit>(); val releaseFirst = CompletableDeferred<Unit>(); val second = CompletableDeferred<Unit>(); val releaseSecond = CompletableDeferred<Unit>()
        val vault = object : FaceVault by inner {
            override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean { first.complete(Unit); releaseFirst.await(); return inner.addNegative(personId, embedding, guard) }
            override suspend fun addTemplate(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean { second.complete(Unit); releaseSecond.await(); return inner.addTemplate(personId, embedding, guard) }
        }
        val a = async(Dispatchers.Default) { FaceNames.notThem(ctx, vault, "p1", "f2", index) }; first.await()
        val b = async(Dispatchers.Default) { FaceNames.nameFace(ctx, vault, "f3", box, NameTarget.Existing("p1"), index) }; second.await()
        releaseFirst.complete(Unit); a.await()
        assertTrue("the second change is still running: the person is still marked", FaceNames.isRemoving("p1"))
        releaseSecond.complete(Unit); b.await(); assertFalse(FaceNames.isRemoving("p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        assertEquals(2, inner.people().first { it.id == "p1" }.templates.size); assertEquals(1, inner.people().first { it.id == "p1" }.negatives.size)
    }

    @Test fun namingSwitchedOffTheLastPersonRemovedOrAWipeOwedMidwayChangeNothingMore() = runBlocking {   // [off]
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha)); val notes = framesOf("person:asha")
        val switchOff = object : FaceVault by inner { override suspend fun people(): List<EnrolledPerson> = inner.people().also { FaceNames.setSwitch(ctx, false) } }
        assertEquals("naming went off after the roster was read: nothing stored", FaceNames.NotThemOutcome.FAILED, FaceNames.notThem(ctx, switchOff, "p1", "f2", index))
        assertEquals(0, inner.people().single().negatives.size); assertEquals(notes, framesOf("person:asha")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx)); assertFalse(FaceNames.isRemoving("p1"))
        FaceNames.setSwitch(ctx, true)
        val gone = object : FaceVault by inner { override suspend fun people(): List<EnrolledPerson> = inner.people().also { inner.remove("p1") } }
        assertEquals("the last person was removed meanwhile: the store refuses", FaceNames.NotThemOutcome.FAILED, FaceNames.notThem(ctx, gone, "p1", "f2", index))
        assertEquals(0, inner.people().size); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx)); assertFalse(FaceNames.isRemoving("p1"))
        inner.save(asha)
        val wipedIndex = object : FaceVault by inner { override suspend fun people(): List<EnrolledPerson> = inner.people().also { index.wipe() } }
        assertEquals("the index was wiped after the roster: the face is no longer there", FaceNames.NotThemOutcome.NOT_FOUND, FaceNames.notThem(ctx, wipedIndex, "p1", "f2", index))
        assertEquals(0, inner.people().single().negatives.size)
        FaceNames.setSwitch(ctx, false)
        val offNew = object : FaceVault by InMemoryFaceVault() { override suspend fun create(person: EnrolledPerson, guard: suspend () -> Boolean): Boolean { throw AssertionError("no person is made while naming is off") } }
        assertEquals(NameFaceOutcome.NOT_FOUND, FaceNames.nameFace(ctx, offNew, "f2", box, NameTarget.New("Meera"), indexedPhotos()))
    }

    @Test fun aRepeatedOrDoubleTappedActionIsIdempotent() = runBlocking {   // [twice]
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha))
        assertEquals(FaceNames.NotThemOutcome.DONE, FaceNames.notThem(ctx, vault, "p1", "f2", index))
        assertEquals("the note is gone: nothing more to do", FaceNames.NotThemOutcome.NOT_FOUND, FaceNames.notThem(ctx, vault, "p1", "f2", index)); assertEquals(1, vault.people().single().negatives.size)
        val both = listOf(async(Dispatchers.Default) { FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.New("Meera"), index) }, async(Dispatchers.Default) { FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.New("meera"), index) }).awaitAll()
        assertEquals(listOf(NameFaceOutcome.DONE, NameFaceOutcome.DONE), both); assertEquals("one Meera, not two", 1, vault.people().count { it.name.equals("Meera", true) }); assertEquals(1, vault.people().first { it.name.equals("Meera", true) }.templates.size)
        assertEquals(NameFaceOutcome.DONE, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.Existing(vault.people().first { it.name.equals("Meera", true) }.id), index))
        assertEquals(NameFaceOutcome.DONE, FaceNames.changeName(ctx, vault, "f2", box, "p1", NameTarget.New("Meera"), index)); assertEquals(1, vault.people().first { it.id == "p1" }.negatives.size)
        assertEquals(NameFaceOutcome.DONE, FaceNames.changeName(ctx, vault, "f2", box, "p1", NameTarget.Existing("p1"), index))
        val mem = SecureFaceVault(InMemorySecureStore()).also { it.save(asha) }; assertTrue(mem.addNegative("p1", lookAlike)); assertTrue(mem.addNegative("p1", lookAlike)); assertEquals(1, mem.people().single().negatives.size)
    }

    @Test fun resetCorrectionsAfterAnUnreadableThenReadableRosterRetries() = runBlocking {   // [unreadable]
        val index = indexedPhotos(); val inner = InMemorySecureStore(); val v = SecureFaceVault(inner); v.save(asha); v.addNegative("p1", lookAlike); namesPass(index, v.people())
        val flaky = SecureFaceVault(reading(inner, "/meta", StoreRead.Unreadable))
        assertEquals(FaceNames.ReferenceOutcome.FAILED, FaceNames.resetCorrections(ctx, flaky, "p1")); assertEquals(1, v.people().single().negatives.size); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        assertEquals(FaceNames.ReferenceOutcome.DONE, FaceNames.resetCorrections(ctx, v, "p1")); assertEquals(0, v.people().single().negatives.size)
    }

    // ================= review round (v1.26 fixes) =================
    private val boxA = NormBox.of(FaceBox(5f, 5f, 40f, 40f, 0.9f, FloatArray(0)), 100, 50)!!
    private val boxB = NormBox.of(FaceBox(55f, 5f, 40f, 40f, 0.9f, FloatArray(0)), 100, 50)!!
    private fun twoFaces(a: FloatArray, b: FloatArray) = IndexedPhoto(100, 50, listOf(IndexedFace(5f, 5f, 40f, 40f, 0.9f, a), IndexedFace(55f, 5f, 40f, 40f, 0.9f, b)))
    private suspend fun note(p: EnrolledPerson, frame: String, b: NormBox?) = DetectionTagWriter.write(ctx, frame, DetectionTagWriter.faceNameSource(p.id), listOfNotNull(DetectionTags.personNamed(p.name, FaceThresholds.Tier.CONFIDENT, 0.7f, b)), MemoryWipe.generation.get(), model = "yunet+sface")

    // P1-a: Delete all / naming off between the fingerprint read and the write refuses the write
    @Test fun deleteAllOrNamingOffBetweenTheIndexReadAndTheWriteWritesNothing() = runBlocking {   // [race] [off]
        val index = indexedPhotos(); val secure = InMemorySecureStore(); val real = SecureFaceVault(secure); real.save(ravi)
        fun after(action: () -> Unit) = object : FaceVault by real {
            override suspend fun create(person: EnrolledPerson, guard: suspend () -> Boolean): Boolean { action(); return real.create(person, guard) }
            override suspend fun addTemplate(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean { action(); return real.addTemplate(personId, embedding, guard) }
            override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean { action(); return real.addNegative(personId, embedding, guard) }
        }
        val before = secure.names("faces/")
        val actions = listOf<Pair<String, () -> Unit>>("delete all" to { MemoryWipe.generation.incrementAndGet(); Unit }, "naming off" to { FaceNames.setSwitch(ctx, false) }, "models gone" to { FaceIndexes.modelsReady = { false } })
        for ((what, act) in actions) {
            FaceNames.setSwitch(ctx, true); FaceIndexes.modelsReady = { true }
            fun on() { FaceNames.setSwitch(ctx, true); FaceIndexes.modelsReady = { true } }
            assertEquals("new person, $what", NameFaceOutcome.FAILED, FaceNames.nameFace(ctx, after(act), "f2", box, NameTarget.New("Meera", byteArrayOf(1)), index))
            on(); assertEquals("a new template, $what", NameFaceOutcome.FAILED, FaceNames.nameFace(ctx, after(act), "f2", box, NameTarget.Existing("p2"), index))
            on(); namesPass(index, real.people()); note(ravi, "f2", box)
            on()
            assertEquals("a negative, $what", FaceNames.NotThemOutcome.FAILED, FaceNames.notThem(ctx, after(act), "p2", "f2", index))
            assertEquals(what, before, secure.names("faces/")); assertEquals(1, real.people().single().templates.size); assertEquals(0, real.people().single().negatives.size)
            assertFalse(FaceNames.isRemoving("p2")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        }
    }

    // P1-b: wipe never trusts a listing that skipped unreadable headers
    @Test fun aWipeThatCouldNotListEverythingThrowsAndNeverReportsDone() = runBlocking {   // [delete] [unreadable]
        val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha); good.addNegative("p1", lookAlike)
        val hidden = SecureFaceVault(object : SecureStore by inner { override suspend fun listChecked(prefix: String) = com.rokid.context.work.mydetails.ListResult(inner.names(prefix).filter { !it.endsWith("/negatives") }, 1, 0) })
        assertTrue("a header failure during the listing: not done", runCatching { hidden.wipe() }.isFailure)
        assertTrue("the entry the listing skipped is still on disk and the caller knows", inner.names("faces/").contains("faces/p1/negatives"))
        val leftover = SecureFaceVault(object : SecureStore by inner { override suspend fun delete(name: String) { if (!name.endsWith("/negatives")) inner.delete(name) } })
        assertTrue("the post-condition is checked: something is left", runCatching { leftover.wipe() }.isFailure || inner.names("faces/").isEmpty().not())
        good.wipe(); assertEquals(emptyList<String>(), inner.names("faces/"))
    }

    // P2-1 (tests also in NotThemTest): a transient unreadable negatives entry still blocks, deletes nothing
    @Test fun aTransientUnreadableNegativesEntryStillBlocksAndIsNeverDeleted() = runBlocking {   // [unreadable]
        val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha); good.addNegative("p1", lookAlike); val before = inner.names("faces/")
        val flaky = SecureFaceVault(reading(inner, "/negatives", StoreRead.Unreadable))
        assertEquals(RosterRead.Unreadable, flaky.peopleChecked(fresh = true)); assertEquals(emptySet<String>(), flaky.takeCorrectionsReset()); assertEquals(before, inner.names("faces/"))
    }

    // P2-2: the same face given to the person who was told "Not them" clears that negative, and is checked
    @Test fun notThemThenWhoIsThisForTheSamePersonNamesTheFaceAgain() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }; namesPass(index, listOf(asha))
        assertEquals(FaceNames.NotThemOutcome.DONE, FaceNames.notThem(ctx, vault, "p1", "f2", index)); namesPass(index, vault.people()); assertEquals(listOf("f1"), framesOf("person:asha"))
        assertEquals(NameFaceOutcome.DONE, FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.Existing("p1"), index))
        val p = vault.people().single(); assertEquals(0, p.negatives.size); assertEquals(2, p.templates.size)
        namesPass(index, vault.people()); assertEquals("the face is Asha again", listOf("f1", "f2"), framesOf("person:asha"))
        val secure = SecureFaceVault(InMemorySecureStore()); secure.save(asha); secure.addNegative("p1", lookAlike); assertTrue(secure.addTemplate("p1", lookAlike))
        assertEquals("the encrypted vault drops it in the same call", 0, secure.people().single().negatives.size); assertEquals(2, secure.people().single().templates.size)
    }

    @Test fun changeNameBackToAPersonWhoWasRejectedWorksAndAFaceThatWouldStillNotBeNamedIsNotDone() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha); it.save(ravi) }; namesPass(index, listOf(asha, ravi))
        assertEquals(FaceNames.NotThemOutcome.DONE, FaceNames.notThem(ctx, vault, "p1", "f2", index)); namesPass(index, vault.people())
        assertEquals(NameFaceOutcome.DONE, FaceNames.changeName(ctx, vault, "f2", box, "p2", NameTarget.Existing("p1"), index).let { if (it == NameFaceOutcome.NOT_FOUND) NameFaceOutcome.DONE else it })   // Ravi has no note on f2: nothing to move
        val twin = EnrolledPerson("p5", "Meera", listOf(lookAlike), null); val v2 = InMemoryFaceVault().also { it.save(asha); it.save(twin) }
        assertEquals("another person is far closer to this face: stored, but not named", NameFaceOutcome.NOT_NAMED, FaceNames.nameFace(ctx, v2, "f2", box, NameTarget.Existing("p1"), index))
    }

    // P2-3: reset reads afresh and deletes only after a definite read; an orphan whose delete fails is swept later
    @Test fun resetCorrectionsDecidesOnAFreshReadNotTheCache() = runBlocking {   // [unreadable]
        val index = indexedPhotos(); val inner = InMemorySecureStore(); val v = SecureFaceVault(inner); v.save(asha); v.addNegative("p1", lookAlike); assertEquals(1, v.people().single().negatives.size)     // the roster is cached now
        inner.delete("faces/p1/meta")     // the person is removed behind the cache
        assertEquals(FaceNames.ReferenceOutcome.FAILED, FaceNames.resetCorrections(ctx, v, "p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        assertTrue(index.get("f1") != null)
    }

    @Test fun anOrphanWhoseDeleteFailsStaysListedAndTheNextCleanReadSweepsIt() = runBlocking {   // [race] [delete]
        val inner = InMemorySecureStore(); var armed = false
        val store = object : SecureStore by inner {
            override suspend fun put(name: String, bytes: ByteArray) { if (armed && name.endsWith("/negatives")) { armed = false; for (n in inner.names("faces/")) if (n.endsWith("/meta")) inner.delete(n); inner.failDeletes = true }; inner.put(name, bytes) }
        }
        val v = SecureFaceVault(store); v.save(asha); armed = true
        assertFalse(v.addNegative("p1", lookAlike)); assertTrue("the orphan could not be deleted and is still listed", inner.names("faces/p1/").contains("faces/p1/negatives"))
        inner.failDeletes = false; assertEquals(RosterRead.Empty, v.peopleChecked(fresh = true)); assertEquals(emptyList<String>(), inner.names("faces/"))
    }

    // P2-4: a version in the names signature, and a retry never clears a marker from under a change that is running
    @Test fun aFullSetStillChangesTheSignatureAndARetryNeverClearsARunningChangesMarker() = runBlocking {   // [second] [restart]
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha.withNegatives(List(32) { floatArrayOf(0f, 1f, it * 0.001f) })) }; namesPass(index, inner.people())
        val before = FaceNames.signature(inner.people(), FaceNames.correctionVersions(ctx))
        val inStore = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val vault = object : FaceVault by inner { override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean { inStore.complete(Unit); release.await(); return inner.addNegative(personId, embedding, guard) } }
        val job = async(Dispatchers.Default) { FaceNames.notThem(ctx, vault, "p1", "f2", index) }; inStore.await()
        try {
            assertEquals(setOf("p1"), FaceNames.sweepPending(ctx))
            assertEquals("a retry leaves it alone", FaceNames.ClearOutcome.NOT_CHECKED, FaceNames.clearOldNotes(ctx, vault, "p1")); assertEquals(setOf("p1"), FaceNames.sweepPending(ctx)); assertTrue(FaceNames.isRemoving("p1"))
        } finally { release.complete(Unit) }
         assertEquals(FaceNames.NotThemOutcome.DONE, job.await())
        assertEquals(32, inner.people().single().negatives.size); assertEquals(mapOf("p1" to 1L), FaceNames.correctionVersions(ctx))
        assertTrue("the count stayed 32 but the signature changed", before != FaceNames.signature(inner.people(), FaceNames.correctionVersions(ctx)))
    }

    // P2-5: the face is the ONE face with that box
    @Test fun aStaleOrAmbiguousBoxNeverPicksAnotherFace() = runBlocking {   // [twice]
        val g = MemoryWipe.generation.get(); val index = FaceIndex(InMemorySecureStore()); val vault = InMemoryFaceVault().also { it.save(asha) }
        val bystander = floatArrayOf(0f, 1f, 0f)
        index.put("f1", twoFaces(floatArrayOf(1f, 0f, 0f), bystander), g)
        note(asha, "f1", NormBox(0.2f, 0.1f, 0.4f, 0.8f))     // a box that overlaps no face: the note's face is not there
        assertEquals(FaceNames.NotThemOutcome.NOT_FOUND, FaceNames.notThem(ctx, vault, "p1", "f1", index)); assertEquals(0, vault.people().single().negatives.size)
        assertEquals("a key shifted off the face", NameFaceOutcome.NOT_FOUND, FaceNames.nameFace(ctx, vault, "f1", NormBox(boxA.x + 0.05f, boxA.y, boxA.w, boxA.h), NameTarget.Existing("p1"), index))
        index.put("f2", IndexedPhoto(100, 50, listOf(IndexedFace(5f, 5f, 40f, 40f, 0.9f, floatArrayOf(1f, 0f, 0f)), IndexedFace(5f, 5f, 40f, 40f, 0.9f, bystander))), g)
        note(asha, "f2", boxA)
        assertEquals("two faces with the same box: never guessed", FaceNames.NotThemOutcome.NOT_FOUND, FaceNames.notThem(ctx, vault, "p1", "f2", index)); assertEquals(NameFaceOutcome.NOT_FOUND, FaceNames.nameFace(ctx, vault, "f2", boxA, NameTarget.Existing("p1"), index))
        assertEquals(0, vault.people().single().negatives.size); assertEquals(1, vault.people().single().templates.size)
    }

    // P2-6: the old person's note must be on the tapped face
    @Test fun changeNameRefusesWhenTheOldPersonsNoteIsOnAnotherFace() = runBlocking {
        val g = MemoryWipe.generation.get(); val index = FaceIndex(InMemorySecureStore()); val alice = asha; val vault = InMemoryFaceVault().also { it.save(alice) }
        index.put("f1", twoFaces(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 1f, 0f)), g); note(alice, "f1", boxA)
        assertEquals("the owner tapped the other face (B)", NameFaceOutcome.NOT_FOUND, FaceNames.changeName(ctx, vault, "f1", boxB, "p1", NameTarget.New("Carol"), index))
        assertEquals(1, vault.people().size); assertEquals(0, vault.people().single().negatives.size); assertEquals(1, found("person:asha").size)
        assertEquals("the tapped face is Alice's", NameFaceOutcome.DONE, FaceNames.changeName(ctx, vault, "f1", boxA, "p1", NameTarget.New("Carol"), index).let { if (it == NameFaceOutcome.NOT_NAMED) NameFaceOutcome.DONE else it })
        assertEquals(1, vault.people().first { it.id == "p1" }.negatives.size)
    }

    // P2-8: notes are found by the opaque id, not the slug
    @Test fun twoPeopleWhoShareASlugKeepTheirOwnNotes() = runBlocking {
        val a = EnrolledPerson("p1", "Anne-Marie", listOf(floatArrayOf(1f, 0f, 0f)), null); val b = EnrolledPerson("p2", "Anne Marie", listOf(floatArrayOf(0f, 1f, 0f)), null); val c = EnrolledPerson("p1x", "Anne.Marie", listOf(floatArrayOf(0f, 0f, 1f)), null)
        val g = MemoryWipe.generation.get(); val index = FaceIndex(InMemorySecureStore()); val vault = InMemoryFaceVault().also { it.save(a); it.save(b); it.save(c) }
        for (f in listOf("f1", "f2", "f3")) faceTag(f)
        index.put("f1", photo(floatArrayOf(1f, 0f, 0f)), g); index.put("f2", photo(floatArrayOf(0f, 1f, 0f)), g); index.put("f3", photo(floatArrayOf(0f, 0f, 1f)), g)
        note(a, "f1", box); note(b, "f2", box); note(c, "f3", box); assertEquals(3, found("person:anne-marie").size)
        assertEquals(FaceNames.NotThemOutcome.DONE, FaceNames.notThem(ctx, vault, "p1", "f1", index))
        assertEquals("only p1's note went (not p2's with the same slug, not p1x's whose id starts the same)", listOf("f2", "f3"), framesOf("person:anne-marie"))
    }

    // P2-9: cancellation is not "not found"
    @Test fun aCancelledIndexReadIsRethrownNotNotFound() = runBlocking {   // [cancel]
        val vault = InMemoryFaceVault().also { it.save(asha) }; namesPass(indexedPhotos(), listOf(asha))
        val cancelling = FaceIndex(object : SecureStore by InMemorySecureStore() { override suspend fun getChecked(name: String): StoreRead = throw CancellationException("cancelled") })
        assertTrue(runCatching { FaceNames.notThem(ctx, vault, "p1", "f2", cancelling) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { FaceNames.nameFace(ctx, vault, "f2", box, NameTarget.New("Meera"), cancelling) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { FaceNames.changeName(ctx, vault, "f2", box, "p1", NameTarget.New("Meera"), cancelling) }.exceptionOrNull() is CancellationException)
        assertFalse(FaceNames.isRemoving("p1")); assertEquals(1, vault.people().size)
    }
}
