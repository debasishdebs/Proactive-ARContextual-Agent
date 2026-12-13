package com.rokid.context.core.log

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoopCountersTest {
    private var now = 1_000_000L
    private var cpu = 5_000L
    private var chg: Boolean? = false
    private val lines = CopyOnWriteArrayList<String>()
    @Volatile private var onLine: () -> Unit = {}
    /** The counters log through PcLog (one literal per line); the test reads what reached the sink. */
    @BeforeTest fun setUp() {
        PcLog.testOnlyResetNeverCallFromProduction()
        PcLog.install(object : LogSink { override fun emit(line: Line, route: Route) { if (line.tag == LoopCounters.TAG) { lines += line.msg; onLine() } } })
        PcLog.setDiagnostic(true)
    }
    @AfterTest fun tearDown() { PcLog.testOnlyResetNeverCallFromProduction() }
    private fun counters(interval: Long = 15 * 60_000L) = LoopCounters({ now }, { cpu }, { chg }, interval)

    @Test fun incrementsAndResetPerLine() {
        val c = counters()
        repeat(3) { c.frame() }; c.hello(); repeat(2) { c.send() }; c.embedding(); c.placeAttempt(); c.placeRefused(); c.ai()
        run { val a = c.beginRun(); c.finishRun("QueueDrainWorker", a, idleDrain = false) }; run { val a = c.beginRun(); c.finishRun("QueueDrainWorker", a, idleDrain = true) }
        now += 15 * 60_000L; cpu += 1_234
        assertTrue(c.emitIfDue())
        assertEquals("loops frames=3 hellos=1 sends=2 qdrain=2 qdrainIdle=1 emb=1 place=1 placeRefused=1 ai=1 cpuMs=1234 wallMin=15 charging=false", lines[0])
        assertEquals("loops worker=QueueDrainWorker runs=2 wallMsSum=0 wallMsMax=0 cpuMsSum=0 cpuMsMax=0", lines[1])
        now += 15 * 60_000L
        assertTrue(c.emitIfDue())
        assertEquals("loops frames=0 hellos=0 sends=0 qdrain=0 qdrainIdle=0 emb=0 place=0 placeRefused=0 ai=0 cpuMs=0 wallMin=15 charging=false", lines.last())
    }

    @Test fun lineHasOnlyNumbersAndTokens() {
        val c = counters(); chg = null; c.frame()
        now += 15 * 60_000L; c.emitIfDue()
        val line = lines.single()
        assertTrue(Regex("^loops( [a-zA-Z]+=(-?[0-9]+|true|false|na))+$").matches(line), line)
    }

    @Test fun restartAndWindowBoundaries() {
        val c = counters()
        c.frame()
        now += 15 * 60_000L - 1
        assertFalse(c.emitIfDue()); assertTrue(lines.isEmpty())            // one ms short: nothing, nothing reset
        now += 1
        assertTrue(c.emitIfDue()); assertTrue(lines.single().startsWith("loops frames=1 "))
        assertFalse(c.emitIfDue(), "a second ask in the same window writes nothing")
        val fresh = counters()                                              // a restarted process starts a new window and a new count
        assertFalse(fresh.emitIfDue()); fresh.frame(); now += 15 * 60_000L; assertTrue(fresh.emitIfDue()); assertTrue(lines.last().startsWith("loops frames=1 "))
    }

    @Test fun anUnreadableCpuIsMinusOneNeverAGuess() {
        cpu = -1; val c = counters(); now += 15 * 60_000L; c.emitIfDue()
        assertTrue(lines.single().contains("cpuMs=-1 "))
    }

    @Test fun concurrentSnapshotAndReset() {
        val pool = Executors.newFixedThreadPool(5); val start = CountDownLatch(1)
        val emitted = lines
        val cc = LoopCounters({ now++ }, { 0 }, { null }, 0)
        repeat(4) { pool.execute { start.await(); repeat(5_000) { cc.frame() } } }
        pool.execute { start.await(); repeat(200) { cc.emitIfDue() } }
        start.countDown(); pool.shutdown(); pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)
        cc.emitIfDue()                                                      // drains what is left (interval 0: the clock moves on each read)
        val sum = emitted.sumOf { Regex("frames=([0-9]+)").find(it)!!.groupValues[1].toInt() }
        assertEquals(20_000, sum, "no increment is lost or doubled across snapshot-and-reset")
    }

    @Test fun acceptedSendCountingOnly() {
        // The link counts a send only when it returns true; this pins the counter side: one call is one send.
        val c = counters(); c.send(); now += 15 * 60_000L; c.emitIfDue()
        assertTrue(lines.single().contains("sends=1 "))
    }

    @Test fun theRunThatEndsAWindowIsInThatWindowsLine() {
        val c = counters()
        val a = c.beginRun()
        now += 15 * 60_000L; cpu += 40                                   // the window elapses while the run is going
        c.finishRun("FrameIngestWorker", a)                              // finishing records the run, then offers the line
        assertTrue(lines[0].startsWith("loops frames=0 "), lines.toString())
        assertEquals("loops worker=FrameIngestWorker runs=1 wallMsSum=900000 wallMsMax=900000 cpuMsSum=40 cpuMsMax=40", lines[1])
    }

    @Test fun aNonDrainRunLeavesTheDrainCountsAlone() {
        val c = counters(); val a = c.beginRun(); c.finishRun("EmbeddingWorker", a)
        now += 15 * 60_000L; c.emitIfDue()
        assertTrue(lines[0].contains(" qdrain=0 qdrainIdle=0 "), lines[0])
    }

    @Test fun theSinkRunsAfterTheLockIsReleased() {
        var otherThreadFinished = false
        lateinit var c: LoopCounters
        c = LoopCounters({ now }, { cpu }, { null }, 15 * 60_000L)
        var once = false
        onLine = {
            // another thread records a run while the log line is written: it can only finish if the lock is not held here (a monitor is reentrant, a second thread is the real test)
            if (!once) { once = true; val t = Thread { c.finishRun("EmbeddingWorker", c.beginRun()); otherThreadFinished = true }; t.start(); t.join(3_000) }
        }
        now += 15 * 60_000L
        assertTrue(c.emitIfDue())
        assertTrue(otherThreadFinished)
    }

    @Test fun perRunRecordsAreAggregatedAsSumsAndMaxima() {
        val c = counters()
        val a = c.beginRun(); now += 300; cpu += 100; c.finishRun("QueueDrainWorker", a, mapOf("summarizer" to 2, "frame_ingest" to 1))
        val b = c.beginRun(); now += 900; cpu += 400; c.finishRun("QueueDrainWorker", b, mapOf("summarizer" to 1))
        val e = c.beginRun(); now += 50; cpu += 10; c.finishRun("EmbeddingWorker", e)
        now += 15 * 60_000L
        assertTrue(c.emitIfDue())
        assertEquals("loops worker=EmbeddingWorker runs=1 wallMsSum=50 wallMsMax=50 cpuMsSum=10 cpuMsMax=10", lines[1])
        assertEquals("loops worker=QueueDrainWorker runs=2 wallMsSum=1200 wallMsMax=900 cpuMsSum=500 cpuMsMax=400", lines[2])
        assertEquals("loops claimed worker=QueueDrainWorker priority=frame_ingest n=1", lines[3])
        assertEquals("loops claimed worker=QueueDrainWorker priority=summarizer n=3", lines[4])
        now += 15 * 60_000L; c.emitIfDue()
        assertEquals(1, lines.size - 5, "the records reset with the window")
    }

    @Test fun workerLinesHaveOnlyNumbersAndTokens() {
        val c = counters(); val a = c.beginRun(); now += 5; c.finishRun("FrameIngestWorker", a, mapOf("read" to 1))
        now += 15 * 60_000L; c.emitIfDue()
        lines.drop(1).forEach { assertTrue(Regex("^loops (claimed )?worker=[A-Za-z]+( [a-zA-Z_]+=[-0-9a-z_]+)+$").matches(it), it) }
        assertEquals(3, lines.size)
    }

    @Test fun anUnreadableCpuClockAddsNoCpu() {
        cpu = -1; val c = counters(); val a = c.beginRun(); now += 7; c.finishRun("EmbeddingWorker", a)
        now += 15 * 60_000L; c.emitIfDue()
        assertTrue(lines[1].contains("cpuMsSum=0 cpuMsMax=0"), lines[1])
    }

    @Test fun aThrowingChargingLookupPrintsNaAndStillWritesTheWindow() {
        val c = LoopCounters({ now }, { cpu }, { throw IllegalStateException("no battery") }, 15 * 60_000L)
        c.frame(); now += 15 * 60_000L
        assertTrue(c.emitIfDue())
        assertTrue(lines[0].startsWith("loops frames=1 ") && lines[0].endsWith(" charging=na"), lines[0])
        now += 1; assertFalse(c.emitIfDue(), "the window advanced, nothing is due again at once")
    }

    @Test fun aWorkerFinishingAfterTheCutoffLandsInTheNextWindow() {
        lateinit var c: LoopCounters
        var late = false
        c = LoopCounters({ now }, { cpu }, {
            // the charging lookup stalls; meanwhile a worker finishes (after the cutoff already taken)
            if (!late) { late = true; val t = Thread { c.finishRun("EmbeddingWorker", c.beginRun()) }; t.start(); t.join(3_000) }
            false
        }, 15 * 60_000L)
        now += 15 * 60_000L
        assertTrue(c.emitIfDue())
        assertEquals(1, lines.size, "the first window has no worker line")
        now += 15 * 60_000L
        assertTrue(c.emitIfDue())
        assertTrue(lines.any { it.startsWith("loops worker=EmbeddingWorker runs=1 ") }, lines.toString())
    }

    @Test fun cpuAndWallTimeAreAttributedToTheContextLabelThatHeldAndResetEachWindow() {
        val c = counters()
        c.noteContext("REST"); now += 60_000; cpu += 100
        c.noteContext("WALKING"); now += 30_000; cpu += 400
        c.noteContext("WALKING"); now += 30_000; cpu += 50
        c.noteContext("REST")
        now += 15 * 60_000L - 120_000L
        assertTrue(c.emitIfDue())
        assertTrue("loops ctx state=REST wallMs=60000 cpuMs=100" in lines, lines.toString())
        assertTrue("loops ctx state=WALKING wallMs=60000 cpuMs=450" in lines, lines.toString())
        lines.clear(); now += 15 * 60_000L; assertTrue(c.emitIfDue())
        assertTrue(lines.none { it.startsWith("loops ctx") }, "the next window starts empty: no evaluation, no line")
    }
}
