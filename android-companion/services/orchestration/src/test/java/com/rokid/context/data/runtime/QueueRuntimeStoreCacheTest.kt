package com.rokid.context.data.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.domain.queue.QueuePriority
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * 9 Dec 2026 profile (frames flowing): 91 % of the phone app's CPU was `Hub.broadcast -> queueDepth -> snapshot -> readStored -> parse`: the whole queue file (5,526 rows) was parsed on every broadcast. These tests pin
 * the cache: the file is parsed once while it stays as this store left it, every write path keeps the cache coherent, and a change from outside is noticed.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class QueueRuntimeStoreCacheTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val file get() = File(ctx.filesDir, "queue_runtime.log")
    @Before fun setUp() { QueueRuntimeStore.clearAll(ctx); AppConfigStore.setPipelineEnabled(ctx, true); QueueRuntimeStore.resetParsedCacheForTest() }
    @After fun tearDown() { QueueRuntimeStore.clearAll(ctx); QueueRuntimeStore.resetParsedCacheForTest() }

    private fun enqueue(n: Int) = repeat(n) {
        QueueRuntimeStore.enqueue(ctx, QueuePriority.EXPLICIT_WRITE, QueuePayloads.explicitWrite("x$it", "en", manual = true), personaSnapshot = "p", ttlHours = 1)
    }

    @Test fun repeatedSnapshotsParseTheFileOnce() {
        enqueue(5)
        repeat(6) { assertEquals(5, QueueRuntimeStore.snapshot(ctx).totalPending) }
        assertEquals("one parse for six broadcasts", 1, QueueRuntimeStore.parseCountForTest)
    }

    @Test fun anEnqueueExtendsAValidCacheWithoutAnotherParse() {
        enqueue(3)
        assertEquals(3, QueueRuntimeStore.snapshot(ctx).totalPending)
        val parses = QueueRuntimeStore.parseCountForTest
        enqueue(2)
        assertEquals(5, QueueRuntimeStore.snapshot(ctx).totalPending)
        assertEquals("the new rows were added to the cached list", parses, QueueRuntimeStore.parseCountForTest)
    }

    @Test fun claimsAndOutcomesKeepTheCountsRight() {
        enqueue(3)
        assertEquals(3, QueueRuntimeStore.snapshot(ctx).totalPending)
        val job = QueueRuntimeStore.claimNextReady(ctx)
        assertNotNull(job)
        val running = QueueRuntimeStore.snapshot(ctx)
        assertEquals(1, running.runningByQueue.getValue(QueuePriority.EXPLICIT_WRITE)); assertEquals(3, running.totalPending) // pending counts enqueued + running
        QueueRuntimeStore.markSucceeded(ctx, job!!.id)
        val done = QueueRuntimeStore.snapshot(ctx)
        assertEquals(2, done.totalPending); assertEquals(0, done.runningByQueue.getValue(QueuePriority.EXPLICIT_WRITE))
        QueueRuntimeStore.markFailed(ctx, QueueRuntimeStore.claimNextReady(ctx)!!.id, "boom")
        assertEquals(1, QueueRuntimeStore.snapshot(ctx).failedByQueue.getValue(QueuePriority.EXPLICIT_WRITE))
    }

    @Test fun deleteAllEmptiesTheCache() {
        enqueue(4)
        assertEquals(4, QueueRuntimeStore.snapshot(ctx).totalPending)
        QueueRuntimeStore.clearAll(ctx)
        assertEquals(0, QueueRuntimeStore.snapshot(ctx).totalPending)
        assertTrue(QueueRuntimeStore.recent(ctx, 10).isEmpty())
    }

    @Test fun aChangeFromOutsideIsNoticed() {
        enqueue(2)
        assertEquals(2, QueueRuntimeStore.snapshot(ctx).totalPending)
        val parses = QueueRuntimeStore.parseCountForTest
        val text = file.readText()
        file.writeText(text + text.lines().first { it.isNotBlank() }.replace("explicit_write-", "explicit_write-X") + "\n") // a third row, appended by someone else
        file.setLastModified(file.lastModified() + 5_000L)
        assertEquals(3, QueueRuntimeStore.snapshot(ctx).totalPending)
        assertTrue("the outside change forced a re-parse", QueueRuntimeStore.parseCountForTest > parses)
    }

    @Test fun aTornLastLineIsNotCachedAsClean() {
        enqueue(2)
        file.appendText("not-a-valid-row-without-newline")
        file.setLastModified(file.lastModified() + 5_000L)
        assertEquals(2, QueueRuntimeStore.snapshot(ctx).totalPending) // the unreadable line is skipped and repaired
        enqueue(1)
        assertEquals(3, QueueRuntimeStore.snapshot(ctx).totalPending)
        assertTrue(file.readText().endsWith("\n"))
    }

    /** The rewrites of a claim and of its outcomes keep the cache warm: no parse after the first. */
    @Test fun warmClaimsAndOutcomesNeverParseAgain() {
        enqueue(4)
        QueueRuntimeStore.snapshot(ctx)
        val parses = QueueRuntimeStore.parseCountForTest
        val a = QueueRuntimeStore.claimNextReady(ctx)!!
        QueueRuntimeStore.markSucceeded(ctx, a.id)
        val b = QueueRuntimeStore.claimNextReady(ctx)!!
        QueueRuntimeStore.markFailed(ctx, b.id, "boom")
        QueueRuntimeStore.snapshot(ctx)
        assertEquals("claims, outcomes and snapshots reused the rows written by the previous write", parses, QueueRuntimeStore.parseCountForTest)
        val warm = QueueRuntimeStore.recent(ctx, 10).map { it.id to it.state }.sortedBy { it.first }
        QueueRuntimeStore.invalidateParsedForTest()
        val cold = QueueRuntimeStore.recent(ctx, 10).map { it.id to it.state }.sortedBy { it.first }
        assertEquals("the warm rows equal what a cold parse of the file gives", cold, warm)
    }

    /** Length alone, or modified time alone, is enough to notice an outside change. */
    @Test fun aLengthOnlyOrAnMtimeOnlyChangeForcesAReparse() {
        enqueue(2)
        QueueRuntimeStore.snapshot(ctx)
        var parses = QueueRuntimeStore.parseCountForTest
        val mtime = file.lastModified()
        file.setLastModified(mtime + 7_000L)
        QueueRuntimeStore.snapshot(ctx)
        assertTrue("an mtime-only change re-parsed", QueueRuntimeStore.parseCountForTest > parses)
        parses = QueueRuntimeStore.parseCountForTest
        val text = file.readText(); val keep = file.lastModified()
        file.writeText(text + "\n")        // one more byte (a blank line), then the old mtime back
        file.setLastModified(keep)
        QueueRuntimeStore.snapshot(ctx)
        assertTrue("a length-only change re-parsed", QueueRuntimeStore.parseCountForTest > parses)
    }

    /** A warm cache followed by a torn tail: the append ends the torn line first and the rows on disk are exactly the readable ones plus the new row. */
    @Test fun aWarmCacheOverATornTailIsRepairedExactly() {
        enqueue(2)
        QueueRuntimeStore.snapshot(ctx)
        file.appendText("torn-without-newline")
        file.setLastModified(file.lastModified() + 5_000L)
        enqueue(1)
        val onDisk = file.readLines().filter { it.isNotBlank() }
        assertEquals("two rows, the torn text on its own line, and the new row", 4, onDisk.size)
        assertEquals(3, QueueRuntimeStore.snapshot(ctx).totalPending)
        assertTrue(file.readText().endsWith("\n"))
    }
}
