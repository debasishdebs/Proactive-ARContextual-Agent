package com.rokid.context.glasses.link

import com.rokid.context.core.model.context.ContextState as C
import com.rokid.context.glasses.link.UploadBacklog.Mode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UploadBacklogTest {
    private val min = 60_000L

    @Test fun immediateModeNeverHolds() {
        val b = UploadBacklog(300, 120)
        assertFalse(b.hold(0, Mode.IMMEDIATE, urgent = false)); assertFalse(b.wouldHold(0, Mode.IMMEDIATE, false))
    }

    @Test fun sittingHoldsUntilTheOldestFrameHasWaitedItsTimeThenReleasesEverything() {
        val b = UploadBacklog(300, 120)
        assertTrue(b.hold(1 * min, Mode.SITTING, false)); assertTrue(b.hold(4 * min, Mode.SITTING, false))
        assertFalse(b.hold(5 * min, Mode.SITTING, false), "5 minutes: release")
        assertFalse(b.hold(10_000, Mode.SITTING, false), "the next, younger frames go in the same release")
        b.onEmpty()
        assertTrue(b.hold(10_000, Mode.SITTING, false), "an empty buffer starts a new wait")
    }

    @Test fun vehicleUsesItsOwnTimeAndZeroMeansAtOnce() {
        val b = UploadBacklog(300, 120)
        assertTrue(b.hold(60_000, Mode.VEHICLE, false)); assertFalse(b.hold(120_000, Mode.VEHICLE, false))
        val c = UploadBacklog(0, 0); assertFalse(c.hold(0, Mode.SITTING, false)); assertFalse(c.hold(0, Mode.VEHICLE, false))
    }

    @Test fun aMarkPhotoIsNeverHeldAndStandingUpReleasesTheBacklog() {
        val b = UploadBacklog(300, 120)
        assertFalse(b.hold(0, Mode.SITTING, urgent = true))
        assertTrue(b.hold(30_000, Mode.SITTING, false))
        assertFalse(b.hold(30_000, Mode.IMMEDIATE, false), "walking again: the held frames go now")
        assertTrue(b.hold(30_000, Mode.SITTING, false), "and a new sitting spell starts a new wait")
    }

    @Test fun wouldHoldDoesNotLatchTheRelease() {
        val b = UploadBacklog(300, 120)
        assertFalse(b.wouldHold(6 * min, Mode.SITTING, false)); assertTrue(b.hold(1 * min, Mode.SITTING, false), "wouldHold changed nothing")
    }

    @Test fun settingsAreLive() {
        val b = UploadBacklog(300, 120); b.restSec = 60
        assertFalse(b.hold(60_000, Mode.SITTING, false)); assertEquals(60, b.restSec)
    }

    @Test fun modeFollowsTheAppliedRowAndTheFreshPhoneLabelEvenWithApplyOff() {
        assertEquals(Mode.SITTING, UploadBacklog.modeFor(C.REST, null, null), "the glasses' own stillness or an applied phone REST")
        assertEquals(Mode.SITTING, UploadBacklog.modeFor(C.UNKNOWN, C.REST, 60_000), "a fresh phone REST label counts although it is not applied")
        assertEquals(Mode.IMMEDIATE, UploadBacklog.modeFor(C.UNKNOWN, C.REST, 400_000), "a stale label does not")
        assertEquals(Mode.VEHICLE, UploadBacklog.modeFor(C.UNKNOWN, C.VEHICLE_PASSENGER, 10_000)); assertEquals(Mode.VEHICLE, UploadBacklog.modeFor(C.UNKNOWN, C.FLIGHT, 10_000))
        assertEquals(Mode.IMMEDIATE, UploadBacklog.modeFor(C.UNKNOWN, C.WALKING, 1_000)); assertEquals(Mode.IMMEDIATE, UploadBacklog.modeFor(C.UNKNOWN, null, null))
        assertEquals(Mode.IMMEDIATE, UploadBacklog.modeFor(C.WALKING, C.VEHICLE_DRIVING, 400_000))
    }
}
