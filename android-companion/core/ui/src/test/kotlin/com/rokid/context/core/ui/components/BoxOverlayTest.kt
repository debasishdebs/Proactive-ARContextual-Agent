package com.rokid.context.core.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BoxOverlayTest {
    private val box = BoxFraction(0.25f, 0.25f, 0.5f, 0.5f)
    private fun assertRect(l: Float, t: Float, r: Float, b: Float, got: PxRect?) { val g = got!!; assertEquals(l, g.left, 0.01f); assertEquals(t, g.top, 0.01f); assertEquals(r, g.right, 0.01f); assertEquals(b, g.bottom, 0.01f) }

    @Test fun aPhotoThatFillsTheViewMapsTheFractionsStraight() {
        assertRect(100f, 50f, 300f, 150f, BoxOverlay.rect(box, 400, 200, 400f, 200f, FitMode.FIT))
        assertRect(100f, 50f, 300f, 150f, BoxOverlay.rect(box, 400, 200, 400f, 200f, FitMode.CROP))
    }

    @Test fun fitLetterboxesAWidePhotoInASquare() {
        // 400x200 into 100x100: scale 0.25, the photo is 100x50 centred (25 px bars above and below)
        assertRect(25f, 25f + 12.5f, 75f, 25f + 37.5f, BoxOverlay.rect(box, 400, 200, 100f, 100f, FitMode.FIT))
    }

    @Test fun fitPillarboxesATallPhotoInASquare() {
        // 200x400 into 100x100: scale 0.25, the photo is 50x100 centred (25 px bars left and right)
        assertRect(25f + 12.5f, 25f, 25f + 37.5f, 75f, BoxOverlay.rect(box, 200, 400, 100f, 100f, FitMode.FIT))
    }

    @Test fun fitClipsABoxPastThePhotoEdgeToTheView() {
        // a box spilling past the photo's right edge is clipped to the view, never drawn into extra space
        assertRect(75f, 25f, 100f, 75f, BoxOverlay.rect(BoxFraction(0.75f, 0f, 0.5f, 1f), 400, 200, 100f, 100f, FitMode.FIT))
    }

    @Test fun cropFillsASquareFromAWidePhotoAndShiftsTheBoxByTheCutSides() {
        // scale 0.5: the photo is 200x100 centred in 100x100, 50 px cut off each side; the box (x 100..300, y 50..150 px of the photo) lands at x 100*0.5-50 .. 300*0.5-50
        assertRect(0f, 25f, 100f, 75f, BoxOverlay.rect(box, 400, 200, 100f, 100f, FitMode.CROP).also { })
    }

    @Test fun cropFromATallPhotoCutsTopAndBottom() {
        // 200x400 into 100x100: scale 0.5, the photo is 100x200, 50 px cut above and below; the box y 100..300 px -> 50-50 .. 150-50
        assertRect(25f, 0f, 75f, 100f, BoxOverlay.rect(box, 200, 400, 100f, 100f, FitMode.CROP))
    }

    @Test fun aBoxCutAwayByCropIsClippedOrNull() {
        val edge = BoxFraction(0f, 0.4f, 0.1f, 0.2f)   // a face at the far left of a wide photo
        assertNull(BoxOverlay.rect(edge, 400, 200, 100f, 100f, FitMode.CROP))
        val partly = BoxFraction(0.2f, 0.4f, 0.2f, 0.2f)   // x 80..160 px of 400: 40..80 after scale, minus the 50 cut = -10..30 -> clipped to 0..30
        assertRect(0f, 40f, 30f, 60f, BoxOverlay.rect(partly, 400, 200, 100f, 100f, FitMode.CROP))
    }

    @Test fun degenerateSizesGiveNothing() {
        assertNull(BoxOverlay.rect(box, 0, 100, 100f, 100f, FitMode.FIT)); assertNull(BoxOverlay.rect(box, 100, 100, 0f, 100f, FitMode.FIT))
    }
}
