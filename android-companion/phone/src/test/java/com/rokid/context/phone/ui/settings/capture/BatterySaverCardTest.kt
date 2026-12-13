package com.rokid.context.phone.ui.settings.capture

import android.app.Application
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.ui.theme.PcTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** 12 Dec 2026: with the battery saver dial shown, the settings it manages are Developer mode only; the ones it does not manage stay reachable; without the dial nothing changes. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h2400dp")
class BatterySaverCardTest {
    @get:Rule val compose = createComposeRule()

    private fun show(dev: Boolean, level: Int?) {
        compose.setContent { PcTheme { CaptureSettingsScreen(CaptureSettingsUiState(developerMode = dev), onBack = {}, saverLevel = level) } }
    }
    private fun scrollTo(tag: String) { compose.onNodeWithTag("capture_settings").performScrollToNode(hasTestTag(tag)) }

    @Test fun theDialShowsAndHidesTheManagedSettingsOutsideDeveloperMode() {
        show(dev = false, level = 2)
        scrollTo("battery_saver_level"); compose.onNodeWithTag("battery_saver_level").assertIsDisplayed()
        scrollTo("photos_per_hour"); compose.onNodeWithTag("photos_per_hour").assertIsDisplayed() // its own dial, always shown with the saver
        scrollTo("walking_hint"); compose.onNodeWithTag("walking_hint").assertIsDisplayed() // not managed by the dial: stays reachable
        compose.onNodeWithTag("rest_still").assertDoesNotExist()
        compose.onNodeWithTag("pause_sensors").assertDoesNotExist()
        compose.onNodeWithTag("imu_batch").assertDoesNotExist()
        scrollTo("upload_backlog_card"); compose.onNodeWithTag("upload_backlog_card").assertIsDisplayed()
    }

    @Test fun developerModeShowsEverySubSettingUnderTheDial() {
        show(dev = true, level = 2)
        scrollTo("rest_still"); compose.onNodeWithTag("rest_still").assertIsDisplayed()
        scrollTo("pause_sensors"); compose.onNodeWithTag("pause_sensors").assertIsDisplayed()
        scrollTo("imu_batch"); compose.onNodeWithTag("imu_batch").assertIsDisplayed()
    }

    @Test fun aHandChangedLevelReadsCustomWasThatLevel() {
        compose.setContent { PcTheme { CaptureSettingsScreen(CaptureSettingsUiState(), onBack = {}, saverLevel = 0, saverCustom = "High") } }
        scrollTo("battery_saver_level")
        compose.onNodeWithTag("battery_saver_level").assert(hasContentDescription("Level: Custom (was High)"))
    }

    @Test fun withoutTheDialNothingIsHidden() {
        show(dev = false, level = null)
        compose.onNodeWithTag("battery_saver_card").assertDoesNotExist()
        scrollTo("rest_still"); compose.onNodeWithTag("rest_still").assertIsDisplayed()
    }
}
