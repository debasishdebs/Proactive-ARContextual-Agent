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
            record = { at, r -> if (fail) error("db"); marks += at to r },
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
            MarkPhotoReason.PAUSE_ZONE to "photos are not allowed in a pause zone",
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
    }

    @Test fun aSaveThatFailsSaysSo() = runTest {
        val r = Rig(this, fail = true)
        r.timer.start(0); runCurrent()
        assertEquals(PhoneMarkResult.Failed, (r.timer.state.value as PhoneMarkState.Done).result)
        assertEquals("Couldn't mark this moment. Try again.", PhoneMarkText.done(PhoneMarkResult.Failed))
    }

    /** Risk: the production gate order (a pause zone comes before the link and wear decision). */
    @Test fun aPauseZoneOutranksTheRecordersDecision() {
        assertEquals(MarkPhotoReason.PAUSE_ZONE, PhoneMarkText.decide(true, null))
        assertEquals(MarkPhotoReason.PAUSE_ZONE, PhoneMarkText.decide(true, MarkPhotoReason.GLASSES_NOT_CONNECTED))
        assertEquals(MarkPhotoReason.GLASSES_NOT_WORN, PhoneMarkText.decide(false, MarkPhotoReason.GLASSES_NOT_WORN))
        assertEquals(null, PhoneMarkText.decide(false, null))
    }

    /** Risk: a crazy delay from a reusing screen. */
    @Test fun theDelayIsClamped() = runTest {
        val r = Rig(this)
        r.timer.start(999); runCurrent()
        assertEquals(PhoneMarkState.Counting(PhoneMarkTimer.MAX_DELAY_SECONDS, null), r.timer.state.value)
    }
}
