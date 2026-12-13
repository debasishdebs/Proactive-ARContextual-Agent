package com.rokid.context.orchestration.forget

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** v1.7.0: the master switch for every on-device model: OFF by default, gates the offline caption/tier flags. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class OnDeviceModelsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private fun clean() { ctx.getSharedPreferences(OnDeviceModels.PREFS, Context.MODE_PRIVATE).edit().clear().commit(); ctx.getSharedPreferences(DeveloperFlags.PREFS, Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun defaultIsOff() { clean(); assertFalse(OnDeviceModels.enabled(ctx)) }

    @Test fun setEnabledPersists() { clean(); OnDeviceModels.setEnabled(ctx, true); assertTrue(OnDeviceModels.enabled(ctx)); OnDeviceModels.setEnabled(ctx, false); assertFalse(OnDeviceModels.enabled(ctx)) }

    @Test fun offlineCaptionAndTierAreOffWhileTheMasterSwitchIsOff() {
        clean()
        assertTrue("the Developer flags stay ON by default", DeveloperFlags.offlineCaptionRaw(ctx) && DeveloperFlags.offlineTierRaw(ctx))
        assertFalse(DeveloperFlags.offlineCaption(ctx)); assertFalse(DeveloperFlags.offlineTier(ctx))
    }

    @Test fun theFlagsFollowTheirOwnSwitchesOnceTheMasterIsOn() {
        clean(); OnDeviceModels.setEnabled(ctx, true)
        assertTrue(DeveloperFlags.offlineCaption(ctx)); assertTrue(DeveloperFlags.offlineTier(ctx))
        DeveloperFlags.setOfflineCaption(ctx, false); DeveloperFlags.setOfflineTier(ctx, false)
        assertFalse(DeveloperFlags.offlineCaption(ctx)); assertFalse(DeveloperFlags.offlineTier(ctx))
    }

    @Test fun theSourceTreatsAFailedReadAsOff() {
        val src = listOf("src/main/java/com/rokid/context/orchestration/forget/OnDeviceModels.kt", "services/orchestration/src/main/java/com/rokid/context/orchestration/forget/OnDeviceModels.kt")
            .map { java.io.File(it) }.first { it.exists() }.readText()
        assertTrue(Regex("""getBoolean\(KEY, false\) \}\.getOrDefault\(false\)""").containsMatchIn(src))
        assertEquals("on_device_models", OnDeviceModels.PREFS)
    }
}
