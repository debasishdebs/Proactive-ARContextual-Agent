package com.rokid.context.data.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.domain.queue.QueuePriority
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** 7 Dec 2026 profile: snapshot() (a read) rewrote the whole queue file, one open per row. These tests pin the cheap behaviour. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class QueueRuntimeStoreWriteTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val file get() = File(ctx.filesDir, "queue_runtime.log")
    @Before fun setUp() { QueueRuntimeStore.clearAll(ctx); AppConfigStore.setPipelineEnabled(ctx, true) }
    @After fun tearDown() = QueueRuntimeStore.clearAll(ctx)

    private fun enqueue(n: Int) = repeat(n) {
        QueueRuntimeStore.enqueue(ctx, QueuePriority.EXPLICIT_WRITE, QueuePayloads.explicitWrite("x$it", "en", manual = true), personaSnapshot = "p", ttlHours = 1)
    }

    @Test fun snapshotOfUnchangedQueueDoesNotTouchTheFile() {
        enqueue(5)
        file.setLastModified(1_000_000L)
        val before = file.readText()
        QueueRuntimeStore.snapshot(ctx)
        assertEquals(1_000_000L, file.lastModified())
        assertEquals(before, file.readText())
    }

    @Test fun snapshotThatExpiresARowRewritesAndKeepsEveryRow() {
        enqueue(3)
        QueueRuntimeStore.snapshot(ctx, nowEpochMs = System.currentTimeMillis() + 2 * 3_600_000L)
        val rows = QueueRuntimeStore.recent(ctx, 10)
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.state == QueueRuntimeStore.STATE_EXPIRED })
    }

    @Test fun writeAllKeepsTheRowFormatAndLeavesNoOtherFile() {
        enqueue(4)
        QueueRuntimeStore.snapshot(ctx, nowEpochMs = System.currentTimeMillis() + 2 * 3_600_000L)
        assertEquals(listOf("queue_runtime.log"), ctx.filesDir.listFiles().orEmpty().map { it.name }.filter { it.startsWith("queue_runtime") })
        val lines = file.readLines()
        assertEquals(4, lines.size)
        assertTrue(lines.all { it.split("\t").size == 11 })
    }

    @Test fun theStagedCopyLivesOnlyInTheNoBackupDirAndIsGoneAfterAWrite() {
        enqueue(3)
        QueueRuntimeStore.snapshot(ctx, nowEpochMs = System.currentTimeMillis() + 2 * 3_600_000L)   // forces one rewrite
        assertEquals(emptyList<String>(), ctx.noBackupFilesDir.listFiles().orEmpty().map { it.name }.filter { it.startsWith("queue_runtime") })
        assertEquals(emptyList<String>(), ctx.filesDir.listFiles().orEmpty().map { it.name }.filter { it.startsWith("queue_runtime") && it != "queue_runtime.log" })
        assertEquals(3, file.readLines().size)
    }

    @Test fun deleteAllRemovesAnOrphanedStagedCopy() {
        enqueue(2)
        val orphan = File(ctx.noBackupFilesDir, "queue_runtime.stage").also { it.parentFile?.mkdirs(); it.writeText("orphan fact text\n") }
        QueueRuntimeStore.clearAll(ctx)
        assertFalse(orphan.exists())
        assertFalse(file.exists())
    }

    @Test fun anOrphanedStagedCopyIsOverwrittenByTheNextRewrite() {
        enqueue(2)
        File(ctx.noBackupFilesDir, "queue_runtime.stage").also { it.parentFile?.mkdirs(); it.writeText("stale\n") }
        QueueRuntimeStore.snapshot(ctx, nowEpochMs = System.currentTimeMillis() + 2 * 3_600_000L)
        assertEquals(2, file.readLines().size)
        assertFalse(File(ctx.noBackupFilesDir, "queue_runtime.stage").exists())
    }

    @Test fun aTornLastLineIsRepairedSoTheNextEnqueueIsNotSwallowed() {
        enqueue(2)
        file.appendText("summarizer-torn\tSUMMARIZER\tENQ")          // killed mid-append: no newline, unreadable
        QueueRuntimeStore.snapshot(ctx)                                // a read still repairs the file
        assertTrue(file.readText().endsWith("\n"))
        assertEquals(2, file.readLines().size)
        enqueue(1)
        assertEquals(3, QueueRuntimeStore.recent(ctx, 10).size)
    }

    @Test fun anEnqueueAfterATornTailIsStillReadable() {
        enqueue(1)
        file.appendText("summarizer-torn\tSUMMARIZER\tENQ")          // a killed write left an unterminated tail
        enqueue(1)                                                     // must not be joined onto the torn text
        assertEquals(2, QueueRuntimeStore.recent(ctx, 10).size)
    }

    @Test fun anUnreadableMiddleLineIsDroppedByTheRepairAndTheRestSurvives() {
        enqueue(2)
        val lines = file.readLines()
        file.writeText(lines[0] + "\nnot a row\n" + lines[1] + "\n")
        QueueRuntimeStore.snapshot(ctx)
        assertEquals(2, file.readLines().size)
    }

    @Test fun idleClaimDoesNotRewriteTheFile() {
        enqueue(2)
        QueueRuntimeStore.claim(ctx); QueueRuntimeStore.claim(ctx)        // both rows RUNNING: nothing left to claim
        file.setLastModified(3_000_000L)
        assertEquals(null, QueueRuntimeStore.claim(ctx))
        assertEquals(3_000_000L, file.lastModified())
    }

    @Test fun largeFileSnapshotKeepsAllRowsInOrder() {
        enqueue(300)
        val before = file.readLines()
        QueueRuntimeStore.snapshot(ctx)
        assertEquals(before, file.readLines())
        assertEquals(300, QueueRuntimeStore.recent(ctx, 1000).size)
    }

    @Test fun anOrphanedStageIsRemovedAtStartupAndTheLiveQueueIsUntouched() {
        enqueue(2)
        val orphan = File(ctx.noBackupFilesDir, "queue_runtime.stage").also { it.parentFile?.mkdirs(); it.writeText("orphan fact text\n") }
        val before = file.readText()
        assertTrue(QueueRuntimeStore.removeOrphanedStage(ctx))
        assertFalse(orphan.exists())
        assertEquals(before, file.readText())
        assertFalse("nothing to remove the second time", QueueRuntimeStore.removeOrphanedStage(ctx))
    }
}
