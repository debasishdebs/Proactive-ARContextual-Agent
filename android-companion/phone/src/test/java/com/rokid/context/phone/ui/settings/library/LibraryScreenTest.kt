package com.rokid.context.phone.ui.settings.library

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.ui.theme.PcTheme
import com.rokid.context.phone.ui.settings.SettingsRootScreen
import com.rokid.context.phone.ui.settings.SettingsRootUiState
import com.rokid.context.phone.ui.settings.people.PeopleModel
import com.rokid.context.phone.ui.shell.Routes
import com.rokid.context.work.library.LibraryObject
import com.rokid.context.work.library.ObjectRefusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The Library screen on fakes: its four tabs, the lists and their lambdas, the Add object flow and the object detail. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class LibraryScreenTest {
    @get:Rule val compose = createComposeRule()

    private var state by mutableStateOf(LibraryUiState(loading = false))
    private val calls = ArrayList<String>()
    private val asha = LibraryPerson("Asha", "Friend", null)
    private val ravi = LibraryPerson("Ravi", null, null)
    private val drill = LibraryObject("o1", "Drill", "Tool", "in the shed", listOf(0, 3), listOf(1))

    private fun show(initialTab: Int = 0) = compose.setContent {
        PcTheme {
            LibraryScreen(
                state, back = { calls += "back" }, onOpenPeople = { calls += "people" }, onOpenVehicles = { calls += "vehicles" }, onOpenPlaceGuide = { calls += "places" },
                onAdd = { n, c, no -> calls += "add:$n|$c|$no" }, onUpdate = { id, n, c, no -> calls += "update:$id|$n|$c|$no" }, onDelete = { calls += "delete:$it" },
                onPickPhotos = { id, p -> calls += "pick:$id|$p" }, onRemovePhoto = { id, p, n -> calls += "remove:$id|$p|$n" }, loadPhoto = { _, _, _ -> null },
                onDismiss = { calls += "dismiss" }, onCreatedShown = { calls += "created-shown" }, initialTab = initialTab,
            )
        }
    }

    private fun see(tag: String) { compose.onNodeWithTag("library_settings").performScrollToNode(hasTestTag(tag)) }
    private fun tap(tag: String) { see(tag); compose.onNodeWithTag(tag).performClick() }
    private fun type(tag: String, text: String) { see(tag); compose.onNodeWithTag(tag).performTextInput(text) }
    /** Scrolls to the node, then gives it (the unmerged tree for text inside a clickable row). */
    private fun node(tag: String, unmerged: Boolean = false) = compose.onNodeWithTag(tag, useUnmergedTree = unmerged).also { see(tag) }
    /** Opens a dropdown and taps its item (the menu is a popup: it is not scrolled to). */
    private fun pick(tag: String, i: Int) { tap(tag); compose.onNodeWithTag("${tag}_$i").performSemanticsAction(SemanticsActions.OnClick) }
    private fun set(s: LibraryUiState) { compose.runOnIdle { state = s }; compose.waitForIdle() }

    @Test fun thereAreFourTabsInOrder() {
        show()
        for (i in 0..3) compose.onNodeWithTag("library_tab_$i").assertExists()
        assertEquals(listOf("People", "Vehicles", "Places", "Objects"), LibraryModel.TABS)
        compose.onNodeWithTag("library_tab_3").performClick()
        compose.onNodeWithTag("library_objects_note").assertTextEquals(LibraryModel.OBJECTS_NOTE)
        assertEquals("Saved for later use: automatic recognition of objects comes later.", LibraryModel.OBJECTS_NOTE)
    }

    @Test fun thePeopleTabListsThePeopleAndEveryRowAndButtonOpensThePeoplePage() {
        state = LibraryUiState(loading = false, people = listOf(asha, ravi)); show()
        compose.onNodeWithTag("library_people_count").assertTextContains("People: 2")
        compose.onNodeWithTag("library_person_0").assertExists(); compose.onNodeWithTag("library_person_1").assertExists()
        see("library_person_0"); compose.onNodeWithTag("library_person_relation_0", useUnmergedTree = true).assertTextEquals("Friend"); compose.onNodeWithTag("library_person_relation_1", useUnmergedTree = true).assertDoesNotExist()
        tap("library_person_0"); tap("library_person_1"); tap("library_add_person"); tap("library_manage_people")
        assertEquals(listOf("people", "people", "people", "people"), calls)
    }

    @Test fun anUnreadableRosterShowsThePlainLineAndNothingElse() {
        state = LibraryUiState(loading = false, peopleBlocked = true, people = listOf(asha)); show()
        compose.onNodeWithTag("library_people_unreadable").assertTextEquals(LibraryModel.PEOPLE_UNREADABLE)
        compose.onNodeWithTag("library_person_0").assertDoesNotExist(); compose.onNodeWithTag("library_add_person").assertDoesNotExist(); compose.onNodeWithTag("library_people_count").assertDoesNotExist()
        compose.onAllNodesWithText("Asha").assertCountEquals(0)
    }

    @Test fun someUnreadableFacesAreSaidInTheExistingWordsAboveTheReadablePeople() {
        state = LibraryUiState(loading = false, people = listOf(asha), peopleUnreadable = 2); show()
        compose.onNodeWithTag("library_people_unreadable").assertTextEquals(PeopleModel.unreadable(2))
        compose.onNodeWithTag("library_person_0").assertExists()
    }

    @Test fun theVehiclesTabListsLabelAndKindNeverAPlate() {
        state = LibraryUiState(loading = false, vehicles = listOf(LibraryVehicle("Family car", "car"), LibraryVehicle("Scooter", "motorcycle"))); show(1)
        compose.onNodeWithTag("library_vehicles_count").assertTextContains("Vehicles: 2")
        compose.onNodeWithTag("library_vehicle_0").assertExists(); compose.onNodeWithTag("library_vehicle_1").assertExists()
        compose.onAllNodesWithText("Family car").assertCountEquals(1); compose.onAllNodesWithText("motorcycle").assertCountEquals(1)
        tap("library_vehicle_1"); tap("library_add_vehicle"); tap("library_manage_vehicles"); tap("library_vehicle_0")
        assertEquals(listOf("vehicles", "vehicles", "vehicles", "vehicles"), calls)
    }

    @Test fun noPlateReachesTheVehiclesTabInTheTypesOrTheSources() {
        assertEquals(setOf("label", "kind"), LibraryVehicle::class.java.declaredFields.map { it.name }.filterNot { it.startsWith("$") }.toSet())
        val dir = java.io.File("src/main/java/com/rokid/context/phone/ui/settings/library").takeIf { it.isDirectory } ?: java.io.File("phone/src/main/java/com/rokid/context/phone/ui/settings/library")
        val text = dir.listFiles { f -> f.extension == "kt" }!!.joinToString("\n") { it.readText() }
        assertTrue("sources found", "LibraryVehicle" in text)
        assertTrue("no plate or registration is read here", !Regex("(?i)plate|registration|\\.reg\\b").containsMatchIn(text))
    }

    @Test fun thePlacesTabListsTheNamesAndOpensThePlaceGuide() {
        state = LibraryUiState(loading = false, places = listOf("Fake cafe", "Fake gate")); show(2)
        compose.onNodeWithTag("library_places_count").assertTextContains("Places: 2")
        tap("library_place_1"); tap("library_open_place_guide"); tap("library_place_0")
        assertEquals(listOf("places", "places", "places"), calls)
    }

    @Test fun theEmptyTabsSaySo() {
        show(); compose.onNodeWithTag("library_people_empty").assertExists()
        compose.onNodeWithTag("library_tab_1").performClick(); compose.onNodeWithTag("library_vehicles_empty").assertExists()
        compose.onNodeWithTag("library_tab_2").performClick(); compose.onNodeWithTag("library_places_empty").assertExists()
        compose.onNodeWithTag("library_tab_3").performClick(); compose.onNodeWithTag("library_objects_empty").assertExists()
    }

    @Test fun theObjectListShowsNameCategoryAndCounts() {
        state = LibraryUiState(loading = false, objects = listOf(drill)); show(3)
        compose.onNodeWithTag("object_row_0").assertExists(); see("object_row_0"); compose.onNodeWithTag("object_line_0", useUnmergedTree = true).assertTextEquals("Tool · 2 like this · 1 not this")
        compose.onNodeWithTag("library_objects_count").assertTextContains("Objects: 1")
    }

    @Test fun blankAndTooLongNamesAreRefusedBeforeAnythingIsSent() {
        show(3); tap("object_add")
        tap("object_new_submit")
        node("object_new_error").assertTextEquals(LibraryModel.refusal(ObjectRefusal.NAME)); assertTrue(calls.isEmpty())
        type("object_new_name", "x".repeat(41)); tap("object_new_submit")
        node("object_new_error").assertTextEquals(LibraryModel.refusal(ObjectRefusal.NAME))
        assertTrue(calls.isEmpty())
    }

    @Test fun aPresetCategoryAndNotesAreSent() {
        show(3); tap("object_add")
        type("object_new_name", "  Kettle "); pick("object_new_category", 2); type("object_new_notes", "blue")
        tap("object_new_submit")
        assertEquals(listOf("add:Kettle|Appliance|blue"), calls)
    }

    @Test fun aCustomCategoryIsTypedAndItsLengthIsChecked() {
        show(3); tap("object_add")
        type("object_new_name", "Kettle"); pick("object_new_category", 11)
        tap("object_new_submit"); node("object_new_error").assertTextEquals(LibraryModel.refusal(ObjectRefusal.CATEGORY))
        type("object_new_custom", "c".repeat(31)); tap("object_new_submit")
        node("object_new_error").assertTextEquals(LibraryModel.refusal(ObjectRefusal.CATEGORY)); assertTrue(calls.isEmpty())
    }

    @Test fun aValidCustomCategoryIsSent() {
        show(3); tap("object_add")
        type("object_new_name", "Kettle"); pick("object_new_category", 11); type("object_new_custom", " Camping "); tap("object_new_submit")
        assertEquals(listOf("add:Kettle|Camping|"), calls)
    }

    @Test fun overlongNotesAreRefusedBeforeAnythingIsSent() {
        show(3); tap("object_add"); type("object_new_name", "Kettle"); pick("object_new_category", 0); type("object_new_notes", "n".repeat(201)); tap("object_new_submit")
        node("object_new_error").assertTextEquals(LibraryModel.refusal(ObjectRefusal.NOTES)); assertTrue(calls.isEmpty())
    }

    @Test fun aNewObjectOpensItsDetailOnceAndIsAcknowledged() {
        state = LibraryUiState(loading = false, objects = listOf(drill), created = "o1"); show(3)
        compose.waitForIdle()
        compose.onNodeWithTag("object_edit_name").assertExists()
        assertEquals(listOf("created-shown"), calls)
    }

    @Test fun theDetailRenamesChangesCategoryManagesPhotosAndDeletesWithAConfirm() {
        state = LibraryUiState(loading = false, objects = listOf(drill)); show(3)
        tap("object_row_0")
        node("object_pos_count").assertTextEquals("2 of 8"); node("object_neg_count").assertTextEquals("1 of 8")
        node("object_pos_photo_3_missing").assertExists()   // the photo could not be read: said in words
        tap("object_pos_remove_3"); tap("object_neg_remove_1"); tap("object_add_positive"); tap("object_add_negative")
        assertEquals(listOf("remove:o1|true|3", "remove:o1|false|1", "pick:o1|true", "pick:o1|false"), calls); calls.clear()
        type("object_edit_name", "Big "); pick("object_edit_category", 1); tap("object_edit_submit")
        assertEquals(listOf("update:o1|Big Drill|Electronics|in the shed"), calls); calls.clear()
        tap("object_delete"); compose.onNodeWithTag("object_delete_dialog").assertExists(); assertTrue(calls.isEmpty())
        compose.onNodeWithTag("object_delete_cancel").performClick(); assertTrue(calls.isEmpty())
        tap("object_delete"); compose.onNodeWithTag("object_delete_confirm").performClick()
        assertEquals(listOf("delete:o1"), calls)
        compose.onNodeWithTag("object_add").assertExists()   // back on the list
    }

    @Test fun aCustomCategoryOfAnObjectComesBackInTheDetail() {
        state = LibraryUiState(loading = false, objects = listOf(drill.copy(category = "Camping"))); show(3)
        tap("object_row_0"); tap("object_edit_submit")
        assertEquals(listOf("update:o1|Drill|Camping|in the shed"), calls)
    }

    @Test fun anUnreadableObjectIsListedAndCanBeRemoved() {
        state = LibraryUiState(loading = false, objects = listOf(drill), unreadableObjects = listOf("bad-1"), hiddenFiles = 1); show(3)
        compose.onNodeWithTag("object_unreadable_0").assertTextEquals(LibraryModel.UNREADABLE_OBJECT)
        compose.onNodeWithTag("library_objects_hidden").assertExists()
        tap("object_unreadable_remove_0"); assertEquals(listOf("delete:bad-1"), calls)
    }

    @Test fun anUnlistableLibraryOffersNoChange() {
        state = LibraryUiState(loading = false, objectsReadable = false); show(3)
        compose.onNodeWithTag("library_objects_unreadable").assertTextEquals(LibraryModel.OBJECTS_UNREADABLE_LIST); compose.onNodeWithTag("object_add").assertDoesNotExist()
    }

    @Test fun aMessageIsShownAndTheButtonsWaitWhileBusy() {
        state = LibraryUiState(loading = false, objects = listOf(drill), message = LibraryModel.refusal(ObjectRefusal.DUPLICATE), messageIsError = true, busy = true); show(3)
        compose.onNodeWithTag("library_message").assertTextEquals(LibraryModel.refusal(ObjectRefusal.DUPLICATE))
        compose.onNodeWithTag("object_add").assertIsNotEnabled()
        set(state.copy(busy = false)); compose.onNodeWithTag("object_add").assertIsEnabled()
    }

    @Test fun everyRefusalHasPlainDistinctWordsAndTheCapsAreNamed() {
        for (r in ObjectRefusal.entries) assertTrue("$r", LibraryModel.refusal(r).length > 10)
        assertEquals(ObjectRefusal.entries.size, ObjectRefusal.entries.map { LibraryModel.refusal(it) }.toSet().size)
        assertTrue("100" in LibraryModel.refusal(ObjectRefusal.TOO_MANY_OBJECTS)); assertTrue("8" in LibraryModel.refusal(ObjectRefusal.TOO_MANY_PHOTOS)); assertTrue("16" in LibraryModel.refusal(ObjectRefusal.TOO_MANY_PHOTOS))
        assertEquals("Added 2 photos. 1 not added. That file is not a photo this phone can read.".replace("1 not added", "Not added"), LibraryModel.photosReport(2, listOf(ObjectRefusal.NOT_AN_IMAGE)))
        assertEquals("Added 1 photo.", LibraryModel.photosReport(1, emptyList()))
    }

    // Review (c) and (g).
    @Test fun aBlankedVehicleLabelShowsOnlyTheKind() {
        state = LibraryUiState(loading = false, vehicles = listOf(LibraryVehicle("", "car"))); show(1)
        compose.onAllNodesWithText("car").assertCountEquals(1)
    }

    @Test fun wipeMyDetailsIsEnabledWhenOnlyObjectsExist() {
        compose.setContent { PcTheme { com.rokid.context.phone.ui.settings.mydetails.MyDetailsScreen(com.rokid.context.phone.ui.settings.mydetails.MyDetailsUiState(counts = com.rokid.context.work.mydetails.DetailCounts(objects = 2), loading = false), {}, {}, {}, {}) } }
        compose.onNodeWithTag("my_details_settings").performScrollToNode(hasTestTag("my_details_wipe"))
        compose.onNodeWithTag("my_details_wipe").assertIsEnabled()
    }

    @Test fun libraryIsALiveSettingsRowThatOpensItsRoute() {
        assertEquals("settings/library", Routes.SETTINGS_LIBRARY); assertTrue(Routes.SETTINGS_LIBRARY in Routes.LIVE_SETTINGS)
        var opened: String? = null
        compose.setContent { PcTheme { SettingsRootScreen(SettingsRootUiState(), Routes.LIVE_SETTINGS, { opened = it }) } }
        compose.onNodeWithTag("settings_list").performScrollToNode(hasText(LibraryModel.ROW_TITLE))
        compose.onNodeWithText(LibraryModel.ROW_TITLE).performClick()
        assertEquals(Routes.SETTINGS_LIBRARY, opened)
    }
}
