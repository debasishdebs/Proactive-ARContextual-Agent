package com.rokid.context.phone.ui.list

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.ui.theme.PcTheme
import com.rokid.context.phone.ui.Fixtures
import com.rokid.context.phone.ui.Fixtures.TODAY
import com.rokid.context.phone.ui.preview.ActivityData
import com.rokid.context.phone.ui.preview.FakeActivityData
import com.rokid.context.work.frames.detect.PersonPhotoIds
import com.rokid.context.work.frames.detect.PersonPhotoRef
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** v1.24: the calendar is on every list that shows dated items, not only a list opened from an Activity tile. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xhdpi")
class ListCalendarScreenTest {
    @get:Rule val compose = createComposeRule()
    private val vms = mutableListOf<ListViewModel>()
    @After fun tearDown() { vms.forEach { it.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() } }

    private val now = Fixtures.at(TODAY, 9)
    private val old = Fixtures.at(TODAY.minusDays(30), 9)

    private fun show(kind: ListKind, ids: List<String>, data: ActivityData): ListViewModel {
        val vm = ListViewModel(kind, ids, null, data, { Fixtures.ZONE }, { TODAY }, SavedStateHandle()).also { vms += it }
        compose.setContent { PcTheme { ListScreen(vm.source, onBack = {}, onMessage = {}, filter = if (vm.canFilter) FilterUi(vm.filter, vm::applyFilter, vm::clearFilter) { TODAY } else null) } }
        compose.waitForIdle()
        return vm
    }

    @Test fun anUnscopedMomentsListHasACalendarThatFiltersAndClears() {
        val data = FakeActivityData(mems = listOf(Fixtures.memory("m1", "Coffee", now), Fixtures.memory("m2", "Old trip", old)), windowable = true)
        show(ListKind.MOMENTS, listOf("m1", "m2"), data)
        compose.onNodeWithContentDescription("Filter by date").assertExists()
        compose.onNodeWithTag("list_row_m1").assertExists(); compose.onNodeWithTag("list_row_m2").assertExists()
        compose.onNodeWithTag("list_filter_button").performClick()
        compose.onNodeWithTag("list_filter_dialog").assertExists(); compose.onNodeWithTag("list_filter_calendar").assertExists()
        compose.onNodeWithTag("list_filter_preset_today").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("list_filter_dialog").assertDoesNotExist()
        compose.onNodeWithTag("list_filter_chip").assertExists()
        compose.onNodeWithTag("list_row_m1").assertExists(); compose.onNodeWithTag("list_row_m2").assertDoesNotExist()
        compose.onNodeWithTag("list_filter_clear").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("list_filter_chip").assertDoesNotExist(); compose.onNodeWithTag("list_row_m2").assertExists()
    }

    @Test fun aPersonsPhotosListHasTheCalendarToo() {
        val id = PersonPhotoIds.of("c0ffee00-1111-4222-8333-444455556666")
        val base = FakeActivityData(frames = listOf(Fixtures.frame("f1", now), Fixtures.frame("f2", old)), windowable = true)
        val data = object : ActivityData by base { override suspend fun personPhotos(personId: String) = listOf(PersonPhotoRef("f1", null), PersonPhotoRef("f2", null)) }
        show(ListKind.PERSON_PHOTOS, listOf(id), data)
        compose.onNodeWithContentDescription("Filter by date").assertExists()
        compose.onNodeWithTag("list_filter_button").performClick()
        compose.onNodeWithTag("list_filter_preset_last_7").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("list_row_f1").assertExists(); compose.onNodeWithTag("list_row_f2").assertDoesNotExist()
    }

    @Test fun aListWhoseDataCannotBeWindowedShowsNoCalendar() {
        show(ListKind.ANSWERS, listOf("q1"), FakeActivityData(asks = listOf(Fixtures.ask("q1", now))))
        compose.onNodeWithContentDescription("Filter by date").assertDoesNotExist()
    }
}
