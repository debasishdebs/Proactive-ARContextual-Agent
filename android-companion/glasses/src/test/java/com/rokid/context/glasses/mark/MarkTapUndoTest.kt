package com.rokid.context.glasses.mark

import com.rokid.context.core.model.MarkMessage
import com.rokid.context.core.model.MarkRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** v1.31 UNDO_MARK: the last mark taken on these glasses, within 5 minutes, through the same undo message as a double-tap during a listen. */
@OptIn(ExperimentalCoroutinesApi::class)
class MarkTapUndoTest {
    private class MemStore : MarkStore {
        var text: String? = null; var fail = false; var writes = 0; var failAt = -1
        override fun read() = text
        override fun write(text: String): Boolean { if (fail || writes++ == failAt) return false; this.text = text; return true }
    }
    private class Runner(val gate: CompletableDeferred<Unit>? = null) : MarkPhotoRunner {
        val discards = ArrayList<String>(); var cancelled = 0; var takes = 0; var boomDiscard = false
        override suspend fun take(markRef: String): MarkPhotoOutcome {
            takes++
            try { gate?.await() } catch (e: kotlinx.coroutines.CancellationException) { cancelled++; throw e }
            return MarkPhotoOutcome.Taken("f")
        }
        override fun discard(markRef: String) { if (boomDiscard) throw IllegalStateException("disk"); discards += markRef }
    }

    private val sent = ArrayList<MarkMessage>()
    private var linkUp = true
    private var now = 1_000_000L
    private val store = MemStore()

    private var onSend: (() -> Unit)? = null
    private var worker: (Runnable) -> Unit = { it.run() }

    private fun TestScope.rig(runner: Runner? = null): Triple<MarkTap, MarkOutbox, MarkCue> {
        val o = MarkOutbox(store, wallClock = { now }, newEpoch = { "ep" })
        val cue = MarkCue(backgroundScope)
        return Triple(MarkTap(o, cue, send = { m -> if (linkUp) { onSend?.also { onSend = null }?.invoke(); sent += m; true } else false }, enabled = { true }, wallClock = { now }, elapsed = { now }, bootCount = { 1 }, photo = runner, scope = backgroundScope, worker = { worker(it) }), o, cue)
    }
    private fun undos() = sent.filter { it.undo != null }.map { it.undo }

    @Test fun undoWithinTheWindowSendsTheSameUndoMessageAndTheCue() = runTest {
        val (t, _, cue) = rig(); t.onMark(); runCurrent(); now += 299_000
        t.onUndoLast(); runCurrent()
        assertEquals(listOf<Long?>(1L), undos()); assertEquals(MarkCue.UNDONE, cue.text.value)
    }

    @Test fun afterTheWindowItIsNothingToUndoAndNothingChanges() = runTest {
        val (t, o, cue) = rig(); t.onMark(); runCurrent(); now += 300_001; val before = o.size; val n = sent.size
        t.onUndoLast(); runCurrent()
        assertEquals(MarkCue.NOTHING_TO_UNDO, cue.text.value); assertEquals(n, sent.size); assertEquals(before, o.size)
    }

    @Test fun nothingYetShowsTheCueAndSendsNothing() = runTest {
        val (t, o, cue) = rig(); t.onUndoLast(); runCurrent()
        assertEquals(MarkCue.NOTHING_TO_UNDO, cue.text.value); assertTrue(sent.isEmpty()); assertEquals(0, o.size)
        assertTrue(MarkCue.NOTHING_TO_UNDO.length <= 14, "the corner holds 14 characters")
    }

    /** Lesson: depth 5, one mark per press, never the same twice. */
    @Test fun undoTwiceTakesThePreviousMarkThenNothing() = runTest {
        val (t, _, cue) = rig(); t.onMark(); now += 1_000; t.onTap(false); runCurrent()
        t.onUndoLast(); t.onUndoLast(); runCurrent()
        assertEquals(listOf<Long?>(2L, 1L), undos())
        t.onUndoLast(); runCurrent(); assertEquals(2, undos().size); assertEquals(MarkCue.NOTHING_TO_UNDO, cue.text.value)
    }

    @Test fun anOlderMarkOutsideTheWindowIsNotReachedByASecondPress() = runTest {
        val (t, _, _) = rig(); t.onMark(); now += 200_000; t.onMark(); now += 150_000; runCurrent()
        t.onUndoLast(); t.onUndoLast(); runCurrent()
        assertEquals(listOf<Long?>(2L), undos(), "mark 1 is 350 s old")
    }

