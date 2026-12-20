package com.rokid.context.phone.ui.home

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.ui.theme.PcTheme
import com.rokid.context.phone.mark.PhoneMarkResult
import com.rokid.context.phone.mark.PhoneMarkState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.junit.Assert.assertEquals

/** v1.27: the "Mark a moment" card shows what the timer says and calls the right action. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class MarkMomentCardTest {
    @get:Rule val compose = createComposeRule()
    private val calls = ArrayList<String>()
    private val actions = MarkMomentActions({ calls += "choose$it" }, { calls += "mark" }, { calls += "cancel" }, { calls += "anyway" }, { calls += "dismiss" })
    private fun show(s: PhoneMarkState, delay: Int = 0) = compose.setContent { PcTheme { MarkMomentCard(s, delay, actions) } }

    @Test fun idleOffersNowThreeAndFiveAndMark() {
        show(PhoneMarkState.Idle)
        compose.onNodeWithText("Now").assertExists(); compose.onNodeWithText("In 3 s").performClick(); compose.onNodeWithText("In 5 s").performClick()
        compose.onNodeWithTag("mark_go").performClick()
        assertEquals(listOf("choose3", "choose5", "mark"), calls)
    }

    @Test fun countingShowsTheBigNumberAndCancel() {
        show(PhoneMarkState.Counting(3, null))
        compose.onNodeWithTag("mark_count").assertExists(); compose.onNodeWithText("3").assertExists()
        compose.onNodeWithTag("mark_cancel").performClick()
        assertEquals(listOf("cancel"), calls)
    }

    @Test fun linkDownOffersMarkWithoutPhotoOrCancel() {
        show(PhoneMarkState.LinkDown(0, null))
        compose.onNodeWithTag("mark_link_down").assertExists()
        compose.onNodeWithTag("mark_anyway").performClick(); compose.onNodeWithTag("mark_cancel").performClick()
        assertEquals(listOf("anyway", "cancel"), calls)
    }

    @Test fun theResultIsShownInPlainWordsAndDismissed() {
        show(PhoneMarkState.Done(PhoneMarkResult.Marked("pause_zone"), null))
        compose.onNodeWithText("Marked, no photo: photos are not allowed in a pause zone.").assertExists()
        compose.onNodeWithTag("mark_ok").performClick()
        assertEquals(listOf("dismiss"), calls)
    }
}
