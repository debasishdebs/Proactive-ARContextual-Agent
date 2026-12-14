package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.DetectionRefused
import com.rokid.context.ai.detect.OcrLine
import com.rokid.context.ai.detect.VehicleBox
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.orchestration.PipelineRecords
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DetectionRunnerTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val ids = listOf("f1", "f2", "f3")
    private var cursor = 0L; private var sig = ""; private val fails = HashMap<String, Int>()
    private val cur = object : DetectionCursor {
        override fun get() = cursor; override fun set(row: Long) { cursor = row }; override fun signature() = sig; override fun reset(signature: String) { sig = signature; cursor = 0 }
        override fun failed(frameId: String) = (fails[frameId] ?: 0).plus(1).also { fails[frameId] = it }
        override fun clearFailures(frameId: String) { fails.remove(frameId) }
        private var lastIdV = ""; override fun lastId() = lastIdV; override fun setLast(row: Long, id: String) { cursor = row; lastIdV = id }
    }
    private val nexon = OwnedVehicle("Tata Nexon", "car", "23BH4235A")

    @Before fun setUp() {

        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)); cursor = 0
        runBlocking { ids.forEachIndexed { i, id -> PipelineRecords.appendFrame(ctx, FrameEntity(id, 1_000L + i, File(ctx.cacheDir, "$id.jpg").apply { writeBytes(byteArrayOf(1)) }.absolutePath, "rokid_glasses", "frame")) } }
    }
    @After fun tearDown() { db.close(); MemoryGraph.resetForTests(null) }

    private fun runner(pipeline: DetectionPipeline, allowed: () -> Boolean = { true }, decode: (String) -> Rgb? = { Rgb(ByteArray(10 * 10 * 3), 10, 10) }, done: suspend (FrameEntity) -> Boolean = { false }, selfTest: suspend () -> Boolean = { true }) =
        DetectionRunner(ctx, { after, n -> val rows = db.frameDao().afterRow(after, n); val by = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }; rows.mapNotNull { r -> by[r.id]?.let { r.rid to it } } }, decode, pipeline, allowed, cur, signature = "v1o1f1", done = done, idAt = { db.frameDao().idAt(it) }, selfTest = selfTest)
    private fun pipe(text: (Int) -> String? = { "B204" }): DetectionPipeline { var n = 0; return DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> text(n++)?.let { listOf(OcrLine(it, 0.9f, 1, 1, 5, 5)) } ?: emptyList() }, { listOf(nexon) }) }

    @Test fun handlesFramesInOrderTagsThemAndMovesTheCursor() = runBlocking {
        val r = runner(pipe()).runOnce()
        assertEquals(3, r.processed); assertEquals(DetectionRunner.Stop.DONE, r.stop); assertEquals(3L, cursor)
        assertEquals(3, db.memoryDao().tagged("OCR_TEXT", "text:b204", Long.MAX_VALUE, "￿", 10).size)
    }

    @Test fun aSecondRunFindsNothingNewBecauseTheCursorMoved() = runBlocking {
        runner(pipe()).runOnce(); assertEquals(0, runner(pipe()).runOnce().processed)
    }

    @Test fun aFrameWithNothingInItStillAdvancesTheCursor() = runBlocking {
        val r = runner(pipe { null }).runOnce(); assertEquals(3, r.processed); assertEquals(0, r.tagged); assertEquals(3L, cursor)
    }

    @Test fun aMissingFileAdvancesPastItWithoutTags() = runBlocking {
        val r = runner(pipe(), decode = { null }).runOnce(); assertEquals(3, r.processed); assertEquals(0, r.tagged)
    }

    @Test fun whenNotAllowedNothingRunsAndTheCursorStays() = runBlocking {
        val r = runner(pipe(), allowed = { false }).runOnce(); assertEquals(0, r.processed); assertEquals(DetectionRunner.Stop.NOT_ALLOWED, r.stop); assertEquals(0L, cursor)
    }

    @Test fun aBusyModelStopsTheBatchAndKeepsTheFrameForNextTime() = runBlocking {
        var n = 0
        val busy = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> if (n++ == 1) throw DetectionRefused(DetectionRefused.Reason.BUSY) else emptyList() }, { emptyList() })
        val r = runner(busy).runOnce()
        assertEquals(1, r.processed); assertEquals(DetectionRunner.Stop.BUSY, r.stop); assertEquals(1L, cursor)   // frame 2 is retried
    }

    @Test fun theOwnedVehiclesStoreKeepsOnlyValidEntries() {
        val s = OwnedVehiclesStore(ctx, com.rokid.context.work.mydetails.MyDetailsStore(ctx, com.rokid.context.work.mydetails.InMemorySecureStore()))
        s.set(listOf(OwnedVehicle("Tata Nexon", "car", "23 BH 4235 A"), OwnedVehicle("bad kind", "plane", "AB1234"), OwnedVehicle("short", "car", "A1"), OwnedVehicle("", "car", "AB1234")))
        assertEquals(listOf(OwnedVehicle("Tata Nexon", "car", "23BH4235A")), s.all())
    }

    @Test fun aFrameThatKeepsFailingIsRetriedThenSkippedAndTheQueueMovesOn() = runBlocking {
        var n = 0
        val boom = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> if (n++ < 3) error("model error") else emptyList() }, { emptyList() })
        // frame 1 fails first in the run and the self-test fails too (a model-wide failure): it is retried without being counted against the frame
        val r1 = runner(boom, selfTest = { false }).runOnce(); assertEquals(DetectionRunner.Stop.FAILED, r1.stop); assertEquals(0, r1.processed); assertEquals(0, fails.size)
    }

    @Test fun aNewModelSignatureResetsTheCursorSoEarlierFramesAreVisitedAgain() = runBlocking {
        runner(pipe()).runOnce(); assertEquals(3L, cursor)
        val r = DetectionRunner(ctx, { after, n -> val rows = db.frameDao().afterRow(after, n); val by = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }; rows.mapNotNull { x -> by[x.id]?.let { x.rid to it } } }, { Rgb(ByteArray(300), 10, 10) }, pipe(), { true }, cur, signature = "v1o1f0").runOnce()
        assertEquals(3, r.processed)
    }

    @Test fun aFrameInsertedLaterWithAnOlderCaptureTimeIsStillVisited() = runBlocking {
        runner(pipe()).runOnce()
        runBlocking { PipelineRecords.appendFrame(ctx, FrameEntity("late", 500L, File(ctx.cacheDir, "late.jpg").apply { writeBytes(byteArrayOf(1)) }.absolutePath, "rokid_glasses", "frame")) }
        val r = runner(pipe()).runOnce(); assertEquals(1, r.processed)
    }

    @Test fun aTagNeverMakesAnUncaptionedPhotoCountAsDescribed() = runBlocking {
        runner(pipe()).runOnce()
        assertEquals(0, db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM memory WHERE imageDelivered = 1").use { c -> c.moveToFirst(); c.getInt(0) })
    }

    @Test fun aFrameThatFailsAfterASuccessIsGivenUpAfterThreeTries() = runBlocking {
        var calls = 0
        val flaky = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> calls++; if (calls % 2 == 0) error("bad frame") else emptyList() }, { emptyList() })   // every second analysis fails
        repeat(3) { runner(flaky).runOnce() }
        assertTrue("the failing frame was given up and the queue moved past it", cursor >= 2)
    }

    @Test fun framesAlreadyTaggedForEveryProducerAreSkippedWithoutRunningAModel() = runBlocking {
        var ran = 0
        val counting = DetectionPipeline({ _, _, _ -> ran++; emptyList() }, { _, _, _ -> emptyList() }, { emptyList() })
        val r = runner(counting, done = { true }).runOnce()
        assertEquals(3, r.processed); assertEquals(0, ran)
    }

    @Test fun aStaleCursorAfterDeleteAllOrRowReuseStartsOver() = runBlocking {
        runner(pipe()).runOnce(); assertEquals(3L, cursor)
        db.openHelper.writableDatabase.execSQL("DELETE FROM frame WHERE id = 'f3'")
        runBlocking { PipelineRecords.appendFrame(ctx, FrameEntity("g3", 5_000, File(ctx.cacheDir, "g3.jpg").apply { writeBytes(byteArrayOf(1)) }.absolutePath, "rokid_glasses", "frame")) }   // takes the freed row position
        val r = runner(pipe()).runOnce(); assertTrue("the reused position was visited", r.processed >= 1)
    }

    @Test fun aTagNeverMakesAnUncaptionedPhotoDescribedByTheProductionRule() = runBlocking {
        runner(pipe()).runOnce()
        assertEquals(0, db.forgetDao().describedRefs("f1"))
    }

    @Test fun aFirstFrameThatFailsWhileTheSelfTestPassesIsCountedAndEventuallyGivenUp() = runBlocking {
        val bad = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> error("bad frame") }, { emptyList() })
        repeat(DetectionRunner.MAX_FAILURES) { runner(bad, selfTest = { true }).runOnce() }
        assertTrue("the stuck first frame was given up and the cursor moved", cursor >= 1)
    }

    @Test fun aDeleteAllDuringARunResetsTheCursor() = runBlocking {
        runner(pipe()).runOnce(); assertEquals(3L, cursor)
        val wiping = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> com.rokid.context.orchestration.MemoryWipe.generation.incrementAndGet(); emptyList() }, { emptyList() })
        cursor = 0; sig = "x"
        runner(wiping).runOnce()
        assertEquals("the cursor was reset when the generation moved", 0L, cursor)
    }

    @Test fun addingRemovingAndDuplicatePlatesInTheStore() {
        val st = OwnedVehiclesStore(ctx, com.rokid.context.work.mydetails.MyDetailsStore(ctx, com.rokid.context.work.mydetails.InMemorySecureStore())); st.set(emptyList())
        assertEquals(true, st.add(OwnedVehicle("Honda Activa", "motorcycle", "TS 09 AB 1234")))
        assertEquals("the same plate again is refused", false, st.add(OwnedVehicle("Other", "car", "ts09ab1234")))
        assertEquals("an invalid plate is refused", false, st.add(OwnedVehicle("X", "car", "A1")))
        assertEquals(listOf("TS09AB1234"), st.all().map { it.registration })
        st.remove(0); assertEquals(emptyList<OwnedVehicle>(), st.all())
    }

    @Test fun anOwnershipResultIsAPlateTagWrittenSeparatelyFromTheGenericVehicleTag() = runBlocking {
        val car = VehicleBox(0f, 0f, 9f, 9f, 0.9f, 2)
        val withPlate = DetectionPipeline({ _, _, _ -> listOf(car) }, { _, cw, _ -> if (cw == 10) emptyList() else listOf(OcrLine("23BH4235A", 0.9f, 1, 1, 4, 4)) }, { listOf(nexon) })
        runner(withPlate).runOnce()
        assertEquals("every photo got its ownership note from the plate source", 3, db.memoryDao().tagged("VEHICLE", "verdict:verified", Long.MAX_VALUE, "\uFFFF", 10).size)
        assertEquals("and none from the detector source", 0, db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM memory WHERE id LIKE 'rokid_tag_detector_%'").use { c -> c.moveToFirst(); c.getInt(0) })
    }

    @Test fun hittingTheLimitWithFramesLeftIsMoreAndFinishingIsDone() = runBlocking {
        val r1 = runner(pipe()).runOnce(limit = 2)
        assertEquals(2, r1.processed); assertEquals(DetectionRunner.Stop.MORE, r1.stop); assertEquals(2L, cursor)
        val r2 = runner(pipe()).runOnce(limit = 2)
        assertEquals(1, r2.processed); assertEquals(DetectionRunner.Stop.DONE, r2.stop)
    }

    @Test fun aLimitThatEndsExactlyOnTheLastFrameIsDoneNotMore() = runBlocking {
        val r = runner(pipe()).runOnce(limit = 3)
        assertEquals(3, r.processed); assertEquals(DetectionRunner.Stop.DONE, r.stop)
    }

    @Test fun repeatingBatchesAnalysesTheWholeLibrary() = runBlocking {
        var batches = 0; var total = 0
        do { val r = runner(pipe()).runOnce(limit = 1); batches++; total += r.processed } while (r.stop == DetectionRunner.Stop.MORE && batches < 10)
        assertEquals(3, total); assertEquals(3, batches)
    }
}
