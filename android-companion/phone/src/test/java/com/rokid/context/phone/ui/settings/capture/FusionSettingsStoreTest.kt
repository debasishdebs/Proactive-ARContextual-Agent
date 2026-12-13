package com.rokid.context.phone.ui.settings.capture

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** v0.9.7 B item 2: the stored phone fusion thresholds: validated on write and on load, only non-default keys, reset clears. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class FusionSettingsStoreTest {
    private fun prefs(name: String) = ApplicationProvider.getApplicationContext<Application>().getSharedPreferences(name, 0).also { it.edit().clear().commit() }

    @Test fun aWriteIsClampedAndADefaultIsNoOverride() {
        val s = FusionSettingsStore(prefs("fs1"))
        s.set("fastKmh", 99.0); s.set("enterVehicleMs", 30_000.0); s.set("bogus", 1.0)
        assertEquals(mapOf("fastKmh" to 40.0), s.overrides.value)
    }

    @Test fun valuesSurviveAReloadAndABadStoredValueIsCleanedAtLoad() {
        val p = prefs("fs2"); FusionSettingsStore(p).set("fastTtlMs", 150_000.0)
        assertEquals(mapOf("fastTtlMs" to 150_000.0), FusionSettingsStore(p).overrides.value)
        p.edit().putString("values", """{"fastKmh":1000,"stillFrac":"x","nope":3}""").commit()
        assertEquals(mapOf("fastKmh" to 40.0), FusionSettingsStore(p).overrides.value)
        p.edit().putString("values", "not json").commit()
        assertTrue(FusionSettingsStore(p).overrides.value.isEmpty())
    }

    @Test fun resetGoesBackToDefaults() {
        val p = prefs("fs3"); val s = FusionSettingsStore(p)
        s.set("fastKmh", 30.0); s.reset()
        assertTrue(s.overrides.value.isEmpty()); assertTrue(FusionSettingsStore(p).overrides.value.isEmpty())
    }

    @Test fun aPhoneThatNeverSavedStartsAtTheRestCutoffSeed() {
        val p = prefs("fs4"); val s = FusionSettingsStore(p)
        assertTrue(s.overrides.value.isEmpty())
        s.seedIfNeverSaved()
        assertEquals(mapOf("stillFrac" to 0.75), s.overrides.value)
        assertEquals("the seed is stored, a reload keeps it", mapOf("stillFrac" to 0.75), FusionSettingsStore(p).overrides.value)
    }

    @Test fun aStoredValueOrBackToDefaultsIsNeverReplacedBySeed() {
        val p = prefs("fs5"); val s = FusionSettingsStore(p)
        s.set("stillFrac", 0.9); s.seedIfNeverSaved()
        assertEquals(mapOf("stillFrac" to 0.9), s.overrides.value)
        val p2 = prefs("fs6"); val s2 = FusionSettingsStore(p2)
        s2.set("fastKmh", 30.0); s2.reset(); s2.seedIfNeverSaved()
        assertTrue("back to defaults is a saved choice", s2.overrides.value.isEmpty())
    }

    @Test fun theSeedIsAValidOverrideInsideTheSafeRange() {
        assertEquals(com.rokid.context.capture.plan.FusionSettings.clean(FusionSettingsStore.SEED), FusionSettingsStore.SEED)
    }

    /** s82: the Signals preset 0.638 (below the 0.70 photo-hint default) is kept, with the photo-hint cut-off following it down, instead of both being dropped. */
    @Test fun aLowRestCutOffKeepsItselfAndLowersThePhotoHintCutOff() {
        val store = FusionSettingsStore(null)
        store.set("stillFrac", 0.638)
        assertEquals(mapOf("stillFrac" to 0.638, "stillFracWithImage" to 0.638), store.overrides.value)
        store.set("stillFrac", 0.75)
        assertEquals("raising it back keeps the lowered photo-hint value valid", 0.75, store.overrides.value["stillFrac"]!!, 1e-9)
    }
}
