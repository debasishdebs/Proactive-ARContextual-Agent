package com.rokid.context.glasses.hud

import com.rokid.context.core.hud.Swipe
import com.rokid.context.core.model.Gesture
import com.rokid.context.core.model.GestureAction
import com.rokid.context.core.model.GestureDefaults
import com.rokid.context.core.model.Overlay
import kotlin.test.Test
import kotlin.test.assertEquals

/** v1.27: MARK is an ordinary assignable action. The router is untouched, so the default table must be exactly today's and a MARK mapping must route like any other mapping. */
class MarkGestureRoutingTest {
    private val defaults = GestureDefaults.map
    private val fwd = PadInput.Swiped(Swipe(forward = true, long = false))

    /** Risk: the default map or its routing drifts (OFF must be today's behaviour). */
    @Test fun defaultTableIsUnchanged() {
        assertEquals(mapOf(Gesture.TAP to GestureAction.ASK, Gesture.DOUBLE_TAP to GestureAction.PAUSE_RESUME, Gesture.SWIPE_FORWARD to GestureAction.NEXT_PAGE, Gesture.SWIPE_BACK to GestureAction.PREV_PAGE), defaults)
        assertEquals(Routed.Mapped(GestureAction.ASK), InputRouter.route(PadInput.Tapped, null, defaults))
        assertEquals(Routed.Mapped(GestureAction.PAUSE_RESUME), InputRouter.route(PadInput.DoubleTapped, null, defaults))
        assertEquals(Routed.ExitGate, InputRouter.route(PadInput.DoubleTapped, null, defaults, gate = true))
        assertEquals(Routed.Mapped(GestureAction.NEXT_PAGE), InputRouter.route(fwd, null, defaults))
        assertEquals(Routed.FinishListening, InputRouter.route(PadInput.Tapped, null, defaults, recording = true))
        assertEquals(Routed.CancelListening, InputRouter.route(PadInput.DoubleTapped, null, defaults, recording = true))
    }

    /** Risk: a MARK mapping does not reach the mark path (tap, swipe; Double-tap is fixed, see below). */
    @Test fun markOnEachGestureRoutesToMark() {
        assertEquals(Routed.Mapped(GestureAction.MARK), InputRouter.route(PadInput.Tapped, null, defaults + (Gesture.TAP to GestureAction.MARK)))
        assertEquals(Routed.Mapped(GestureAction.MARK), InputRouter.route(fwd, null, defaults + (Gesture.SWIPE_FORWARD to GestureAction.MARK)))
    }

    /** Risk: a MARK on Double-tap (an old map) removes the exit gate. It is ignored: Double-tap stays Pause / resume and the gate stays armed. */
    @Test fun markOnDoubleTapIsIgnoredAndTheExitGateStays() {
        assertEquals(Routed.ExitGate, InputRouter.route(PadInput.DoubleTapped, null, defaults + (Gesture.DOUBLE_TAP to GestureAction.MARK), gate = true))
        assertEquals(Routed.Mapped(GestureAction.PAUSE_RESUME), InputRouter.route(PadInput.DoubleTapped, null, defaults + (Gesture.DOUBLE_TAP to GestureAction.MARK)))
    }

    /** Risk: the while-listening rules change (tap sends, double-tap cancels, whatever the map says). */
    @Test fun listeningRulesAreUnchangedWithMarkMapped() {
        val m = defaults + (Gesture.TAP to GestureAction.MARK) + (Gesture.DOUBLE_TAP to GestureAction.MARK)
        assertEquals(Routed.FinishListening, InputRouter.route(PadInput.Tapped, Overlay.Listening(""), m, recording = true))
        assertEquals(Routed.CancelListening, InputRouter.route(PadInput.DoubleTapped, Overlay.Listening(""), m, recording = true))
    }

    private val longFwd = PadInput.Swiped(Swipe(forward = true, long = true))
    private val longBack = PadInput.Swiped(Swipe(forward = false, long = true))

    /** Risk: with the default map a long swipe changes (it must still be the short swipe's action with long = true, for both directions). */
    @Test fun longSwipesWithoutAnEntryBehaveAsToday() {
        assertEquals(Routed.Mapped(GestureAction.NEXT_PAGE, long = true), InputRouter.route(longFwd, null, defaults))
        assertEquals(Routed.Mapped(GestureAction.PREV_PAGE, long = true), InputRouter.route(longBack, null, defaults))
        val remapped = defaults + (Gesture.SWIPE_FORWARD to GestureAction.MARK)
        assertEquals(Routed.Mapped(GestureAction.MARK, long = true), InputRouter.route(longFwd, null, remapped), "follows the short swipe")
    }

    /** Risk: an explicit long entry is ignored, or leaks to the short swipe. */
    @Test fun anExplicitLongEntryIsUsedForLongSwipesOnly() {
        val m = defaults + (Gesture.SWIPE_FORWARD_LONG to GestureAction.MARK) + (Gesture.SWIPE_BACK_LONG to GestureAction.ASK)
        assertEquals(Routed.Mapped(GestureAction.MARK, long = true), InputRouter.route(longFwd, null, m))
        assertEquals(Routed.Mapped(GestureAction.ASK, long = true), InputRouter.route(longBack, null, m))
        assertEquals(Routed.Mapped(GestureAction.NEXT_PAGE), InputRouter.route(fwd, null, m), "short swipe unchanged")
    }

    /** Risk: NONE (unassigned) does something. */
    @Test fun noneLeavesTheInputIgnored() {
        val m = defaults + (Gesture.SWIPE_FORWARD_LONG to GestureAction.NONE) + (Gesture.TAP to GestureAction.NONE)
        assertEquals(Routed.Mapped(GestureAction.NONE, long = true), InputRouter.route(longFwd, null, m))
        assertEquals(Routed.Mapped(GestureAction.NONE), InputRouter.route(PadInput.Tapped, null, m))
    }
}
