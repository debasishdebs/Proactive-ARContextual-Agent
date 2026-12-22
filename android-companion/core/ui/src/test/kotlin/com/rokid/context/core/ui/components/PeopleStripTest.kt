package com.rokid.context.core.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeopleStripTest {
    private fun box(x: Float, kind: BoxKind, label: String, y: Float = 0.2f, w: Float = 0.1f, h: Float = 0.1f) = LabelledBox(BoxFraction(x, y, w, h), label, kind)

    @Test fun namedFacesComeFirstLeftToRightThenUnnamedLeftToRightAndVehiclesAreLeftOut() {
        val out = PeopleStrip.faces(listOf(box(0.7f, BoxKind.UNNAMED, ""), box(0.5f, BoxKind.CONFIDENT, "Ravi"), box(0.1f, BoxKind.UNNAMED, ""), box(0.9f, BoxKind.POSSIBLE, "Possibly Asha"), box(0.0f, BoxKind.VEHICLE, "Car")))
        assertEquals(listOf("Ravi", "Possibly Asha", "", ""), out.map { it.label })
        assertEquals(listOf(0.5f, 0.9f, 0.1f, 0.7f), out.map { it.box.x })
    }

    @Test fun captionsFollowTheKind() {
        assertEquals("Ravi", PeopleStrip.caption(box(0f, BoxKind.CONFIDENT, "Ravi")))
        assertEquals("Possibly Ravi", PeopleStrip.caption(box(0f, BoxKind.POSSIBLE, "Possibly Ravi")))
        assertEquals("Unnamed", PeopleStrip.caption(box(0f, BoxKind.UNNAMED, "")))
        assertEquals("Add name", PeopleStrip.caption(box(0f, BoxKind.UNNAMED, ""), actionsAvailable = true))
        assertEquals("Ravi", PeopleStrip.caption(box(0f, BoxKind.CONFIDENT, "Ravi"), actionsAvailable = true))
    }

    @Test fun thePlusBadgeShowsOnlyOnAnUnnamedFaceWhenAnActionIsWired() {
        val unnamed = box(0f, BoxKind.UNNAMED, ""); val named = box(0f, BoxKind.CONFIDENT, "Ravi")
        assertEquals(listOf(false, false, true, false), listOf(PeopleStrip.showsBadge(unnamed, false), PeopleStrip.showsBadge(named, false), PeopleStrip.showsBadge(unnamed, true), PeopleStrip.showsBadge(named, true)))
    }

    @Test fun theCropIsASquareAroundTheFaceWithAMarginOnEverySide() {
        // 1000 x 800 photo, a 100 x 80 px face centred at (500, 400): side = 100 * 1.5 = 150
        val c = PeopleStrip.crop(BoxFraction(0.45f, 0.45f, 0.1f, 0.1f), 1000, 800)!!
        assertEquals(150, c.size); assertEquals(425, c.left); assertEquals(325, c.top)
    }

    @Test fun aFaceAtAnEdgeShiftsTheCropInsideThePhotoWithoutShrinkingIt() {
        val c = PeopleStrip.crop(BoxFraction(0f, 0f, 0.1f, 0.1f), 1000, 800)!!
        assertEquals(0, c.left); assertEquals(0, c.top); assertEquals(150, c.size)
        val r = PeopleStrip.crop(BoxFraction(0.9f, 0.9f, 0.1f, 0.1f), 1000, 800)!!
        assertEquals(1000, r.left + r.size); assertEquals(800, r.top + r.size)
    }

    @Test fun aFaceAsBigAsThePhotoIsLimitedToTheShortSideOfATallOrWidePhoto() {
        val wide = PeopleStrip.crop(BoxFraction(0f, 0f, 1f, 1f), 1000, 400)!!
        assertEquals(400, wide.size); assertTrue(wide.left in 0..600); assertEquals(0, wide.top)
        val tall = PeopleStrip.crop(BoxFraction(0.2f, 0.1f, 0.6f, 0.8f), 300, 900)!!
        assertEquals(300, tall.size); assertEquals(0, tall.left); assertTrue(tall.top in 0..600)
    }

    @Test fun theTallerSideOfANonSquareFaceSetsTheSize() {
        val c = PeopleStrip.crop(BoxFraction(0.4f, 0.3f, 0.1f, 0.2f), 1000, 1000)!!
        assertEquals(300, c.size)     // 0.2 * 1000 * 1.5
    }

    @Test fun degenerateInputsGiveNoCropAndNeverDivideByZero() {
        assertNull(PeopleStrip.crop(BoxFraction(0.1f, 0.1f, 0.2f, 0.2f), 0, 100))
        assertNull(PeopleStrip.crop(BoxFraction(0.1f, 0.1f, 0.2f, 0.2f), 100, 0))
        assertNull(PeopleStrip.crop(BoxFraction(0.1f, 0.1f, 0f, 0.2f), 100, 100))
        assertNull(PeopleStrip.crop(BoxFraction(0.1f, 0.1f, 0.2f, -1f), 100, 100))
        val tiny = PeopleStrip.crop(BoxFraction(0.5f, 0.5f, 0.0001f, 0.0001f), 10, 10)
        assertNotNull(tiny); assertTrue(tiny!!.size >= 1 && tiny.left >= 0 && tiny.top >= 0 && tiny.left + tiny.size <= 10 && tiny.top + tiny.size <= 10)
        val off = PeopleStrip.crop(BoxFraction(2f, 2f, 0.5f, 0.5f), 100, 100)!!     // a box outside the photo still gives a crop inside it
        assertTrue(off.left >= 0 && off.top >= 0 && off.left + off.size <= 100 && off.top + off.size <= 100)
    }
}
