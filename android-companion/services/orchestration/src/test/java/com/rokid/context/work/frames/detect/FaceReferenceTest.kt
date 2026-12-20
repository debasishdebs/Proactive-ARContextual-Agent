package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.FreshDataOpGateRule
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceBox
import com.rokid.context.ai.detect.FaceEnrolment
import com.rokid.context.ai.detect.FaceResult
import com.rokid.context.ai.detect.FaceVault
import com.rokid.context.ai.detect.InMemoryFaceVault
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.orchestration.DataOpGate
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.orchestration.PipelineRecords
import com.rokid.context.orchestration.forget.OnDeviceModels
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.SecureFaceVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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

/** v1.21: more reference photos for an enrolled person: the templates grow without the person ever disappearing, and their old notes are re-matched against the new reference. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FaceReferenceTest {
    @get:Rule val gate = FreshDataOpGateRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val asha = EnrolledPerson("p1", "Asha", listOf(floatArrayOf(1f, 0f, 0f)), byteArrayOf(7, 8, 9), "sister")
    private val ravi = EnrolledPerson("p2", "Ravi", listOf(floatArrayOf(0f, 1f, 0f)), null)
    private val away = floatArrayOf(0f, 0f, -1f)     // a second reference of Asha that pulls her mean away from photo f2

    @Before fun setUp() {
        FaceNames.kicker = {}     // these tests are not about scheduling: the real worker must not run inside them
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)); FaceVaults.resetForTests()
        ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().clear().commit(); ctx.getSharedPreferences(OnDeviceModels.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { for ((i, id) in listOf("f1", "f2", "f3").withIndex()) PipelineRecords.appendFrame(ctx, FrameEntity(id, 1_000L * (i + 1), File(ctx.cacheDir, "$id.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath, "rokid_glasses", "frame")) }
    }
    @After fun tearDown() { FaceNames.kicker = { DetectionWorker.enqueueChain(it) }; db.close(); MemoryGraph.resetForTests(null); FaceVaults.resetForTests() }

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

    /** A names pass over the index, as the worker builds it (a fresh cursor: the signature changed). */
    private suspend fun namesPass(index: FaceIndex, people: List<EnrolledPerson>) {
        val strict = DetectionPipeline({ _, _, _ -> throw AssertionError("vehicle detector must not run") }, { _, _, _ -> throw AssertionError("OCR must not run") }, { emptyList() })
        val decode: (String) -> Rgb? = { throw AssertionError("an indexed photo is never decoded") }
        val times = StageTimes()
        DetectionRunner(ctx, frames(), decode, strict, { true }, Cur(), FaceNames.signature(people), done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) },
            namingOn = { true }, times = times, personPresent = { id -> !FaceNames.isRemoving(id) && people.any { it.id == id } },
            analyse = FaceNamesPass.analyser(index, { people }, decode, { throw AssertionError("no engine") }, times)).runOnce()
    }

    /** f1 is Asha for real; f2 is a look-alike (a false positive of the one-photo reference); f3 is Ravi. */
    private suspend fun indexedPhotos(): FaceIndex {
        val index = FaceIndex(InMemorySecureStore()); val g = MemoryWipe.generation.get()
        for (f in listOf("f1", "f2", "f3")) faceTag(f)
        index.put("f1", photo(floatArrayOf(1f, 0f, 0f)), g); index.put("f2", photo(floatArrayOf(0.55f, 0f, 0.835f)), g); index.put("f3", photo(floatArrayOf(0f, 1f, 0f)), g)
        return index
    }

    // ---- the vault ----
    @Test fun templatesGrowAndTheThumbnailAndRelationAreKept() = runBlocking {
        val vault = SecureFaceVault(InMemorySecureStore()); vault.save(asha)
        assertTrue(vault.setTemplates("p1", asha.templates + away))
        val p = vault.people().single()
        assertEquals(2, p.templates.size); assertArrayEquals(away, p.templates[1], 0f); assertArrayEquals(byteArrayOf(7, 8, 9), p.thumbnail); assertEquals("sister", p.relation); assertEquals("Asha", p.name)
    }

    @Test fun theCapIsSixteenAndNothingBeyondItIsStored() = runBlocking {
        val vault = SecureFaceVault(InMemorySecureStore()); vault.save(asha)
        assertEquals(16, FaceEnrolment.MAX_TEMPLATES)
        assertTrue(vault.setTemplates("p1", List(16) { floatArrayOf(1f, 0f, 0f) })); assertEquals(16, vault.people().single().templates.size)
        assertFalse(vault.setTemplates("p1", List(17) { floatArrayOf(1f, 0f, 0f) })); assertEquals("the refusal keeps what was there", 16, vault.people().single().templates.size)
    }

    @Test fun aFailedWriteKeepsTheOldTemplatesAndThePersonIsNeverMissing() = runBlocking {
        val store = InMemorySecureStore(); val vault = SecureFaceVault(store); vault.save(asha)
        store.putsBeforeFailure = 0
        assertFalse(vault.setTemplates("p1", asha.templates + away))
        store.putsBeforeFailure = null
        assertEquals(1, vault.people().single().templates.size)
    }

    @Test fun aPersonWhoIsNotThereOrABadIdGetsNothing() = runBlocking {
        val vault = SecureFaceVault(InMemorySecureStore())
        assertFalse(vault.setTemplates("p1", listOf(away))); assertFalse(vault.setTemplates("../x", listOf(away))); assertEquals(0, vault.people().size)
    }

    @Test fun thePersonIsListedAtEveryMomentOfTheWrite() = runBlocking {
        val inner = InMemorySecureStore(); var seen = -1
        lateinit var vault: SecureFaceVault
        val store = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun put(name: String, bytes: ByteArray) { seen = vault.people().size; inner.put(name, bytes) }
        }
        vault = SecureFaceVault(store); vault.save(asha); seen = -1
        vault.setTemplates("p1", asha.templates + away)
        assertEquals("the old templates are still readable while the new ones are written", 1, seen)
    }

    @Test fun theNamesPassSignatureChangesWhenTheTemplatesDo() {
        assertTrue(FaceNames.signature(listOf(asha)) != FaceNames.signature(listOf(EnrolledPerson("p1", "Asha", asha.templates + away, null))))
    }

    // ---- the stale notes ----
    @Test fun aChangedReferenceRemovesThePersonsNotesAndTheNamesPassWritesThemAgainOnlyWhereTheyStillMatch() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha); it.save(ravi) }
        namesPass(index, listOf(asha, ravi))
        assertEquals("one photo of Asha is a false positive", listOf("f1", "f2"), framesOf("person:asha")); assertEquals(listOf("f3"), framesOf("person:ravi"))
        val before = found("person:ravi").single().id

        assertEquals(FaceNames.ReferenceOutcome.DONE, FaceNames.changeReference(ctx, vault, asha, asha.templates + away))
        assertEquals("Asha's notes are gone at once", 0, found("person:asha").size)
        assertEquals("Ravi's note is untouched", listOf(before), found("person:ravi").map { it.id })
        assertEquals(2, vault.people().first { it.id == "p1" }.templates.size); assertFalse(FaceNames.isRemoving("p1"))

        namesPass(index, vault.people())
        assertEquals("f2 no longer matches, f1 still does", listOf("f1"), framesOf("person:asha"))
        assertEquals("Ravi was not written twice", listOf(before), found("person:ravi").map { it.id })
    }

    @Test fun noTombstoneBlocksTheSameNoteIdBeingWrittenAgain() = runBlocking {
        val vault = InMemoryFaceVault().also { it.save(asha) }
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed("Asha", com.rokid.context.ai.detect.FaceThresholds.Tier.CONFIDENT, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface")
        val id = found("person:asha").single().id
        assertEquals(FaceNames.ReferenceOutcome.DONE, FaceNames.changeReference(ctx, vault, asha, asha.templates + away))
        assertEquals("the photo is not locked by a tombstone", 0, db.forgetDao().allTombstones().size)
        assertEquals("the very same note id is written again", 1, DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed("Asha", com.rokid.context.ai.detect.FaceThresholds.Tier.CONFIDENT, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface"))
        assertEquals(id, found("person:asha").single().id)
    }

    @Test fun aFailedSweepAfterTheStoreLeavesTheNewTemplatesAndTheNamesPassRestartsAndRewritesTheNotes() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }
        namesPass(index, listOf(asha)); assertEquals(listOf("f1", "f2"), framesOf("person:asha"))
        val sigBefore = FaceNames.signature(vault.people())
        DataOpGate.shared = DataOpGate(waitMs = 50)
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) { DataOpGate.shared.export { held.complete(Unit); release.await() } }
        held.await()
        try { assertEquals(FaceNames.ReferenceOutcome.UPDATED_PARTLY, FaceNames.changeReference(ctx, vault, asha, asha.templates + away)) } finally { release.complete(Unit); job.join() }
        assertEquals(2, vault.people().single().templates.size); assertFalse(FaceNames.isRemoving("p1"))
        assertTrue("the signature changed, so the names cursor resets", FaceNames.signature(vault.people()) != sigBefore)
        assertEquals("notes the sweep did not reach stay", listOf("f1", "f2"), framesOf("person:asha"))
        assertEquals("the owed sweep is recorded", setOf("p1"), FaceNames.sweepPending(ctx))
        // the sweep-only retry (the card's button, or the worker before the names pass), then the restarted pass: the false one is gone, the true one is back
        assertEquals(FaceNames.ClearOutcome.CLEARED, FaceNames.clearOldNotes(ctx, vault, "p1"))
        assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx)); assertEquals(0, found("person:asha").size)
        assertEquals("the names cursor is restarted", "", ctx.getSharedPreferences(DetectionWorker.PROGRESS_PREFS, Context.MODE_PRIVATE).getString(DetectionWorker.NAMES_SIGNATURE, ""))
        namesPass(index, vault.people())
        assertEquals(listOf("f1"), framesOf("person:asha"))
    }

    @Test fun aFailedStoreChangesNothingAndKeepsTheOldNotes() = runBlocking {
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha) }
        namesPass(index, listOf(asha)); val notes = framesOf("person:asha")
        val vault = object : FaceVault by inner { override suspend fun setTemplates(personId: String, templates: List<FloatArray>) = false }
        assertEquals(FaceNames.ReferenceOutcome.FAILED, FaceNames.changeReference(ctx, vault, asha, asha.templates + away))
        assertEquals(1, inner.people().single().templates.size); assertEquals(notes, framesOf("person:asha")); assertFalse(FaceNames.isRemoving("p1"))
    }

    @Test fun aRemoveBetweenTheMetaCheckAndTheWriteLeavesNoOrphanedTemplates() = runBlocking {
        val inner = InMemorySecureStore(); lateinit var vault: SecureFaceVault; var armed = false
        val store = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun put(name: String, bytes: ByteArray) { if (armed && name.endsWith("/templates") && inner.names("faces/").any { it.endsWith("/meta") }) for (n in inner.names("faces/")) inner.delete(n); inner.put(name, bytes) }
        }
        vault = SecureFaceVault(store); vault.save(asha); armed = true
        assertFalse(vault.setTemplates("p1", asha.templates + away))
        assertEquals(emptyList<String>(), inner.names("faces/")); assertEquals(0, vault.people().size)
    }

    @Test fun theNewTemplatesAreStoredBeforeTheSweepAndThePersonStaysBlockedFromNewNotesUntilTheEnd() = runBlocking {
        val index = indexedPhotos(); val inner = InMemoryFaceVault().also { it.save(asha) }
        namesPass(index, listOf(asha))
        var left = -1; var blocked = false
        val vault = object : FaceVault by inner {
            override suspend fun setTemplates(personId: String, templates: List<FloatArray>): Boolean { left = found("person:asha").size; blocked = FaceNames.isRemoving(personId); return inner.setTemplates(personId, templates) }
        }
        assertEquals(FaceNames.ReferenceOutcome.DONE, FaceNames.changeReference(ctx, vault, asha, asha.templates + away))
        assertEquals("nothing is deleted before the store succeeded", 2, left); assertTrue(blocked); assertEquals(0, found("person:asha").size); assertFalse(FaceNames.isRemoving("p1"))
    }

    @Test fun aRemoveThatStopsPartWayLeavesNoTemplatesBehindAndNoBlockedRoster() = runBlocking {
        val inner = InMemorySecureStore(); val vault = SecureFaceVault(inner); vault.save(asha)
        inner.delete("faces/p1/meta")                       // the removal's first step ran, the process died
        assertEquals(0, vault.people().size)
        assertEquals("the orphaned templates are swept", emptyList<String>(), inner.names("faces/"))
    }

    @Test fun everyVaultChangeIsSerialisedSoARemoveCannotBeUndoneByAnEditThatReadTheOldPerson() = runBlocking {
        val inner = InMemorySecureStore(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var armed = false
        val store = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun put(name: String, bytes: ByteArray) { if (armed && name.endsWith("/templates")) { armed = false; entered.complete(Unit); release.await() }; inner.put(name, bytes) }
        }
        val vault = SecureFaceVault(store); vault.save(asha); armed = true
        val edit = launch(Dispatchers.Default) { vault.setTemplates("p1", asha.templates + away) }
        entered.await()                                                   // the edit read the person and is writing
        val rel = launch(Dispatchers.Default) { vault.setRelation("p1", "mom") }
        val rm = launch(Dispatchers.Default) { vault.remove("p1") }
        kotlinx.coroutines.delay(100); release.complete(Unit); edit.join(); rel.join(); rm.join()
        assertEquals("whatever the order, a person removed last stays removed", emptyList<String>(), inner.names("faces/")); assertEquals(0, vault.people().size)
        vault.save(asha)
        val rm2 = launch(Dispatchers.Default) { vault.wipe() }; val rel2 = launch(Dispatchers.Default) { vault.setRelation("p1", "x") }
        rm2.join(); rel2.join(); vault.wipe(); assertEquals(emptyList<String>(), inner.names("faces/"))
    }

    // ---- an optional or unattributable failure never blocks naming for ever ----
    @Test fun anUnreadableThumbnailIsJustNoThumbnail() = runBlocking {
        val inner = InMemorySecureStore(); SecureFaceVault(inner).save(asha)
        val flaky = SecureFaceVault(object : com.rokid.context.work.mydetails.SecureStore by inner { override suspend fun getChecked(name: String) = if (name.endsWith("/thumb")) com.rokid.context.work.mydetails.StoreRead.Unreadable else inner.getChecked(name) })
        val p = flaky.people().single(); assertEquals("p1", p.id); assertEquals(null, p.thumbnail)
    }

    @Test fun anUnattributableHeaderFailureBlocksAtFirstThenStopsBlockingAReadableRosterButNeverMeansNobody() = runBlocking {
        val inner = InMemorySecureStore(); SecureFaceVault(inner).save(asha)
        var failures = 1
        val store = object : com.rokid.context.work.mydetails.SecureStore by inner { override suspend fun listChecked(prefix: String) = com.rokid.context.work.mydetails.ListResult(inner.names(prefix), failures, 0) }
        var now = 0L; val vault = SecureFaceVault(store, clock = { now })
        assertEquals(com.rokid.context.work.mydetails.RosterRead.Unreadable, vault.peopleChecked())
        now += 60_000; assertEquals(com.rokid.context.work.mydetails.RosterRead.Unreadable, vault.peopleChecked())
        now += 60_000; assertEquals("three checks but under 30 minutes", com.rokid.context.work.mydetails.RosterRead.Unreadable, vault.peopleChecked())
        now += 31 * 60_000; val r = vault.peopleChecked()
        assertTrue("now the readable person is listed", r is com.rokid.context.work.mydetails.RosterRead.Roster && r.people.single().id == "p1")
        inner.delete("faces/p1/meta"); now += 10 * 60_000
        assertEquals("an empty readable roster is still not 'nobody' while the failure is there", com.rokid.context.work.mydetails.RosterRead.Unreadable, vault.peopleChecked())
        failures = 0; now += 10 * 60_000
        assertEquals("the failure went away: now it is definite", com.rokid.context.work.mydetails.RosterRead.Empty, vault.peopleChecked())
    }

    // ---- a folder that cannot be listed is a failure, not an empty store ----
    @Test fun aFolderThatCannotBeListedIsNeverAnEmptyListing() = runBlocking {
        val store = com.rokid.context.work.mydetails.KeystoreSecureStore(ctx, com.rokid.context.work.mydetails.InMemoryKeys())
        assertEquals("no folder yet: nothing", emptyList<String>(), store.names("x"))
        store.put("x/a", byteArrayOf(1))
        val dir = java.io.File(ctx.filesDir, com.rokid.context.work.mydetails.KeystoreSecureStore.DIR)
        assertTrue(dir.setReadable(false)); assertTrue(dir.setExecutable(false))
        try {
            if (dir.listFiles() == null) {     // the sandbox honours the permission change: the store must say it could not list
                assertFalse(runCatching { store.names("x") }.isSuccess); assertFalse(runCatching { store.listChecked("x") }.isSuccess)
            }
        } finally { dir.setReadable(true); dir.setExecutable(true) }
    }

    @Test fun aNamesPassThatStartsWhilePersonIsMarkedDoesNotAdvancePastThePhotosAndNamesThemAfterwards() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }
        val cur = Cur()
        val strict = DetectionPipeline({ _, _, _ -> throw AssertionError() }, { _, _, _ -> throw AssertionError() }, { emptyList() })
        val times = StageTimes(); val people = listOf(asha)
        fun runner() = DetectionRunner(ctx, frames(), { null }, strict, { true }, cur, FaceNames.signature(people), done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) },
            personPresent = { id -> !FaceNames.isRemoving(id) && people.any { it.id == id } }, namingOn = { true }, times = times,
            analyse = FaceNamesPass.analyser(index, { people }, { null }, { throw AssertionError() }, times))
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val slow = object : FaceVault by vault { override suspend fun setTemplates(personId: String, templates: List<FloatArray>): Boolean { val ok = vault.setTemplates(personId, templates); entered.complete(Unit); release.await(); return ok } }
        val change = launch(Dispatchers.Default) { FaceNames.changeReference(ctx, slow, asha, asha.templates + away) }
        entered.await()                                      // stored, sweep not started: the person is still marked
        val r = runner().runOnce()
        assertEquals(DetectionRunner.Stop.NOT_ALLOWED, r.stop); assertEquals("the cursor did not move", 0L, cur.cursor); assertEquals(0, found("person:asha").size)
        release.complete(Unit); change.join()
        runner().runOnce()
        assertEquals(listOf("f1", "f2"), framesOf("person:asha"))
    }

    @Test fun aCompletedChangeLeavesNoMarkerAndAFailedStoreSetsNone() = runBlocking {
        val vault = InMemoryFaceVault().also { it.save(asha) }
        assertEquals(FaceNames.ReferenceOutcome.DONE, FaceNames.changeReference(ctx, vault, asha, asha.templates + away)); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        val failing = object : FaceVault by vault { override suspend fun setTemplates(personId: String, templates: List<FloatArray>) = false }
        assertEquals(FaceNames.ReferenceOutcome.FAILED, FaceNames.changeReference(ctx, failing, asha, asha.templates + away)); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
    }

    @Test fun theWorkersRetryClearsTheOwedSweeps() = runBlocking {
        val vault = InMemoryFaceVault().also { it.save(asha) }
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed("Asha", com.rokid.context.ai.detect.FaceThresholds.Tier.CONFIDENT, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface")
        DataOpGate.shared = DataOpGate(waitMs = 50)
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) { DataOpGate.shared.export { held.complete(Unit); release.await() } }
        held.await()
        try { assertEquals(FaceNames.ReferenceOutcome.UPDATED_PARTLY, FaceNames.changeReference(ctx, vault, asha, asha.templates + away)) } finally { release.complete(Unit); job.join() }
        assertEquals(setOf("p1"), FaceNames.sweepPending(ctx)); assertEquals(1, found("person:asha").size)
        FaceNames.retryPendingSweeps(ctx, vault)
        assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx)); assertEquals(0, found("person:asha").size)
    }

    @Test fun anUnreadableRosterKeepsTheMarkerAndConcludesNothing() = runBlocking {
        val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha)
        val broken = SecureFaceVault(object : com.rokid.context.work.mydetails.SecureStore by inner { override suspend fun listChecked(prefix: String): com.rokid.context.work.mydetails.ListResult = throw java.io.IOException("keystore") })
        owe("p1")
        assertEquals(FaceNames.ClearOutcome.NOT_CHECKED, FaceNames.clearOldNotes(ctx, broken, "p1"))
        assertEquals(setOf("p1"), FaceNames.sweepPending(ctx)); assertEquals("nothing was swept", 1, found("person:asha").size)
        assertEquals(FaceNames.ClearOutcome.CLEARED, FaceNames.clearOldNotes(ctx, good, "p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
    }

    @Test fun aPersonWhoIsReallyGoneClearsTheirMarker() = runBlocking {
        owe("p1")
        assertEquals(FaceNames.ClearOutcome.CLEARED, FaceNames.clearOldNotes(ctx, SecureFaceVault(InMemorySecureStore()), "p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        owe("p1"); val other = SecureFaceVault(InMemorySecureStore()); other.save(ravi)
        assertEquals("a readable roster without them", FaceNames.ClearOutcome.CLEARED, FaceNames.clearOldNotes(ctx, other, "p1")); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
    }

    @Test fun theMarkerIsSetBeforeTheStoreAndAFailedStoreLeavesNone() = runBlocking {
        val inner = InMemoryFaceVault().also { it.save(asha) }; var atStore: Set<String>? = null
        val failing = object : FaceVault by inner { override suspend fun setTemplates(personId: String, templates: List<FloatArray>): Boolean { atStore = FaceNames.sweepPending(ctx); return false } }
        assertEquals(FaceNames.ReferenceOutcome.FAILED, FaceNames.changeReference(ctx, failing, asha, asha.templates + away))
        assertEquals(setOf("p1"), atStore); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
        owe("p1")
        assertEquals(FaceNames.ReferenceOutcome.FAILED, FaceNames.changeReference(ctx, failing, asha, asha.templates + away)); assertEquals("an earlier owed sweep stays", setOf("p1"), FaceNames.sweepPending(ctx))
    }

    /** Records an owed sweep the way a partial change does: through a real change whose sweep cannot run. */
    private suspend fun owe(id: String) {
        val vault = InMemoryFaceVault().also { it.save(asha) }
        DetectionTagWriter.write(ctx, "f2", DetectionTagWriter.faceNameSource(id), listOfNotNull(DetectionTags.personNamed("Asha", com.rokid.context.ai.detect.FaceThresholds.Tier.CONFIDENT, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface")
        DataOpGate.shared = DataOpGate(waitMs = 50)
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val job = kotlinx.coroutines.GlobalScope.launch(Dispatchers.Default) { DataOpGate.shared.export { held.complete(Unit); release.await() } }
        held.await()
        try { FaceNames.changeReference(ctx, vault, asha, asha.templates + away) } finally { release.complete(Unit); job.join() }
        DataOpGate.shared = DataOpGate()
    }

    private var held = CompletableDeferred<Unit>(); private var release = CompletableDeferred<Unit>(); private lateinit var holder: kotlinx.coroutines.Job

    @Test fun aRetryThatRunsWhileTheStoreIsInFlightNeitherUnmarksTheChangeNorLosesTheOwedSweep() = runBlocking {
        val inner = InMemoryFaceVault().also { it.save(asha) }
        DetectionTagWriter.write(ctx, "f2", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed("Asha", com.rokid.context.ai.detect.FaceThresholds.Tier.CONFIDENT, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface")
        var markedAfterRetry = false; var pendingAfterRetry: Set<String>? = null
        val vault = object : FaceVault by inner {
            override suspend fun setTemplates(personId: String, templates: List<FloatArray>): Boolean {
                FaceNames.clearOldNotes(ctx, inner, personId)            // the worker's retry fires inside the store window: it must not touch the marker of a change that is running
                markedAfterRetry = FaceNames.isRemoving(personId); pendingAfterRetry = FaceNames.sweepPending(ctx)
                DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed("Asha", com.rokid.context.ai.detect.FaceThresholds.Tier.CONFIDENT, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface")     // the names pass of the same worker wrote a note
                DataOpGate.shared = DataOpGate(waitMs = 50)              // then the change's own sweep fails
                held = CompletableDeferred(); release = CompletableDeferred()
                holder = kotlinx.coroutines.GlobalScope.launch(Dispatchers.Default) { DataOpGate.shared.export { held.complete(Unit); release.await() } }
                held.await()
                return inner.setTemplates(personId, templates)
            }
        }
        val r = try { FaceNames.changeReference(ctx, vault, asha, asha.templates + away) } finally { release.complete(Unit); holder.join() }
        assertTrue("the person stays marked until the change ends", markedAfterRetry); assertFalse(FaceNames.isRemoving("p1"))
        assertEquals("the retry refuses while the change runs and leaves the marker (v1.26)", setOf("p1"), pendingAfterRetry)
        assertEquals(FaceNames.ReferenceOutcome.UPDATED_PARTLY, r)
        assertEquals("the owed sweep is recorded again", setOf("p1"), FaceNames.sweepPending(ctx))
        assertEquals(FaceNames.ClearOutcome.CLEARED, FaceNames.clearOldNotes(ctx, inner, "p1")); assertEquals(0, found("person:asha").size); assertEquals(emptySet<String>(), FaceNames.sweepPending(ctx))
    }

    @Test fun twoMarksOnOnePersonNeedTwoUnmarks() = runBlocking {
        val vault = InMemoryFaceVault().also { it.save(asha) }; val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val slow = object : FaceVault by vault { override suspend fun setTemplates(personId: String, templates: List<FloatArray>): Boolean { entered.complete(Unit); release.await(); return vault.setTemplates(personId, templates) } }
        val change = launch(Dispatchers.Default) { FaceNames.changeReference(ctx, slow, asha, asha.templates + away) }
        entered.await()
        FaceNames.clearOldNotes(ctx, vault, "p1"); assertTrue(FaceNames.isRemoving("p1"))
        release.complete(Unit); change.join(); assertFalse(FaceNames.isRemoving("p1"))
    }

    // ---- inconclusive reads never destroy templates ----
    @Test fun anUnreadableMetaAfterTheWriteKeepsTheNewTemplatesAndReportsSuccess() = runBlocking {
        val inner = InMemorySecureStore(); var armed = false
        val flaky = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun getChecked(name: String): com.rokid.context.work.mydetails.StoreRead = if (armed && postPut && name.endsWith("/meta")) com.rokid.context.work.mydetails.StoreRead.Unreadable else inner.getChecked(name)
            override suspend fun put(name: String, bytes: ByteArray) { inner.put(name, bytes); if (name.endsWith("/templates")) postPut = true }
        }
        val vault = SecureFaceVault(flaky); vault.save(asha); armed = true; postPut = false
        assertTrue(vault.setTemplates("p1", asha.templates + away))
        armed = false
        assertEquals("the new templates stay", 2, vault.people().single().templates.size)
    }
    private var postPut = false

    // ---- a relation edit cannot resurrect a removed person ----
    @Test fun aRelationEditThatRacesARemoveLeavesNoNameOrRelationOnDisk() = runBlocking {
        val inner = InMemorySecureStore(); lateinit var vault: SecureFaceVault; var armed = false
        val store = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun put(name: String, bytes: ByteArray) { if (armed && name.endsWith("/meta")) { armed = false; for (n in inner.names("faces/")) inner.delete(n) }; inner.put(name, bytes) }
        }
        vault = SecureFaceVault(store); vault.save(asha); armed = true
        assertFalse(vault.setRelation("p1", "mom"))
        assertEquals(emptyList<String>(), inner.names("faces/")); assertEquals(0, vault.people().size)
    }

    @Test fun aRelationEditWithUnreadableTemplatesKeepsEverything() = runBlocking {
        val inner = InMemorySecureStore(); var flaky = false
        val store = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun getChecked(name: String): com.rokid.context.work.mydetails.StoreRead = if (flaky && name.endsWith("/templates")) com.rokid.context.work.mydetails.StoreRead.Unreadable else inner.getChecked(name)
        }
        val vault = SecureFaceVault(store); vault.save(asha); flaky = true
        assertTrue(vault.setRelation("p1", "mom")); flaky = false
        assertEquals("mom", vault.people().single().relation)
    }

    @Test fun aRemoveThatCannotDeleteOneEntryStillDeletesTheRestAndSaysSo() = runBlocking {
        val inner = InMemorySecureStore(); val store = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun delete(name: String) { if (name.endsWith("/thumb")) throw java.io.IOException("locked"); inner.delete(name) }
        }
        val vault = SecureFaceVault(store); vault.save(asha)
        try { vault.remove("p1"); org.junit.Assert.fail("the failure must be reported") } catch (_: java.io.IOException) {}
        assertEquals(listOf("faces/p1/thumb"), inner.names("faces/"))
    }

    // ---- an unreadable roster is "unknown", never "nobody" ----
    @Test fun anUnreadableRosterMidRunKeepsTheNotesAndTheCursorAndStopsBusy() = runBlocking {
        val index = indexedPhotos(); val inner = InMemorySecureStore(); val good = SecureFaceVault(inner); good.save(asha)
        var broken = false
        val vault = SecureFaceVault(object : com.rokid.context.work.mydetails.SecureStore by inner { override suspend fun listChecked(prefix: String): com.rokid.context.work.mydetails.ListResult = if (broken) throw java.io.IOException("keystore") else inner.listChecked(prefix) })
        val cur = Cur(); val times = StageTimes()
        val strict = DetectionPipeline({ _, _, _ -> throw AssertionError() }, { _, _, _ -> throw AssertionError() }, { emptyList() })
        fun runner(sig: String) = DetectionRunner(ctx, frames(), { null }, strict, { true }, cur, sig, done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) },
            personPresent = { id -> FaceNamesPass.present(vault, id) }, namingOn = { true }, times = times,
            analyse = FaceNamesPass.analyser(index, { FaceNamesPass.peopleOrRefuse(vault) }, { null }, { throw AssertionError() }, times))
        assertEquals(DetectionRunner.Stop.DONE, runner("s").runOnce().stop); assertEquals(listOf("f1", "f2"), framesOf("person:asha"))
        val rowAfter = cur.cursor
        cur.reset("s2"); vault.save(asha); broken = true     // the save drops the roster cache: the next read goes to the store
        val r = runner("s2").runOnce()
        assertEquals(DetectionRunner.Stop.BUSY, r.stop); assertEquals("the cursor did not move", 0L, cur.cursor)
        assertEquals("no note was swept", listOf("f1", "f2"), framesOf("person:asha")); assertTrue(rowAfter > 0)
    }

    @Test fun aDefiniteEmptyRosterMeansNobodyAndAReadableOneListsThem() = runBlocking {
        assertEquals(0, FaceNamesPass.peopleOrRefuse(SecureFaceVault(InMemorySecureStore())).size)
        val v = SecureFaceVault(InMemorySecureStore()); v.save(asha)
        assertTrue(FaceNamesPass.present(v, "p1")); assertFalse(FaceNamesPass.present(v, "p9"))
    }

    // ---- the names pass honours the worker's budget per photo ----
    @Test fun aSpentBudgetStopsTheRunBeforeTheNextPhoto() = runBlocking {
        val index = indexedPhotos(); val cur = Cur(); val times = StageTimes(); val people = listOf(asha)
        val strict = DetectionPipeline({ _, _, _ -> throw AssertionError() }, { _, _, _ -> throw AssertionError() }, { emptyList() })
        var photos = 0
        val r = DetectionRunner(ctx, frames(), { null }, strict, { true }, cur, "s", done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) },
            personPresent = { true }, namingOn = { true }, times = times, timeUp = { photos++ >= 1 },
            analyse = FaceNamesPass.analyser(index, { people }, { null }, { throw AssertionError() }, times)).runOnce()
        assertEquals(DetectionRunner.Stop.MORE, r.stop); assertEquals("one photo, then the budget was spent", 1, r.analysed)
    }

    // ---- a match made with the old templates is never written after they changed ----
    @Test fun aMatchMadeBeforeTheReferenceChangedIsNotWrittenAfterwardsAndIsMatchedAgain() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }
        val cur = Cur(); val times = StageTimes(); val old = listOf(asha)
        val base = FaceNamesPass.analyser(index, { old }, { null }, { throw AssertionError() }, times)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var paused = false
        val strict = DetectionPipeline({ _, _, _ -> throw AssertionError() }, { _, _, _ -> throw AssertionError() }, { emptyList() })
        fun runner(analyse: suspend (FrameEntity) -> PhotoAnalysis?) = DetectionRunner(ctx, frames(), { null }, strict, { true }, cur, "s", done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) },
            personPresent = { id -> !FaceNames.isRemoving(id) && vault.people().any { it.id == id } }, namingOn = { true }, times = times, analyse = analyse)
        val run = launch(Dispatchers.Default) { runner { f -> base(f).also { if (!paused) { paused = true; entered.complete(Unit); release.await() } } }.runOnce() }
        entered.await()                                           // photo matched with the OLD templates, not written yet
        assertEquals(FaceNames.ReferenceOutcome.DONE, FaceNames.changeReference(ctx, vault, asha, asha.templates + away))      // the change and its sweep finish; the mark is gone
        release.complete(Unit); run.join()
        assertEquals("the stale match was refused", 0, found("person:asha").size)
        namesPass(index, vault.people())
        assertEquals("matched again with the new templates", listOf("f1"), framesOf("person:asha"))
    }

    // ---- an unreadable header of an enrolled person is never taken for "not a person" ----
    @Test fun anEnrolledPersonWhoseMetaHeaderStaysUnreadableIsNeverDeletedNorPassedAndTheRosterIsNotNobody() = runBlocking {
        val inner = InMemorySecureStore(); val seed = SecureFaceVault(inner); seed.save(asha); seed.save(ravi)
        var broken = true
        val store = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun listChecked(prefix: String) = if (broken) com.rokid.context.work.mydetails.ListResult(inner.names(prefix).filter { it != "faces/p1/meta" }, 1, 0) else inner.listChecked(prefix)
        }
        var now = 0L; val vault = SecureFaceVault(store, clock = { now })
        repeat(3) { now += 15 * 60_000; vault.peopleChecked() }
        now += 15 * 60_000
        val r = vault.peopleChecked()
        assertTrue(r is com.rokid.context.work.mydetails.RosterRead.Roster && r.people.map { it.id } == listOf("p2") && r.unknown == setOf("p1"))
        assertTrue("nothing of the unreadable enrolment was deleted", inner.names("faces/").containsAll(listOf("faces/p1/meta", "faces/p1/templates", "faces/p1/thumb")))
        try { FaceNamesPass.peopleOrRefuse(vault); org.junit.Assert.fail("the names pass must not run past photos") } catch (e: com.rokid.context.ai.detect.DetectionRefused) { assertEquals(com.rokid.context.ai.detect.DetectionRefused.Reason.BUSY, e.reason) }
        broken = false; now += 6 * 60_000
        assertEquals(setOf("p1", "p2"), (vault.peopleChecked() as com.rokid.context.work.mydetails.RosterRead.Roster).people.map { it.id }.toSet())
    }

    @Test fun aMatchStartedBeforeAChangeThatLandsWhileTheRosterIsReadCarriesTheOldEpochAndIsRefused() = runBlocking {
        val index = indexedPhotos(); val vault = InMemoryFaceVault().also { it.save(asha) }
        val cur = Cur(); val times = StageTimes(); val old = listOf(asha)
        val strict = DetectionPipeline({ _, _, _ -> throw AssertionError() }, { _, _, _ -> throw AssertionError() }, { emptyList() })
        var changed = false
        val people: suspend () -> List<EnrolledPerson> = { if (!changed) { changed = true; FaceNames.changeReference(ctx, vault, asha, asha.templates + away) }; old }     // the change lands between the epoch capture and the roster
        val r = DetectionRunner(ctx, frames(), { null }, strict, { true }, cur, "s", done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) },
            personPresent = { id -> !FaceNames.isRemoving(id) && vault.people().any { it.id == id } }, namingOn = { true }, times = times,
            analyse = FaceNamesPass.analyser(index, people, { null }, { throw AssertionError() }, times)).runOnce()
        assertEquals(DetectionRunner.Stop.NOT_ALLOWED, r.stop); assertEquals(0, found("person:asha").size)
    }

    @Test fun aSweepStopsBetweenRoundsOnItsStepBudgetAndLeavesTheRestForLater() = runBlocking {
        for (f in listOf("f1", "f2", "f3")) DetectionTagWriter.write(ctx, f, DetectionTagWriter.faceNameSource("p1"), listOfNotNull(DetectionTags.personNamed("Asha", com.rokid.context.ai.detect.FaceThresholds.Tier.CONFIDENT, 0.7f)), MemoryWipe.generation.get(), model = "yunet+sface")
        assertEquals(3, found("person:asha").size)
        assertFalse(FaceNames.sweep(ctx, FaceNames.token("Asha"), stop = { true }, page = 1))
        assertEquals("one round ran, the rest is left", 2, found("person:asha").size)
        assertTrue(FaceNames.sweep(ctx, FaceNames.token("Asha"))); assertEquals(0, found("person:asha").size)
    }

    @Test fun anEnrolmentThatIsUnreadableRightNowIsNeverTreatedAsGoneByTheSweepRetry() = runBlocking {
        val inner = InMemorySecureStore(); val seed = SecureFaceVault(inner); seed.save(asha); seed.save(ravi)
        val store = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun listChecked(prefix: String) = com.rokid.context.work.mydetails.ListResult(inner.names(prefix).filter { it != "faces/p1/meta" }, 1, 0)
        }
        var now = 0L; val vault = SecureFaceVault(store, clock = { now })
        repeat(5) { now += 15 * 60_000; vault.peopleChecked() }
        val r = vault.peopleChecked(); assertTrue(r is com.rokid.context.work.mydetails.RosterRead.Roster && r.unknown == setOf("p1"))
        owe("p1")
        assertEquals(FaceNames.ClearOutcome.NOT_CHECKED, FaceNames.clearOldNotes(ctx, vault, "p1"))
        assertEquals("the marker stays", setOf("p1"), FaceNames.sweepPending(ctx))
    }
}
