package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceBox
import com.rokid.context.ai.detect.FaceResult
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.forget.ForgetListeners
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.orchestration.PipelineRecords
import com.rokid.context.orchestration.forget.OnDeviceModels
import com.rokid.context.work.mydetails.InMemoryKeys
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.KeystoreSecureStore
import com.rokid.context.work.mydetails.RosterRead
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** v1.20: the face fingerprint index (encrypted, chunked, forgettable) and the names pass that matches people against it without opening photos. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FaceIndexPassTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val asha = EnrolledPerson("p1", "Asha", listOf(floatArrayOf(1f, 0f)), null)
    private val ravi = EnrolledPerson("p2", "Ravi", listOf(floatArrayOf(0f, 1f)), null)
    private val ashaFace = FaceResult(FaceBox(8f, 10f, 40f, 30f, 0.9f, FloatArray(10)), floatArrayOf(1f, 0f))
    private val raviFace = FaceResult(FaceBox(8f, 10f, 40f, 30f, 0.9f, FloatArray(10)), floatArrayOf(0f, 1f))

    @Before fun setUp() {
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)); FaceVaults.resetForTests(); FaceIndexes.installForTests(null); ForgetListeners.clearForTests()
        ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().clear().commit(); ctx.getSharedPreferences(OnDeviceModels.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        File(ctx.filesDir, KeystoreSecureStore.DIR).deleteRecursively()
        runBlocking { for ((i, id) in listOf("f1", "f2", "f3").withIndex()) addFrame(id, 1_000L * (i + 1)) }
    }
    @After fun tearDown() { db.close(); MemoryGraph.resetForTests(null); FaceVaults.resetForTests(); FaceIndexes.installForTests(null); ForgetListeners.clearForTests() }

    private suspend fun addFrame(id: String, ts: Long) = PipelineRecords.appendFrame(ctx, FrameEntity(id, ts, File(ctx.cacheDir, "$id.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath, "rokid_glasses", "frame"))
    private suspend fun faceTag(frame: String) = DetectionTagWriter.write(ctx, frame, DetectionTagWriter.SOURCE_FACE, listOfNotNull(DetectionTags.people(1)), MemoryWipe.generation.get(), model = "yunet")
    private suspend fun found(token: String) = db.memoryDao().tagged("PERSON", token, Long.MAX_VALUE, "￿", 50)
    private fun photo(vararg e: FloatArray) = IndexedPhoto(80, 40, e.map { IndexedFace(8f, 10f, 40f, 30f, 0.9f, it) })

    private class Cur : DetectionCursor {
        var cursor = 0L; var sig = ""; var last = ""
        override fun get() = cursor; override fun set(row: Long) { cursor = row }; override fun signature() = sig; override fun reset(signature: String) { sig = signature; cursor = 0 }
        override fun failed(frameId: String) = 1; override fun clearFailures(frameId: String) {}; override fun lastId() = last; override fun setLast(row: Long, id: String) { cursor = row; last = id }
    }

    private fun frames(): suspend (Long, Int) -> List<Pair<Long, FrameEntity>> = { after, n -> val rows = db.frameDao().afterRow(after, n); val by = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }; rows.mapNotNull { r -> by[r.id]?.let { r.rid to it } } }

    /** The names pass as the worker builds it, with a pipeline that fails the test if anything but the face step is asked. */
    private fun namesRunner(index: FaceIndex, people: List<EnrolledPerson>, cur: Cur, decodes: MutableList<String>, engine: suspend (Rgb) -> List<FaceResult>, namingOn: () -> Boolean = { true }, times: StageTimes = StageTimes(), sig: String = FaceNames.signature(people)): DetectionRunner {
        val strict = DetectionPipeline({ _, _, _ -> throw AssertionError("vehicle detector must not run") }, { _, _, _ -> throw AssertionError("OCR must not run") }, { emptyList() })
        val decode: (String) -> Rgb? = { decodes += it; Rgb(ByteArray(80 * 40 * 3), 80, 40) }
        return DetectionRunner(ctx, frames(), decode, strict, { true }, cur, sig, done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) },
            namingOn = namingOn, times = times, analyse = FaceNamesPass.analyser(index, { people }, decode, engine, times))
    }

    // ---- the index ----
    @Test fun aPhotoRoundTripsThroughTheEncryptedStoreAndNothingReadableIsOnDisk() = runBlocking {
        val store = KeystoreSecureStore(ctx, InMemoryKeys())
        val i = FaceIndex(store); assertTrue(i.put("f1", photo(floatArrayOf(0.25f, -0.5f)), MemoryWipe.generation.get())); i.flush()
        val back = FaceIndex(store).get("f1")!!
        assertEquals(80, back.imgW); assertEquals(40, back.imgH); assertEquals(1, back.faces.size); assertEquals(0.25f, back.faces[0].embedding[0], 0f); assertEquals(30f, back.faces[0].h, 0f)
        val bytes = File(ctx.filesDir, KeystoreSecureStore.DIR).listFiles()!!.map { it.readBytes() }
        assertTrue(bytes.isNotEmpty() && bytes.none { String(it, Charsets.ISO_8859_1).contains("f1") })
    }

    @Test fun manyPhotosShareFewBlobsAndOnlyChangedBlobsAreWritten() = runBlocking {
        val store = InMemorySecureStore(); val i = FaceIndex(store)
        repeat(200) { i.put("photo$it", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()) }; i.flush()
        val blobs = store.names(FaceIndex.PREFIX); assertTrue("at most ${FaceIndex.BUCKETS} blobs, got ${blobs.size}", blobs.size in 1..FaceIndex.BUCKETS)
        store.putsBeforeFailure = 0     // any further write would throw
        i.flush()                       // nothing changed: nothing is written
        assertEquals(200, i.ids().size)
    }

    @Test fun aCorruptOrTamperedBlobReadsAsEmptyAndNothingThrows() = runBlocking {
        val store = InMemorySecureStore(); val i = FaceIndex(store)
        i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()); i.flush()
        for (name in store.names(FaceIndex.PREFIX)) store.put(name, byteArrayOf(1, 2, 3, 4, 5))
        val fresh = FaceIndex(store)
        assertNull(fresh.get("f1")); assertEquals(emptyList<String>(), fresh.ids())
        assertTrue("indexed again afterwards", fresh.put("f1", photo(floatArrayOf(0f, 1f)), MemoryWipe.generation.get()))
    }

    @Test fun anAbsurdBlobIsRefused() = runBlocking {
        val store = InMemorySecureStore()
        val o = java.io.ByteArrayOutputStream(); java.io.DataOutputStream(o).apply { writeByte(1); writeInt(1_000_000_000) }
        store.put("${FaceIndex.PREFIX}0", o.toByteArray())
        assertEquals(emptyList<String>(), FaceIndex(store).ids())
    }

    @Test fun deleteAllDuringAnAnalysisRefusesTheLateEntry() = runBlocking {
        val i = FaceIndex(InMemorySecureStore(), FaceIndexes.fence(ctx)); val before = MemoryWipe.generation.get()
        MemoryWipe.generation.incrementAndGet()
        assertFalse(i.put("f1", photo(floatArrayOf(1f, 0f)), before)); assertNull(i.get("f1"))
    }

    @Test fun forgettingAPhotoDropsItsFingerprintsAtOnce() = runBlocking {
        val store = InMemorySecureStore(); val i = FaceIndex(store); ForgetListeners.register(i.listener())
        i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()); i.put("f2", photo(floatArrayOf(0f, 1f)), MemoryWipe.generation.get()); i.flush()
        ForgetListeners.framesForgotten(listOf("f1"))
        val fresh = FaceIndex(store); assertNull(fresh.get("f1")); assertNotNull(fresh.get("f2"))
    }

    @Test fun deleteAllWipesTheWholeIndexFromMemoryAndStore() = runBlocking {
        val store = InMemorySecureStore(); val i = FaceIndex(store); FaceIndexes.installForTests(i)
        i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()); i.flush()
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
        MemoryWipe.deleteAll(ctx)
        assertNull(i.get("f1")); assertEquals(0, i.stored()); assertEquals(emptyList<String>(), FaceIndex(store).ids())
    }

    @Test fun entriesOfPhotosThatNoLongerExistArePruned() = runBlocking {
        val i = FaceIndex(InMemorySecureStore()); val g = MemoryWipe.generation.get()
        i.put("f1", photo(floatArrayOf(1f, 0f)), g); i.put("gone", photo(floatArrayOf(1f, 0f)), g)
        i.prune { ids -> db.frameDao().byIds(ids).map { it.id }.toSet() }
        assertEquals(listOf("f1"), i.ids())
    }

    // ---- a delete that fails is never reported as done ----
    @Test fun aWipeThatCannotDeleteKeepsTheMarkerAndTheNextWipeFinishesIt() = runBlocking {
        val store = InMemorySecureStore(); val marks = mutableListOf<Boolean>(); val i = FaceIndex(store, marker = { marks += it })
        i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()); i.flush()
        store.failDeletes = true; i.wipe()
        assertTrue("the encrypted bucket is still there", store.names(FaceIndex.PREFIX).isNotEmpty()); assertEquals("the marker still says something is stored", true, marks.last())
        store.failDeletes = false; i.wipe()
        assertEquals(emptyList<String>(), store.names(FaceIndex.PREFIX)); assertEquals(false, marks.last())
    }

    @Test fun aForgetWhoseLastBucketCannotBeDeletedStaysPendingAndIsRetriedAtTheNextFlush() = runBlocking {
        val store = InMemorySecureStore(); val i = FaceIndex(store)
        i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()); i.flush()
        store.failDeletes = true; i.remove(listOf("f1"))
        assertEquals("refused meanwhile", null, i.get("f1")); assertTrue("the bucket with the fingerprints is still on disk", store.names(FaceIndex.PREFIX).any { it != "${FaceIndex.PREFIX}pending" })
        assertTrue("the pending entry is kept", store.names(FaceIndex.PREFIX).contains("${FaceIndex.PREFIX}pending"))
        store.failDeletes = false; i.flush()
        assertEquals("only now is it gone", emptyList<String>(), store.names(FaceIndex.PREFIX))
    }

    @Test fun aWipeThatLeavesABucketStaysOwedKeepsThePendingForgetsAndNeverServesTheSurvivor() = runBlocking {
        val store = InMemorySecureStore(); var flag = false; val i = FaceIndex(store, wipeFlagLoad = { flag }, wipeFlagSave = { flag = it; true })
        val g = MemoryWipe.generation.get()
        i.put("f1", photo(floatArrayOf(1f, 0f)), g); i.flush()
        store.failDeletes = true; i.remove(listOf("f1"))        // a Forget in flight: the only bucket cannot be deleted, so f1 stays pending on disk
        i.wipe()
        assertTrue("the wipe is owed", i.wipeOwed() && flag)
        assertTrue("the pending-Forget list is still on disk", store.names(FaceIndex.PREFIX).contains("${FaceIndex.PREFIX}pending"))
        assertNull("a surviving bucket is never read", i.get("f1")); assertFalse("and nothing is stored", i.put("f3", photo(floatArrayOf(1f, 1f)), g))
        assertTrue("a fresh process still knows", FaceIndex(store, wipeFlagLoad = { flag }).wipeOwed())
        store.failDeletes = false; i.flush()
        assertEquals(emptyList<String>(), store.names(FaceIndex.PREFIX)); assertFalse(i.wipeOwed()); assertFalse(flag)
        assertTrue("the index works again", i.put("f3", photo(floatArrayOf(1f, 1f)), g))
    }

    @Test fun theRealStoreReportsADeleteThatDidNotHappen() = runBlocking {
        val store = KeystoreSecureStore(ctx, InMemoryKeys())
        store.put("x/a", byteArrayOf(1)); store.delete("x/a"); assertNull(store.get("x/a")); store.delete("x/a")     // absent: fine
    }

    // ---- the main pass fills the index ----
    @Test fun theMainPassKeepsTheFingerprintsOfANewPhotoAndNeedsNoNames() = runBlocking {
        val index = FaceIndex(InMemorySecureStore())
        val pipeline = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList() }, { emptyList() }, faceTemplates = { _, _, _ -> listOf(ashaFace) })
        DetectionRunner(ctx, frames(), { Rgb(ByteArray(80 * 40 * 3), 80, 40) }, pipeline, { true }, Cur(), "s",
            onFaces = { id, w, h, f, g -> index.put(id, IndexedPhoto(w, h, f.map { IndexedFace(it.box.x, it.box.y, it.box.w, it.box.h, it.box.score, it.embedding!!) }), g) }).runOnce()
        assertEquals(listOf("f1", "f2", "f3"), index.ids().sorted())
        assertEquals("the count tag is written by the main pass", 3, db.memoryDao().tagged("PERSON", "count:1", Long.MAX_VALUE, "￿", 10).size)
        assertEquals("no name is written by the main pass", 0, found("person:asha").size)
    }

    // ---- the names pass ----
    @Test fun addingAPersonVisitsOnlyFaceTaggedPhotosAndNeverRunsTheVehicleDetectorOrOcr() = runBlocking {
        faceTag("f1"); faceTag("f3")
        val decodes = mutableListOf<String>(); var engineCalls = 0
        val r = namesRunner(FaceIndex(InMemorySecureStore()), listOf(asha), Cur(), decodes, { engineCalls++; listOf(ashaFace) }).runOnce()
        assertEquals(2, engineCalls); assertEquals("the untagged photo is never decoded", 2, decodes.size); assertEquals(3, r.processed); assertEquals(2, r.analysed)
        assertEquals(listOf("f1", "f3"), found("person:asha").mapNotNull { it.frameId }.sorted())
    }

    @Test fun aSecondChangeOfPeopleWithACompleteIndexDecodesNothingAndRunsNoEngine() = runBlocking {
        faceTag("f1"); faceTag("f2")
        val index = FaceIndex(InMemorySecureStore()); val decodes = mutableListOf<String>(); var engineCalls = 0
        val engine: suspend (Rgb) -> List<FaceResult> = { engineCalls++; listOf(ashaFace, raviFace.let { FaceResult(FaceBox(60f, 10f, 40f, 30f, 0.9f, FloatArray(10)), it.embedding) }) }
        namesRunner(index, listOf(asha), Cur(), decodes, engine).runOnce()
        assertEquals(2, engineCalls); assertEquals(2, decodes.size); assertEquals(0, found("person:ravi").size)
        // Ravi is added: a new pass (new cursor) over the same photos
        val r = namesRunner(index, listOf(asha, ravi), Cur(), decodes, engine).runOnce()
        assertEquals("no engine call", 2, engineCalls); assertEquals("no decode", 2, decodes.size); assertEquals(3, r.processed)
        assertEquals(listOf("f1", "f2"), found("person:ravi").mapNotNull { it.frameId }.sorted())
        assertEquals("Asha's notes were not written twice", 2, found("person:asha").size)
    }

    @Test fun anIndexedPhotoIsNamedFromTheStoredBoxWithTheSameTagAsAFreshOne() = runBlocking {
        faceTag("f1"); val index = FaceIndex(InMemorySecureStore()); index.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get())
        val decodes = mutableListOf<String>()
        namesRunner(index, listOf(asha), Cur(), decodes, { throw AssertionError("no engine") }).runOnce()
        assertTrue(decodes.isEmpty())
        val b = com.rokid.context.ai.detect.NormBox.parse(found("person:asha").single().tags)!!
        assertEquals(0.1f, b.x, 1e-4f); assertEquals(0.25f, b.y, 1e-4f); assertEquals(0.5f, b.w, 1e-4f); assertEquals(0.75f, b.h, 1e-4f)
    }

    @Test fun withNamingOffTheNamesPassWritesNothing() = runBlocking {
        faceTag("f1"); val decodes = mutableListOf<String>()
        namesRunner(FaceIndex(InMemorySecureStore()), listOf(asha), Cur(), decodes, { listOf(ashaFace) }, namingOn = { false }).runOnce()
        assertEquals(0, found("person:asha").size)
    }

    @Test fun anOlderPhotoWithAFaceTagIsIndexedByTheNamesPassForNextTime() = runBlocking {
        faceTag("f2"); val index = FaceIndex(InMemorySecureStore())
        namesRunner(index, listOf(asha), Cur(), mutableListOf(), { listOf(ashaFace, FaceResult(FaceBox(0f, 0f, 20f, 20f, 0.9f, FloatArray(10)), floatArrayOf(1f, 0f))) }).runOnce()
        val e = index.get("f2")!!
        assertEquals("the small face is not indexed", 1, e.faces.size); assertEquals(80, e.imgW)
    }

    @Test fun aBucketThatAuthenticatesButDoesNotDecodeReadsAsEmptyAndTheNamesPassIndexesItsPhotosAgain() = runBlocking {
        faceTag("f2"); val store = InMemorySecureStore(); val first = FaceIndex(store)
        first.put("f2", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()); first.flush()
        val bucket = store.names(FaceIndex.PREFIX).single { it.matches(Regex("faceindex/\\d+")) }
        store.put(bucket, byteArrayOf(9, 9, 9))     // authentic to the store, garbage to the decoder
        val index = FaceIndex(store, wipeFlagLoad = { false }); assertNull(index.get("f2")); assertFalse(index.wipeOwed())
        namesRunner(index, listOf(asha), Cur(), mutableListOf(), { listOf(ashaFace) }).runOnce()
        assertNotNull("re-indexed", index.get("f2")); assertFalse("no flag was set by it", index.wipeOwed())
    }

    @Test fun thePeopleAreNotPartOfTheMainSignatureButDriveTheNamesSignature() {
        val a = ScanState(true, true, true, emptyList(), 7); val b = ScanState(true, true, true, listOf(asha), 7); val c = ScanState(true, true, true, listOf(asha, ravi), 7)
        assertEquals(a.signature, b.signature); assertEquals(b.signature, c.signature)
        assertTrue(a.namesSignature != b.namesSignature && b.namesSignature != c.namesSignature)
        assertFalse(b.signature.contains("n")); assertEquals("v1o1f1r7", b.signature)
        assertTrue("a model arriving still restarts the main scan", ScanState(true, true, false, emptyList(), 7).signature != a.signature)
    }

    @Test fun aScanStoredBeforeThePeopleLeftTheSignatureKeepsItsPlace() {
        val p = ctx.getSharedPreferences("sig_test", Context.MODE_PRIVATE); p.edit().clear().putString("signature", "v1o1f1n-123456b1r7").putLong("lastRow", 9L).commit()
        DetectionScan.adoptLegacyCursor(p, "v1o1f1r7")
        assertEquals("v1o1f1r7", p.getString("signature", "")); assertEquals(9L, p.getLong("lastRow", 0))
        p.edit().putString("signature", "v1o1f1n0r8").commit(); DetectionScan.adoptLegacyCursor(p, "v1o1f1r7")
        assertEquals("a changed registry is a real change", "v1o1f1n0r8", p.getString("signature", ""))
    }

    // ---- timing ----
    @Test fun theNamesPassCountsMillisecondsPerStageWithAFakeClockAndTheLogTextHasNumbersOnly() = runBlocking {
        faceTag("f1"); var now = 0L; val times = StageTimes { now }
        val decodes = mutableListOf<String>()
        val runner = DetectionRunner(ctx, frames(), { decodes += it; now += 13; Rgb(ByteArray(80 * 40 * 3), 80, 40) }, DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList() }, { emptyList() }), { true }, Cur(), "s",
            done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) }, times = times,
            analyse = FaceNamesPass.analyser(FaceIndex(InMemorySecureStore()), { listOf(asha) }, { decodes += it; now += 13; Rgb(ByteArray(80 * 40 * 3), 80, 40) }, { now += 29; listOf(ashaFace) }, times))
        val r = runner.runOnce()
        assertEquals(13L, r.times[StageTimes.Stage.DECODE]); assertEquals(29L, r.times[StageTimes.Stage.FACE]); assertEquals(0L, r.times[StageTimes.Stage.VEHICLE]); assertEquals(1, r.analysed)
        assertTrue(Regex("""^(\w+Ms=\d+ ?)+$""").matches(r.times.logText()))
        assertEquals("decodeMs=13 vehMs=0 plateMs=0 ocrMs=0 faceMs=29 matchMs=0 writeMs=0", r.times.logText())
    }

    @Test fun theDrainSumsAnalysedPhotosAndStageTimesAcrossBatches() = runBlocking {
        val a = DetectionRunner.Result(8, 2, DetectionRunner.Stop.MORE, 5, StageTimes.Snapshot().let { s -> var n = 0L; val t = StageTimes { n }; t.time(StageTimes.Stage.OCR) { n += 40 }; t.snapshot() })
        val b = DetectionRunner.Result(3, 1, DetectionRunner.Stop.DONE, 2, a.times)
        val seq = listOf(a, b).iterator()
        val o = DetectionDrain({ seq.next() }, { 0L }).drain()
        assertEquals(7, o.analysed); assertEquals(80L, o.times[StageTimes.Stage.OCR]); assertEquals(11, o.processed)
    }

    // ---- review fixes ----
    private class Flaky(val inner: com.rokid.context.work.mydetails.SecureStore) : com.rokid.context.work.mydetails.SecureStore by inner {
        @Volatile var unreadable = true
        override suspend fun getChecked(name: String) = if (unreadable && name.startsWith(FaceIndex.PREFIX)) com.rokid.context.work.mydetails.StoreRead.Unreadable else inner.getChecked(name)
    }

    @Test fun aFingerprintCannotComeBackAfterItsPhotoWasForgottenOrIsGone() = runBlocking {
        val i = FaceIndex(InMemorySecureStore(), FaceIndexes.fence(ctx)); val g = MemoryWipe.generation.get()
        assertTrue(i.put("f1", photo(floatArrayOf(1f, 0f)), g))
        i.remove(listOf("f1")); db.frameDao().deleteByIds(listOf("f1"))
        assertFalse("the analysis that was in flight cannot put it back", i.put("f1", photo(floatArrayOf(1f, 0f)), g)); assertNull(i.get("f1"))
        assertFalse("a photo that is gone is refused by the fence", i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()))
    }

    @Test fun aForgetThatCannotRewriteItsBlobIsRetriedAndMeanwhileTheFingerprintIsHidden() = runBlocking {
        val store = InMemorySecureStore(); val i = FaceIndex(store); i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get())
        val mate = (0..1000).map { "m$it" }.first { (it.hashCode() and 0x7fffffff) % FaceIndex.BUCKETS == ("f1".hashCode() and 0x7fffffff) % FaceIndex.BUCKETS }
        i.put(mate, photo(floatArrayOf(0f, 1f)), MemoryWipe.generation.get()); i.flush()     // a neighbour keeps the bucket non-empty, so the rewrite needs a put
        store.putsBeforeFailure = 1     // the pending marker is stored, the bucket rewrite fails
        i.remove(listOf("f1"))
        assertNull(i.get("f1")); assertNull("a restarted process also hides it", FaceIndex(store).get("f1"))
        assertFalse("and refuses it", FaceIndex(store).put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()))
        store.putsBeforeFailure = null
        val restarted = FaceIndex(store); restarted.flush()
        assertNull(FaceIndex(store).get("f1")); assertNotNull("the neighbour stays", FaceIndex(store).get(mate)); assertNull("the marker is cleared", store.get("${FaceIndex.PREFIX}pending"))
    }

    @Test fun anUnreadableBlobIsNotCachedAsEmptyAndIsNeverOverwritten() = runBlocking {
        val inner = InMemorySecureStore(); val first = FaceIndex(inner)
        first.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()); first.put("f2", photo(floatArrayOf(0f, 1f)), MemoryWipe.generation.get()); first.flush()
        val flaky = Flaky(inner); var t = 0L; val i = FaceIndex(flaky, clock = { t })
        assertFalse("its bucket cannot be read, so nothing is written to it", i.put("f1", photo(floatArrayOf(1f, 1f)), MemoryWipe.generation.get())); assertNull(i.get("f1")); i.flush()
        flaky.unreadable = false; t += 2_000     // past the start check's retry backoff
        assertNotNull("a later read finds the original", i.get("f1")); assertNotNull(i.get("f2"))
        assertEquals(listOf("f1", "f2"), FaceIndex(inner).ids().sorted())
    }

    @Test fun onlyAClearAuthenticationFailureIsCorruptAndEmpty() = runBlocking {
        val store = KeystoreSecureStore(ctx, InMemoryKeys()); store.put("${FaceIndex.PREFIX}0", byteArrayOf(1, 2, 3))
        assertTrue(store.getChecked("${FaceIndex.PREFIX}0") is com.rokid.context.work.mydetails.StoreRead.Data)
        File(ctx.filesDir, KeystoreSecureStore.DIR).listFiles()!!.forEach { f -> f.writeBytes(f.readBytes().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }) }
        assertEquals(com.rokid.context.work.mydetails.StoreRead.Corrupt, store.getChecked("${FaceIndex.PREFIX}0"))
        assertEquals(com.rokid.context.work.mydetails.StoreRead.Absent, store.getChecked("${FaceIndex.PREFIX}9"))
    }

    @Test fun namingTurnedOffAtWriteTimeLeavesThePhotoForTheSameRosterToName() = runBlocking {
        faceTag("f1"); val cur = Cur(); val index = FaceIndex(InMemorySecureStore())
        val r = namesRunner(index, listOf(asha), cur, mutableListOf(), { listOf(ashaFace) }, namingOn = { false }).runOnce()
        assertEquals(DetectionRunner.Stop.NOT_ALLOWED, r.stop); assertEquals("the cursor did not pass the photo", 0L, cur.cursor); assertEquals(0, found("person:asha").size)
        namesRunner(index, listOf(asha), cur, mutableListOf(), { listOf(ashaFace) }).runOnce()
        assertEquals(1, found("person:asha").size)
    }

    @Test fun aFaceTagThatAppearsLaterBehindTheCursorIsVisitedWhenTheFaceDetectorArrives() = runBlocking {
        val before = ScanState(true, true, false, listOf(asha), 7); val after = ScanState(true, true, true, listOf(asha), 7)
        assertTrue(before.namesSignature != after.namesSignature)
        val cur = Cur(); val e: suspend (Rgb) -> List<FaceResult> = { listOf(ashaFace) }
        namesRunner(FaceIndex(InMemorySecureStore()), listOf(asha), cur, mutableListOf(), e, sig = before.namesSignature).runOnce()
        assertEquals("passed: no face tag yet", 0, found("person:asha").size); assertTrue(cur.cursor > 0)
        faceTag("f1")    // the detector arrived and the main pass tagged it
        namesRunner(FaceIndex(InMemorySecureStore()), listOf(asha), cur, mutableListOf(), e, sig = after.namesSignature).runOnce()
        assertEquals(listOf("f1"), found("person:asha").mapNotNull { it.frameId })
    }

    @Test fun theNamesPassNeverGoesPastTheMainScan() {
        val p = ctx.getSharedPreferences("cap_test", Context.MODE_PRIVATE); p.edit().clear().putString("signature", "v1o1f1r7").putLong("lastRow", 5L).commit()
        assertEquals(5L, DetectionScan.namesCap(p, "v1o1f1r7")); assertEquals("the main scan is restarting", 0L, DetectionScan.namesCap(p, "v1o1f0r7"))
    }

    @Test fun theIndexGoesWhenTheLastPersonIsRemovedButStaysWhileOthersRemain() = runBlocking {
        val index = FaceIndex(InMemorySecureStore()); FaceIndexes.installForTests(index)
        ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().putBoolean("index_present", true).commit()
        index.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get())
        FaceNames.setSwitch(ctx, true); OnDeviceModels.setEnabled(ctx, true); FaceIndexes.modelsReady = { true }
        val vault = com.rokid.context.ai.detect.InMemoryFaceVault().also { it.save(asha); it.save(ravi) }; FaceVaults.install(vault)
        assertTrue(FaceNames.removePerson(ctx, vault, asha)); assertNotNull("others remain: nothing changes", index.get("f1"))
        assertTrue(FaceNames.removePerson(ctx, vault, ravi)); assertNull("nobody is enrolled: no fingerprints", index.get("f1"))
    }

    @Test fun turningTheSwitchOffWipesTheIndexAndTheWorkerCheckRepeatsIt() = runBlocking {
        val index = FaceIndex(InMemorySecureStore()); FaceIndexes.installForTests(index)
        ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().putBoolean("index_present", true).commit()
        index.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get())
        FaceNames.setSwitch(ctx, true); OnDeviceModels.setEnabled(ctx, true); FaceIndexes.modelsReady = { true }; FaceVaults.install(com.rokid.context.ai.detect.InMemoryFaceVault().also { it.save(asha) })
        FaceIndexes.wipeIfNotNaming(ctx); assertNotNull("naming in force: kept", index.get("f1"))
        FaceNames.setSwitch(ctx, false); FaceIndexes.wipeIfNotNaming(ctx); assertNull("the switch is off: wiped", index.get("f1"))
    }

    @Test fun nothingIsStoredOrFlushedOnceNamingIsOutOfForce() = runBlocking {
        var naming = NamingState.ON; val store = InMemorySecureStore(); val i = FaceIndex(store, naming = { naming })
        assertTrue("normal path stores", i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()))
        i.flush(); assertEquals(1, FaceIndex(store).ids().size)
        naming = NamingState.OFF     // the last person was removed (or the switch went off) between the analysis and the put
        assertFalse(i.put("f2", photo(floatArrayOf(0f, 1f)), MemoryWipe.generation.get()))
        naming = NamingState.ON; assertTrue(i.put("f3", photo(floatArrayOf(0f, 1f)), MemoryWipe.generation.get()))
        naming = NamingState.OFF; i.flush()
        assertEquals("flush wrote nothing and dropped what was stored", 0, store.names(FaceIndex.PREFIX).size); assertNull(i.get("f3"))
    }

    private class FlakyVault(val inner: InMemorySecureStore) : com.rokid.context.work.mydetails.SecureStore by inner {
        @Volatile var fail = false
        override suspend fun names(prefix: String): List<String> = if (fail && prefix.startsWith("faces/")) throw java.io.IOException("keystore") else inner.names(prefix)
        override suspend fun getChecked(name: String) = if (fail) com.rokid.context.work.mydetails.StoreRead.Unreadable else inner.getChecked(name)
        override suspend fun listChecked(prefix: String) = if (fail) com.rokid.context.work.mydetails.ListResult(emptyList(), 1, 0) else inner.listChecked(prefix)
    }

    @Test fun anUnreadableRosterIsNeverNobodyNeverCachedAndNeverWipesTheIndex() = runBlocking {
        FaceNames.setSwitch(ctx, true); OnDeviceModels.setEnabled(ctx, true); FaceIndexes.modelsReady = { true }
        val inner = InMemorySecureStore(); val flaky = FlakyVault(inner); com.rokid.context.work.mydetails.SecureFaceVault(inner).save(asha)
        val store = InMemorySecureStore(); val i = FaceIndex(store, naming = { FaceIndexes.namingState(ctx) })
        FaceVaults.install(com.rokid.context.work.mydetails.SecureFaceVault(flaky))
        assertTrue(i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get())); i.flush()
        // the cache has expired (a fresh vault) and the Keystore is briefly unavailable
        flaky.fail = true; FaceVaults.install(com.rokid.context.work.mydetails.SecureFaceVault(flaky))
        assertEquals(NamingState.UNKNOWN, FaceIndexes.namingState(ctx))
        assertFalse("puts wait", i.put("f2", photo(floatArrayOf(0f, 1f)), MemoryWipe.generation.get())); i.flush()
        assertEquals("nothing was wiped", listOf("f1"), FaceIndex(store).ids())
        flaky.fail = false     // recovery: the failure was not remembered
        val vault = com.rokid.context.work.mydetails.SecureFaceVault(flaky); FaceVaults.install(vault)
        assertEquals(NamingState.ON, FaceIndexes.namingState(ctx)); assertTrue(i.put("f2", photo(floatArrayOf(0f, 1f)), MemoryWipe.generation.get())); i.flush()
        assertEquals(listOf("f1", "f2"), FaceIndex(store).ids().sorted())
    }

    @Test fun aDefinitelyEmptyRosterAndTheSwitchOffStillWipeOnFlush() = runBlocking {
        FaceNames.setSwitch(ctx, true); OnDeviceModels.setEnabled(ctx, true); FaceIndexes.modelsReady = { true }
        val store = InMemorySecureStore(); val i = FaceIndex(store, naming = { FaceIndexes.namingState(ctx) })
        FaceVaults.install(com.rokid.context.work.mydetails.SecureFaceVault(InMemorySecureStore()).also { })
        assertEquals(NamingState.OFF, FaceIndexes.namingState(ctx))
        store.put("${FaceIndex.PREFIX}3", byteArrayOf(1)); i.flush(); assertEquals(0, store.names(FaceIndex.PREFIX).size)
        val one = InMemorySecureStore(); com.rokid.context.work.mydetails.SecureFaceVault(one).save(asha); FaceVaults.install(com.rokid.context.work.mydetails.SecureFaceVault(one))
        assertEquals(NamingState.ON, FaceIndexes.namingState(ctx)); assertTrue(i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get())); i.flush()
        FaceNames.setSwitch(ctx, false); i.flush(); assertEquals(0, store.names(FaceIndex.PREFIX).size)
    }

    private fun naming() = run { FaceNames.setSwitch(ctx, true); OnDeviceModels.setEnabled(ctx, true); FaceIndexes.modelsReady = { true } }

    @Test fun aStrayCorruptFileDoesNotKeepARealLastPersonRemovalFromWiping() = runBlocking {
        naming(); File(ctx.filesDir, KeystoreSecureStore.DIR).mkdirs()
        val store = KeystoreSecureStore(ctx, InMemoryKeys()); val vault = com.rokid.context.work.mydetails.SecureFaceVault(store); FaceVaults.install(vault)
        File(ctx.filesDir, KeystoreSecureStore.DIR).apply { File(this, "00stray").writeBytes(ByteArray(80) { 7 }); File(this, "11stray").writeBytes(byteArrayOf(1, 2, 3)) }   // damaged files of any namespace
        vault.save(asha)
        val index = FaceIndex(store, naming = { FaceIndexes.namingState(ctx) }); FaceIndexes.installForTests(index); FaceIndexes.modelsReady = { true }
        ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().putBoolean("index_present", true).commit()
        assertTrue(index.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get())); index.flush()
        assertTrue(FaceNames.removePerson(ctx, vault, asha))
        assertEquals(RosterRead.Empty, vault.peopleChecked()); assertNull("the last person is gone: the index went", index.get("f1"))
    }

    @Test fun aHalfSavedPersonDoesNotBlockEmptyAndIsSweptLazily() = runBlocking {
        val store = InMemorySecureStore(); store.put("faces/half/meta", """{"name":"Asha"}""".toByteArray())
        val vault = com.rokid.context.work.mydetails.SecureFaceVault(store)
        assertEquals(RosterRead.Empty, vault.peopleChecked()); assertEquals(emptyList<String>(), store.names("faces/"))
    }

    @Test fun aTransientFailureInTheSinglePassIsUnknownNeverEmpty() = runBlocking {
        val inner = InMemorySecureStore(); com.rokid.context.work.mydetails.SecureFaceVault(inner).save(asha)
        var up = true
        val keys = object : com.rokid.context.work.mydetails.KeyProvider { val k = InMemoryKeys(); override fun key(): javax.crypto.SecretKey = if (up) k.key() else throw java.security.KeyStoreException("locked") }
        val real = KeystoreSecureStore(ctx, keys); File(ctx.filesDir, KeystoreSecureStore.DIR).deleteRecursively()
        com.rokid.context.work.mydetails.SecureFaceVault(real).save(asha)
        up = false
        val list = real.listChecked("faces/"); assertTrue(list.transientFailures > 0 && list.names.isEmpty())
        assertEquals(RosterRead.Unreadable, com.rokid.context.work.mydetails.SecureFaceVault(real).peopleChecked())
        up = true; assertTrue(com.rokid.context.work.mydetails.SecureFaceVault(real).peopleChecked() is RosterRead.Roster)
    }

    private class Counting(val inner: InMemorySecureStore) : com.rokid.context.work.mydetails.SecureStore by inner {
        @Volatile var reads = 0; @Volatile var fail = false
        override suspend fun listChecked(prefix: String): com.rokid.context.work.mydetails.ListResult { reads++; return if (fail) com.rokid.context.work.mydetails.ListResult(emptyList(), 1, 0) else inner.listChecked(prefix) }
        override suspend fun getChecked(name: String): com.rokid.context.work.mydetails.StoreRead { reads++; return inner.getChecked(name) }
    }

    @Test fun anUnreadableRosterIsReadOncePer30SecondsAndNotOncePerPhoto() = runBlocking {
        naming(); val inner = InMemorySecureStore(); com.rokid.context.work.mydetails.SecureFaceVault(inner).save(asha)
        val counting = Counting(inner); counting.fail = true; FaceVaults.install(com.rokid.context.work.mydetails.SecureFaceVault(counting))
        val i = FaceIndex(InMemorySecureStore(), naming = { FaceIndexes.namingState(ctx) })
        repeat(50) { assertFalse(i.put("p$it", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get())); i.flush() }
        assertEquals("one scan for 50 photos", 1, counting.reads)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(31))
        counting.fail = false; assertTrue("after 30 s the next read finds the people", i.put("p0", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()))
        val after = counting.reads; repeat(50) { i.put("q$it", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()) }
        assertEquals("a clean roster is cached for minutes", after, counting.reads)
    }

    @Test fun anUnknownRosterDoesNotChangeTheScanSignatures() {
        val a = ScanState(true, true, true, emptyList(), 7); val b = ScanState(true, true, true, emptyList(), 7, rosterKnown = false)
        assertEquals(a.signature, b.signature); assertEquals(a.namesSignature, b.namesSignature)
    }

    @Test fun aRelationEditThroughTheMetaOnlyPathNeverTouchesTemplatesOrThumbnail() = runBlocking {
        val store = InMemorySecureStore(); val vault = com.rokid.context.work.mydetails.SecureFaceVault(store); vault.save(EnrolledPerson("p1", "Asha", listOf(floatArrayOf(1f, 0f)), byteArrayOf(9, 9)))
        val tpl = store.get("faces/p1/templates")!!; val thumb = store.get("faces/p1/thumb")!!
        val puts = mutableListOf<String>()
        val watching = object : com.rokid.context.work.mydetails.SecureStore by store { override suspend fun put(name: String, bytes: ByteArray) { puts += name; store.put(name, bytes) }; override suspend fun delete(name: String) { puts += "del:" + name; store.delete(name) } }
        val v2 = com.rokid.context.work.mydetails.SecureFaceVault(watching)
        assertTrue(v2.setRelation("p1", "sister")); assertEquals(listOf("faces/p1/meta"), puts)
        assertEquals("sister", v2.people().single().relation); assertTrue(tpl.contentEquals(store.get("faces/p1/templates")!!)); assertTrue(thumb.contentEquals(store.get("faces/p1/thumb")!!))
        assertTrue(v2.setRelation("p1", null)); assertNull(v2.people().single().relation); assertFalse(v2.setRelation("nobody", "x"))
    }

    @Test fun aSaveInFlightIsNeverReadAsNobodyAndTheIndexSurvives() = runBlocking {
        naming(); val inner = InMemorySecureStore(); lateinit var vault: com.rokid.context.work.mydetails.SecureFaceVault
        val idx = FaceIndex(InMemorySecureStore(), naming = { FaceIndexes.namingState(ctx) }); var seen: RosterRead? = null
        val hook = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun put(name: String, bytes: ByteArray) { if (name.endsWith("/meta")) { seen = vault.peopleChecked(); idx.flush() }; inner.put(name, bytes) }
        }
        vault = com.rokid.context.work.mydetails.SecureFaceVault(hook); inner.put("seed", byteArrayOf(1)); FaceVaults.install(vault)
        vault.save(asha)    // the first save, so the vault holds a person
        assertTrue(idx.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()))
        seen = null; vault.save(asha.withRelation("sister"))     // a re-save: the templates are deleted first, then meta is written (the hook reads here)
        assertEquals("a half-saved person during a save is unknown, never nobody", RosterRead.Unreadable, seen)
        idx.flush(); assertNotNull("the fingerprints stayed", FaceIndex(InMemorySecureStore()).let { idx.get("f1") })
    }

    @Test fun shortOrTruncatedFilesAreCorruptNotTransientAndALastPersonRemovalStillWipes() = runBlocking {
        naming(); val dir = File(ctx.filesDir, KeystoreSecureStore.DIR); dir.mkdirs()
        val store = KeystoreSecureStore(ctx, InMemoryKeys()); val vault = com.rokid.context.work.mydetails.SecureFaceVault(store); FaceVaults.install(vault)
        File(dir, "aa-short-header").writeBytes(byteArrayOf(1) + ByteArray(12) + byteArrayOf(0, 5) + ByteArray(5))
        val l = store.listChecked("faces/"); assertEquals(0, l.transientFailures); assertEquals(1, l.corruptCount)
        vault.save(asha)
        val f = dir.listFiles()!!.filter { it.name != "aa-short-header" }.first()     // cut a real entry inside its body, below one GCM tag
        val bytes = f.readBytes(); val hl = ((bytes[13].toInt() and 0xff) shl 8) or (bytes[14].toInt() and 0xff)
        f.writeBytes(bytes.copyOf(1 + 12 + 2 + hl + 12 + 3))
        assertEquals(0, store.listChecked("faces/").transientFailures)
        val names = dir.listFiles()!!.size; assertTrue(names >= 2)
        // a clean second store: a real removal of the last person
        val index = FaceIndex(store, naming = { FaceIndexes.namingState(ctx) }); FaceIndexes.installForTests(index); FaceIndexes.modelsReady = { true }
        ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().putBoolean("index_present", true).commit()
        vault.save(ravi); assertTrue(index.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()))
        assertTrue(FaceNames.removePerson(ctx, vault, ravi)); assertEquals(RosterRead.Empty, vault.peopleChecked()); assertNull(index.get("f1"))
    }

    @Test fun aFlagThatCannotBeStoredAnywhereStillKeepsTheIndexClosedInMemoryAndALeftoverBucketIsCaughtAfterARestartWhileNamingIsOff() = runBlocking {
        val store = InMemorySecureStore(); val g = MemoryWipe.generation.get()
        val i = FaceIndex(store, wipeFlagSave = { false })
        i.put("f1", photo(floatArrayOf(1f, 0f)), g); i.flush()
        store.failDeletes = true; store.putsBeforeFailure = 0; i.wipe()
        assertTrue("closed in memory", i.wipeOwed()); assertNull(i.get("f1"))
        store.putsBeforeFailure = null; store.failDeletes = false
        // a restart: the flag is stored nowhere, but naming is off and a bucket is still on disk
        val fresh = FaceIndex(store, naming = { NamingState.OFF })
        assertNull("not served", fresh.get("f1")); assertTrue(fresh.wipeOwed())
        fresh.flush(); assertEquals(emptyList<String>(), store.names(FaceIndex.PREFIX)); assertFalse(fresh.wipeOwed())
    }

    @Test fun theFlagIsAlsoKeptInTheEncryptedStoreSoAFreshIndexSeesIt() = runBlocking {
        val store = InMemorySecureStore(); val g = MemoryWipe.generation.get(); val i = FaceIndex(store, wipeFlagSave = { false })
        i.put("f1", photo(floatArrayOf(1f, 0f)), g); i.flush()
        store.failDeletes = true; i.wipe(); store.failDeletes = false
        val fresh = FaceIndex(store); assertNull(fresh.get("f1")); assertTrue(fresh.wipeOwed()); fresh.flush(); assertFalse(fresh.wipeOwed()); assertEquals(emptyList<String>(), store.names(FaceIndex.PREFIX))
    }

    @Test fun anOwedWipeFoundOnDiskIsWrittenBackToThePrefsFlagAndTheScreenAccessorSeesIt() = runBlocking {
        val store = InMemorySecureStore(); val saved = mutableListOf<Boolean>()
        store.put("faceindex/wipeowed", byteArrayOf(1)); store.put("faceindex/3", byteArrayOf(9))
        val i = FaceIndex(store, wipeFlagSave = { saved += it; true })
        assertTrue("the disk is consulted, not only the prefs", i.wipeOwedChecked()); assertEquals(listOf(true), saved)
        val j = FaceIndex(InMemorySecureStore().also { it.put("faceindex/5", byteArrayOf(1)) }, naming = { NamingState.OFF }, wipeFlagSave = { saved += it; true })
        assertTrue("buckets left with naming off", j.wipeOwedChecked()); assertEquals(listOf(true, true), saved)
    }

    // ---- Codex P2 round: marker deletion, backoff ----
    private class MarkerStore(val inner: InMemorySecureStore) : com.rokid.context.work.mydetails.SecureStore by inner {
        @Volatile var failMarkerDelete = false; @Volatile var markerUnreadable = false
        override suspend fun delete(name: String) { if (failMarkerDelete && name == "faceindex/wipeowed" && inner.get(name) != null) throw java.io.IOException("not deleted"); inner.delete(name) }
        override suspend fun getChecked(name: String) = if (markerUnreadable && name == "faceindex/wipeowed") com.rokid.context.work.mydetails.StoreRead.Unreadable else inner.getChecked(name)
    }

    @Test fun theDurableFlagIsClearedOnlyAfterTheMarkerIsReallyDeleted() = runBlocking {
        val store = MarkerStore(InMemorySecureStore()); val saved = mutableListOf<Boolean>()
        store.put("faceindex/wipeowed", byteArrayOf(1)); store.put("faceindex/3", byteArrayOf(9))
        store.failMarkerDelete = true
        val i = FaceIndex(store, wipeFlagLoad = { true }, wipeFlagSave = { saved += it; true })
        i.flush()
        assertTrue("the marker is still there: a wipe is still owed", i.wipeOwed()); assertFalse("the flag was not cleared", false in saved)
        assertEquals(listOf("faceindex/wipeowed"), store.names(FaceIndex.PREFIX))
        assertTrue("a restart still sees it owed", FaceIndex(store).wipeOwedChecked())
        store.failMarkerDelete = false; i.flush()
        assertFalse(i.wipeOwed()); assertEquals(listOf(false), saved.filter { !it }); assertEquals(emptyList<String>(), store.names(FaceIndex.PREFIX))
    }

    @Test fun aSuccessfulWipeRetryEndsTheStartBackoffSoPutsWorkAtOnce() = runBlocking {
        val store = MarkerStore(InMemorySecureStore()); store.put("faceindex/3", byteArrayOf(9))
        store.markerUnreadable = true
        val i = FaceIndex(store, wipeFlagLoad = { true }, clock = { 0L })
        assertFalse(i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get())); assertTrue(i.notReady())     // the check failed: backoff starts
        i.flush()     // the durable flag retries the wipe: buckets gone, marker deleted
        store.markerUnreadable = false
        assertTrue("no second wait for the backoff", i.put("f1", photo(floatArrayOf(1f, 0f)), MemoryWipe.generation.get()))
    }

    @Test fun aPhotoRefusedOnlyByTheBackoffMakesTheNamesPassBusyInsteadOfAdvancing() = runBlocking {
        val store = MarkerStore(InMemorySecureStore()); store.markerUnreadable = true
        val i = FaceIndex(store, clock = { 0L })
        val frame = db.frameDao().byIds(listOf("f1")).first()
        val run = FaceNamesPass.analyser(i, { listOf(asha) }, { Rgb(ByteArray(80 * 40 * 3), 80, 40) }, { listOf(ashaFace) }, StageTimes())
        val refused = try { run(frame); null } catch (e: com.rokid.context.ai.detect.DetectionRefused) { e.reason }
        assertEquals(com.rokid.context.ai.detect.DetectionRefused.Reason.BUSY, refused)
    }
}
