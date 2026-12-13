package com.rokid.context.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.rokid.context.core.log.Level
import com.rokid.context.core.log.Line
import com.rokid.context.core.log.LogSink
import com.rokid.context.core.log.LoopCounters
import com.rokid.context.core.log.PcLog
import com.rokid.context.core.log.Route
import com.rokid.context.domain.queue.QueuePriority
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** WP-D3 (telemetry only): the per-run batch-summary line, and the idle line that must stay. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class QueueDrainBatchSummaryTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val lines = CopyOnWriteArrayList<String>()

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ctx)
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx))
        PcLog.testOnlyResetNeverCallFromProduction()
        PcLog.install(object : LogSink { override fun emit(line: Line, route: Route) { if (line.level == Level.I) { lines += line.msg } } })
        PcLog.setDiagnostic(true)
    }

    @After fun tearDown() { PcLog.testOnlyResetNeverCallFromProduction(); MemoryGraph.get(ctx).db.close(); MemoryGraph.resetForTests(null) }

    @Test fun batchSummaryLineHasOnlyNumbersAndTokens() {
        val counts = QueuePriority.entries.associateWith { 0 }.toMutableMap().also { it[QueuePriority.SUMMARIZER] = 2; it[QueuePriority.FRAME_INGEST] = 1 }
        QueueDrainSummary.log(counts, idle = false, kind = "once")
        val line = lines.single { it.startsWith("drain batch") }
        assertTrue(line, Regex("^drain batch claimed=3( [a-z_]+=[0-9]+)+ idle=false kind=once$").matches(line))
        assertEquals("drain batch claimed=3 priority_reprocess=0 explicit_write=0 read=0 summarizer=2 frame_ingest=1 retry=0 idle=false kind=once", line)
        lines.clear(); QueueDrainSummary.log(QueuePriority.entries.associateWith { 0 }, idle = true, kind = "periodic")
        assertEquals("drain batch claimed=0 priority_reprocess=0 explicit_write=0 read=0 summarizer=0 frame_ingest=0 retry=0 idle=true kind=periodic", lines.single { it.startsWith("drain batch") })
    }

    @Test fun anUntaggedPersistedRequestIsUnknownNotPeriodic() {
        assertEquals("unknown", QueueDrainSummary.kindOf(setOf("com.rokid.context.work.QueueDrainWorker", OrchestrationScheduler.TAG_QUEUE_DRAIN)))   // what an older build persisted
        assertEquals("once", QueueDrainSummary.kindOf(setOf(QueueDrainWorker.TAG_ONCE)))
        assertEquals("periodic", QueueDrainSummary.kindOf(setOf(QueueDrainWorker.TAG_PERIODIC)))
        // and the worker of such a request logs `unknown` (no tag is set by the test builder)
        runBlocking { TestListenableWorkerBuilder<QueueDrainWorker>(ctx).build().doWork() }
        assertTrue(lines.toString(), lines.any { it.startsWith("drain batch claimed=0 ") && it.endsWith(" kind=unknown") })
    }

    @Test fun newRequestsCarryAnExplicitKindTag() {
        val s = OrchestrationScheduler(ctx)
        s.enqueueQueueDrainNow(); s.scheduleQueueDrain()
        val infos = androidx.work.WorkManager.getInstance(ctx).getWorkInfosByTag(OrchestrationScheduler.TAG_QUEUE_DRAIN).get()
        assertEquals(2, infos.size)
        assertEquals(setOf("once", "periodic"), infos.map { QueueDrainSummary.kindOf(it.tags) }.toSet())
    }

    @Test fun idleRunStillLogsIdleLine() {
        val r = runBlocking { TestListenableWorkerBuilder<QueueDrainWorker>(ctx).build().doWork() }
        assertEquals(androidx.work.ListenableWorker.Result.success(), r)
        assertTrue(lines.toString(), "queue drain idle" in lines)
        assertTrue(lines.toString(), lines.any { it.startsWith("drain batch claimed=0 ") && " idle=true " in it })
    }

    @Test fun workerOnlyProcessEmitsFromARealWorkerHook() {
        // A fresh fake-clock instance (not the process-wide default); no hub: only the worker's own finish offers the line.
        val saved = LoopCounters.shared
        var now = 0L
        LoopCounters.install(LoopCounters({ now }, { 0 }, { null }, 1_000L))
        try {
            now = 1_000L                                                    // the window elapses during the run
            runBlocking { TestListenableWorkerBuilder<QueueDrainWorker>(ctx).build().doWork() }
            assertTrue(lines.toString(), lines.any { it.startsWith("loops frames=0 ") && " qdrain=1 qdrainIdle=1 " in it })
            assertTrue(lines.toString(), lines.any { it.startsWith("loops worker=QueueDrainWorker runs=1 ") })
        } finally { LoopCounters.install(saved) }
    }
}
