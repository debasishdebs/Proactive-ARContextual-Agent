package com.rokid.context.phone.hub

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextHubServiceLocationTest {
    private val DEV = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    private val MIC = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    private val LOC = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION

    @Test fun locationOnlyWhenWantedInFrontAndPermitted() {
        for (sdk in listOf(31, 35)) {
            assertEquals(DEV or LOC, ContextHubService.withLocation(DEV, want = true, inFront = true, permitted = true, sdk = sdk))
            assertEquals(DEV, ContextHubService.withLocation(DEV, want = false, inFront = true, permitted = true, sdk = sdk))
            assertEquals(DEV, ContextHubService.withLocation(DEV, want = true, inFront = false, permitted = true, sdk = sdk)) // background suspicion
            assertEquals(DEV, ContextHubService.withLocation(DEV, want = true, inFront = true, permitted = false, sdk = sdk))
        }
    }

    @Test fun locationIsDroppedWhenNoLongerWanted() {
        assertEquals(DEV or MIC, ContextHubService.withLocation(DEV or MIC or LOC, want = false, inFront = false, permitted = true, sdk = 35))
    }

    @Test fun microphoneIsKeptWhenLocationIsAdded() {
        assertEquals(DEV or MIC or LOC, ContextHubService.withLocation(DEV or MIC, want = true, inFront = true, permitted = true, sdk = 34))
    }

    @Test fun refusedLocationKeepsTheMicrophone() {
        val tried = ArrayList<Int>()
        val entered = ContextHubService.enterWithFallback(DEV or MIC or LOC) { t -> tried += t; if (t and LOC != 0) error("refused") }
        assertEquals(DEV or MIC, entered); assertEquals(listOf(DEV or MIC or LOC, DEV or MIC), tried)
    }

    @Test fun refusedMicrophoneKeepsLocation() {
        val entered = ContextHubService.enterWithFallback(DEV or MIC or LOC) { t -> if (t and MIC != 0) error("refused") }
        assertEquals(DEV or LOC, entered)
    }

    @Test fun refusedEverythingFallsToDeviceAndDeviceRefusedIsNull() {
        assertEquals(DEV, ContextHubService.enterWithFallback(DEV or MIC or LOC) { t -> if (t != DEV) error("x") })
        assertNull(ContextHubService.enterWithFallback(DEV or MIC) { error("x") })
        assertNull(ContextHubService.enterWithFallback(DEV) { error("x") })
    }

    @Test fun existingMicOnlyFallbackIsUnchanged() {
        assertEquals(DEV, ContextHubService.enterWithFallback(DEV or MIC) { t -> if (t and MIC != 0) error("x") })
        assertEquals(DEV or MIC, ContextHubService.enterWithFallback(DEV or MIC) { })
    }

    @Test fun holdsLocation() {
        assertTrue(ContextHubService.holdsLocation(DEV or LOC)); assertFalse(ContextHubService.holdsLocation(DEV)); assertFalse(ContextHubService.holdsLocation(null))
    }

    @Test fun reentryRulesForRefresh() {
        // a refresh that only adds/removes the location bit keeps everything else as currently held
        assertEquals(DEV or MIC or LOC, ContextHubService.withLocation(DEV or MIC, true, true, true, 35))
        assertTrue(ContextHubService.needsReentry(DEV or MIC, DEV or MIC or LOC))
        assertFalse(ContextHubService.needsReentry(DEV or MIC, DEV or MIC))
    }

    @Test fun refreshTargetActsOnlyFromTheFrontAndKeepsTheMic() {
        // front, wanted: add location, keep the mic
        assertEquals(DEV or MIC or LOC, ContextHubService.refreshTarget(DEV or MIC, want = true, inFront = true, permitted = true, sdk = 35))
        // background: nothing (no re-entry, so the mic type is never re-asked from the background)
        assertNull(ContextHubService.refreshTarget(DEV or MIC, want = true, inFront = false, permitted = true, sdk = 35))
        assertNull(ContextHubService.refreshTarget(DEV or MIC or LOC, want = false, inFront = false, permitted = true, sdk = 35))
        // not started yet
        assertNull(ContextHubService.refreshTarget(null, true, true, true, 35))
        // already as wanted
        assertNull(ContextHubService.refreshTarget(DEV or MIC or LOC, true, true, true, 35))
        // dropped from the front
        assertEquals(DEV or MIC, ContextHubService.refreshTarget(DEV or MIC or LOC, false, true, true, 35))
    }

    @Test fun stickyRestartNeverTakesLocationOrMicrophone() {
        val t = ContextHubService.foregroundTypes(35, micGranted = true, inFront = false)
        assertEquals(DEV, ContextHubService.withLocation(t, want = true, inFront = false, permitted = true, sdk = 35))
    }

    @Test fun refusedLocationIsNotRetriedWithinTheSameResume() {
        val r = MicRetry()
        assertEquals(DEV or MIC or LOC, r.toTry(DEV or MIC or LOC, 1L))
        r.entered(tried = DEV or MIC or LOC, entered = DEV or MIC) // location refused
        assertEquals(DEV or MIC, r.toTry(DEV or MIC or LOC, 1L))    // same resume: not again
        assertEquals(DEV or MIC, r.toTry(DEV or MIC or LOC, null))  // a recheck counts as the latest resume
        assertEquals(DEV or MIC or LOC, r.toTry(DEV or MIC or LOC, 2L)) // the next resume tries once more
    }

    @Test fun micRefusalMemoryIsIndependentOfLocation() {
        val r = MicRetry()
        r.entered(tried = DEV or MIC or LOC, entered = DEV or LOC) // mic refused, location held
        assertEquals(DEV or LOC, r.toTry(DEV or MIC or LOC, 0L))
    }

    @Test fun refreshTypesOnlyReEntersFromTheFront() {
        assertEquals(DEV or MIC or LOC, ContextHubService.refreshTypesTarget(DEV or MIC, DEV or MIC or LOC, inFront = true))
        assertNull(ContextHubService.refreshTypesTarget(DEV or MIC, DEV or MIC or LOC, inFront = false))
        assertNull(ContextHubService.refreshTypesTarget(DEV or MIC, DEV or MIC, inFront = true))
    }

    // ---- WP-E: the restore prompt of one hub run ----

    private class Rec { val calls = mutableListOf<Boolean>() ; val prompt = PlaceRestorePrompt { calls += it } }

    @Test fun restoreNotificationAfterThreeNoAccess() {
        val r = Rec()
        r.prompt.onAttempt(true); r.prompt.onAttempt(true); assertTrue("two are not enough", r.calls.isEmpty())
        r.prompt.onAttempt(true); assertEquals(listOf(true), r.calls)
        r.prompt.onAttempt(true); r.prompt.onAttempt(true); assertEquals("once per hub run", listOf(true), r.calls)
    }

    @Test fun aSuccessfulOrOtherAttemptEndsTheStreak() {
        val r = Rec()
        r.prompt.onAttempt(true); r.prompt.onAttempt(true); r.prompt.onAttempt(false); r.prompt.onAttempt(true); r.prompt.onAttempt(true)
        assertTrue("not three in a row", r.calls.isEmpty()); assertEquals(2, r.prompt.streak())
    }

    @Test fun restoreNotificationClearedWhenTypeHeld() {
        val r = Rec()
        repeat(3) { r.prompt.onAttempt(true) }; assertTrue(r.prompt.needed())
        r.prompt.onLocationHeld(false); assertTrue("not held yet: nothing changes", r.prompt.needed())
        r.prompt.onLocationHeld(true); assertFalse(r.prompt.needed()); assertEquals(listOf(true, false), r.calls); assertEquals(0, r.prompt.streak())
    }

    @Test fun serviceRestartResetsCount() {
        val first = Rec(); first.prompt.onAttempt(true); first.prompt.onAttempt(true)
        val second = Rec() // a new hub run builds a new prompt
        assertEquals(0, second.prompt.streak()); second.prompt.onAttempt(true); assertTrue(second.calls.isEmpty())
        repeat(2) { second.prompt.onAttempt(true) }; assertEquals(listOf(true), second.calls)
    }

    @Test fun staleNotificationCancelledOnRestore() {
        val r = Rec()
        repeat(3) { r.prompt.onAttempt(true) }
        r.prompt.onLocationHeld(true); r.prompt.onLocationHeld(true)
        assertEquals("cleared once, not repeatedly", listOf(true, false), r.calls)
    }

    @Test fun aDelayedReportAfterTheTypeIsHeldCannotRaiseThePrompt() {
        val r = Rec()
        r.prompt.onAttempt(true); r.prompt.onAttempt(true)
        r.prompt.onLocationHeld(true)
        r.prompt.onAttempt(true) // the third report was delayed past the restore
        assertTrue(r.calls.isEmpty()); assertFalse(r.prompt.needed())
        val born = mutableListOf<Boolean>(); val held = PlaceRestorePrompt(initiallyHeld = true) { born += it }
        repeat(3) { held.onAttempt(true) }; assertTrue("a run that starts with the type held never prompts", born.isEmpty())
    }

    @Test fun noRestorePromptWhenNoRunIsActive() { ContextHubService.restorePrompt = null; ContextHubService.onPlaceFixAccess(true) /* no-op, must not throw */ }
}