    @Test fun onlyTheLastFiveAreReachable() = runTest {
        val (t, _, _) = rig(); repeat(7) { t.onMark(); now += 1_000 }; runCurrent()
        repeat(8) { t.onUndoLast() }; runCurrent()
        assertEquals(listOf<Long?>(7L, 6L, 5L, 4L, 3L), undos())
    }

    @Test fun aMarkUndoneByTheListenDoubleTapIsNotUndoneAgain() = runTest {
        val (t, _, cue) = rig(); t.onTap(listen = true); runCurrent(); t.onUndo(); runCurrent()
        t.onUndoLast(); runCurrent()
        assertEquals(listOf<Long?>(1L), undos()); assertEquals(MarkCue.NOTHING_TO_UNDO, cue.text.value)
    }

    @Test fun undoingAListenMarkByGestureLeavesNothingForTheDoubleTap() = runTest {
        val (t, _, _) = rig(); t.onTap(listen = true); runCurrent(); t.onUndoLast(); t.onUndo(); runCurrent()
        assertEquals(listOf<Long?>(1L), undos())
    }

    /** Lesson: a mark that came from the phone (or a voice mark of another origin) never enters the list. */
    @Test fun aPhoneMarkIsNeverUndone() = runTest {
        val (t, _, cue) = rig(Runner())
        t.onPhoneRequest(com.rokid.context.core.model.MarkPhotoRequest(ref = MarkRef.of("phone", 5)))
        runCurrent(); t.onUndoLast()
        assertTrue(sent.none { it.undo != null }); assertEquals(MarkCue.NOTHING_TO_UNDO, cue.text.value)
    }

    @Test fun anInFlightPhotoIsCancelledAndAnUndeliveredOneDiscarded() = runTest {
        val r = Runner(gate = CompletableDeferred()); val (t, _, _) = rig(r); t.onMark(); runCurrent()
        t.onUndoLast(); runCurrent()
        assertEquals(1, r.cancelled); assertEquals(listOf("ep:1"), r.discards)
    }

    /** Lesson: link down, the mark never left: it is removed from the outbox, no undo and no ghost mark later. */
    @Test fun withTheLinkDownTheQueuedMarkIsRemovedAndNeverDeliveredLater() = runTest {
        linkUp = false; val (t, o, cue) = rig(); t.onMark(); runCurrent(); assertEquals(1, o.size)
        t.onUndoLast(); runCurrent()
        assertEquals(1, o.size, "only the undo intent is queued"); assertEquals(MarkCue.UNDONE, cue.text.value)
        linkUp = true; t.flush(); runCurrent()
        assertTrue(sent.none { it.undo == null }, "no ghost mark"); assertEquals(listOf<Long?>(1L), undos())
    }

    @Test fun aMarkThatWasSentButNotAckedStillGetsAnUndoMessage() = runTest {
        val (t, o, _) = rig(); t.onMark(); runCurrent(); linkUp = false
        t.onUndoLast(); runCurrent(); linkUp = true; t.flush(); runCurrent()
        assertEquals(listOf<Long?>(1L), undos(), "the phone has mark 1, so the undo is queued and delivered later")
        assertEquals(2, o.size, "mark and undo both wait for the ack")
    }

    @Test fun aMarkSentAfterAFlushCountsAsDelivered() = runTest {
        linkUp = false; val (t, _, _) = rig(); t.onMark(); runCurrent(); linkUp = true; t.flush(); runCurrent()
        t.onUndoLast(); runCurrent()
        assertEquals(listOf<Long?>(1L), undos())
    }

    /** Process restart: the list is memory only, so a fresh MarkTap has nothing to undo (safe: nothing is undone by mistake). */
    @Test fun aRestartForgetsTheLastMark() = runTest {
        val (t, _, _) = rig(); t.onMark(); runCurrent()
        val (t2, _, cue2) = rig(); t2.onUndoLast(); runCurrent()
        assertEquals(MarkCue.NOTHING_TO_UNDO, cue2.text.value); assertEquals(1, sent.size)
    }

    @Test fun rapidRepeatedPressesUndoEachMarkOnceAndNeverMoreThanTaken() = runTest {
        val (t, _, _) = rig(); t.onMark(); t.onMark(); runCurrent()
        repeat(10) { t.onUndoLast() }; runCurrent()
        assertEquals(listOf<Long?>(2L, 1L), undos())
    }

