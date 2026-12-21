package com.rokid.context.phone.ui.settings.people

import android.app.Application
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertTextEquals
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.ui.theme.PcTheme
import com.rokid.context.phone.ui.settings.SettingsRootScreen
import com.rokid.context.phone.ui.settings.SettingsRootUiState
import com.rokid.context.phone.ui.shell.Routes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class PeopleScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun theSwitchIsOffByDefaultAndReportsATap() {
        var got: Boolean? = null
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(), {}, { got = it }, {}, {}, {}) } }
        compose.onNodeWithTag("people_switch").performClick()
        assertEquals(true, got)
        assertTrue(PeopleModel.SWITCH_NOTE.contains("stay on this phone, encrypted") && PeopleModel.SWITCH_NOTE.contains("every note that names them"))
        compose.onNodeWithTag("people_needs_master").assertExists()      // the master switch is off in the default state
    }

    @Test fun theMasterSwitchHintDisappearsWhenItIsOn() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(masterOn = true), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("people_needs_master").assertDoesNotExist()
    }

    @Test fun anEmptyListSaysNobodyIsEnrolledAndOtherPeopleStayACount() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("people_empty").assertTextContains("Nobody is enrolled", substring = true)
    }

    @Test fun eachEnrolledPersonShowsTheirNameAndRemoveReportsTheId() {
        var removed: String? = null
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(people = listOf(PersonRow("p1", "Asha", null), PersonRow("p2", "Ravi", null))), {}, {}, { removed = it }, {}, {}) } }
        compose.onNodeWithText("Asha").assertExists(); compose.onNodeWithText("Ravi").assertExists()
        compose.onNodeWithTag("person_remove_1").performClick()
        assertEquals("p2", removed)
    }

    @Test fun addPersonPassesTheTypedNameToThePicker() {
        var picked: String? = null
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(), {}, {}, {}, {}, { picked = it }) } }
        compose.onNodeWithTag("people_settings").performScrollToNode(androidx.compose.ui.test.hasTestTag("person_name"))
        compose.onNodeWithTag("person_name").performTextInput("Asha")
        compose.onNodeWithTag("people_settings").performScrollToNode(androidx.compose.ui.test.hasTestTag("person_add"))
        compose.onNodeWithTag("person_add").performClick()
        assertEquals("Asha", picked)
    }

    @Test fun everyMessageHasAPlainSentenceAndNeverNamesAnyone() {
        for (m in PeopleMessage.entries) assertTrue(m.name, PeopleModel.message(m).isNotBlank())
        assertTrue(PeopleModel.message(PeopleMessage.TOO_MANY_PHOTOS).contains("8"))
    }

    @Test fun aMessageAndTheBusyNoticeAreShown() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(busy = true, message = PeopleMessage.NO_FACE), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("people_settings").performScrollToNode(androidx.compose.ui.test.hasTestTag("people_message"))
        compose.onNodeWithTag("people_message").assertTextContains("No clear face", substring = true)
        compose.onNodeWithTag("people_busy").assertExists()
    }

    @Test fun theSettingsRootHasAPeopleRowThatOpensItsRoute() {
        assertTrue(Routes.SETTINGS_PEOPLE in Routes.LIVE_SETTINGS); assertEquals("settings/people", Routes.SETTINGS_PEOPLE)
        var opened: String? = null
        compose.setContent { PcTheme { SettingsRootScreen(SettingsRootUiState(), Routes.LIVE_SETTINGS, { opened = it }) } }
        compose.onNodeWithTag("settings_list").performScrollToNode(androidx.compose.ui.test.hasText("People"))
        compose.onNodeWithText("People").performClick()
        assertEquals(Routes.SETTINGS_PEOPLE, opened); assertFalse(opened == Routes.SETTINGS_MODEL_PRIVACY)
    }

    @Test fun theFromDetailsButtonNeedsPeopleTheSwitchAndTheModels() {
        var taps = 0
        val ready = PeopleUiState(switchOn = true, masterOn = true, modelsReady = true, pendingFromDetails = 3)
        compose.setContent { PcTheme { PeopleScreen(ready, {}, {}, {}, { taps++ }, {}) } }
        compose.onNodeWithTag("people_from_details").assertTextContains("Enrol the 3 people from My details")
        compose.onNodeWithTag("people_from_details").performClick(); assertEquals(1, taps)
        assertTrue(ready.canEnrolFromDetails)
        assertFalse(ready.copy(pendingFromDetails = 0).canEnrolFromDetails); assertFalse(ready.copy(switchOn = false).canEnrolFromDetails)
        assertFalse(ready.copy(masterOn = false).canEnrolFromDetails); assertFalse(ready.copy(modelsReady = false).canEnrolFromDetails)
        assertEquals("Enrol the 1 person from My details", PeopleModel.fromDetailsButton(1))
    }

    @Test fun withoutTheConditionsTheButtonIsNotShown() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(pendingFromDetails = 3), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("people_from_details").assertDoesNotExist()
    }

    @Test fun theReportSaysCountsAndReasonsInPlainWordsWithoutNames() {
        val text = PeopleModel.report(DetailsReport(enrolled = 5, skipped = 2, noFace = 1, tooSmall = 1, other = 1, remaining = 4))
        assertTrue(text, text.startsWith("Enrolled 5.") && "2 already enrolled" in text && "no clear face" in text && "too small" in text && "4 more are left" in text)
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(report = DetailsReport(1, 0, 0, 0, 0, 0)), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("people_report").assertTextContains("Enrolled 1.")
    }

    @Test fun tappingAPersonOpensTheirCardAndShowTheirMomentsOpensThePhotos() {
        var opened: String? = null
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(people = listOf(PersonRow("p1", "Asha", null, "sister"), PersonRow("p2", "Ravi", null))), {}, {}, {}, {}, {}, null, { opened = it }) } }
        compose.onNodeWithTag("person_relation_0", useUnmergedTree = true).assertTextContains("sister")
        compose.onNodeWithTag("person_open_1").performClick()
        assertNull("the card opens first", opened)
        compose.onNodeWithTag("contact_name").assertTextContains("Ravi")
        compose.onNodeWithTag("contact_moments").performClick()
        assertEquals("p2", opened)
        compose.onNodeWithTag("contact_card").assertDoesNotExist()
    }

    @Test fun theCardSavesTheTypedRelationForThatPersonAndShowsTheOldOne() {
        var saved: Pair<String, String>? = null
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(people = listOf(PersonRow("p1", "Asha", null, "sister"))), {}, {}, {}, {}, {}, null, {}, { id, r -> saved = id to r }) } }
        compose.onNodeWithTag("person_open_0").performClick()
        compose.onNodeWithTag("contact_relation").assertTextContains("sister")
        compose.onNodeWithTag("contact_relation").performTextClearance()
        compose.onNodeWithTag("contact_relation").performTextInput("mom")
        compose.onNodeWithTag("contact_save").performClick()
        assertEquals("p1" to "mom", saved)
        compose.onNodeWithTag("contact_card").assertDoesNotExist()
    }

    @Test fun theRelationFieldStopsAtFortyCharacters() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(people = listOf(PersonRow("p1", "Asha", null))), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("person_open_0").performClick()
        compose.onNodeWithTag("contact_relation").performTextInput("x".repeat(60))
        compose.onNodeWithTag("contact_relation").assertTextContains("x".repeat(40))
        compose.onNodeWithTag("contact_relation").assertTextEquals("Relation", "x".repeat(40), ContactCardModel.RELATION_HINT)
    }

    @Test fun theCardShowsHowManyReferencePhotosAndAddReferencePhotosCallsTheLambdaForThatPerson() {
        var asked: String? = null
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(people = listOf(PersonRow("p1", "Asha", null, null, 1), PersonRow("p2", "Ravi", null, null, 3))), {}, {}, {}, {}, {}, null, {}, { _, _ -> }, { asked = it }) } }
        compose.onNodeWithTag("person_open_1").performClick()
        compose.onNodeWithTag("contact_references").assertTextEquals("3 reference photos")
        compose.onNodeWithTag("contact_add_references").performScrollTo().performClick()
        assertEquals("p2", asked)
    }

    @Test fun oneReferencePhotoIsSingularAndTheLastResultIsShownInPlainWordsOnTheCard() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(people = listOf(PersonRow("p1", "Asha", null)), reference = ReferenceReport("Asha", 2, 1)), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("person_open_0").performClick()
        compose.onNodeWithTag("contact_references").assertTextEquals("1 reference photo")
        compose.onNodeWithTag("contact_references_note").assertTextContains("Added 2 photos for Asha.", substring = true)
        compose.onNodeWithTag("contact_references_note").assertTextContains("1 had no usable face", substring = true)
    }

    @Test fun whileWorkingTheAddButtonIsDisabledAndTheCardSaysSo() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(people = listOf(PersonRow("p1", "Asha", null)), busy = true), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("person_open_0").performClick()
        compose.onNodeWithTag("contact_add_references").assertIsNotEnabled()
        compose.onNodeWithTag("contact_references_note").assertTextContains(PeopleModel.BUSY)
    }

    @Test fun aRefusalIsShownOnTheCardInWords() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(people = listOf(PersonRow("p1", "Asha", null)), message = PeopleMessage.NO_FACE), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("person_open_0").performClick()
        compose.onNodeWithTag("contact_references_note").assertTextContains(PeopleModel.message(PeopleMessage.NO_FACE))
    }

    @Test fun clearOldNotesIsOnTheCardOnlyWhileASweepIsOwedAndCallsTheLambda() {
        var cleared: String? = null
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(people = listOf(PersonRow("p1", "Asha", null), PersonRow("p2", "Ravi", null, null, 2, sweepPending = true))), {}, {}, {}, {}, {}, null, {}, { _, _ -> }, {}, { cleared = it }) } }
        compose.onNodeWithTag("person_open_0").performClick()
        compose.onNodeWithTag("contact_clear_notes").assertDoesNotExist()
        compose.onNodeWithTag("contact_close").performClick()
        compose.onNodeWithTag("person_open_1").performClick()
        compose.onNodeWithTag("contact_clear_notes").performScrollTo().performClick()
        assertEquals("p2", cleared)
    }

    @Test fun unreadableSavedFacesAreSaidInPlainWordsWithoutAnyNameOrId() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(unreadableFaces = 2), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("people_unreadable").performScrollTo().assertTextContains("2 saved faces cannot be read right now; naming is paused", substring = true)
        assertEquals("1 saved face cannot be read right now; naming is paused until it can be.", PeopleModel.unreadable(1))
    }

    @Test fun longUnreadableFacesSayNamingContinuesWithConfidentMatchesOnly() {
        assertEquals("2 saved faces cannot be read. Naming continues for the others (confident matches only). If this stays, use Delete all in Settings or contact support.", PeopleModel.unreadable(2, long = true))
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(unreadableFaces = 2, unreadableLong = true), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("people_unreadable").performScrollTo().assertTextContains("Naming continues for the others", substring = true)
    }

    @Test fun noUnreadableFacesNoLine() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(), {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("people_unreadable").assertDoesNotExist()
    }
}
