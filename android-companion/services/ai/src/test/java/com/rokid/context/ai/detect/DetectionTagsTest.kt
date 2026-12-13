package com.rokid.context.ai.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectionTagsTest {
    private val nexon = DetectionTags.Owned("Tata Nexon", "23BH4235A")
    private val car = VehicleBox(0f, 0f, 100f, 100f, 0.79f, 2)

    @Test fun aConfidentOcrReadIsAHighTierFactTheOwnersFlatAndDeskNumbersCameFromOcr() {
        val flat = DetectionTags.ocr("B204", 0.80f)!!
        assertEquals(DetectionTags.OCR_TEXT, flat.type); assertEquals("Text in the photo: B204", flat.text); assertEquals("src:ocr conf:0.80 text:b204", flat.tags); assertTrue(flat.highTier)
        assertEquals("Text in the photo: WS412", DetectionTags.ocr("  WS412 ", 0.85f)!!.text)
    }

    @Test fun lowConfidenceNoiseAndLongTextAreNotTags() {
        assertNull(DetectionTags.ocr("B204", 0.69f))
        assertNull(DetectionTags.ocr("-- .", 0.95f)); assertNull(DetectionTags.ocr("x", 0.95f))
        assertNull(DetectionTags.ocr("a".repeat(61), 0.95f))
    }

    @Test fun aVerifiedPlateSaysYoursAProbableOneHedgesAndUnverifiedNamesOnlyTheClass() {
        val v = DetectionTags.vehicle(car, PlateMatch.Verdict.VERIFIED, nexon)
        assertEquals("Your Tata Nexon (23BH4235A) is in the photo", v.text); assertTrue(v.highTier); assertTrue("verdict:verified" in v.tags)
        val p = DetectionTags.vehicle(car, PlateMatch.Verdict.PROBABLE, nexon)
        assertEquals("Probably your Tata Nexon (23BH4235A) is in the photo", p.text); assertFalse(p.highTier)
        val u = DetectionTags.vehicle(car, PlateMatch.Verdict.UNVERIFIED, nexon)
        assertEquals("A car is in the photo", u.text); assertFalse(u.highTier); assertFalse("plate:" in u.tags)
        assertEquals("a verdict without a registered vehicle never claims ownership", "A car is in the photo", DetectionTags.vehicle(car, PlateMatch.Verdict.VERIFIED, null).text)
    }

    @Test fun peopleAreCountedNeverNamed() {
        assertNull(DetectionTags.people(0))
        assertEquals("1 person is in the photo", DetectionTags.people(1)!!.text)
        val two = DetectionTags.people(2)!!; assertEquals("2 people are in the photo", two.text); assertEquals("src:face count:2", two.tags); assertEquals(DetectionTags.PERSON, two.type)
    }

    @Test fun tokensAreLowercaseWholeWordsForTargetedSearch() {
        assertEquals("plate:23bh4235a", DetectionTags.token("plate", "23BH4235A"))
        assertEquals("text:ws412", DetectionTags.ocr("WS412", 0.85f)!!.tags.split(' ').single { it.startsWith("text:") })
        assertEquals("text:roll-of-honour", DetectionTags.ocr("ROLL OF HONOUR", 0.9f)!!.tags.split(' ').single { it.startsWith("text:") })
        assertTrue("verified plate tag carries the lowercase plate token", "plate:23bh4235a" in DetectionTags.vehicle(car, PlateMatch.Verdict.VERIFIED, nexon).tags.split(' '))
        assertTrue("five tokens at most: the memory writer keeps five", DetectionTags.vehicle(car, PlateMatch.Verdict.VERIFIED, nexon).tags.split(' ').size <= 5)
    }

    @Test fun aPlateQueryWithSpacesAndDashesFindsTheStoredCompactPlate() {
        assertEquals("plate:23bh4235a", DetectionTags.token("plate", "23 BH-4235 A"))
        assertEquals("composed and decomposed accents give the same token", DetectionTags.token("text", "\u00c9tage"), DetectionTags.token("text", "E\u0301tage"))
    }
}
