package com.rokid.context.data.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.domain.queue.QueuePriority
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** WP-D5b: finished rows older than 3 days are pruned (hourly, never in a claim); live and recent rows stay. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class QueueRuntimeStorePruneTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val file get() = File(ctx.filesDir, "queue_runtime.log")
    private val day = 24L * 3_600_000L
    private val now = 1_800_000_000_000L
    @Before fun setUp() { QueueRuntimeStore.clearAll(ctx); QueueRuntimeStore.resetPruneGateForTest(); AppConfigStore.setPipelineEnabled(ctx, true) }
    @After fun tearDown() = QueueRuntimeStore.clearAll(ctx)

    private fun add(ageMs: Long, state: String, queue: QueuePriority = QueuePriority.EXPLICIT_WRITE): String {
        val r = QueueRuntimeStore.enqueue(ctx, queue, QueuePayloads.explicitWrite("t", "en", manual = true), "p", ttlHours = 1, enqueueAtEpochMs = now - ageMs)
        when (state) {
            QueueRuntimeStore.STATE_SUCCEEDED -> QueueRuntimeStore.markSucceeded(ctx, r.id)
            QueueRuntimeStore.STATE_FAILED -> QueueRuntimeStore.markFailed(ctx, r.id, "boom")
        }
        return r.id
    }

    private fun ids() = QueueRuntimeStore.recent(ctx, 100).map { it.id }.toSet()

    @Test fun dropsOldTerminalRowsAndKeepsLiveAndRecentOnes() {
        val oldDone = add(5 * day, QueueRuntimeStore.STATE_SUCCEEDED)
        val oldFailed = add(4 * day, QueueRuntimeStore.STATE_FAILED)
        val recentDone = add(1 * day, QueueRuntimeStore.STATE_SUCCEEDED)
        val oldLive = add(5 * day, QueueRuntimeStore.STATE_ENQUEUED)   // not terminal until normalised: must survive pruning
        assertEquals(2, QueueRuntimeStore.pruneTerminal(ctx, now, force = true))
        assertEquals(setOf(recentDone, oldLive), ids())
        assertTrue(!ids().contains(oldDone) && !ids().contains(oldFailed))
    }

    @Test fun claimOrderIsUnchangedByPruning() {
        add(5 * day, QueueRuntimeStore.STATE_SUCCEEDED)
        val a = add(100, QueueRuntimeStore.STATE_ENQUEUED)
        val b = add(50, QueueRuntimeStore.STATE_ENQUEUED)
        QueueRuntimeStore.pruneTerminal(ctx, now, force = true)
        assertEquals(a, QueueRuntimeStore.claimNextReady(ctx, now)?.id)
        assertEquals(b, QueueRuntimeStore.claimNextReady(ctx, now)?.id)
        assertNull(QueueRuntimeStore.claimNextReady(ctx, now))
    }

    @Test fun claimNeverPrunes() {
        val old = add(5 * day, QueueRuntimeStore.STATE_SUCCEEDED)
        add(10, QueueRuntimeStore.STATE_ENQUEUED)
        assertNotNull(QueueRuntimeStore.claimNextReady(ctx, now))
        assertTrue(ids().contains(old))
    }

    @Test fun pruneRunsAtMostOncePerHourUnlessForced() {
        QueueRuntimeStore.pruneTerminal(ctx, now, force = true, elapsedMs = 1_000L)
        val old = add(5 * day, QueueRuntimeStore.STATE_SUCCEEDED)
        // a wall clock that jumped a day ahead does not open the gate: only elapsed time does
        assertEquals(0, QueueRuntimeStore.pruneTerminal(ctx, now + day, elapsedMs = 60_000L))
        assertTrue(ids().contains(old))
        assertEquals(1, QueueRuntimeStore.pruneTerminal(ctx, now, elapsedMs = 1_000L + 3_700_000L))
    }

    @Test fun snapshotRunsTheMaintenanceAndAnOutcomeForAPrunedRowIsANoOp() {
        val old = add(5 * day, QueueRuntimeStore.STATE_SUCCEEDED)
        val live = add(10, QueueRuntimeStore.STATE_ENQUEUED)
        QueueRuntimeStore.snapshot(ctx, now)
        assertEquals(setOf(live), ids())
        QueueRuntimeStore.markSucceeded(ctx, old)               // late outcome for a pruned id: nothing to revive
        assertEquals(setOf(live), ids())
    }

    @Test fun anElapsedClockThatWentBackwardsNeverBlocksThePass() {
        val old = add(5 * day, QueueRuntimeStore.STATE_SUCCEEDED)
        QueueRuntimeStore.pruneTerminal(ctx, now, force = true, elapsedMs = 1L)   // stamps elapsed 1
        add(5 * day + 1, QueueRuntimeStore.STATE_SUCCEEDED)
        // a stamp from the far past (elapsed went backwards, e.g. a new boot) never blocks
        assertEquals(1, QueueRuntimeStore.pruneTerminal(ctx, now, elapsedMs = 0L))
        assertTrue(!ids().contains(old))
    }

    @Test fun recentStillListsTheNewestRowsAfterPruning() {
        repeat(5) { add(day / 2 + it, QueueRuntimeStore.STATE_SUCCEEDED) }
        QueueRuntimeStore.pruneTerminal(ctx, now, force = true)
        assertEquals(3, QueueRuntimeStore.recent(ctx, 3).size)
    }

    @Test fun deleteAllStillWipesEverything() {
        add(5 * day, QueueRuntimeStore.STATE_SUCCEEDED)
        add(10, QueueRuntimeStore.STATE_ENQUEUED)
        QueueRuntimeStore.clearAll(ctx)
        assertTrue(!file.exists())
    }

    @Test fun anUnchangedFileIsNotRewritten() {
        add(10, QueueRuntimeStore.STATE_ENQUEUED)
        file.setLastModified(1_000_000L)
        QueueRuntimeStore.pruneTerminal(ctx, now, force = true)
        assertEquals(1_000_000L, file.lastModified())
    }

    @Test fun aFailedPruneWriteNeverThrowsFromSnapshotAndBacksOffTheGate() {
        val oldDone = add(5 * day, QueueRuntimeStore.STATE_SUCCEEDED)
        val live = add(0L, QueueRuntimeStore.STATE_ENQUEUED)
        val stage = File(ctx.noBackupFilesDir, "queue_runtime.stage")
        stage.mkdirs(); File(stage, "blocker").writeText("x")      // the staging write cannot open: a low-space style failure
        try {
            val snap = QueueRuntimeStore.snapshot(ctx, now)               // must not throw
            assertEquals(1, snap.pendingByQueue[QueuePriority.EXPLICIT_WRITE])
            assertNotNull(QueueRuntimeStore.pruneGateForTest())          // backed off, so every heartbeat does not retry the write
            assertEquals(setOf(oldDone, live), ids())                     // nothing was lost
        } finally { File(stage, "blocker").delete(); stage.delete() }
        assertEquals(0, QueueRuntimeStore.pruneTerminal(ctx, now))        // still inside the back-off hour
        assertEquals(1, QueueRuntimeStore.pruneTerminal(ctx, now, force = true))
    }

    /** Codex P3: a failing snapshot repair (a torn line) is not retried on every heartbeat; it is retried once the monotonic hour has passed. */
    @Test fun aFailedSnapshotRepairBacksOffForAnHourOfElapsedTime() {
        val live = add(0L, QueueRuntimeStore.STATE_ENQUEUED)
        QueueRuntimeStore.pruneTerminal(ctx, now, elapsedMs = 0L)         // the prune gate is now closed for the hour: only the repair back-off is under test
        file.appendText("{torn")                                          // an unreadable last line: the snapshot wants to repair the file
        val stage = File(ctx.noBackupFilesDir, "queue_runtime.stage")
        stage.mkdirs(); File(stage, "blocker").writeText("x")
        val hour = 60L * 60L * 1000L
        try { QueueRuntimeStore.snapshot(ctx, now, elapsedMs = 1_000L) } finally { File(stage, "blocker").delete(); stage.delete() }
        assertTrue("the repair failed: the file is still damaged", file.readText().contains("{torn"))
        val stamp = file.lastModified(); file.setLastModified(1_000_000L)
        QueueRuntimeStore.snapshot(ctx, now, elapsedMs = hour - 1)   // staging works again, but the back-off still holds
        assertTrue("no retry inside the hour", file.readText().contains("{torn")); assertEquals(1_000_000L, file.lastModified())
        QueueRuntimeStore.snapshot(ctx, now, elapsedMs = 1_000L + hour)       // the hour has passed
        assertTrue("repaired after the boundary", !file.readText().contains("{torn"))
        assertEquals(setOf(live), ids()); assertTrue(stamp > 0)
    }
}
