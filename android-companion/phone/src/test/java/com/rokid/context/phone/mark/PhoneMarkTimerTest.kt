package com.rokid.context.phone.mark

import com.rokid.context.core.model.MarkPhotoReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** v1.27 "Mark in N s": the countdown, the cancel paths, the time of the mark, the link-down choice and the gates, on a fake clock (virtual time = wall time). */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneMarkTimerTest {
    private class Rig(scope: TestScope, var reason: String? = null, var fail: Boolean = false) {
        val marks = ArrayList<Pair<Long, String?>>()
        val timer = PhoneMarkTimer(
            scope = scope.backgroundScope,
            wallClock = { 1_000_000L + scope.testScheduler.currentTime },
            photoReason = { reason },
            record = { at, r, _ -> if (fail) error("db"); marks += at to r },
        )
    }

    /** Risk: it ticks wrong or fires twice / early. */
    @Test fun countsDownAndFiresOnceAtZero() = runTest {
        val r = Rig(this)
        assertTrue(r.timer.start(3)); runCurrent()
        assertEquals(PhoneMarkState.Counting(3, null), r.timer.state.value)
        advanceTimeBy(1_001); assertEquals(PhoneMarkState.Counting(2, null), r.timer.state.value)
        advanceTimeBy(1_000); assertEquals(PhoneMarkState.Counting(1, null), r.timer.state.value)
        assertTrue(r.marks.isEmpty())
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, r.marks.size)
        assertEquals(PhoneMarkState.Done(PhoneMarkResult.Marked(null), null), r.timer.state.value)
        advanceTimeBy(10_000); assertEquals("once", 1, r.marks.size)
    }

    /** Risk: the mark is stamped with the press instead of zero. */
    @Test fun theMarkTimeIsTheTimeAtZero() = runTest {
        val r = Rig(this)
        r.timer.start(5); runCurrent()
        advanceTimeBy(5_001); runCurrent()
        assertEquals(1_000_000L + 5_000L, r.marks.single().first)
    }

    /** Risk: "Now" waits, or skips the gates. */
    @Test fun nowMarksAtOnceThroughTheGates() = runTest {
        val r = Rig(this, reason = MarkPhotoReason.PAUSE_ZONE)
        r.timer.start(0); runCurrent()
        assertEquals(listOf(1_000_000L to MarkPhotoReason.PAUSE_ZONE), r.marks)
    }

    /** Risk: a cancelled countdown still marks or asks for a photo later. */
    @Test fun cancelBeforeZeroMarksNothing() = runTest {
        val r = Rig(this)
        r.timer.start(5); runCurrent(); advanceTimeBy(2_000)
        r.timer.cancel()
        assertEquals(PhoneMarkState.Idle, r.timer.state.value)
        advanceTimeBy(20_000); runCurrent()
        assertTrue(r.marks.isEmpty())
    }

    /** Risk: the app in the background (past 2 s) leaves a surprise mark; a rotation (back inside 2 s) must keep the countdown. */
    @Test fun backgroundForMoreThanTwoSecondsCancelsButARotationDoesNot() = runTest {
        val r = Rig(this)
        r.timer.start(5); runCurrent()
        r.timer.onBackground(); advanceTimeBy(1_500); r.timer.onForeground() // a rotation
        advanceTimeBy(1_000)
        assertTrue(r.timer.state.value is PhoneMarkState.Counting)
        r.timer.onBackground(); advanceTimeBy(2_100); runCurrent()
        assertEquals(PhoneMarkState.Idle, r.timer.state.value)
        advanceTimeBy(20_000); assertTrue(r.marks.isEmpty())
    }

    /** Risk: a screen-off leaves a surprise mark. */
    @Test fun screenOffCancels() = runTest {
        val r = Rig(this)
        r.timer.start(3); runCurrent(); r.timer.onScreenOff()
        advanceTimeBy(10_000); assertTrue(r.marks.isEmpty()); assertEquals(PhoneMarkState.Idle, r.timer.state.value)
    }

    /** Risk: a double press starts two countdowns and so two marks. */
    @Test fun aSecondStartWhileCountingIsRefused() = runTest {
        val r = Rig(this)
        assertTrue(r.timer.start(5, "a")); assertFalse(r.timer.start(5, "b")); assertFalse(r.timer.start(0, "c"))
        advanceTimeBy(5_001); runCurrent()
        assertEquals(1, r.marks.size)
        assertEquals("a", (r.timer.state.value as PhoneMarkState.Done).purpose)
    }

    /** Risk: a finished result blocks the next mark. */
    @Test fun anotherCountdownCanStartAfterTheResult() = runTest {
        val r = Rig(this)
        r.timer.start(0); runCurrent()
        assertTrue(r.timer.start(0)); runCurrent()
        assertEquals(2, r.marks.size)
    }

    /** Risk: the link is down and the mark is lost or a photo is queued for later. */
    @Test fun linkDownOffersChoicesAndQueuesNothing() = runTest {
        val r = Rig(this, reason = MarkPhotoReason.GLASSES_NOT_CONNECTED)
        r.timer.start(3); advanceTimeBy(3_001); runCurrent()
        assertEquals(PhoneMarkState.LinkDown(1_000_000L + 3_000L, null), r.timer.state.value)
        advanceTimeBy(60_000); assertTrue("nothing saved while it waits", r.marks.isEmpty())
        r.reason = null // the link comes back: still no surprise photo
        r.timer.markAnyway(); runCurrent()
        assertEquals(listOf(1_000_000L + 3_000L to MarkPhotoReason.GLASSES_NOT_CONNECTED), r.marks)
    }

    @Test fun linkDownThenCancelMarksNothing() = runTest {
        val r = Rig(this, reason = MarkPhotoReason.GLASSES_NOT_CONNECTED)
        r.timer.start(0); runCurrent()
        assertTrue(r.timer.state.value is PhoneMarkState.LinkDown)
        r.timer.cancel(); runCurrent()
        assertEquals(PhoneMarkState.Idle, r.timer.state.value); assertTrue(r.marks.isEmpty())
        r.timer.markAnyway(); runCurrent(); assertTrue(r.marks.isEmpty())
    }

    @Test fun linkDownThenBackgroundCancels() = runTest {
        val r = Rig(this, reason = MarkPhotoReason.GLASSES_NOT_CONNECTED)
        r.timer.start(0); runCurrent(); r.timer.onBackground(); advanceTimeBy(2_100)
        assertEquals(PhoneMarkState.Idle, r.timer.state.value)
    }

    /** Risk: a gate refusal fails silently or still asks for a photo: each reason is kept with the mark and worded plainly. */
    @Test fun everyGateRefusalSavesWithItsReasonAndSaysWhy() = runTest {
        for ((reason, words) in listOf(
            MarkPhotoReason.GLASSES_NOT_WORN to "the glasses are not worn",
            MarkPhotoReason.CAMERA_BUSY to "the camera is busy",
            MarkPhotoReason.NO_PHOTO_SUPPORT to "these glasses cannot take a photo for a mark",
        )) {
            val r = Rig(this, reason = reason)
            r.timer.start(0); runCurrent()
            assertEquals(reason, r.marks.single().second)
            assertEquals(reason, "Marked, no photo: $words.", PhoneMarkText.done((r.timer.state.value as PhoneMarkState.Done).result))
        }
        assertEquals(PhoneMarkText.MARKED_ASKING, PhoneMarkText.done(PhoneMarkResult.Marked(null)))
        // a zone pause reads like any other pause (plain, same words)
        val z = Rig(this, reason = MarkPhotoReason.PAUSE_ZONE); z.timer.start(0); runCurrent()
        assertEquals(PhoneMarkText.PAUSED, PhoneMarkText.done((z.timer.state.value as PhoneMarkState.Done).result))
    }

    @Test fun aSaveThatFailsSaysSo() = runTest {
        val r = Rig(this, fail = true)
        r.timer.start(0); runCurrent()
        assertEquals(PhoneMarkResult.Failed, (r.timer.state.value as PhoneMarkState.Done).result)
        assertEquals("Couldn't mark this moment. Try again.", PhoneMarkText.done(PhoneMarkResult.Failed))
    }

    /** Risk: the production gate order (a pause zone comes before the link and wear decision). */
    @Test fun aPauseZoneOutranksTheRecordersDecision() {
        assertEquals(MarkPhotoReason.PAUSE_ZONE, PhoneMarkText.decide(true, false, null))
        assertEquals(MarkPhotoReason.PAUSE_ZONE, PhoneMarkText.decide(true, false, MarkPhotoReason.GLASSES_NOT_CONNECTED))
        assertEquals(MarkPhotoReason.GLASSES_NOT_WORN, PhoneMarkText.decide(false, false, MarkPhotoReason.GLASSES_NOT_WORN))
        assertEquals(null, PhoneMarkText.decide(false, false, null))
    }

    /** Risk: a crazy delay from a reusing screen. */
    @Test fun theDelayIsClamped() = runTest {
        val r = Rig(this)
        r.timer.start(999); runCurrent()
        assertEquals(PhoneMarkState.Counting(PhoneMarkTimer.MAX_DELAY_SECONDS, null), r.timer.state.value)
    }

    /** C1 risk: capture paused by the owner (manual pause or quiet hours, not a zone) and a countdown still asks the glasses for a photo. */
    @Test fun aPausedCaptureMarksWithoutAPhotoAndSaysSo() = runTest {
        assertEquals(MarkPhotoReason.PAUSE_ZONE, PhoneMarkText.decide(zone = true, paused = true, recorderDecision = null))
        assertEquals(MarkPhotoReason.CAPTURE_PAUSED, PhoneMarkText.decide(zone = false, paused = true, recorderDecision = null))
        assertEquals("a pause beats a worn glasses decision", MarkPhotoReason.CAPTURE_PAUSED, PhoneMarkText.decide(false, true, MarkPhotoReason.GLASSES_NOT_WORN))
        assertEquals(null, PhoneMarkText.decide(false, false, null))
        val r = Rig(this, reason = PhoneMarkText.decide(false, true, null))
        r.timer.start(3); runCurrent(); advanceTimeBy(3_001); runCurrent()
        assertEquals(listOf(1_000_000L + 3_000L to MarkPhotoReason.CAPTURE_PAUSED), r.marks)
        assertEquals("Capture is paused: marked without a photo.", PhoneMarkText.done((r.timer.state.value as PhoneMarkState.Done).result))
        assertEquals(PhoneMarkText.PAUSED, PhoneMarkText.done(PhoneMarkResult.Marked(MarkPhotoReason.PAUSE_ZONE)))
    }

    private fun TestScope.timerWith(photoState: (suspend (Long) -> String?)?, gates: MutableList<String?> = ArrayList(), recorderDelayMs: Long = 0, onSaving: () -> Unit = {}, gateNow: () -> String? = { null }) = PhoneMarkTimer(
        scope = backgroundScope, wallClock = { 1_000_000L + testScheduler.currentTime }, photoReason = { null },
        record = { _, _, gate -> onSaving(); kotlinx.coroutines.delay(recorderDelayMs); gates += gate() }, // the delay = waiting for the recorder lock; the gate is asked after it, like the recorder does
        photoState = photoState, gateNow = gateNow,
    )

    /** C4 risk: zero reached, the save waits on the recorder lock, the screen goes off, and the photo request goes out afterwards. */
    @Test fun screenOffWhileTheSaveWaitsStopsThePhotoRequest() = runTest {
        val gates = ArrayList<String?>()
        val t = timerWith(null, gates, recorderDelayMs = 2_000)
        t.start(3); runCurrent(); advanceTimeBy(3_001); runCurrent()
        assertTrue(t.state.value is PhoneMarkState.Saving)
        t.onScreenOff(); advanceTimeBy(2_100); runCurrent()
        assertEquals("the recorder was told not to ask", listOf<String?>(MarkPhotoReason.CANCELLED), gates)
        assertEquals(PhoneMarkState.Done(PhoneMarkResult.Marked(MarkPhotoReason.CANCELLED), null), t.state.value)
    }

    /** C4 control: the screen stays on, the gate lets the request go. */
    @Test fun withTheScreenOnTheGateAllowsThePhotoRequest() = runTest {
        val gates = ArrayList<String?>()
        val t = timerWith(null, gates, recorderDelayMs = 500)
        t.start(0); runCurrent(); advanceTimeBy(600); runCurrent()
        assertEquals(listOf<String?>(null), gates)
    }

    /** D1 risk: a pause, quiet hours or a screen lock that begins WHILE the save is suspended still lets the photo request go. */
    @Test fun aGateThatFailsDuringTheSuspendedSaveStopsTheRequestButKeepsTheMark() = runTest {
        for (token in listOf(MarkPhotoReason.CANCELLED, MarkPhotoReason.CAPTURE_PAUSED, MarkPhotoReason.PAUSE_ZONE)) {
            var now: String? = null
            val gates = ArrayList<String?>()
            val t = timerWith(null, gates, recorderDelayMs = 2_000, gateNow = { now })
            t.start(0); runCurrent(); advanceTimeBy(500)
            now = token // begins during the write
            advanceTimeBy(2_000); runCurrent()
            assertEquals(listOf<String?>(token), gates)
            assertEquals(PhoneMarkState.Done(PhoneMarkResult.Marked(token), null), t.state.value)
        }
    }

    /** D3 risk: a stalled Room read keeps the card on "Asking the glasses" past the deadline. */
    @Test fun aStalledPhotoReadStillEndsInNoAnswerAtTheDeadline() = runTest {
        val t = timerWith({ kotlinx.coroutines.awaitCancellation() })
        t.start(0); runCurrent(); advanceTimeBy(9_000); runCurrent()
        assertEquals(PhoneMarkResult.Marked(null, PhotoFollow.WAITING), (t.state.value as PhoneMarkState.Done).result)
        advanceTimeBy(1_100); runCurrent()
        assertEquals(PhoneMarkResult.Marked(null, PhotoFollow.NO_ANSWER), (t.state.value as PhoneMarkState.Done).result)
    }

    /** C7 risk: the glasses answer the photo request (or do not) and Home says "Asking the glasses" forever. */
    @Test fun theCardEndsInTheFinalPhotoState() = runTest {
        suspend fun outcome(state: suspend (Long) -> String?): PhoneMarkState {
            val t = timerWith(state); t.start(0); runCurrent(); advanceTimeBy(12_000); runCurrent(); return t.state.value
        }
        assertEquals(PhoneMarkResult.Marked(null, PhotoFollow.TAKEN), (outcome { MarkPhotoReason.OK } as PhoneMarkState.Done).result)
        assertEquals(PhoneMarkResult.Marked(MarkPhotoReason.HEAT), (outcome { MarkPhotoReason.HEAT } as PhoneMarkState.Done).result)
        assertEquals(PhoneMarkResult.Marked(MarkPhotoReason.CAMERA_BUSY), (outcome { MarkPhotoReason.CAMERA_BUSY } as PhoneMarkState.Done).result)
        assertEquals(PhoneMarkResult.Marked(MarkPhotoReason.GLASSES_NOT_CONNECTED), (outcome { MarkPhotoReason.GLASSES_NOT_CONNECTED } as PhoneMarkState.Done).result)
        assertEquals("no report in time", PhoneMarkResult.Marked(null, PhotoFollow.NO_ANSWER), (outcome { MarkPhotoReason.PENDING } as PhoneMarkState.Done).result)
        assertEquals("an unreadable state is also no answer", PhoneMarkResult.Marked(null, PhotoFollow.NO_ANSWER), (outcome { error("db") } as PhoneMarkState.Done).result)
        assertEquals("Marked. Photo taken.", PhoneMarkText.done(PhoneMarkResult.Marked(null, PhotoFollow.TAKEN)))
        assertEquals("Marked. No answer from the glasses about the photo.", PhoneMarkText.done(PhoneMarkResult.Marked(null, PhotoFollow.NO_ANSWER)))
        assertEquals("Marked, no photo: the glasses were too warm.", PhoneMarkText.done(PhoneMarkResult.Marked(MarkPhotoReason.HEAT)))
    }

    /** C7: a late answer arrives after the wait began; and a dismissed card is not brought back. */
    @Test fun aLateAnswerUpdatesTheCardButADismissedCardStaysDismissed() = runTest {
        var s: String? = MarkPhotoReason.PENDING
        val t = timerWith({ s })
        t.start(0); runCurrent(); advanceTimeBy(2_000)
        assertEquals(PhoneMarkResult.Marked(null), (t.state.value as PhoneMarkState.Done).result)
        s = MarkPhotoReason.OK; advanceTimeBy(1_000); runCurrent()
        assertEquals(PhoneMarkResult.Marked(null, PhotoFollow.TAKEN), (t.state.value as PhoneMarkState.Done).result)
        val u = timerWith({ MarkPhotoReason.PENDING })
        u.start(0); runCurrent(); u.dismiss(); advanceTimeBy(12_000); runCurrent()
        assertEquals(PhoneMarkState.Idle, u.state.value)
    }
}
