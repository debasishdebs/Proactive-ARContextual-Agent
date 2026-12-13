package com.rokid.context.ai.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlateMatchTest {
    private val reg = "23BH4235A"

    @Test fun normalizesCaseSpacesAndDashes() = assertEquals(reg, PlateMatch.normalize("  23 BH-4235 a "))

    @Test fun acceptsTheMeasuredReadsOfTheOwnersPlate() {
        assertTrue(PlateMatch.matches("23BH4235A", 0.82f, reg))   // front photo
        assertTrue(PlateMatch.matches("N23BH4235A", 0.84f, reg))  // rear photo, one stray character
        assertTrue(PlateMatch.matches("N23BH4235AI", 0.8f, reg))  // two stray characters is the limit
    }

    @Test fun rejectsADifferentPlateLowConfidenceAndTooManyStrays() {
        assertFalse(PlateMatch.matches("23BH4238A", 0.9f, reg))
        assertFalse(PlateMatch.matches("23BH42352", 0.83f, reg))  // the whole-frame misread of the last character is not an exact match (it is PROBABLE, below)
        assertFalse(PlateMatch.matches("23BH4235A", 0.5f, reg))
        assertFalse(PlateMatch.matches("AB23BH4235ACD9", 0.9f, reg))
        assertFalse(PlateMatch.matches("", 0.9f, reg)); assertFalse(PlateMatch.matches("23BH4235A", 0.9f, ""))
    }

    @Test fun aMotorcycleRegistrationOnlyMatchesAMotorcycleBox() {
        assertTrue(PlateMatch.sameKind("motorcycle", "motorcycle")); assertFalse(PlateMatch.sameKind("car", "motorcycle"))
    }

    @Test fun oneOrTwoCharactersOffIsProbablyYoursNeverVerified() {
        assertEquals(PlateMatch.Verdict.VERIFIED, PlateMatch.verdict("N23BH4235A", 0.84f, reg))
        assertEquals("the real whole-frame misread", PlateMatch.Verdict.PROBABLE, PlateMatch.verdict("23BH42352", 0.83f, reg))
        assertEquals(PlateMatch.Verdict.PROBABLE, PlateMatch.verdict("23BH4238A", 0.9f, reg))      // one substituted character
        assertEquals(PlateMatch.Verdict.PROBABLE, PlateMatch.verdict("23BH42A5A", 0.9f, reg))      // one more
        assertEquals("two edits is the limit", PlateMatch.Verdict.PROBABLE, PlateMatch.verdict("23BH4285B", 0.9f, reg))
        assertEquals("three edits is not", PlateMatch.Verdict.UNVERIFIED, PlateMatch.verdict("23BH4985B", 0.9f, reg))
        assertEquals("a stray character beside two edits is still probable", PlateMatch.Verdict.PROBABLE, PlateMatch.verdict("23BH4285BX", 0.9f, reg))
        assertEquals(PlateMatch.Verdict.UNVERIFIED, PlateMatch.verdict("23BH42352", 0.5f, reg))     // low confidence: unverified whatever it looks like
        assertEquals(PlateMatch.Verdict.UNVERIFIED, PlateMatch.verdict("B204", 0.9f, reg))          // a flat number is not a plate
        assertEquals(PlateMatch.Verdict.UNVERIFIED, PlateMatch.verdict("WS412", 0.9f, reg))
        assertEquals(PlateMatch.Verdict.UNVERIFIED, PlateMatch.verdict("", 0.9f, reg))
        assertEquals("a different plate three characters away", PlateMatch.Verdict.UNVERIFIED, PlateMatch.verdict("DL3CAB1234", 0.9f, reg))
    }

    @Test fun editsAndStraysAreLimitedTogether() {
        assertEquals("two deletions plus four stray characters is not a plate read", PlateMatch.Verdict.UNVERIFIED, PlateMatch.verdict("XX23B4235XX", 0.9f, reg))
        assertEquals(PlateMatch.Verdict.PROBABLE, PlateMatch.verdict("X23BH4238A", 0.9f, reg))   // one stray, one edit
    }
}
