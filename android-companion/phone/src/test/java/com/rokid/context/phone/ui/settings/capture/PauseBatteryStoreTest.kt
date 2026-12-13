package com.rokid.context.phone.ui.settings.capture

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.work.budget.AdmissionRule
import com.rokid.context.work.budget.AdmitRefusal
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.junit.Test

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class PauseBatteryStoreTest {
    @Test fun defaultsToTwentyForBothDevices() {
        val s = PauseBatteryStore(); assertEquals(20, s.phonePct.value); assertEquals(20, s.glassesPct.value)
        assertEquals(20, s.limits().phonePct); assertEquals(20, s.limits().glassesPct)
    }
    @Test fun eachDeviceIsSetOnItsOwnAndSnapsToAnOption() {
        val s = PauseBatteryStore(); s.setPhone(30); s.setGlasses(0)
        assertEquals(30, s.limits().phonePct); assertEquals(0, s.limits().glassesPct)
        s.setPhone(23); assertEquals(20, s.phonePct.value) // snaps to the nearest option, ties to the lower
        s.setGlasses(999); assertEquals(50, s.glassesPct.value)
    }
    @Test fun optionsIncludeNeverAndTheDefault() {
        assertEquals(true, 0 in PauseBatteryStore.OPTIONS); assertEquals(true, PauseBatteryStore.DEFAULT in PauseBatteryStore.OPTIONS)
    }
    @Test fun placeInSaverDefaultsOnAndPersists() {
        val prefs = ApplicationProvider.getApplicationContext<Application>().getSharedPreferences("pause_battery_test", 0).also { it.edit().clear().commit() }
        val s = PauseBatteryStore(prefs)
        assertEquals(true, s.placeInSaver.value); assertEquals(true, s.limits().placeChecksInSaver)
        s.setPlaceInSaver(false)
        assertEquals(false, PauseBatteryStore(prefs).limits().placeChecksInSaver)
        assertEquals(true, PauseBatteryStore().limits().placeChecksInSaver)
    }
    @Test fun theSwitchChangesLiveAdmissionThroughTheStoreLimits() {
        val s = PauseBatteryStore()
        fun admit() = AdmissionRule.refusal(true, 80, false, 80, s.limits(), true, place = true) { true }
        assertEquals(null, admit())
        s.setPlaceInSaver(false); assertEquals(AdmitRefusal.BATTERY_SAVER, admit())
        s.setPlaceInSaver(true); assertEquals(null, admit())
    }
}