    @Test fun undoDoesNotUseUpPhotoSlots() = runTest {
        val r = Runner(gate = CompletableDeferred()); val (t, _, _) = rig(r)
        repeat(3) { t.onMark() }; runCurrent(); t.onUndoLast(); runCurrent()
        t.onMark(); runCurrent()
        assertEquals(1, r.cancelled); assertEquals(4, r.takes, "the undone job released its slot, the fourth mark got a camera")
    }

    /** Review P2 (2): the bridge thread flushes an offline mark while Undo removes it. Failure injection: Undo starts inside the flush's send; it must wait, then see the mark as sent and queue the undo. */
    @Test fun anUndoRacingAFlushStillTellsThePhone() = runTest {
        linkUp = false; val (t, _, _) = rig(); t.onMark(); runCurrent(); linkUp = true
        var th: Thread? = null
        onSend = { th = Thread { t.onUndoLast() }.also { it.start() }; Thread.sleep(150) }
        t.flush(); th!!.join(); runCurrent()
        assertEquals(1, sent.count { it.undo == null }); assertEquals(listOf<Long?>(1L), undos(), "no ack-without-undo ghost")
    }

    /** Review P2 (3): the phone ACKs the mark while its photo is still buffered; Undo must still discard the JPEG. */
    @Test fun anAckedMarkWithABufferedPhotoIsStillDiscarded() = runTest {
        val r = Runner(); val (t, o, _) = rig(r); t.onMark(); runCurrent()
        o.onAck(com.rokid.context.core.model.MarkAck(epoch = "ep", seqs = listOf(1L))); assertEquals(0, o.size)
        t.onUndoLast(); runCurrent()
        assertEquals(listOf("ep:1"), r.discards); assertEquals(listOf<Long?>(1L), undos())
    }

    /** Review P2 (4): pc_mark refused but the photo upload may have succeeded: the mark is dropped, the undo with its seq is still queued and delivered. */
    @Test fun anUnsentMarkWithAPhotoStillQueuesTheUndoForTheSeq() = runTest {
        linkUp = false; val r = Runner(); val (t, o, _) = rig(r); t.onMark(); runCurrent()
        t.onUndoLast(); runCurrent(); linkUp = true; t.flush(); runCurrent()
        assertEquals(listOf<Long?>(1L), undos()); assertTrue(sent.none { it.undo == null }, "the mark itself never reaches the phone"); assertEquals(listOf("ep:1"), r.discards)
    }

    /** Review P2 (5): the preference commit fails: not removed, no success claim, nothing lost, and a second press retries. */
    @Test fun aFailedCommitIsNotClaimedAsUndoneAndASecondPressRetries() = runTest {
        linkUp = false; val (t, o, cue) = rig(); t.onMark(); runCurrent()
        store.fail = true; t.onUndoLast(); runCurrent()
        assertEquals(MarkCue.UNDO_FAILED, cue.text.value); assertEquals(1, o.size)
        store.fail = false; t.onUndoLast(); runCurrent()
        assertEquals(1, o.size, "the undo intent only"); assertEquals(MarkCue.UNDONE, cue.text.value)
        linkUp = true; t.flush(); runCurrent(); assertTrue(sent.none { it.undo == null })
    }

    /** Round 2 (1): the gesture handler never waits for or performs the undo; the work runs on the worker and the cue shows when it completes. */
    @Test fun theGestureReturnsAtOnceAndTheWorkRunsOnTheWorker() = runTest {
        val queued = ArrayList<Runnable>(); worker = { queued += it }
        val (t, _, cue) = rig(); t.onMark(); runCurrent()
        t.onUndoLast(); assertEquals(1, queued.size); assertTrue(undos().isEmpty()); assertTrue(cue.text.value != MarkCue.UNDONE)
        queued.single().run(); runCurrent()
        assertEquals(listOf<Long?>(1L), undos()); assertEquals(MarkCue.UNDONE, cue.text.value)
    }

    /** Round 2 (2): a failed remove must not throw the photo away first. */
    @Test fun aFailedRemoveKeepsTheBufferedPhoto() = runTest {
        linkUp = false; val r = Runner(); val (t, _, cue) = rig(r); t.onMark(); runCurrent()
        store.fail = true; t.onUndoLast(); runCurrent()
        assertEquals(MarkCue.UNDO_FAILED, cue.text.value); assertTrue(r.discards.isEmpty())
    }

    /** Round 2 (2): the undo itself cannot be stored or sent: no "mark undone", the press stays retryable. */
    @Test fun anUndoThatCannotBeStoredOrSentIsNotClaimed() = runTest {
        val (t, _, cue) = rig(); t.onMark(); runCurrent()
        linkUp = false; store.fail = true; t.onUndoLast(); runCurrent()
        assertEquals(MarkCue.UNDO_FAILED, cue.text.value)
        store.fail = false; linkUp = true; t.onUndoLast(); runCurrent()
        assertEquals(MarkCue.UNDONE, cue.text.value); assertTrue(undos().contains(1L))
    }

