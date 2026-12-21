package com.rokid.context.glasses.mark

import com.rokid.context.core.model.MarkPhotoReason
import com.rokid.context.core.model.MarkPhotoRequest
import com.rokid.context.core.model.MarkPhotoResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** v1.27 C6: a wearer MARK and a phone request must never both take "the last free slot": the check and the reservation are one step. */
class MarkTapSlotsTest {
    private class MemStore : MarkStore { var text: String? = null; override fun read() = text; override fun write(text: String): Boolean { this.text = text; return true } }

    /** Risk: two entry points racing for the free slot start more than three photo jobs (the camera is held by too many). */
    @Test fun racingEntryPointsNeverExceedThreeJobs() {
        repeat(40) { round ->
            val started = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val runner = object : MarkPhotoRunner {
                override suspend fun take(markRef: String): MarkPhotoOutcome { started.incrementAndGet(); gate.await(); return MarkPhotoOutcome.Taken("f") }
                override fun discard(markRef: String) = Unit
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val reports = CopyOnWriteArrayList<MarkPhotoResult>()
            val wall = 5_000_000L + round
            val tap = MarkTap(MarkOutbox(MemStore(), wallClock = { wall }, newEpoch = { "ep" }), MarkCue(scope), send = { true }, enabled = { true }, wallClock = { wall }, elapsed = { 1 }, bootCount = { 1 },
                photo = runner, scope = scope, sendPhotoResult = { reports += it; true })
            val callers = 8
            val barrier = CyclicBarrier(callers)
            val threads = (0 until callers).map { i ->
                thread { barrier.await(); if (i % 2 == 0) tap.onMark() else tap.onPhoneRequest(MarkPhotoRequest(ref = "phone:${wall + i}", atMs = wall, sessionStartMs = 1)) }
            }
            threads.forEach { it.join() }
            val deadline = System.currentTimeMillis() + 2_000
            while (reports.size < callers - 3 && System.currentTimeMillis() < deadline) Thread.sleep(5)
            assertTrue(started.get() <= 3, "round $round: ${started.get()} photo jobs ran at once")
            assertEquals(callers - 3, reports.count { it.reason == MarkPhotoReason.CAMERA_BUSY }, "round $round: the rest are told camera_busy")
            gate.complete(Unit); scope.cancel()
        }
    }

    /** Risk: a slot leaks when a job is cancelled before it ever starts (undo), and the camera is then "busy" for ever. */
    @Test fun aFinishedOrUndoneJobFreesItsSlot() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runner = object : MarkPhotoRunner {
            override suspend fun take(markRef: String): MarkPhotoOutcome = MarkPhotoOutcome.Taken("f")
            override fun discard(markRef: String) = Unit
        }
        val reports = CopyOnWriteArrayList<MarkPhotoResult>()
        val tap = MarkTap(MarkOutbox(MemStore(), wallClock = { 5L }, newEpoch = { "ep" }), MarkCue(scope), send = { true }, enabled = { true }, wallClock = { 5L }, elapsed = { 1 }, bootCount = { 1 },
            photo = runner, scope = scope, sendPhotoResult = { reports += it; true })
        repeat(10) { tap.onMark(); Thread.sleep(30) } // far more than three, one after another
        assertTrue(reports.isEmpty(), "no job was ever refused as busy: $reports")
        scope.cancel()
    }
}
