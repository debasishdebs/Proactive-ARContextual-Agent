package com.rokid.context.work.budget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePowerPolicyTest {
    private var now = 0L
    private var fg = true
    private var thermal = PhoneThermal.NONE
    private val policy = PhonePowerPolicy({ now }, { fg }, ThermalStatusProvider { thermal })

    @Test fun backgroundBatchesVectors60s() {
        assertEquals(0L, policy.vectorBatchIntervalMs()) // foreground: on every arrival
        fg = false
        assertEquals(15_000L, policy.vectorBatchIntervalMs())
        assertTrue(policy.mayRunBackground(BackgroundWork.IMAGE_VECTORS))
    }

    @Test fun moderatePausesBackground() {
        thermal = PhoneThermal.MODERATE
        assertFalse(policy.mayRunBackground(BackgroundWork.IMAGE_VECTORS))
        assertFalse(policy.mayRunBackground(BackgroundWork.CAPTION_QUEUE))
        assertFalse(policy.mayRunBackground(BackgroundWork.BACKFILL))
        // Non-user extraction: at most one call per 30 s.
        assertTrue(policy.tryExtraction())
        now = 29_999; assertFalse(policy.tryExtraction())
        now = 30_000; assertTrue(policy.tryExtraction())
    }

    @Test fun moderateMayRunBackgroundHonoursThe30sLimit() {
        thermal = PhoneThermal.MODERATE
        assertTrue(policy.mayRunBackground(BackgroundWork.EXTRACTION)) // allowance free
        assertTrue(policy.tryExtraction())
        now = 29_999; assertFalse(policy.mayRunBackground(BackgroundWork.EXTRACTION))
        now = 30_000; assertTrue(policy.mayRunBackground(BackgroundWork.EXTRACTION))
    }

    @Test fun severePausesAll() {
        thermal = PhoneThermal.SEVERE
        assertFalse(policy.tryExtraction())
        assertFalse(policy.mayRunBackground(BackgroundWork.EXTRACTION))
        assertFalse(policy.mayRunBackground(BackgroundWork.IMAGE_VECTORS))
        thermal = PhoneThermal.MODERATE // below SEVERE, but not below MODERATE: stays paused
        now = 10 * 60_000L
        assertFalse(policy.mayRunBackground(BackgroundWork.IMAGE_VECTORS))
        thermal = PhoneThermal.LIGHT // below MODERATE: needs 2 min
        now += 1_000; assertFalse(policy.mayRunBackground(BackgroundWork.EXTRACTION))
        now += 119_000; assertFalse(policy.mayRunBackground(BackgroundWork.EXTRACTION))
        now += 1_000; assertTrue(policy.mayRunBackground(BackgroundWork.EXTRACTION))
        assertTrue(policy.tryExtraction())
    }

    @Test fun userAskAlwaysAllowed() {
        thermal = PhoneThermal.SEVERE; fg = false
        assertTrue(policy.mayRunBackground(BackgroundWork.USER_ASK))
        thermal = PhoneThermal.CRITICAL
        assertTrue(policy.mayRunBackground(BackgroundWork.USER_ASK))
    }

    @Test fun placeCardsHaveTheirOwnAllowanceAtModerate() {
        thermal = PhoneThermal.MODERATE
        assertTrue(policy.tryExtraction()) // extraction takes its 30 s allowance ...
        assertTrue("... and a place card is not starved by it", policy.tryPlaceCall())
        now = 9_999; assertFalse(policy.tryPlaceCall())
        now = 10_000; assertTrue(policy.tryPlaceCall())
        assertFalse("extraction is still inside its own 30 s", policy.tryExtraction())
    }

    @Test fun placeCallsRunFreelyBelowModerateAndPauseAtSevere() {
        thermal = PhoneThermal.LIGHT
        assertTrue(policy.tryPlaceCall()); assertTrue(policy.tryPlaceCall())
        thermal = PhoneThermal.SEVERE
        assertFalse(policy.tryPlaceCall())
        thermal = PhoneThermal.NONE // SEVERE stays latched for 2 minutes below MODERATE
        assertFalse(policy.tryPlaceCall())
        now = 2 * 60_000 - 1; assertFalse(policy.tryPlaceCall()) // the 2 min recovery starts at the first reading below MODERATE
        now = 2 * 60_000; assertTrue(policy.tryPlaceCall())
    }
}
