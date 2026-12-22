package com.rokid.context.phone.hub

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.model.HudSettings
import com.rokid.context.core.model.QuietHours
import com.rokid.context.core.model.Wire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class HubSettingsStoreTest {
    private val prefs = ApplicationProvider.getApplicationContext<Application>().getSharedPreferences("hss_test", 0)

    /** M12: quiet-hours minutes are range-checked at write and at read. */
    @Test fun outOfRangeQuietHoursAreDroppedAtWriteAndRead() {
        val store = HubSettingsStore(prefs) { "hud" }
        store.write(HudSettings(quietHours = QuietHours(22 * 60, 1_440)))
        assertNull(store.read().quietHours)
        prefs.edit().putString("hud_settings", Wire.encode(HudSettings(quietHours = QuietHours(-1, 60)))).commit()
        assertNull(store.read().quietHours)
        store.write(HudSettings(quietHours = QuietHours(0, 1_439)))
        assertEquals(QuietHours(0, 1_439), store.read().quietHours)
    }

    /** Codex P1: a stored Tap = Undo is repaired on load, so what pushSettings reads and sends (V2 and legacy) says Ask for Tap; a stored long-swipe Mark is untouched. */
    @Test fun storedTapUndoMarkIsRepairedAndLongSwipeMarkKept() {
        prefs.edit().putString("hud_settings", """{"v":1,"captureMode":"SMART","gesturesV2":{"TAP":"UNDO_MARK","SWIPE_BACK_LONG":"MARK","SWIPE_BACK":"UNDO_MARK"}}""").commit()
        val s = HubSettingsStore(prefs) { "hud" }.read()
        val wire = Wire.encode(s)
        assertEquals(com.rokid.context.core.model.GestureAction.ASK, s.gestureMap()[com.rokid.context.core.model.Gesture.TAP])
        assertEquals(com.rokid.context.core.model.GestureAction.ASK, s.gestures[com.rokid.context.core.model.Gesture.TAP])
        assertEquals(com.rokid.context.core.model.GestureAction.MARK, s.gestureMap()[com.rokid.context.core.model.Gesture.SWIPE_BACK_LONG])
        assertEquals(com.rokid.context.core.model.GestureAction.UNDO_MARK, s.gestureMap()[com.rokid.context.core.model.Gesture.SWIPE_BACK])
        assertEquals(false, wire.contains("\"TAP\":\"UNDO_MARK\""))
    }

    /** Existing installs upgrade to Smart (no stored captureMode); an explicit Fixed choice survives. */
    @Test fun upgradedInstallsDefaultToSmartAndFixedSticks() {
        prefs.edit().clear().commit()
        val store = HubSettingsStore(prefs) { "hud" }
        assertEquals(com.rokid.context.core.model.CaptureMode.SMART, store.read().captureMode)
        prefs.edit().putString("hud_settings", """{"v":1,"captureIntervalSec":600}""").commit()
        assertEquals(com.rokid.context.core.model.CaptureMode.SMART, store.read().captureMode)
        store.write(HudSettings(captureMode = com.rokid.context.core.model.CaptureMode.FIXED))
        assertEquals(com.rokid.context.core.model.CaptureMode.FIXED, store.read().captureMode)
    }

    /** s82: a stored 30 s sitting hold and a vehicle hold are both cleared once; the clean value is stored, and a later explicit write is left alone. */
    @Test fun storedUploadHoldsAreClearedOnce() {
        prefs.edit().clear().commit()
        prefs.edit().putString("hud_settings", Wire.encode(HudSettings(uploadBacklogRestSec = 30, uploadBacklogVehicleSec = 120))).commit()
        val store = HubSettingsStore(prefs) { "hud" }
        assertEquals(0, store.read().uploadBacklogRestSec)
        assertEquals(0, store.read().uploadBacklogVehicleSec)
        assertEquals(0, (Wire.decode<HudSettings>(prefs.getString("hud_settings", "")!!) as com.rokid.context.core.model.Decoded.Ok).value.uploadBacklogRestSec)
        store.write(HudSettings(uploadBacklogRestSec = 60))
        assertEquals(60, store.read().uploadBacklogRestSec)
    }

    /** s82: a fresh install (nothing stored) sets the marker and reads 0. */
    @Test fun freshInstallHasNoHold() {
        prefs.edit().clear().commit()
        assertEquals(0, HubSettingsStore(prefs) { "hud" }.read().uploadBacklogRestSec)
    }
}
