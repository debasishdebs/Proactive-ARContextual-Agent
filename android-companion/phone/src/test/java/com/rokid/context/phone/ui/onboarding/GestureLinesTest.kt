package com.rokid.context.phone.ui.onboarding

import com.rokid.context.core.model.Gesture
import com.rokid.context.core.model.GestureAction
import com.rokid.context.core.model.GestureDefaults
import org.junit.Test
import org.junit.Assert.assertEquals

/** v1.27: the onboarding gesture lines follow the map; the defaults read exactly as before. */
class GestureLinesTest {
    @Test fun defaultsReadAsBefore() {
        assertEquals(listOf("Tap — Ask", "Double-tap — Pause / resume", "Swipe — Next / previous page", "Long-press — Hi Rokid (reserved)"), gestureLines())
    }

    @Test fun aRemappedMapIsShown() {
        val m = GestureDefaults.map + (Gesture.TAP to GestureAction.MARK) + (Gesture.DOUBLE_TAP to GestureAction.ASK) + (Gesture.SWIPE_BACK to GestureAction.NONE)
        assertEquals(listOf("Tap — Mark a moment", "Double-tap — Ask", "Swipe forward — Next page", "Long-press — Hi Rokid (reserved)"), gestureLines(m))
    }
}
