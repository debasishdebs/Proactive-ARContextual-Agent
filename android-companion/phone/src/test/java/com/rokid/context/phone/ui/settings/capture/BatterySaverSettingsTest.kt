package com.rokid.context.phone.ui.settings.capture

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.model.BatterySaver
import com.rokid.context.core.model.HudSettings
import com.rokid.context.core.model.SaverLevel
import com.rokid.context.phone.context.ContextSourceSettings
import com.rokid.context.phone.ui.settings.HudSettingsControl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** 12 Dec 2026: the glasses battery saver dial: a level writes the settings it owns (one fusion write for the pair), and is read back from them. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class BatterySaverSettingsTest {
    private class FakeHud(start: HudSettings = HudSettings()) : HudSettingsControl {
        private val s = MutableStateFlow(start)
        override val settings: StateFlow<HudSettings> = s
        override fun update(transform: (HudSettings) -> HudSettings) { s.value = transform(s.value) }
    }
    private fun prefs(n: String) = ApplicationProvider.getApplicationContext<Application>().getSharedPreferences(n, 0).also { it.edit().clear().commit() }

    @Before fun setUp() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun eachLevelIsReadBackFromTheSettingsItWrote() {
        for (l in SaverLevel.entries.filter { it != SaverLevel.OFF }) {
            val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx_$l")); val ctx = ContextSourceSettings(prefs("cx_$l"))
            BatterySaverViewModel(hud, fusion, ctx).select(l)
            assertEquals("$l", l, BatterySaverViewModel.levelOf(hud.settings.value, ctx.applyToCapture, fusion.overrides.value))
        }
    }

    @Test fun lowTurnsContextOffAndMediumTurnsItOn() {
        val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx2")); val ctx = ContextSourceSettings(prefs("cx2"))
        val vm = BatterySaverViewModel(hud, fusion, ctx)
        vm.select(SaverLevel.LOW); assertEquals(false, ctx.applyToCapture)
        vm.select(SaverLevel.MEDIUM); assertEquals(true, ctx.applyToCapture)
        assertEquals(0.75, fusion.overrides.value["stillFrac"]!!, 1e-9)
        assertEquals(500, hud.settings.value.imuBatchMs); assertEquals(0, hud.settings.value.uploadBacklogRestSec)
    }

    @Test fun extremeKeepsThePhotoHintCutoffUnderTheRestCutoff() {
        val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx3")); val ctx = ContextSourceSettings(prefs("cx3"))
        BatterySaverViewModel(hud, fusion, ctx).select(SaverLevel.EXTREME)
        assertEquals("both are stored, neither dropped", mapOf("stillFrac" to 0.65, "stillFracWithImage" to 0.65), fusion.overrides.value)
    }

    @Test fun changingOneSettingByHandReadsAsOff() {
        val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx4")); val ctx = ContextSourceSettings(prefs("cx4"))
        BatterySaverViewModel(hud, fusion, ctx).select(SaverLevel.HIGH)
        hud.update { it.copy(imuBatchMs = 250) }
        assertEquals(SaverLevel.OFF, BatterySaverViewModel.levelOf(hud.settings.value, ctx.applyToCapture, fusion.overrides.value))
    }

    @Test fun theLevelFlowFollowsASelectionAndAHandChange() = runTest {
        val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx6")); val ctx = ContextSourceSettings(prefs("cx6"))
        val vm = BatterySaverViewModel(hud, fusion, ctx)
        val job = backgroundScope.launch { vm.level.collect {} }
        advanceUntilIdle(); assertEquals(SaverLevel.OFF, vm.level.value)
        vm.select(SaverLevel.HIGH); advanceUntilIdle(); assertEquals(SaverLevel.HIGH, vm.level.value)
        hud.update { it.copy(restStillSec = 60) }; advanceUntilIdle(); assertEquals("one hand change and the dial reads Off", SaverLevel.OFF, vm.level.value)
        job.cancel()
    }

    @Test fun offAfterAnActiveLevelKeepsItsValues() {
        val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx7")); val ctx = ContextSourceSettings(prefs("cx7"))
        val vm = BatterySaverViewModel(hud, fusion, ctx)
        vm.select(SaverLevel.EXTREME); val after = hud.settings.value
        vm.select(SaverLevel.OFF)
        assertEquals("Off writes no value: the Extreme values stay", after.copy(saverLevel = 0), hud.settings.value)
        assertEquals(false, hud.settings.value.wakeForCards)
    }

    @Test fun aLevelNeverTouchesThePrivacySwitches() {
        val before = HudSettings()
        for (l in SaverLevel.entries) {
            val hud = FakeHud(before); val fusion = FusionSettingsStore(prefs("fx8_$l")); val ctx = ContextSourceSettings(prefs("cx8_$l"))
            BatterySaverViewModel(hud, fusion, ctx).select(l)
            val a = hud.settings.value
            assertEquals("$l", before.pauseWhenNotWorn, a.pauseWhenNotWorn); assertEquals("$l", before.wearParkEnabled, a.wearParkEnabled)
            assertEquals("$l", before.captureMode, a.captureMode); assertEquals("$l", before.diagRecord, a.diagRecord)
            assertEquals("$l", before.motionSourcesOff, a.motionSourcesOff); assertEquals("$l", before.pauseWhenPhoneInUse, a.pauseWhenPhoneInUse)
        }
    }

    @Test fun photosPerHourIsItsOwnDialAChangeDoesNotTurnTheLevelOff() {
        val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx9")); val ctx = ContextSourceSettings(prefs("cx9"))
        val vm = BatterySaverViewModel(hud, fusion, ctx)
        vm.select(SaverLevel.HIGH); assertEquals(90, hud.settings.value.photosPerHour)
        vm.setPhotosPerHour(30)
        assertEquals(30, hud.settings.value.photosPerHour)
        assertEquals(SaverLevel.HIGH, BatterySaverViewModel.levelOf(hud.settings.value, ctx.applyToCapture, fusion.overrides.value))
    }

    @Test fun aHandChangeAfterALevelReadsCustomWasThatLevelAndOffClearsIt() {
        val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx10")); val ctx = ContextSourceSettings(prefs("cx10"))
        val vm = BatterySaverViewModel(hud, fusion, ctx)
        assertEquals(null, BatterySaverViewModel.customOf(hud.settings.value, ctx.applyToCapture, fusion.overrides.value))
        vm.select(SaverLevel.HIGH)
        assertEquals(null, BatterySaverViewModel.customOf(hud.settings.value, ctx.applyToCapture, fusion.overrides.value))
        assertEquals(true, hud.settings.value.thinLogs)
        hud.update { it.copy(imuBatchMs = 250) }
        assertEquals(SaverLevel.HIGH, BatterySaverViewModel.customOf(hud.settings.value, ctx.applyToCapture, fusion.overrides.value))
        assertEquals(SaverLevel.OFF, BatterySaverViewModel.levelOf(hud.settings.value, ctx.applyToCapture, fusion.overrides.value))
        vm.select(SaverLevel.OFF)
        assertEquals("Off stops claiming a level", null, BatterySaverViewModel.customOf(hud.settings.value, ctx.applyToCapture, fusion.overrides.value))
        assertEquals(250, hud.settings.value.imuBatchMs)
    }

    @Test fun offWritesNothing() {
        val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx5")); val ctx = ContextSourceSettings(prefs("cx5"))
        val before = hud.settings.value; val applyBefore = ctx.applyToCapture
        BatterySaverViewModel(hud, fusion, ctx).select(SaverLevel.OFF)
        assertEquals(before.copy(saverLevel = 0), hud.settings.value); assertEquals(applyBefore, ctx.applyToCapture); assertTrue(fusion.overrides.value.isEmpty())
    }

    /** s82: picking Off while every value still equals a level must read Off, not that level. */
    @Test fun offReadsOffEvenWhenTheValuesStillMatchALevel() {
        val hud = FakeHud(); val fusion = FusionSettingsStore(prefs("fx9")); val ctx = ContextSourceSettings(prefs("cx9"))
        val vm = BatterySaverViewModel(hud, fusion, ctx)
        vm.select(SaverLevel.MEDIUM); vm.select(SaverLevel.OFF)
        assertEquals(SaverLevel.OFF, BatterySaverViewModel.levelOf(hud.settings.value, ctx.applyToCapture, fusion.overrides.value))
    }

    /** s82: no level asks for an upload hold (the Forget fence is not built yet). */
    @Test fun noLevelHoldsUploads() {
        SaverLevel.entries.forEach { assertEquals("$it", 0, BatterySaver.glasses(it).uploadBacklogRestSec ?: 0) }
    }
}
