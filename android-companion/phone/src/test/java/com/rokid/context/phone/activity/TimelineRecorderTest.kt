package com.rokid.context.phone.activity

import com.rokid.context.activity.TimelineStore
import com.rokid.context.core.model.FrameMeta
import com.rokid.context.core.model.MotionHint
import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.PauseOrigin
import com.rokid.context.core.model.PauseRecord
import com.rokid.context.core.model.activity.GlBlock
import com.rokid.context.core.model.activity.PhBlock
import com.rokid.context.core.model.context.ContextDecision
import com.rokid.context.core.model.context.ContextReason
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.core.model.context.Evidence
import com.rokid.context.core.model.context.PhoneActivity
import com.rokid.context.phone.context.SourceStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TimelineRecorderTest {
    private lateinit var root: File
    private var now = 1_765_000_000_000L
    private var chg = false
    private var phoneReads = 0
    private lateinit var store: TimelineStore
    private lateinit var rec: TimelineRecorder
    private val status = mapOf("phone_activity" to SourceStatus.ON, "phone_steps" to SourceStatus.OFF)

    @Before fun setUp() {
        root = Files.createTempDirectory("rec").toFile()
        store = TimelineStore(File(root, TimelineStore.DIR), generation = { 0L }, clock = { now }, mono = { now }, executor = java.util.concurrent.Executor { it.run() })
        rec = TimelineRecorder(store, { phoneReads++; PhBlock(80, chg, true, false, "wifi", 0) }, "1.9.3-test", clock = { now }, offsetMin = { 0 }, mono = { now })
        rec.gl = { GlBlock(true, true, false, 70, 1000, 0, false, emptyList()) }
    }
    @After fun tearDown() { root.deleteRecursively() }

    private fun decision(st: ContextState = ContextState.REST, reasons: Set<ContextReason> = setOf(ContextReason.GLASSES_STILL)) =
        ContextDecision(st, 0.9f, now - 1000, reasons, null, st, false)

    private fun eval(d: ContextDecision = decision(), force: Boolean = false, ev: List<Evidence> = emptyList(), s: Map<String, SourceStatus> = status) =
        rec.evaluated(now, d, s, { true }, force, ev)

    private fun lines(): List<String> { store.flush(); return File(root, TimelineStore.DIR).listFiles().orEmpty().sortedBy { it.name }.flatMap { it.readLines() } }

    @Test fun ctxIsWrittenOnStartOnAChangeAndOnATickNotOnQuietEvaluations() {
        eval()
        now += 10_000; eval(); now += 10_000; eval() // nothing changed, inside 60 s
        assertEquals(1, lines().count { it.contains("\"t\":\"ctx\"") })
        now += 50_000; eval()
        assertTrue(lines().last().contains("\"why\":\"tick\""))
        now += 1_000; eval(decision(ContextState.WALKING, setOf(ContextReason.STEPS)))
        assertTrue(lines().last().contains("\"why\":\"change\"") && lines().last().contains("\"st\":\"WALKING\""))
    }

    @Test fun ctxCarriesTheSourceThatHoldsTheState() {
        eval(decision(ContextState.WALKING, setOf(ContextReason.PHONE_WALK)), ev = listOf(Evidence.ActivityTransition(now - 1_200_000, PhoneActivity.WALKING, true)))
        val l = lines().first { it.contains("\"t\":\"ctx\"") }
        assertTrue(l, l.contains("\"rs\":[\"PHONE_WALK\"]"))
        assertTrue(l, l.contains("\"ar\":{\"a\":\"WALKING\",\"en\":true,\"age\":1200000}"))
        assertTrue(l, l.contains("\"src\":{\"phone_activity\":\"ON\",\"phone_steps\":\"OFF\"}"))
    }

    @Test fun forceWritesRebuildAndStopFlushesAndRestartsWithStart() {
        eval(); now += 1_000; eval(force = true)
        assertTrue(lines().last().contains("\"why\":\"rebuild\""))
        rec.stopped(); assertEquals(0, store.buffered)
        now += 1_000; eval()
        assertTrue(lines().last().contains("\"why\":\"start\""))
    }

    @Test fun theFrameRecordKeepsLumaGlassesBatterySampleSeqAndTheDecisionAge() {
        eval(); now += 2_000
        rec.frame(FrameMeta(frameId = "f_0123456789abcdef", chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 5, luma = 96, batteryPct = 58, motion = MotionState.STILL, dwell = true, blur = 0.2f, width = 640, sampleSeq = 41, sessionId = "0123456789abcdef"), capturedAtPhoneMs = now - 900, rxMs = now)
        val l = lines().last()
        assertTrue(l, l.contains("\"wid\":\"f_0123456789abcdef\""))
        assertTrue(l, l.contains("\"lu\":96") && l.contains("\"gb\":58") && l.contains("\"seq\":41") && l.contains("\"sid\":\"0123456789abcdef\""))
        assertTrue(l, l.contains("\"ctx\":{\"st\":\"REST\",\"cand\":\"REST\",\"conf\":0.9,\"rs\":[\"GLASSES_STILL\"],\"age\":2000}"))
        assertTrue(l, l.contains("\"cap\":${now - 900}") && l.contains("\"mk\":false"))
    }

    @Test fun aResendThatCompletesAReceiptRecordsNoSecondFrame() {
        rec.frame(FrameMeta(frameId = "f_1", chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 1), capturedAtPhoneMs = null, rxMs = now)
        assertEquals(0, lines().count { it.contains("\"t\":\"frame\"") })
    }

    @Test fun phoneSignalsAreReadAtMostOncePer30sAcrossFramesAndCtx() {
        repeat(20) { rec.frame(FrameMeta(frameId = "f_$it", chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 1), now, now); now += 500 }
        eval()
        assertEquals(1, phoneReads)
        now += 30_000; eval(decision(ContextState.WALKING))
        assertEquals(2, phoneReads)
    }

    @Test fun aChargingChangeBecomesASessRecordAtTheNextRead() {
        eval(); chg = true; now += 31_000; eval(decision(ContextState.WALKING))
        assertTrue(lines().any { it.contains("\"ev\":\"phone_chg_on\"") })
    }

    @Test fun hintWearAndPauseSessionRecords() {
        rec.hint(MotionHint(MotionState.WALKING, 1, stillFrac5m = 0.1f, classifierHash = "a1b2c3d4e5f6", wearEst = false), sameSession = true)
        rec.wear(true); rec.wear(true); rec.wear(null)
        rec.pauses(emptyList()); rec.pauses(listOf(PauseRecord("p", PauseOrigin.PHONE, 1), PauseRecord("q", PauseOrigin.GLASSES, 1))); rec.pauses(emptyList())
        rec.sess("link_up")
        val l = lines()
        assertTrue(l.any { it.contains("\"t\":\"hint\"") && it.contains("\"s\":\"WALKING\"") && it.contains("\"same\":true") && it.contains("\"ch\":\"a1b2c3d4e5f6\"") })
        assertEquals(listOf("worn", "wear_unknown", "paused", "resumed", "link_up"), l.filter { it.contains("\"t\":\"sess\"") }.map { Regex("\"ev\":\"(\\w+)\"").find(it)!!.groupValues[1] })
        assertTrue(l.any { it.contains("\"ev\":\"paused\",\"po\":[\"GLASSES\",\"PHONE\"]") })
    }

    @Test fun theMetaLineOpensTheDayFileAndCarriesTheHashes() {
        rec.fusionApplied("abc123def456")
        rec.hint(MotionHint(MotionState.STILL, 1, classifierHash = "feedfeedfeed"), true)
        val first = lines().first()
        assertTrue(first, first.contains("\"t\":\"meta\"") && first.contains("\"app\":\"1.9.3-test\"") && first.contains("\"fusion\":\"abc123def456\""))
    }

    @Test fun anUnsafeAppVersionFallsBackToUnknownNotARecordLoss() {
        val r = TimelineRecorder(store, { PhBlock(null, null, null, null, null, null) }, "1.0 beta", clock = { now }, offsetMin = { 0 }, mono = { now })
        r.sess("hub_start")
        assertTrue(lines().first().contains("\"app\":\"unknown\""))
    }

    @Test fun noRecordEverCarriesPrivateLookingContent() {
        eval(); rec.hint(MotionHint(MotionState.STILL, 1), true); rec.sess("hub_start")
        rec.frame(FrameMeta(frameId = "f_1", chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 1, sessionId = "my private session"), now, now)
        val all = lines().joinToString("\n")
        assertFalse(all.contains("private")); assertFalse(Regex("-?\\d{1,3}\\.\\d{4,}").containsMatchIn(all))
        assertEquals(0L, store.invalid) // an unsafe session id is dropped from the record, not the record
    }

    @Test fun aRecordHeldInAPhoneSignalReadAcrossDeleteAllIsDroppedAndTheNextOneStartsClean() {
        val gen = java.util.concurrent.atomic.AtomicLong(0)
        val inRead = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        var block = true; var reads = 0
        val st = TimelineStore(File(root, TimelineStore.DIR), generation = { gen.get() }, clock = { now }, executor = java.util.concurrent.Executor { it.run() })
        val r = TimelineRecorder(st, { reads++; if (block) { inRead.countDown(); release.await() }; PhBlock(55, false, true, false, "wifi", 0) }, "t", clock = { now }, offsetMin = { 0 })
        val old = Evidence.Steps(now - 5_000, 90)
        val t = Thread { r.evaluated(now, decision(), status, { true }, false, listOf(old)) }
        t.start(); inRead.await()
        gen.incrementAndGet(); st.wipe { File(root, TimelineStore.DIR).deleteRecursively() } // Delete all while the evaluation is mid-assembly
        block = false; release.countDown(); t.join()
        st.flush()
        assertEquals(0, st.buffered); assertEquals(1L, st.stale); assertFalse(File(root, TimelineStore.DIR).exists())
        // the next evaluation re-reads the phone, starts a fresh cadence ("start") and carries none of the pre-wipe evidence
        val readsBefore = reads; now += 1_000
        r.evaluated(now, decision(), status, { true }, false, listOf(old))
        st.flush()
        val l = File(root, TimelineStore.DIR).listFiles()!!.flatMap { it.readLines() }.first { it.contains("\"t\":\"ctx\"") }
        assertEquals(readsBefore + 1, reads); assertTrue(l, l.contains("\"why\":\"start\""))
        assertFalse(l, l.contains("\"stp\":")) // the steps evidence of before the wipe is not in the record
    }

    @Test fun aWipeBetweenAFrameAndTheNextOneDropsTheOldDecisionFromTheFrameContext() {
        eval(); now += 1_000
        store.wipe { File(root, TimelineStore.DIR).deleteRecursively() }
        rec.frame(FrameMeta(frameId = "f_1", chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 1), now, now)
        val l = lines().first { it.contains("\"t\":\"frame\"") }
        assertFalse(l, l.contains("\"ctx\":{"))
    }

    @Test fun producersAndDeleteAllRunningTogetherLeaveNoRecordFromBeforeTheLastWipe() {
        val gen = java.util.concurrent.atomic.AtomicLong(0)
        val st = TimelineStore(File(root, TimelineStore.DIR), generation = { gen.get() }, clock = { now }, flushLines = 8, executor = java.util.concurrent.Executor { it.run() })
        val r = TimelineRecorder(st, { PhBlock(80, false, true, false, "wifi", 0) }, "t", clock = { now }, offsetMin = { 0 })
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val ts = (0 until 3).map { k -> Thread { var i = 0; while (!stop.get()) { r.sess("link_up"); r.frame(FrameMeta(frameId = "f_${k}${i++}", chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 1), now, now) } }.apply { start() } }
        repeat(40) { Thread.sleep(2); gen.incrementAndGet(); st.wipe { File(root, TimelineStore.DIR).deleteRecursively() } }
        stop.set(true); ts.forEach { it.join() }
        val wipedAt = st.wipeEpoch
        assertEquals(40L, wipedAt)
        gen.incrementAndGet(); st.wipe { File(root, TimelineStore.DIR).deleteRecursively() } // the last Delete all, producers idle
        st.flush()
        assertFalse(File(root, TimelineStore.DIR).exists()); assertEquals(0, st.buffered)
    }

    // ---- P2-b: monotonic cache lifetimes, atomic timezone sample, failed read = unknown

    private fun monoRecorder(read: () -> PhBlock, mono: () -> Long, off: () -> Int = { 0 }) =
        TimelineRecorder(store, { read() }, "t", clock = { now }, offsetMin = { off() }, mono = mono)

    @Test fun thePhoneCacheLivesOnTheMonotonicClockNotOnWallTimeOrEventTimestamps() {
        var m = 5_000_000L; var reads = 0
        val r = monoRecorder({ reads++; PhBlock(80, false, true, false, "wifi", 0) }, { m })
        fun frame() = r.frame(FrameMeta(frameId = "f_1", chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 1), now, rxMs = now)
        frame(); assertEquals(1, reads)
        now -= 3_600_000; frame(); frame() // the wall clock stepped back an hour (or events were stamped on another dispatcher): still the same cache
        now += 7_200_000; frame(); assertEquals(1, reads)
        m += 29_999; frame(); assertEquals(1, reads)
        m += 2; frame(); assertEquals(2, reads) // past 30 s of elapsed time
    }

    @Test fun aFailedPhoneReadIsUnknownAndNeverThePreviousSampleExtended() {
        var m = 5_000_000L; var fail = false
        val r = monoRecorder({ if (fail) throw IllegalStateException("denied") else PhBlock(80, false, true, false, "wifi", 0) }, { m })
        r.frame(FrameMeta(frameId = "f_0a", chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 1), now, now)
        fail = true; m += 31_000
        r.frame(FrameMeta(frameId = "f_0b", chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 1), now, now)
        val f = lines().filter { it.contains("\"t\":\"frame\"") }
        assertTrue(f[0], f[0].contains("\"batt\":80"))
        assertFalse(f[1], f[1].contains("\"batt\":") || f[1].contains("\"net\":"))
    }

    @Test fun theUtcOffsetIsResolvedFromTheZoneRulesForEachRecordAcrossADstTransition() {
        val ny = java.util.TimeZone.getTimeZone("America/New_York")
        // 2026-03-08 07:00 UTC is the US spring-forward instant: -300 min before it, -240 min after it (same zone id, same process)
        val transition = java.time.ZonedDateTime.of(2026, 3, 8, 7, 0, 0, 0, java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        val r = TimelineRecorder(store, { PhBlock(null, null, null, null, null, null) }, "t", clock = { now }, offsetMin = { ts -> ny.getOffset(ts) / 60_000 }, mono = { 5_000_000L }) // the monotonic clock never moves: any cache would be hit
        now = transition - 60_000; r.sess("link_up")
        now = transition + 60_000; r.sess("link_down")
        val l = lines()
        assertTrue(l[l.indexOfFirst { it.contains("link_up") }], l.first { it.contains("link_up") }.contains("\"tz\":-300"))
        assertTrue(l.first { it.contains("link_down") }, l.first { it.contains("link_down") }.contains("\"tz\":-240"))
    }

    /** One simulated 15 h day through recorder and store: line counts and size stay in the design budget (about 2 MB a day), and every line parses as one JSON object. */
    @Test fun oneSimulatedDayStaysInBudget() {
        var frames = 0; var hints = 0
        var st = ContextState.REST
        val end = now + 15 * 3_600_000L
        val start = now
        var i = 0
        while (now < end) {
            now += 10_000; i++
            if (i % 120 == 0) st = if (st == ContextState.REST) ContextState.WALKING else ContextState.REST // a change every 20 min
            val d = decision(st, if (st == ContextState.WALKING) setOf(ContextReason.GLASSES_WALK, ContextReason.STEPS) else setOf(ContextReason.GLASSES_STILL))
            eval(d, ev = listOf(Evidence.Steps(now - 5_000, 80), Evidence.ActivityTransition(now - 600_000, PhoneActivity.WALKING, true)))
            rec.tick()
            if (i % 6 == 0) { rec.hint(MotionHint(MotionState.STILL, 1, stillFrac5m = 0.9f, classifierHash = "default"), true); hints++ }
            if (i % 4 == 0 && frames < 1500) { rec.frame(FrameMeta(frameId = "f_%016x".format(i), chunkIdx = 0, chunkCount = 1, crc32 = 0, capturedAtMs = 1, luma = 90, batteryPct = 60, motion = MotionState.STILL, blur = 0.1f, width = 640, sampleSeq = i.toLong(), sessionId = "s1"), now, now); frames++ }
        }
        store.flush()
        val files = File(root, TimelineStore.DIR).listFiles().orEmpty()
        val all = files.flatMap { it.readLines() }
        val ctxN = all.count { it.contains("\"t\":\"ctx\"") }
        assertEquals(frames, all.count { it.contains("\"t\":\"frame\"") })
        assertEquals(hints, all.count { it.contains("\"t\":\"hint\"") })
        assertTrue("ctx lines $ctxN", ctxN in 900..1300)
        assertTrue("size ${files.sumOf { it.length() }}", files.sumOf { it.length() } < 3_000_000L)
        assertTrue(all.all { kotlinx.serialization.json.Json.parseToJsonElement(it) is kotlinx.serialization.json.JsonObject }) // every simulated row really parses
        assertEquals(0L, store.invalid); assertEquals(0L, store.writeFail); assertEquals(0L, store.dropped)
        assertTrue(now > start)
    }

    @Test fun anOrderlyStopAwaitsTheFinalDrainOffTheCallerThread() {
        val queued = ArrayList<Runnable>() // an executor that never runs by itself: requestFlush alone writes nothing
        val st = TimelineStore(File(root, TimelineStore.DIR), generation = { 0L }, clock = { now }, mono = { now }, executor = java.util.concurrent.Executor { queued += it })
        val r = TimelineRecorder(st, { PhBlock(null, null, null, null, null, null) }, "t", clock = { now }, offsetMin = { 0 }, mono = { now })
        r.sess("link_up"); r.stopped()
        assertFalse(File(root, TimelineStore.DIR).exists() && File(root, TimelineStore.DIR).listFiles().orEmpty().isNotEmpty())
        kotlinx.coroutines.runBlocking { r.flushOnStop() }
        val l = File(root, TimelineStore.DIR).listFiles()!!.flatMap { it.readLines() }
        assertTrue(l.toString(), l.any { it.contains("link_up") }); assertEquals(0, st.buffered)
    }
}
