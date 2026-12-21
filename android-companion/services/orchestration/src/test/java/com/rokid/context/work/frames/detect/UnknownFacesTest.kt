package com.rokid.context.work.frames.detect

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.DetectionRefused
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceBox
import com.rokid.context.ai.detect.FaceMatcher
import com.rokid.context.ai.detect.FaceResult
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.forget.ForgetListeners
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.orchestration.PipelineRecords
import com.rokid.context.orchestration.forget.OnDeviceModels
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.ListResult
import com.rokid.context.work.mydetails.SecureFaceVault
import com.rokid.context.work.mydetails.SecureStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** v1.29: saved faces that stay unreadable pause naming only for a bounded (monotonic) time; afterwards the readable people are named under a stricter bar with `deg:1` notes, nothing is deleted, and recovery re-checks exactly those notes. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class UnknownFacesTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val prefs get() = ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE)
    private val asha = EnrolledPerson("p1", "Asha", listOf(floatArrayOf(1f, 0f)), null)
    private val ravi = EnrolledPerson("p2", "Ravi", listOf(floatArrayOf(0f, 1f)), null)
    private val one = setOf("p1")
    private val min = 60_000L

    @Before fun setUp() {
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)); FaceVaults.resetForTests(); FaceIndexes.installForTests(null); ForgetListeners.clearForTests(); UnknownFaces.resetForTests()
        prefs.edit().clear().commit(); ctx.getSharedPreferences(OnDeviceModels.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }
    @After fun tearDown() { UnknownFaces.resetForTests() }

    private fun obs(unknown: Set<String>, t: Long, boot: Int = 1) = UnknownFaces.degraded(ctx, unknown, t * min, boot)

    // ---- the timer (E3, E4, E6) ----
    @Test fun underThirtyMinutesIsNotDegradedAndAtThirtyItIs() {
        assertFalse(obs(one, 0)); assertFalse(obs(one, 29)); assertEquals("", UnknownFaces.modePart(ctx)); assertTrue(obs(one, 30)); assertTrue(UnknownFaces.isDegraded(ctx))
        assertTrue(UnknownFaces.modePart(ctx).startsWith("u") && UnknownFaces.modePart(ctx).endsWith("d"))
    }

    @Test fun aDifferentSetRestartsTheTimerBeforeTheLatch() {
        obs(one, 0); assertFalse(obs(setOf("p1", "p3"), 40)); assertFalse(obs(setOf("p1", "p3"), 69)); assertTrue(obs(setOf("p1", "p3"), 70))
    }

    @Test fun anElapsedValueGoingBackwardsOrARebootRestartsTheTimer() {
        obs(one, 100); assertFalse(obs(one, 50)); assertFalse(obs(one, 79)); assertTrue(obs(one, 80))     // monotonic went back: restart at 50
        UnknownFaces.resetForTests(); prefs.edit().clear().commit()
        obs(one, 100, boot = 1); assertFalse("a reboot restarts, even though the elapsed value is higher", obs(one, 200, boot = 2)); assertFalse(obs(one, 229, boot = 2)); assertTrue(obs(one, 230, boot = 2))
    }

    @Test fun theWallClockIsNeverRead() {
        val src = File("src/main/java/com/rokid/context/work/frames/detect/UnknownFaces.kt").readText()
        assertFalse(Regex("""System\.currentTimeMillis|Instant\.now|Calendar\.getInstance|\bDate\(""").containsMatchIn(src.lines().filterNot { it.trim().startsWith("*") || it.trim().startsWith("/*") }.joinToString("\n")))
    }

    @Test fun theTimerSurvivesARestartBecauseItIsInThePrefs() {
        obs(one, 0); UnknownFaces.resetForTests()     // a new process holds nothing in memory
        assertTrue(obs(one, 31))
    }

    @Test fun anEmptySetClearsTheTimerAtOnceSoAReturningSetStartsOver() {
        obs(one, 0); assertFalse(obs(emptySet(), 20)); assertFalse(prefs.contains("unknown_since_el"))
        assertFalse(obs(one, 25)); assertFalse(obs(one, 54)); assertTrue(obs(one, 55))
    }

    /** A SharedPreferences whose commits fail while [fail] is set. */
    private class Flaky(private val real: SharedPreferences, val fail: () -> Boolean) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor { val e = real.edit(); return object : SharedPreferences.Editor by e {
            override fun putLong(k: String, v: Long) = apply { e.putLong(k, v) }
            override fun putInt(k: String, v: Int) = apply { e.putInt(k, v) }
            override fun putString(k: String, v: String?) = apply { e.putString(k, v) }
            override fun putBoolean(k: String, v: Boolean) = apply { e.putBoolean(k, v) }
            override fun putStringSet(k: String, v: MutableSet<String>?) = apply { e.putStringSet(k, v) }
            override fun remove(k: String) = apply { e.remove(k) }
            override fun commit(): Boolean = if (fail()) false else e.commit()
        } }
    }

    @Test fun aFailedClearNeverLetsAnExpiredTimerComeBack() {
        var failing = false; UnknownFaces.prefsOverride = { Flaky(prefs, { failing }) }
        obs(one, 0); failing = true; assertFalse(obs(emptySet(), 20)); failing = false     // the clear failed: the stored start is untrusted
        assertFalse("the same set 40 minutes later must start over, not read the old start", obs(one, 40)); assertFalse(obs(one, 69)); assertTrue(obs(one, 70))
    }

    @Test fun aFailedWriteIsNotLongEnoughAndAFailedReadIsStrict() {
        var failing = false; UnknownFaces.prefsOverride = { Flaky(prefs, { failing }) }
        obs(one, 0); failing = true; assertFalse("the latch write failed", obs(one, 31)); assertFalse(UnknownFaces.isDegraded(ctx)); failing = false; assertTrue(obs(one, 32))
        UnknownFaces.prefsOverride = { throw IllegalStateException("prefs unreadable") }
        assertTrue("a failed mode read is strict", UnknownFaces.isDegraded(ctx)); assertEquals("u?d", UnknownFaces.modePart(ctx))
    }

    @Test fun onceDegradedItStaysSoUntilTheSetHasBeenEmptyForTenMinutes() {
        obs(one, 0); assertTrue(obs(one, 30)); val part = UnknownFaces.modePart(ctx)
        // a face that flickers every minute for an hour: never leaves the mode, the mode part never moves
        for (t in 31..90) { assertTrue(obs(if (t % 2 == 0) emptySet() else one, t.toLong())); assertEquals(part, UnknownFaces.modePart(ctx)) }
        assertTrue(obs(emptySet(), 91)); assertTrue(obs(emptySet(), 99)); assertEquals(part, UnknownFaces.modePart(ctx))
        assertFalse("10 minutes empty (since minute 90)", obs(emptySet(), 100)); assertEquals("", UnknownFaces.modePart(ctx)); assertFalse(UnknownFaces.isDegraded(ctx))
    }

    @Test fun aFlickeringFaceBeforeTheLatchNeverMovesTheNamesSignatureNorStartsTheMode() {
        val clean = ScanState(true, true, true, listOf(asha, ravi), 7, rosterSig = UnknownFaces.rosterSignature(ctx, listOf(asha, ravi), emptySet(), false)).namesSignature
        val seen = HashSet<String>()
        for (t in 1..120) {
            val u = if (t % 2 == 0) emptySet() else one
            val deg = obs(u, t.toLong()); val people = if (u.isEmpty()) listOf(asha, ravi) else listOf(ravi)
            seen += ScanState(true, true, true, people, 7, unknownPart = UnknownFaces.modePart(ctx), rosterSig = UnknownFaces.rosterSignature(ctx, people, u, deg)).namesSignature
            assertFalse(deg)
        }
        assertEquals("at most one value, so the pass is never restarted by the pause", setOf(clean), seen)
    }

    @Test fun degradedSignatureIgnoresTheHiddenPersonFlickeringBackAndDefaultInstallsAreUnchanged() {
        obs(one, 0); obs(one, 30)
        val a = ScanState(true, true, true, listOf(ravi), 7, unknownPart = UnknownFaces.modePart(ctx), rosterSig = UnknownFaces.rosterSignature(ctx, listOf(ravi), one, true)).namesSignature
        val b = ScanState(true, true, true, listOf(asha, ravi), 7, unknownPart = UnknownFaces.modePart(ctx), rosterSig = UnknownFaces.rosterSignature(ctx, listOf(asha, ravi), emptySet(), true)).namesSignature
        assertEquals(a, b); assertTrue(a.contains("u") && a.endsWith("d"))
        assertEquals("n0f1", ScanState(true, true, true, emptyList(), 7).namesSignature)
        assertEquals(FaceNames.signature(listOf(ravi)) + "f0", ScanState(true, true, false, listOf(ravi), 7).namesSignature)
    }

    // ---- the gate, the matcher ----
    private fun vault(inner: InMemorySecureStore): SecureFaceVault {
        val store = object : SecureStore by inner { override suspend fun listChecked(prefix: String) = ListResult(inner.names(prefix).filter { it != "faces/p1/meta" }, 1, 0) }
        var now = 0L; return SecureFaceVault(store, clock = { now += 15 * min; now })
    }
    private suspend fun seeded(): Pair<InMemorySecureStore, SecureFaceVault> {
        val inner = InMemorySecureStore(); SecureFaceVault(inner).also { it.save(asha); it.save(ravi) }
        val v = vault(inner); repeat(4) { v.peopleChecked() }; return inner to v
    }
    private fun refused(block: suspend () -> Unit) = try { runBlocking { block() }; fail("must be BUSY") } catch (e: DetectionRefused) { assertEquals(DetectionRefused.Reason.BUSY, e.reason) }

    @Test fun underThirtyIsBusyAtThirtyTheReadablePeopleAreReturnedAndNothingIsDeletedAndAWholeFailedReadStaysBusy() = runBlocking {
        val (inner, v) = seeded(); val before = inner.names("faces/")
        refused { FaceNamesPass.peopleOrRefuse(v) { UnknownFaces.degraded(ctx, it, 0, 1) } }
        refused { FaceNamesPass.peopleOrRefuse(v) }
        assertEquals(listOf("p2"), FaceNamesPass.peopleOrRefuse(v) { UnknownFaces.degraded(ctx, it, 30 * min, 1) }.map { it.id })
        assertEquals(before, inner.names("faces/"))
        val broken = object : SecureStore by inner { override suspend fun listChecked(prefix: String): ListResult = throw java.io.IOException("x") }
        refused { FaceNamesPass.peopleOrRefuse(SecureFaceVault(broken)) { UnknownFaces.degraded(ctx, it, 10_000 * min, 1) } }
    }

    @Test fun anyPerFrameReadThatSeesNothingUnreadableClearsTheTimer() = runBlocking {
        obs(one, 0); assertTrue(prefs.contains("unknown_since_el"))
        FaceNamesPass.peopleOrRefuse(com.rokid.context.ai.detect.InMemoryFaceVault().also { it.save(ravi) }) { UnknownFaces.degraded(ctx, it, 5 * min, 1) }
        assertFalse(prefs.contains("unknown_since_el")); obs(one, 6)
        FaceNamesPass.peopleOrRefuse(SecureFaceVault(InMemorySecureStore())) { UnknownFaces.degraded(ctx, it, 7 * min, 1) }     // Empty roster
        assertFalse(prefs.contains("unknown_since_el"))
    }

    private fun face(a: Float, b: Float) = FaceResult(FaceBox(0f, 0f, 80f, 80f, 0.9f, FloatArray(10)), floatArrayOf(a, b))

    @Test fun degradedMatchingNeedsAHigherScoreAndALeadOverTheRunnerUpAndTagsTheNote() {
        val lookAlike = face(0.85f, 0.52f)     // cosine 0.52 with Ravi's reference (0,1)
        val close = face(0.1f, 0.995f)
        assertEquals(0, FaceNamesPass.match(listOf(lookAlike), 100, 100, listOf(ravi), degraded = true).size)
        val named = FaceNamesPass.match(listOf(close), 100, 100, listOf(ravi), degraded = true).single()
        assertTrue("deg:1" in named.tag.tags.split(' ') && "tier:confident" in named.tag.tags.split(' '))
        assertFalse("deg:1" in FaceNamesPass.match(listOf(close), 100, 100, listOf(ravi)).single().tag.tags.split(' '))
        val twin = EnrolledPerson("p3", "Meera", listOf(floatArrayOf(0.2f, 0.98f)), null)
        assertEquals("no margin over the runner-up among the readable people", 0, FaceMatcher.match(listOf(close), listOf(ravi, twin), degraded = true).size)
    }

    // ---- the pass end to end (E1, E2, E5) ----
    private class Cur : DetectionCursor {
        var cursor = 0L; var sig = ""; var last = ""
        override fun get() = cursor; override fun set(row: Long) { cursor = row }; override fun signature() = sig; override fun reset(signature: String) { sig = signature; cursor = 0 }
        override fun failed(frameId: String) = 1; override fun clearFailures(frameId: String) {}; override fun lastId() = last; override fun setLast(row: Long, id: String) { cursor = row; last = id }
    }
    private fun frames(): suspend (Long, Int) -> List<Pair<Long, FrameEntity>> = { after, n -> val rows = db.frameDao().afterRow(after, n); val by = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }; rows.mapNotNull { r -> by[r.id]?.let { r.rid to it } } }
    private suspend fun addFrame(id: String, ts: Long) = PipelineRecords.appendFrame(ctx, FrameEntity(id, ts, File(ctx.cacheDir, "$id.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath, "rokid_glasses", "frame"))
    private suspend fun indexed(vararg embeddings: Pair<String, FloatArray>): FaceIndex {
        val index = FaceIndex(InMemorySecureStore()); val g = MemoryWipe.generation.get()
        for ((i, e) in embeddings.withIndex()) {
            addFrame(e.first, 1_000L * (i + 1))
            DetectionTagWriter.write(ctx, e.first, DetectionTagWriter.SOURCE_FACE, listOfNotNull(DetectionTags.people(1)), g, model = "yunet")
            index.put(e.first, IndexedPhoto(80, 40, listOf(IndexedFace(8f, 10f, 40f, 30f, 0.9f, e.second))), g)
        }
        return index
    }
    private fun runner(index: FaceIndex, cur: Cur, sig: String, people: List<EnrolledPerson>, degraded: Boolean, modeOk: () -> Boolean = { true }): DetectionRunner {
        val strict = DetectionPipeline({ _, _, _ -> throw AssertionError() }, { _, _, _ -> throw AssertionError() }, { emptyList() }); val times = StageTimes()
        return DetectionRunner(ctx, frames(), { null }, strict, { true }, cur, sig, done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) }, namingOn = { true }, times = times,
            analyse = FaceNamesPass.analyser(index, { people }, { null }, { throw AssertionError() }, times, degraded = { degraded }, modeOk = modeOk))
    }
    private suspend fun noteIds() = db.memoryDao().forFrames(listOf("f1", "f2", "f3"), 100).filter { it.id.startsWith("rokid_tag_facename-") }

    @Test fun aFalseNameWrittenInDegradedModeIsRemovedAfterRecoveryAndATrueOneStays() = runBlocking {
        // f1: really Ravi; f2: really the hidden Asha, but 0.65 like Ravi (a look-alike while Asha's reference cannot be read)
        val index = indexed("f1" to floatArrayOf(0.05f, 0.9987f), "f2" to floatArrayOf(0.76f, 0.65f))
        val cur = Cur()
        assertEquals(DetectionRunner.Stop.DONE, runner(index, cur, "degraded", listOf(ravi), true).runOnce().stop)
        val deg = noteIds(); assertEquals("both are named under the stricter bar", 2, deg.size); assertTrue(deg.all { "deg:1" in it.tags.split(' ') })
        // recovery: the full roster, the signature changed, the pass re-matches the library from the index
        assertEquals(DetectionRunner.Stop.DONE, runner(index, cur, "clean", listOf(asha, ravi), false).runOnce().stop)
        val after = noteIds()
        val ravi1 = after.filter { it.frameId == "f1" && it.id.startsWith("rokid_tag_facename-p2_") }
        assertEquals("the true name stays", 1, ravi1.size)
        assertTrue("the false name (a look-alike of the hidden person) is gone", after.none { it.frameId == "f2" && it.id.startsWith("rokid_tag_facename-p2_") })
    }

    @Test fun aDegradedPassIsRefusedWithoutMovingTheCursorWhenTheModeChangedUnderIt() = runBlocking {
        val index = indexed("f1" to floatArrayOf(0.05f, 0.9987f)); val cur = Cur()
        assertEquals(DetectionRunner.Stop.BUSY, runner(index, cur, "degraded", listOf(ravi), true, modeOk = { false }).runOnce().stop)
        assertEquals(0L, cur.cursor); assertEquals(0, noteIds().size)
    }

    @Test fun degradedModeDoesNoHousekeepingSoNothingIsDeletedEvenWithAPendingSweep() = runBlocking {
        val index = indexed("f1" to floatArrayOf(0.05f, 0.9987f))
        DetectionTagWriter.write(ctx, "f1", DetectionTagWriter.faceNameSource("p2"), listOfNotNull(DetectionTags.personNamed("Ravi", com.rokid.context.ai.detect.FaceThresholds.Tier.CONFIDENT, 0.9f)), MemoryWipe.generation.get(), model = "yunet+sface")
        prefs.edit().putStringSet("sweep_pending", setOf("p2")).commit()
        val vault = SecureFaceVault(InMemorySecureStore()); val before = noteIds().map { it.id }
        namesHousekeeping(ctx, vault, index, db, degraded = true, housekeepingOver = { false }, share = 60_000L, started = android.os.SystemClock.elapsedRealtime())
        assertEquals(before, noteIds().map { it.id }); assertEquals(setOf("p2"), FaceNames.sweepPending(ctx))
    }

    @Test fun logsAndPrefsHoldNoNamesOrBiometricValues() {
        obs(one, 0); obs(one, 30)
        assertTrue(prefs.all.values.none { it.toString().contains("Asha") || it.toString().contains("Ravi") })
    }
}
