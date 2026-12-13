package com.rokid.context.memory

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.db.ContextDatabase
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.EmbeddingSpaceEntity
import com.rokid.context.memory.db.ForgetTombstoneEntity
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.FrameMetaEntity
import com.rokid.context.memory.db.FrameVectorEntity
import com.rokid.context.memory.db.ImagePut
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.RespecOutcome
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.memory.db.SceneCentroidEntity
import com.rokid.context.memory.db.SceneEntity
import com.rokid.context.memory.db.SpaceState
import com.rokid.context.memory.forget.ExpiryMarks
import com.rokid.context.memory.retrieval.VectorCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * D7c C5: the in-place text engine respec on the REAL DAOs (synthetic data): atomicity, compare-and-set, image vectors byte-identical (incl. an expired photo with a tombstone and an expiry mark), scene centroid
 * re-key with a retired row left by an older build, the completion recheck, the progress snapshot and the writer fences.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TextEngineRespecDaoTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var db: ContextDatabase = DatabaseFactory.inMemory(ctx)
    private var spaces = EmbeddingSpaces(db.embeddingDao()).also { it.recallSince = { 0L } }
    private val files = mutableListOf<File>()
    @After fun close() { runCatching { db.close() }; files.forEach { it.delete() } }

    private val old = "nomic-embed-text-v1.5|mean|ln|d=256|l2+nomic-embed-vision-v1.5|cls|l2|d=768|l2"
    private val new = "nomic-embed-text-v1.5|onnx-q8@e9b6763|wp512|mean|ln|d=256|l2+nomic-embed-vision-v1.5|cls|l2|d=768|l2"
    private val oldConfig = """{"endpointId":"l","kind":"LLAMACPP_LOCAL","baseUrl":"/m/n.gguf","model":"nomic-embed-v1.5","dim":256}"""
    private val newConfig = """{"endpointId":"l","kind":"LLAMACPP_LOCAL","baseUrl":"/m/o.onnx","model":"nomic-embed-v1.5","dim":256,"textEngine":"onnx-q8@e9b6763"}"""
    private fun blob(vararg f: Float) = VectorCodec.encode(floatArrayOf(*f))

    private suspend fun insertSpace(id: String, fp: String, state: SpaceState, config: String = oldConfig, dim: Int = 2) {
        db.openHelper.writableDatabase.execSQL("INSERT INTO embedding_space (id, fingerprint, configJson, dim, state, canaryJson, createdAt) VALUES ('$id', '$fp', '$config', $dim, '${state.name}', '[old]', ${System.nanoTime() / 1000})")
    }
    private suspend fun mem(id: String, tier: MemoryTier = MemoryTier.SHORT, createdAt: Long = 100) =
        db.memoryDao().insert(MemoryEntity(id, null, "text $id", "note", "", tier, 0.8, ReviewState.OK, false, createdAt, false, ""))
    private suspend fun vec(memory: String, space: String) = db.embeddingDao().putVector(com.rokid.context.memory.db.MemoryVectorEntity(memory, space, blob(1f, 0f)))
    private suspend fun frame(id: String) { db.frameDao().insertIgnore(FrameEntity(id, 1, "/$id.jpg", "rokid_glasses")); db.frameMetaDao().upsert(FrameMetaEntity(id, null, null, "STILL", false, null, null, null, 640, 0.9f, null, null, null, null, 1)) }
    private suspend fun fvec(frame: String, space: String, vararg f: Float) = db.frameVectorDao().upsert(listOf(FrameVectorEntity(frame, space, blob(*f))))
    private suspend fun scene(id: String, rev: Int) = db.sceneDao().upsertScene(SceneEntity(id, 1, 0, 0, 1, "GAP", null, null, null, rev, 1))
    private suspend fun centroid(scene: String, space: String, rev: Int, tag: Float) = db.sceneCentroidDao().upsert(SceneCentroidEntity(scene, space, rev, 2, blob(tag, 0f), 1, 1))

    private suspend fun imageSnapshot(space: String) = db.frameVectorDao().forSpace(space, 1000, 0).associate { it.frameId to it.blob.toList() }

    /** The serving space A with three memories' text vectors and image vectors of a live photo, an EXPIRED photo (no frame row; tombstoned, expiry-marked) and a normal expired one. */
    private suspend fun seedServing(): String {
        insertSpace("A", old, SpaceState.ACTIVE)
        mem("m1"); mem("m2"); mem("m3"); listOf("m1", "m2", "m3").forEach { vec(it, "A") }
        frame("live"); fvec("live", "A", 1f, 2f)
        frame("tomb"); db.forgetDao().insertTombstone(ForgetTombstoneEntity("tomb", 1)); fvec("tomb", "A", 3f, 4f)
        fvec("expired", "A", 5f, 6f) // no frame row: an expired photo, nothing to re-embed from
        ExpiryMarks.mark(db.canvasSlice3Dao(), "expired", 50, 40)
        return "A"
    }

    private suspend fun respec(config: String = newConfig, canary: String = "[new]") = spaces.respec("A", old, new, config, canary, 2)

    @Test fun respecIsOneTransactionAndLeavesImagesAndFramesUntouched() = runBlocking {
        seedServing()
        scene("S1", 1); centroid("S1", old, 1, 7f)
        val imagesBefore = imageSnapshot("A")
        val marksBefore = ExpiryMarks.marked(db.canvasSlice3Dao(), listOf("expired", "live"))
        assertEquals(RespecOutcome.DONE, respec())
        val row = db.embeddingDao().space("A")!!
        assertEquals(new, row.fingerprint); assertEquals(SpaceState.ACTIVE, row.state); assertEquals(2, row.dim); assertEquals("[new]", row.canaryJson)
        assertTrue("the flag is in the same row", SpaceFlags.reembedding(row.configJson)); assertTrue("onnx-q8@e9b6763" in row.configJson)
        assertEquals("text vectors of the space are deleted", 0, db.embeddingDao().vectorCount("A"))
        assertEquals("image vectors byte-identical (incl. the expired photo)", imagesBefore, imageSnapshot("A")); assertEquals(3, imagesBefore.size)
        assertEquals(marksBefore, ExpiryMarks.marked(db.canvasSlice3Dao(), listOf("expired", "live")))
        assertEquals(listOf("tomb"), db.forgetDao().allTombstones())
        assertNull(db.sceneCentroidDao().get("S1", old)); assertNotNull(db.sceneCentroidDao().get("S1", new))
        assertTrue(spaces.searchSuspended())
        assertEquals("the memories themselves stay", 3, db.memoryDao().all().size)
    }

    @Test fun anFailureAfterTheRowUpdateRollsEverythingBack() = runBlocking {
        seedServing(); scene("S1", 1); centroid("S1", old, 1, 7f)
        // the text-vector delete is the LAST step: make it fail after the row update and the centroid re-key already ran
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER boom BEFORE DELETE ON memory_vector BEGIN SELECT RAISE(ABORT, 'boom'); END")
        val failed = runCatching { respec() }.isFailure
        assertTrue(failed)
        val row = db.embeddingDao().space("A")!!
        assertEquals("old fingerprint", old, row.fingerprint); assertEquals(oldConfig, row.configJson); assertEquals("[old]", row.canaryJson)
        assertEquals("all text vectors", 3, db.embeddingDao().vectorCount("A"))
        assertNotNull("the centroid was not re-keyed", db.sceneCentroidDao().get("S1", old)); assertNull(db.sceneCentroidDao().get("S1", new))
        assertFalse(spaces.searchSuspended())
    }

    @Test fun casRefusesAChangedRowAndABuildingRowWaits() = runBlocking {
        seedServing()
        assertEquals(RespecOutcome.CHANGED, spaces.respec("A", "someone-else", new, newConfig, "[new]", 2))
        assertEquals(RespecOutcome.CHANGED, spaces.respec("nope", old, new, newConfig, "[new]", 2))
        assertEquals(old, db.embeddingDao().space("A")!!.fingerprint); assertEquals(3, db.embeddingDao().vectorCount("A"))
        insertSpace("B", "other", SpaceState.BUILDING)
        assertEquals(RespecOutcome.BUILDING_EXISTS, respec())
        assertEquals(old, db.embeddingDao().space("A")!!.fingerprint)
    }

    @Test fun aLiveOwnerOfTheTargetFingerprintRefusesTheRespec() = runBlocking {
        seedServing(); insertSpace("X", new, SpaceState.ACTIVE)
        assertEquals(RespecOutcome.TARGET_OWNED, respec())
        assertEquals(old, db.embeddingDao().space("A")!!.fingerprint); assertNotNull(db.embeddingDao().space("X")); assertEquals(3, db.embeddingDao().vectorCount("A"))
    }

    @Test fun reUpgradeAfterARetiredRowOfAnOlderBuildResolvesBothUniqueKeys() = runBlocking {
        seedServing()
        // an older build's swap retired the ONNX space T, which still holds image vectors (an expired photo only T has) and centroids
        insertSpace("T", new, SpaceState.RETIRED)
        vec("m1", "T")
        fvec("live", "T", 9f, 9f)       // A has its own: A's stays
        fvec("gone", "T", 8f, 8f)       // only T has it (expired photo): kept for A
        frame("tomb2"); db.forgetDao().insertTombstone(ForgetTombstoneEntity("tomb2", 1)); fvec("tomb2", "T", 7f, 7f) // forgotten: must NOT come back
        db.frameVectorDao().upsert(listOf(FrameVectorEntity("narrow", "T", ByteArray(4)))) // a wrong width is not copied
        scene("S1", 2); scene("S2", 2); scene("S3", 2); scene("S4", 2)
        centroid("S1", old, 2, 1f); centroid("S1", new, 1, 2f)   // old current, T stale  -> old wins
        centroid("S2", old, 1, 3f); centroid("S2", new, 2, 4f)   // old stale, T current  -> T's stays
        centroid("S3", new, 2, 5f)                                // only T's
        centroid("S4", old, 2, 6f)                                // only old: re-keyed
        assertEquals(RespecOutcome.DONE, respec())
        assertNull("the retired row is gone (the fingerprint is unique)", db.embeddingDao().space("T"))
        val images = imageSnapshot("A")
        assertEquals(blob(1f, 2f).toList(), images["live"]); assertEquals(blob(5f, 6f).toList(), images["expired"]); assertEquals(blob(8f, 8f).toList(), images["gone"])
        assertFalse("tomb2" in images); assertFalse("narrow" in images)
        val c = db.sceneCentroidDao()
        assertEquals(blob(1f, 0f).toList(), c.get("S1", new)!!.vector.toList()); assertEquals(2, c.get("S1", new)!!.membershipRev)
        assertEquals(blob(4f, 0f).toList(), c.get("S2", new)!!.vector.toList()); assertEquals(blob(5f, 0f).toList(), c.get("S3", new)!!.vector.toList()); assertEquals(blob(6f, 0f).toList(), c.get("S4", new)!!.vector.toList())
        assertEquals("every centroid sits under the new key, none under the old", 0, listOf("S1", "S2", "S3", "S4").count { c.get(it, old) != null })
        assertEquals(0, db.embeddingDao().vectorCount("T")); assertEquals(0, imageSnapshot("T").size)
    }

    /** Codex C3-C5 P1-1: an ordinary photo expiry writes a tombstone AND an ExpiryMarks marker and keeps the vector (it exists nowhere else); only a user-FORGOTTEN photo (tombstone without a marker) is not copied back. */
    @Test fun aRetiredRowsVectorOfAnExpiredMarkedPhotoIsCopiedButAForgottenPhotosIsNot() = runBlocking {
        seedServing()
        insertSpace("T", new, SpaceState.RETIRED)
        frame("expMarked"); db.forgetDao().insertTombstone(ForgetTombstoneEntity("expMarked", 1)); ExpiryMarks.mark(db.canvasSlice3Dao(), "expMarked", 50, 40); fvec("expMarked", "T", 11f, 12f)
        frame("userForgot"); db.forgetDao().insertTombstone(ForgetTombstoneEntity("userForgot", 1)); fvec("userForgot", "T", 13f, 14f)
        assertEquals(RespecOutcome.DONE, respec())
        val images = imageSnapshot("A")
        assertEquals("the expired photo's only copy survives byte for byte", blob(11f, 12f).toList(), images["expMarked"])
        assertFalse("a forgotten photo never comes back", "userForgot" in images)
        assertNull(db.embeddingDao().space("T"))
    }

    /** Codex C3-C5 P1-2: the in-app Roll back never retires the serving row while the migration owns it. */
    @Test fun rollBackIsRefusedWhileTheMigrationOwnsTheServingRow() = runBlocking {
        val clock = InMemoryRetiredClock(); val sp = EmbeddingSpaces(db.embeddingDao(), clock).also { it.recallSince = { 0L } }
        seedServing(); insertSpace("R", "retired-fp", SpaceState.RETIRED); vec("m1", "R"); clock.markRetired("R", System.currentTimeMillis())
        assertNotNull("without the flag it is offered", sp.rollbackTarget())
        assertEquals(RespecOutcome.DONE, sp.respec("A", old, new, newConfig, "[new]", 2))
        assertNull(sp.rollbackTarget()); assertFalse(sp.rollback("R"))
        assertEquals(SpaceState.RETIRED, db.embeddingDao().space("R")!!.state); assertEquals(SpaceState.ACTIVE, db.embeddingDao().space("A")!!.state)
    }

    @Test fun completionRechecksMissingBeforeClearingTheFlag() = runBlocking {
        seedServing(); respec()
        val s = db.embeddingDao().space("A")!!
        assertFalse("three memories are still missing", spaces.completeReembedding(s)); assertTrue(spaces.searchSuspended())
        listOf("m1", "m2").forEach { assertTrue(spaces.put(it, "A", floatArrayOf(1f, 0f))) }
        assertFalse(spaces.completeReembedding(s)); assertTrue(spaces.searchSuspended())
        assertTrue(spaces.put("m3", "A", floatArrayOf(1f, 0f)))
        mem("m4") // written between the last batch and the completion: the flag stays
        assertFalse(spaces.completeReembedding(s)); assertTrue(spaces.searchSuspended())
        assertTrue(spaces.put("m4", "A", floatArrayOf(1f, 0f)))
        assertFalse("a stale row identity changes nothing", spaces.completeReembedding(s.copy(fingerprint = "other")))
        assertTrue(spaces.completeReembedding(s))
        assertFalse(spaces.searchSuspended()); assertFalse(SpaceFlags.reembedding(db.embeddingDao().space("A")!!.configJson))
        assertEquals("the identity is untouched", new, db.embeddingDao().space("A")!!.fingerprint)
    }

    @Test fun progressCountsComeFromOneSnapshotAndOneEligibilityPredicate() = runBlocking {
        seedServing(); respec()
        mem("old-short", MemoryTier.SHORT, createdAt = 10)            // demoted by the recall rule below: neither eligible nor covered
        spaces.recallSince = { 50L }
        listOf("m1").forEach { spaces.put(it, "A", floatArrayOf(1f, 0f)) }
        db.embeddingDao().putVector(com.rokid.context.memory.db.MemoryVectorEntity("old-short", "A", blob(1f, 0f))) // a covered row that is demoted: must not push done past total
        val c = spaces.reembedCounts("A")
        assertEquals(1, c.done); assertEquals("m1,m2,m3 (created at 100 >= 50); old-short is demoted", 3, c.total)
        val p = ReembedProgress(c.done, c.total, waitingForCharger = false)
        assertEquals(33, p.percent)
        assertEquals("Rebuilding the search index: embedding memories 1 of 3 (33 %) - running", p.line())
        assertEquals("Rebuilding the search index: embedding memories 12,400 of 59,000 (21 %) - waiting for charger", ReembedProgress(12_400, 59_000, true).line())
        val scope = CoroutineScope(Dispatchers.Default + Job())
        try {
            val flow = spaces.reembedProgress(scope, pollMs = 20)
            val seen = withTimeout(5_000) { flow.filterNotNull().first() }
            assertEquals(1, seen.done); assertEquals(3, seen.total)
            assertTrue("every collector shares ONE flow", flow === spaces.reembedProgress(scope))
        } finally { scope.coroutineContext[Job]!!.cancel() }
    }

    @Test fun noProgressWhileNothingIsReembedding() = runBlocking {
        seedServing()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        try { assertNull(spaces.reembedProgress(scope, pollMs = 20).value) } finally { scope.coroutineContext[Job]!!.cancel() }
    }

    @Test fun strayBuildingRowsOfAnotherFingerprintAreDiscardedStateChecked() = runBlocking {
        seedServing(); respec()
        insertSpace("S62", "llama-rebuild", SpaceState.BUILDING); vec("m1", "S62")
        assertFalse("its own fingerprint is kept", spaces.discardStrayBuilding("llama-rebuild"))
        assertTrue(spaces.discardStrayBuilding(new))
        assertNull(db.embeddingDao().space("S62")); assertEquals(0, db.embeddingDao().vectorCount("S62"))
        assertFalse("nothing left to discard", spaces.discardStrayBuilding(new))
        assertEquals(new, db.embeddingDao().space("A")!!.fingerprint)
    }

    @Test fun theSceneIndexerBatchWriteChecksTheTargetSpaceInTheSameTransaction() = runBlocking {
        seedServing(); respec(); frame("f9")
        val rows = listOf(FrameVectorEntity("f9", "A", blob(1f, 1f)))
        assertEquals(1, db.embeddingDao().putImageVectorsForLiveFrames(rows, 2))      // the surviving id stays writable
        insertSpace("R", "retired-fp", SpaceState.RETIRED)
        assertEquals("a retired space is not writable", 0, db.embeddingDao().putImageVectorsForLiveFrames(listOf(FrameVectorEntity("f9", "R", blob(1f, 1f))), 2))
        assertEquals("a discarded space does not exist any more", 0, db.embeddingDao().putImageVectorsForLiveFrames(listOf(FrameVectorEntity("f9", "gone", blob(1f, 1f))), 2))
        assertEquals(0, db.frameVectorDao().forFrames("R", listOf("f9")).size + db.frameVectorDao().forFrames("gone", listOf("f9")).size)
    }

    // ---- a file-backed database, closed and reopened: a death before and right after the commit ----

    private fun fileDb(name: String): ContextDatabase {
        val f = ctx.getDatabasePath(name).also { files += it; it.parentFile?.mkdirs() }
        return Room.databaseBuilder(ctx, ContextDatabase::class.java, f.path).allowMainThreadQueries().build()
    }

    @Test fun aDeathBeforeTheCommitLosesNothingAndADeathRightAfterItLeavesTheFlagSet() = runBlocking {
        db.close(); db = fileDb("respec-reopen.db"); spaces = EmbeddingSpaces(db.embeddingDao())
        seedServing()
        // death before the commit: the transaction is open with the row already changed, the process dies (the connection closes without a commit)
        val raw = db.openHelper.writableDatabase
        raw.beginTransaction()
        raw.execSQL("UPDATE embedding_space SET fingerprint = '$new', configJson = '$newConfig' WHERE id = 'A'")
        raw.execSQL("DELETE FROM memory_vector WHERE spaceId = 'A'")
        raw.endTransaction() // no setTransactionSuccessful: rolled back, as SQLite rolls back a journal on death
        db.close(); db = fileDb("respec-reopen.db"); spaces = EmbeddingSpaces(db.embeddingDao())
        assertEquals(old, db.embeddingDao().space("A")!!.fingerprint); assertEquals(3, db.embeddingDao().vectorCount("A"))
        // the real transaction commits, then the process dies before any post-commit step
        assertEquals(RespecOutcome.DONE, respec())
        db.close(); db = fileDb("respec-reopen.db"); spaces = EmbeddingSpaces(db.embeddingDao())
        val row = db.embeddingDao().space("A")!!
        assertEquals(new, row.fingerprint); assertTrue("the durable flag survived the reopen", SpaceFlags.reembedding(row.configJson))
        assertEquals(0, db.embeddingDao().vectorCount("A")); assertEquals(3, imageSnapshot("A").size)
        assertTrue(spaces.searchSuspended())
    }

    /** Codex C3-C5 P2: BOTH databases reopened after a death right after the commit: the places DB still holds the old key, and the worker-start reconciliation (what PlaceRefPhotos.rekey does) moves it; the place vector bytes are identical. */
    @Test fun bothDatabasesReopenedAndTheWorkerStartRekeyRepairsThePlaceVectors() = runBlocking {
        db.close(); db = fileDb("respec-two.db"); spaces = EmbeddingSpaces(db.embeddingDao())
        val pf = ctx.getDatabasePath("places-two.db").also { files += it; it.parentFile?.mkdirs() }
        fun placesDb() = Room.databaseBuilder(ctx, com.rokid.context.memory.place.PlacesDatabase::class.java, pf.path).allowMainThreadQueries().build()
        var pdb = placesDb()
        val vision = "nomic-embed-vision-v1.5|cls|l2|d=768|l2"
        pdb.dao().putPlaces(listOf(com.rokid.context.memory.place.PlaceEntity("wd:Q1", null, "N", "monument", 17.36, 78.47, 50, "s", "wikipedia:en", "p", 1L, true, false, 0, 10)))
        val v = blob(1f, 0f)
        pdb.dao().putImages(listOf(com.rokid.context.memory.place.PlaceImageEntity("wd:Q1", com.rokid.context.memory.place.ImageState.OK, 0, null, 330, 220, "sha", "F", "A", "L", "u", old, 2, v, 1, 10L, 10L, v.size)))
        seedServing()
        assertEquals(RespecOutcome.DONE, respec()) // committed; the process dies before the place re-key
        db.close(); pdb.close()
        db = fileDb("respec-two.db"); spaces = EmbeddingSpaces(db.embeddingDao()); pdb = placesDb()
        val active = db.embeddingDao().current()!!.fingerprint
        assertEquals(new, active)
        val pack = com.rokid.context.memory.place.PlacePack(pdb, null, com.rokid.context.memory.place.PlacePack.DEFAULT_BUDGET_BYTES, { 1_000L }, { })
        assertEquals("before the worker start the place row still has the old key", old, pack.imagesOf(listOf("wd:Q1")).single().space)
        assertEquals(1, pack.rekeyImages(active, active.substringAfter('+'))) // the worker-start step
        val after = pack.imagesOf(listOf("wd:Q1")).single()
        assertEquals(new, after.space); assertTrue(v.contentEquals(after.vector))
        assertEquals(3, imageSnapshot("A").size); assertTrue(spaces.searchSuspended())
        pdb.close()
    }
}
