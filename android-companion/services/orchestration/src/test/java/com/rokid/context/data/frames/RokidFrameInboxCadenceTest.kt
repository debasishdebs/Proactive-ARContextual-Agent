package com.rokid.context.data.frames

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** WP-D6: the receipt reconciliation and the orphan sweeps run at start, on a cadence, and after a failed ingest; not on every drain. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class RokidFrameInboxCadenceTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val now = 1_793_000_000_000L
    private val inbox get() = RokidFrameInbox.inboxDir(ctx)
    private val archive get() = RokidFrameInbox.archiveDir(ctx)
    private val interval = RokidFrameInbox.FULL_RECONCILE_INTERVAL_MS

    @Before fun setUp() {
        DirSync.testOverride = DirSync { true }
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx))
        RokidFrameInbox.forgetFullPassForTest()
        inbox.deleteRecursively(); archive.deleteRecursively()
        inbox.mkdirs(); archive.mkdirs()
    }
    @After fun tearDown() { DirSync.testOverride = null; MemoryGraph.get(ctx).db.close(); MemoryGraph.resetForTests(null) }

    private suspend fun rows() = MemoryGraph.get(ctx).db.frameDao().count()

    private fun meta(wire: String) = ReceiptMeta(wireFrameId = wire, capturedAtMs = now - 1000).toJson()

    /** A v2 receipt whose both halves sit in [dir] (inbox: a new arrival; archive: what a crash after the archive rename leaves). */
    private fun receipt(dir: File, wire: String, prefix: String = "") {
        val stem = prefix + ReceiptNames.stem(now - 5_000, wire)
        File(dir, stem + ReceiptNames.JPG).apply { writeBytes(byteArrayOf(1, 2, 3)); setLastModified(now - 1_000) }
        File(dir, stem + ReceiptNames.SIDECAR).writeBytes(meta(wire))
    }

    @Test fun aCommitAfterTheFirstPassParsesNoReceiptNames() = runBlocking {
        receipt(inbox, "w1")
        assertEquals(1, RokidFrameInbox.ingestPending(ctx, nowMs = { now }))
        val before = ReceiptScan.parsedNames.get()
        receipt(inbox, "w2")
        assertEquals(1, RokidFrameInbox.ingestPending(ctx, nowMs = { now + 1_000 }))
        assertEquals("the second commit scanned nothing", before, ReceiptScan.parsedNames.get())
        assertEquals(2, rows())
    }

    @Test fun theFirstPassScansAndAFullPassAfterTheIntervalScansAgain() = runBlocking {
        receipt(archive, "a1", prefix = "${now}_")
        RokidFrameInbox.ingestPending(ctx, nowMs = { now })
        val afterFirst = ReceiptScan.parsedNames.get()
        assertTrue(afterFirst > 0)
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + interval + 1 })
        assertTrue(ReceiptScan.parsedNames.get() > afterFirst)
    }

    @Test fun aFullPassStillCatchesAReceiptTheFastDrainsMissed() = runBlocking {
        RokidFrameInbox.ingestPending(ctx, nowMs = { now })          // first pass: nothing there
        receipt(archive, "m1", prefix = "${now}_")                    // a receipt only a reconcile would find (no row, both halves archived)
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + 1_000 })  // fast drain: does not look
        assertEquals(0, rows())
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + interval + 1 })
        assertEquals(1, rows())
    }

    @Test fun aProcessRestartReconcilesAtOnce() = runBlocking {
        RokidFrameInbox.ingestPending(ctx, nowMs = { now })
        receipt(archive, "r1", prefix = "${now}_")
        RokidFrameInbox.forgetFullPassForTest()
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + 1_000 })
        assertEquals(1, rows())
    }

    @Test fun aFailedIngestMakesTheNextDrainAFullPass() = runBlocking {
        RokidFrameInbox.ingestPending(ctx, nowMs = { now })
        File(inbox, "rokid_1_a.jpg").writeBytes(byteArrayOf(1, 2))
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + 1_000 }) { _, _, _ -> throw IllegalStateException("db") }
        receipt(archive, "f1", prefix = "${now}_")
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + 2_000 })  // far inside the interval, but the failure left a full pass due
        assertEquals(2, rows())                                       // the retried legacy file and the reconciled receipt
    }

    @Test fun orphanPartsAreSweptOnTheSameCadence() = runBlocking {
        RokidFrameInbox.ingestPending(ctx, nowMs = { now })
        val part = File(inbox, "rokid_1_a.jpg.part").apply { writeBytes(byteArrayOf(1)); setLastModified(now - 600_000) }
        val temp = File(archive, ".imp-old").apply { writeBytes(byteArrayOf(1)); setLastModified(now - 7_200_000) }
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + 1_000 })
        assertTrue("fast drain leaves them", part.exists() && temp.exists())
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + interval + 1 })
        assertFalse(part.exists())
        assertFalse(temp.exists())
    }

    private fun bareArchivedJpeg(wire: String) {
        val stem = "${now}_" + ReceiptNames.stem(now - 5_000, wire)
        File(archive, stem + ReceiptNames.JPG).apply { writeBytes(byteArrayOf(1, 2, 3)); setLastModified(now - 1_000) }
    }
    private val day = 24L * 3_600_000L

    @Test fun aPassThatLeftRecoverableWorkStaysDue() = runBlocking {
        RokidFrameInbox.ingestPending(ctx, nowMs = { now })
        receipt(archive, "s1", prefix = "${now}_")
        // the interval is up, but the directory sync fails: the commit is deferred (SYNC_FAILED), so the pass is not done
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + interval + 1 }, dirSync = DirSync { false })
        assertEquals(0, rows())
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + interval + 2_000 })   // well inside a fresh interval, still due
        assertEquals(1, rows())
    }

    @Test fun aHeldLostSidecarIsStillSettledAfterTheScanWindowWhenTheDefaultsWriteFailedAt24h56m() = runBlocking {
        bareArchivedJpeg("l1")
        RokidFrameInbox.ingestPending(ctx, nowMs = { now })                             // held (not yet 24 h)
        val t1 = now - 5_000 + day + 56 * 60_000L                                         // 24 h 56 m after receipt
        RokidFrameInbox.ingestPending(ctx, nowMs = { t1 }, dirSync = DirSync { false })  // defaults sidecar written but not synced: unsettled
        assertEquals(0, rows())
        val t2 = now - 5_000 + day + 61 * 60_000L                                         // 25 h 01 m: past the scan window
        RokidFrameInbox.ingestPending(ctx, nowMs = { t2 })
        assertEquals(1, rows())
    }

    @Test fun aHoldBeyondTheWindowSurvivesADrainGap() = runBlocking {
        bareArchivedJpeg("l2")
        RokidFrameInbox.ingestPending(ctx, nowMs = { now })                             // held and remembered
        RokidFrameInbox.ingestPending(ctx, nowMs = { now - 5_000 + day + 2 * 3_600_000L })  // first drain after a 26 h gap
        assertEquals(1, rows())
    }

    @Test fun aResendThatRepairsTheArchiveRequestsAFullPass() = runBlocking {
        RokidFrameInbox.ingestPending(ctx, nowMs = { now })
        receipt(archive, "q1", prefix = "${now}_")
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + 1_000 })
        assertEquals(0, rows())
        RokidFrameInbox.requestFullPass(archive)
        RokidFrameInbox.ingestPending(ctx, nowMs = { now + 2_000 })
        assertEquals(1, rows())
    }
}
