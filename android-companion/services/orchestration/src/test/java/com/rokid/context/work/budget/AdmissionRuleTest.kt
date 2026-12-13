package com.rokid.context.work.budget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdmissionRuleTest {
    private val limits = PauseLimits(20, 20)
    private fun r(saver: Boolean = false, phone: Int? = 80, charging: Boolean = false, glasses: Int? = 80, l: PauseLimits = limits, net: Boolean = true, heat: Boolean = true, place: Boolean = false) =
        AdmissionRule.refusal(saver, phone, charging, glasses, l, net, place) { heat }

    @Test fun everythingFineIsAdmitted() = assertNull(r())

    @Test fun eachReasonHasItsOwnToken() {
        assertEquals(AdmitRefusal.BATTERY_SAVER, r(saver = true))
        assertEquals(AdmitRefusal.PHONE_LOW, r(phone = 20))
        assertEquals(AdmitRefusal.GLASSES_LOW, r(glasses = 15))
        assertEquals(AdmitRefusal.NO_NETWORK, r(net = false))
        assertEquals(AdmitRefusal.HEAT, r(heat = false))
    }

    @Test fun aChargingPhoneIsNeverLowButTheGlassesStillCan() {
        assertNull(r(phone = 5, charging = true))
        assertEquals(AdmitRefusal.GLASSES_LOW, r(phone = 5, charging = true, glasses = 5))
    }

    @Test fun zeroMeansNeverPauseForBattery() {
        assertNull(r(phone = 1, glasses = 1, l = PauseLimits(0, 0)))
    }

    @Test fun anUnknownReadingNeverPauses() = assertNull(r(phone = null, glasses = null))

    @Test fun theLimitIsTheUsersAndInclusive() {
        assertNull(r(phone = 21)); assertEquals(AdmitRefusal.PHONE_LOW, r(phone = 20))
        assertNull(r(phone = 31, l = PauseLimits(30, 20))); assertEquals(AdmitRefusal.PHONE_LOW, r(phone = 30, l = PauseLimits(30, 20)))
    }

    @Test fun theHeatAllowanceIsOnlyTakenWhenNothingElseRefused() {
        var asked = 0
        AdmissionRule.refusal(false, 5, false, 80, limits, true) { asked++; true }
        AdmissionRule.refusal(false, 80, false, 80, limits, false) { asked++; true }
        assertEquals("a battery or network refusal must not spend the thermal allowance", 0, asked)
        AdmissionRule.refusal(false, 80, false, 80, limits, true) { asked++; true }
        assertEquals(1, asked)
    }

    @Test fun placeAdmittedInSaverWhenSettingOn() = assertNull(r(saver = true, place = true, l = PauseLimits(20, 20, placeChecksInSaver = true)))

    @Test fun placeRefusedInSaverWhenSettingOff() = assertEquals(AdmitRefusal.BATTERY_SAVER, r(saver = true, place = true, l = PauseLimits(20, 20, placeChecksInSaver = false)))

    @Test fun backgroundStillRefusedInSaver() {
        assertEquals(AdmitRefusal.BATTERY_SAVER, r(saver = true, place = false, l = PauseLimits(20, 20, placeChecksInSaver = true)))
        assertTrue("the setting is on by default", PauseLimits().placeChecksInSaver)
    }

    @Test fun phoneLowStillRefusesPlaceInSaver() {
        assertEquals(AdmitRefusal.PHONE_LOW, r(saver = true, place = true, phone = 20))
        assertNull("exact boundary + 1", r(saver = true, place = true, phone = 21))
        assertNull("charging phone is never low", r(saver = true, place = true, phone = 5, charging = true))
    }

    @Test fun glassesLowStillRefusesPlaceInSaver() = assertEquals(AdmitRefusal.GLASSES_LOW, r(saver = true, place = true, glasses = 20))

    @Test fun placeInSaverStillNeedsNetworkAndHeat() {
        assertEquals(AdmitRefusal.NO_NETWORK, r(saver = true, place = true, net = false))
        assertEquals(AdmitRefusal.HEAT, r(saver = true, place = true, heat = false))
    }

    @Test fun logBucketsAreTensAndNeverExact() {
        assertEquals("70", AdmissionRule.bucket(79)); assertEquals("0", AdmissionRule.bucket(9)); assertEquals("na", AdmissionRule.bucket(null))
        assertFalse(AdmissionRule.bucket(79) == "79")
        assertTrue(AdmitRefusal.entries.map { it.token }.toSet().size == AdmitRefusal.entries.size)
    }

    @Test fun aGlassesReadingOlderThanFifteenMinutesIsUnknown() {
        val now = 10_000_000L
        assertEquals(10, GlassesBattery.fresh(10, now - 60_000, now))
        assertEquals(10, GlassesBattery.fresh(10, now - GlassesBattery.STALE_MS, now))      // inclusive
        assertNull(GlassesBattery.fresh(10, now - GlassesBattery.STALE_MS - 1, now))
        assertNull("never read", GlassesBattery.fresh(10, null, now)); assertNull("no value", GlassesBattery.fresh(null, now, now))
        assertNull("a clock that went back", GlassesBattery.fresh(10, now + 5, now))
        // so a stale 10 % can never pause cards: the rule sees null
        assertNull(AdmissionRule.refusal(false, 80, false, GlassesBattery.fresh(10, now - 3_600_000, now), limits, true) { true })
    }
}
