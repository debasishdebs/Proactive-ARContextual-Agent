package com.rokid.context.work.frames.place

import com.rokid.context.memory.forget.ForgetListeners
import com.rokid.context.memory.place.PlaceEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private val DEMO = PlaceEntity("wd:Q9", null, "Demo", "monument", 17.36, 78.47, 50, "Demo is a monument. It is old.", "wikipedia:en", "page:1", 1_700_000_000_000L, false, false, 0, 100)

/** D23 P2-6 / P2-7: the 3 h hide is recorded only with dedupe v2 on, and a Forget or Delete all clears EVERY repeat state through the committed deletion listeners. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaceRepeatStateForgetTest {
    private val port get() = PlaceGraph.port
    private val flight get() = PlaceSamplers.flight

    @Before fun setUp() { PlaceGraph.registerListeners(); reset() }
    @After fun tearDown() { reset() }
    private fun reset() { port.clear(); port.forgetDismissals(); flight.forgetRepeatState() }

    private fun quickDismiss(frame: String, v2: Boolean = true) {
        port.publish(PlaceCards.photo(DEMO, frame))
        assertTrue(PlaceGraph.dismissFromGlasses(port.card.value!!.cardId, hide = true, dedupeV2On = v2))
    }

    private fun seedRepeatState(frame: String) {
        flight.noteCard(DEMO.id, PlaceFlight.CardAt(17.36, 78.47, 1_000L, frame))
        flight.visits.begin(listOf(PinVisits.Spot(DEMO.id, 17.36, 78.47, 50)), 1_000L, frameId = frame)
        flight.lastAttempt = PlaceFlight.Attempt(17.36, 78.47, 1_000L)
    }

    @Test fun aDismissalMadeWithDedupeV2OffIsNeverRecorded() {
        quickDismiss("f1", v2 = false); assertFalse(port.hiddenNow(DEMO.id))
        quickDismiss("f2", v2 = true); assertTrue(port.hiddenNow(DEMO.id))
    }

    @Test fun deleteAllClearsTheDismissalsTheLastCardsTheVisitsAndTheAttemptThroughTheListener() = runTest {
        quickDismiss("f1"); seedRepeatState("f1")
        assertTrue(port.hiddenNow(DEMO.id)); assertNotNull(flight.cardAt(DEMO.id)); assertTrue(flight.visits.has(listOf(DEMO.id), 2_000L))
        ForgetListeners.deleteAll()
        assertFalse(port.hiddenNow(DEMO.id)); assertNull(flight.cardAt(DEMO.id)); assertFalse(flight.visits.has(listOf(DEMO.id), 2_000L)); assertNull(flight.lastAttempt)
    }

    @Test fun aRangeForgetClearsEveryRepeatStateToo() = runTest {
        quickDismiss("f1"); seedRepeatState("f1")
        ForgetListeners.rangeForgotten(0L, 10_000L, emptyList())
        assertFalse(port.hiddenNow(DEMO.id)); assertNull(flight.cardAt(DEMO.id)); assertFalse(flight.visits.has(listOf(DEMO.id), 2_000L))
    }

    @Test fun aFrameForgetClearsOnlyTheRepeatStateOfThatFrame() = runTest {
        quickDismiss("f1"); seedRepeatState("f1")
        val other = DEMO.copy(id = "wd:Q8")
        flight.noteCard(other.id, PlaceFlight.CardAt(17.36, 78.47, 1_000L, "f2")); flight.visits.begin(listOf(PinVisits.Spot(other.id, 17.36, 78.47, 50)), 1_000L, frameId = "f2")
        ForgetListeners.framesForgotten(listOf("f1"))
        assertFalse(port.hiddenNow(DEMO.id)); assertNull(flight.cardAt(DEMO.id)); assertFalse(flight.visits.has(listOf(DEMO.id), 2_000L))
        assertNotNull("another frame's state stays", flight.cardAt(other.id)); assertTrue(flight.visits.has(listOf(other.id), 2_000L))
    }

    @Test fun anAttemptThatStartedBeforeTheDeleteAllCannotRestoreStateAfterIt() = runTest {
        val e = port.epoch()
        ForgetListeners.deleteAll() // the wipe lands while the attempt is still working
        var noted = false
        val shown = port.publishIfId(PlaceCards.photo(DEMO, "f1"), e) { flight.noteCard(DEMO.id, PlaceFlight.CardAt(17.36, 78.47, 1_000L, "f1")); noted = true }
        assertNull(shown); assertFalse("the repeat-state update is fenced with the publication", noted); assertNull(flight.cardAt(DEMO.id))
        val ok = port.publishIfId(PlaceCards.photo(DEMO, "f2"), port.epoch()) { flight.noteCard(DEMO.id, PlaceFlight.CardAt(17.36, 78.47, 1_000L, "f2")); noted = true }
        assertEquals("pc", ok?.take(2)); assertTrue(noted); assertEquals(1, if (flight.cardAt(DEMO.id) != null) 1 else 0)
    }
}