    /** Round 3 (1): the target is chosen on the gesture thread. Two presses then a new mark C before the worker runs: B then A, never C. */
    @Test fun twoPressesThenANewMarkUndoBThenANeverC() = runTest {
        val queued = ArrayList<Runnable>(); worker = { queued += it }
        val (t, _, _) = rig(); t.onMark(); t.onMark(); runCurrent()
        t.onUndoLast(); t.onUndoLast(); t.onMark(); runCurrent()
        queued.forEach { it.run() }; runCurrent()
        assertEquals(listOf<Long?>(2L, 1L), undos())
    }

    /** Round 3 (1): a listen-cancel and an undo gesture of the same mark send ONE undo, in either order. */
    @Test fun aListenCancelAndAGestureUndoTheSameMarkOnce() = runTest {
        val (t, _, _) = rig(); t.onTap(listen = true); runCurrent()
        t.onUndo(); t.onUndoLast(); runCurrent()
        assertEquals(listOf<Long?>(1L), undos())
    }

    @Test fun aGestureUndoThenAListenCancelOfTheSameMarkSendsOneUndo() = runTest {
        val (t, _, _) = rig(); t.onTap(listen = true); runCurrent()
        t.onUndoLast(); t.onUndo(); runCurrent()
        assertEquals(listOf<Long?>(1L), undos())
    }

    /** Round 3 (2): a press during take(), before its send is done, finds nothing: a half-made mark is never a target. */
    @Test fun anUndoDuringTheTakeBeforeItsSendFindsNothing() = runTest {
        val (t, _, cue) = rig(); onSend = { t.onUndoLast() }
        t.onMark(); runCurrent()
        assertTrue(undos().isEmpty()); assertEquals(MarkCue.NOTHING_TO_UNDO, cue.text.value)
        t.onUndoLast(); runCurrent(); assertEquals(listOf<Long?>(1L), undos(), "once complete it is undoable")
    }

    /** Round 3 (3): the intent is stored but removing the unsent mark fails: both stay consistent, the mark then the undo reach the phone, the cue says undone. */
    @Test fun aFailedRemoveAfterTheIntentStillSendsTheUndoAfterTheMark() = runTest {
        linkUp = false; val (t, _, cue) = rig(); t.onMark(); runCurrent()
        store.writes = 0; store.failAt = 1
        t.onUndoLast(); runCurrent()
        assertEquals(MarkCue.UNDONE, cue.text.value)
        linkUp = true; t.flush(); runCurrent()
        assertEquals(listOf<Long?>(null, 1L), sent.map { it.undo })
    }

    /** Round 3 (4): the photo discard throws: the task does not die silently, the cue says so and the press can be repeated. */
    @Test fun aThrowingPhotoDiscardShowsFailedAndARetryWorks() = runTest {
        val r = Runner(); val (t, _, cue) = rig(r); t.onMark(); runCurrent()
        r.boomDiscard = true; t.onUndoLast(); runCurrent()
        assertEquals(MarkCue.UNDO_FAILED, cue.text.value)
        r.boomDiscard = false; t.onUndoLast(); runCurrent()
        assertEquals(MarkCue.UNDONE, cue.text.value); assertEquals(listOf("ep:1"), r.discards)
    }

    /** Round 3 (4): after a reset a queued task does nothing. */
    @Test fun aQueuedTaskAfterStopDoesNothing() = runTest {
        val queued = ArrayList<Runnable>(); worker = { queued += it }
        val (t, _, cue) = rig(); t.onMark(); runCurrent(); t.onUndoLast(); t.stop()
        queued.single().run(); runCurrent()
        assertTrue(undos().isEmpty()); assertTrue(cue.text.value != MarkCue.UNDONE)
    }

    /** Round 3 (4): a worker that refuses the task (shut down) leaves the mark undoable and says so. */
    @Test fun aRefusingWorkerPutsTheMarkBack() = runTest {
        worker = { throw java.util.concurrent.RejectedExecutionException() }
        val (t, _, cue) = rig(); t.onMark(); runCurrent(); t.onUndoLast()
        assertEquals(MarkCue.UNDO_FAILED, cue.text.value)
        worker = { it.run() }; t.onUndoLast(); runCurrent(); assertEquals(listOf<Long?>(1L), undos())
    }
}
