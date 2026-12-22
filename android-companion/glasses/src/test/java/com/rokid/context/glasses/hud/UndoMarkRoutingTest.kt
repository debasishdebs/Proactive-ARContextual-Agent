package com.rokid.context.glasses.hud

import com.rokid.context.core.hud.Swipe
import com.rokid.context.core.model.Gesture
import com.rokid.context.core.model.GestureAction
import com.rokid.context.core.model.GestureDefaults
import kotlin.test.Test
import kotlin.test.assertEquals

/** v1.31: UNDO_MARK routes like any assigned action; the default table and Double-tap are untouched. */
class UndoMarkRoutingTest {
    private val longBack = PadInput.Swiped(Swipe(forward = false, long = true))
    private val longFwd = PadInput.Swiped(Swipe(forward = true, long = true))

    @Test fun aLongSwipeOnUndoMarkRoutesToIt() {
        val m = GestureDefaults.map + (Gesture.SWIPE_FORWARD_LONG to GestureAction.MARK) + (Gesture.SWIPE_BACK_LONG to GestureAction.UNDO_MARK)
        assertEquals(Routed.Mapped(GestureAction.UNDO_MARK, long = true), InputRouter.route(longBack, null, m))
        assertEquals(Routed.Mapped(GestureAction.MARK, long = true), InputRouter.route(longFwd, null, m))
    }

    @Test fun doubleTapCannotBeUndoMarkAndDefaultsStay() {
        assertEquals(Routed.Mapped(GestureAction.PAUSE_RESUME), InputRouter.route(PadInput.DoubleTapped, null, GestureDefaults.map + (Gesture.DOUBLE_TAP to GestureAction.UNDO_MARK)))
        assertEquals(Routed.Mapped(GestureAction.PREV_PAGE, long = true), InputRouter.route(longBack, null, GestureDefaults.map), "a long swipe still follows its short swipe by default")
        assertEquals(Routed.Mapped(GestureAction.ASK), InputRouter.route(PadInput.Tapped, null, GestureDefaults.map))
    }

    /** Codex P1: a received Tap = Undo mapping is ignored (Tap keeps Ask), in either settings field. */
    @Test fun tapUndoMarkFromTheWireIsIgnored() {
        val s = com.rokid.context.core.model.HudSettings(gesturesV2 = mapOf("TAP" to "UNDO_MARK"))
        assertEquals(Routed.Mapped(GestureAction.ASK), InputRouter.route(PadInput.Tapped, null, s.gestureMap()))
    }
}
