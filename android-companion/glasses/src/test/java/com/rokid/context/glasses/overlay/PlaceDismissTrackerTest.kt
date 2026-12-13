package com.rokid.context.glasses.overlay

import com.rokid.context.core.model.DismissWhy
import com.rokid.context.core.model.PlaceCardInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** D23 P2-5 + R2-5: the glasses say WHY a card left and how long it was up (monotonic), so the phone hides a place only for a quick wearer dismissal. The wearer's gesture is sent ONCE, at gesture time. */
class PlaceDismissTrackerTest {
    private var now = 1_000L
    private val t = PlaceDismissTracker { now }
    private val card = PlaceCardInfo("Charminar", "A monument.", "Wikipedia", id = "pc1")

    @Test fun aGestureDismissalIsSentAtGestureTimeAsUserWithTheShownTime() {
        t.shown(card); now += 3_000
        val c = t.userDismissed(card)!!; assertEquals(DismissWhy.USER, c.why); assertEquals(3_000L, c.shownMs); assertEquals("pc1", c.cardId)
    }

    @Test fun theGestureIsSentOnceALaterUiUpdateSendsNothingMore() {
        t.shown(card); now += 3_000; assertNotNull(t.userDismissed(card))
        now += 4_000 // the UI catches up much later: it must not re-time the dismissal
        assertNull("a second gesture on the same card sends nothing", t.userDismissed(card)); assertNull("already sent at gesture time", t.left(card))
    }

    @Test fun aGestureOnACardIsNotLostWhenAnotherCardTakesOverDirectly() {
        t.shown(card); now += 2_000
        val sent = t.userDismissed(card)!!
        val next = card.copy(id = "pc2"); t.shown(next) // direct A -> B before any UI update for A
        assertEquals(DismissWhy.USER, sent.why); assertEquals("pc1", sent.cardId); assertEquals(2_000L, sent.shownMs)
        now += 5_000; assertEquals("B is its own instance: not marked by the gesture on A", DismissWhy.WITHDRAWN, t.left(next)!!.why)
    }

    @Test fun theTwelveSecondTimeoutIsTimeoutNeverUser() {
        t.shown(card); now += 12_000
        assertEquals(DismissWhy.TIMEOUT, t.left(card)!!.why)
    }

    @Test fun aTimeoutShortenedByTheCardDeadlineIsTimeoutNotWithdrawn() {
        t.shown(card, allowedMs = 4_000L); now += 4_000 // the deadline cut the 12 s card to 4 s
        assertEquals(DismissWhy.TIMEOUT, t.left(card)!!.why)
    }

    @Test fun anObservedTimeoutEventIsTimeoutWhateverTheElapsedTime() {
        t.shown(card); now += 6_000
        assertEquals(DismissWhy.TIMEOUT, t.left(card, timedOut = true)!!.why)
    }

    @Test fun anAnswerTakingOverOrALevelChangeOrAZoneAfterFiveSecondsIsWithdrawn() {
        t.shown(card); now += 5_000
        val c = t.left(card)!!; assertEquals(DismissWhy.WITHDRAWN, c.why); assertEquals(5_000L, c.shownMs)
    }

    @Test fun aWithdrawalBeforeAShortenedLimitIsStillWithdrawn() {
        t.shown(card, allowedMs = 4_000L); now += 1_000
        assertEquals(DismissWhy.WITHDRAWN, t.left(card)!!.why)
    }

    @Test fun aGestureOnAnEarlierCardDoesNotMarkTheNextOne() {
        t.shown(card); t.userDismissed(card); t.left(card)
        val next = card.copy(id = "pc2"); t.shown(next); now += 2_000
        assertEquals(DismissWhy.WITHDRAWN, t.left(next)!!.why)
    }

    @Test fun aCardNeverSeenHasNoShownTimeAndIsWithdrawn() {
        val c = t.left(card)!!; assertEquals(DismissWhy.WITHDRAWN, c.why); assertNull(c.shownMs)
    }

    @Test fun aGestureOnACardNeverSeenIsSentAsWithdrawnWithNoTime() {
        val c = t.userDismissed(card)!!; assertEquals(DismissWhy.WITHDRAWN, c.why); assertNull(c.shownMs)
    }

    @Test fun aRepeatedDrawOfTheSameCardDoesNotRestartTheClock() {
        t.shown(card); now += 4_000; t.shown(card, allowedMs = 99L); now += 1_000
        assertEquals(5_000L, t.left(card)!!.shownMs)
    }
}
