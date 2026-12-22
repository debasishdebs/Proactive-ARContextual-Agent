package com.rokid.context.phone.ui.settings.mydetails

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.ui.theme.PcTheme
import com.rokid.context.phone.ui.settings.SettingsRootScreen
import com.rokid.context.phone.ui.settings.SettingsRootUiState
import com.rokid.context.phone.ui.shell.Routes
import com.rokid.context.work.mydetails.DetailCounts
import com.rokid.context.work.mydetails.DetailKind
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.MyDetailsStore
import com.rokid.context.work.mydetails.Refusal
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class MyDetailsScreenTest {
    @get:Rule val compose = createComposeRule()
    private val counts = DetailCounts(vehicles = 1, people = 2, photos = 3, bluetooth = 1, places = 0, numbers = 2)

    @Test fun everyRefusalHasPlainWordsAndSaysNothingWasImported() {
        for (r in Refusal.entries) {
            val w = MyDetailsModel.refusal(r)
            assertTrue("$r: $w", w.length > 30 && w.endsWith("Nothing was imported."))
        }
        assertEquals("every refusal reads differently", Refusal.entries.size, Refusal.entries.map { MyDetailsModel.refusal(it) }.toSet().size)
    }

    @Test fun theVehiclesAndPeopleRowsOpenTheirPagesAndTheOtherRowsAreNotClickable() {
        var people = 0; var vehicles = 0
        compose.setContent { PcTheme { MyDetailsScreen(MyDetailsUiState(counts = counts, loading = false), {}, {}, {}, {}, { people++ }, { vehicles++ }) } }
        compose.onNodeWithTag("my_details_open_people").performClick()
        assertEquals(1, people); assertEquals(0, vehicles)
        compose.onNodeWithTag("my_details_open_vehicles").performClick()
        assertEquals(1, vehicles)
        compose.onNodeWithContentDescription("People: 2 (3 photos), opens People settings").assertHasClickAction()
        compose.onNodeWithContentDescription("Vehicles: 1, opens My vehicles").assertHasClickAction()
        for (k in listOf("bluetooth", "places", "numbers")) { compose.onNodeWithTag("my_details_open_$k").assertDoesNotExist(); compose.onNodeWithTag("my_details_count_$k").assertHasNoClickAction(); compose.onNodeWithTag("my_details_count_$k").performClick() }
        assertEquals(1, people); assertEquals(1, vehicles)
    }

    @Test fun whileAWriteRunsThePeopleAndVehiclesRowsDoNotNavigate() {
        var opened = 0
        compose.setContent { PcTheme { MyDetailsScreen(MyDetailsUiState(counts = counts, loading = false, busy = true), {}, {}, {}, {}, { opened++ }, { opened++ }) } }
        for (k in listOf("people", "vehicles")) { compose.onNodeWithTag("my_details_open_$k").assertDoesNotExist(); compose.onNodeWithTag("my_details_count_$k").performClick() }
        assertEquals(0, opened)
    }

    @Test fun theScreenShowsCountsPerKindAndNeverValues() {
        compose.setContent { PcTheme { MyDetailsScreen(MyDetailsUiState(counts = counts, loading = false), {}, {}, {}, {}) } }
        compose.onNodeWithTag("my_details_count_vehicles").assertTextContains("Vehicles: 1")
        compose.onNodeWithTag("my_details_count_people").assertTextContains("People: 2 (3 photos)")
        compose.onNodeWithTag("my_details_count_numbers").assertTextContains("Numbers: 2")
        compose.onNodeWithTag("my_details_note").assertTextContains("encrypted copy", substring = true)
    }

    @Test fun importReportsATapAndIsDisabledWhileBusy() {
        var taps = 0; var busy by mutableStateOf(false)
        compose.setContent { PcTheme { MyDetailsScreen(MyDetailsUiState(counts = counts, loading = false, busy = busy), {}, { taps++ }, {}, {}) } }
        compose.onNodeWithTag("my_details_import").assertIsEnabled().performClick(); assertEquals(1, taps)
        busy = true; compose.waitForIdle(); compose.onNodeWithTag("my_details_import").assertIsNotEnabled()
    }

    @Test fun aResultMessageIsShownAsErrorOrNot() {
        compose.setContent { PcTheme { MyDetailsScreen(MyDetailsUiState(loading = false, message = MyDetailsModel.refusal(Refusal.BAD_PATH), messageIsError = true), {}, {}, {}, {}) } }
        compose.onNodeWithTag("my_details_message").assertTextContains("not allowed", substring = true)
    }

    @Test fun removeIsOfferedPerKindOnlyWhereThereIsSomething() {
        val removed = mutableListOf<DetailKind>()
        compose.setContent { PcTheme { MyDetailsScreen(MyDetailsUiState(counts = counts, loading = false), {}, {}, { removed += it }, {}) } }
        compose.onNodeWithTag("my_details_settings").performScrollToNode(hasTestTag("my_details_remove_numbers"))
        compose.onNodeWithTag("my_details_remove_places").assertIsNotEnabled()
        compose.onNodeWithTag("my_details_remove_people").assertIsEnabled().performClick()
        compose.onNodeWithTag("my_details_remove_numbers").performClick()
        assertEquals(listOf(DetailKind.PEOPLE, DetailKind.NUMBERS), removed)
    }

    @Test fun wipeNeedsAConfirmationAndKeepCancelsIt() {
        var wiped = 0
        compose.setContent { PcTheme { MyDetailsScreen(MyDetailsUiState(counts = counts, loading = false), {}, {}, {}, { wiped++ }) } }
        compose.onNodeWithTag("my_details_settings").performScrollToNode(hasTestTag("my_details_wipe"))
        compose.onNodeWithTag("my_details_wipe").performClick()
        compose.onNodeWithTag("my_details_wipe_dialog").assertExists(); assertEquals(0, wiped)
        compose.onNodeWithTag("my_details_wipe_cancel").performClick(); assertEquals(0, wiped)
        compose.onNodeWithTag("my_details_wipe").performClick(); compose.onNodeWithTag("my_details_wipe_confirm").performClick()
        assertEquals(1, wiped)
    }

    @Test fun wipeIsDisabledWhenThereIsNothingToWipe() {
        compose.setContent { PcTheme { MyDetailsScreen(MyDetailsUiState(loading = false), {}, {}, {}, {}) } }
        compose.onNodeWithTag("my_details_settings").performScrollToNode(hasTestTag("my_details_wipe"))
        compose.onNodeWithTag("my_details_wipe").assertIsNotEnabled()
    }

    @Test fun loadingShowsNoCounts() {
        compose.setContent { PcTheme { MyDetailsScreen(MyDetailsUiState(), {}, {}, {}, {}) } }
        compose.onNodeWithTag("my_details_loading").assertExists(); compose.onNodeWithTag("my_details_count_vehicles").assertDoesNotExist()
    }

    @Test fun theSettingsRootHasAMyDetailsRowThatOpensItsRoute() {
        assertEquals("settings/my-details", Routes.SETTINGS_MY_DETAILS)
        assertTrue(Routes.SETTINGS_MY_DETAILS in Routes.LIVE_SETTINGS)
        var opened: String? = null
        compose.setContent { PcTheme { SettingsRootScreen(SettingsRootUiState(), Routes.LIVE_SETTINGS, { opened = it }) } }
        compose.onNodeWithTag("settings_list").performScrollToNode(hasText(MyDetailsModel.ROW_TITLE))
        compose.onNodeWithText(MyDetailsModel.ROW_TITLE).performClick()
        assertEquals(Routes.SETTINGS_MY_DETAILS, opened)
    }

    // --- the production control, on an in-memory store ---
    private val ctx = ApplicationProvider.getApplicationContext<Application>()
    private fun zip(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> entries.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } } }.toByteArray()
    private val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)

    private fun AndroidMyDetailsControl.await(pred: (MyDetailsUiState) -> Boolean) = runBlocking { withTimeout(20_000) { state.first(pred) } }

    @Test fun importingAValidPackStoresItAndSaysSo() {
        val details = MyDetailsStore(ctx, InMemorySecureStore()); val control = AndroidMyDetailsControl(ctx, details)
        val pack = zip("manifest.json" to """{"v":1,"vehicles":[{"label":"Tata Nexon","kind":"car","plate":"23BH4235A"}],"people":[{"name":"Asha","photos":["a.jpg"]}],"numbers":[{"label":"Flat","value":"B204"}]}""".toByteArray(), "a.jpg" to jpg)
        control.importPack { ByteArrayInputStream(pack) }
        val s = control.await { !it.busy && it.message != null }
        assertFalse(s.messageIsError); assertEquals(DetailCounts(vehicles = 1, people = 1, photos = 1, numbers = 1), s.counts)
        assertTrue(s.message!!.startsWith("Imported:")); assertFalse("no value in the message", s.message!!.contains("Asha") || s.message!!.contains("B204") || s.message!!.contains("23BH4235A"))
        control.remove(DetailKind.NUMBERS); assertEquals(0, control.await { it.counts.numbers == 0 }.counts.numbers)
        control.wipe(); assertEquals(0, control.await { it.message == MyDetailsModel.WIPED }.counts.total)
        control.close()
    }

    @Test fun aBadPackIsRefusedInPlainWordsAndTheOldDetailsStay() {
        val details = MyDetailsStore(ctx, InMemorySecureStore()); val control = AndroidMyDetailsControl(ctx, details)
        control.importPack { ByteArrayInputStream(zip("manifest.json" to """{"v":1,"numbers":[{"label":"Flat","value":"B204"}]}""".toByteArray())) }
        control.await { !it.busy && it.counts.numbers == 1 }
        control.importPack { ByteArrayInputStream(zip("manifest.json" to """{"v":1}""".toByteArray(), "../evil.jpg" to jpg)) }
        val s = control.await { it.messageIsError && !it.busy }
        assertEquals(MyDetailsModel.refusal(Refusal.BAD_PATH), s.message); assertEquals("the earlier details are untouched", 1, s.counts.numbers)
        control.importPack { null }
        assertEquals(MyDetailsModel.NOTHING_TO_IMPORT, control.await { it.message == MyDetailsModel.NOTHING_TO_IMPORT }.message)
        control.close()
    }

    @Test fun anUnlistableStoreShowsAFailureAndNeverCrashes() {
        val inner = InMemorySecureStore()
        val broken = object : com.rokid.context.work.mydetails.SecureStore by inner {
            override suspend fun names(prefix: String): List<String> = throw java.io.IOException("unlistable")
            override suspend fun get(name: String): ByteArray? = throw java.io.IOException("unreadable")
            override suspend fun getChecked(name: String): com.rokid.context.work.mydetails.StoreRead = throw java.io.IOException("unreadable")
        }
        val control = AndroidMyDetailsControl(ctx, MyDetailsStore(ctx, broken))
        control.wipe()
        assertTrue(control.await { it.message == MyDetailsModel.NOT_REMOVED }.messageIsError)
        control.refresh(); control.remove(DetailKind.PEOPLE)
        assertTrue(control.await { it.message == MyDetailsModel.NOT_REMOVED }.messageIsError)
        control.close()
    }
}
