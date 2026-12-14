package com.rokid.context.phone.ui.list

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.NormBox
import com.rokid.context.core.ui.components.BoxFraction
import com.rokid.context.core.ui.theme.PcTheme
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.phone.ui.Fixtures
import com.rokid.context.phone.ui.preview.ActivityData
import com.rokid.context.phone.ui.preview.FakeActivityData
import com.rokid.context.work.frames.detect.PersonPhotoIds
import com.rokid.context.work.frames.detect.PersonPhotoRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate

/** The REAL ListScreen over a RecordListSource opened with a person's opaque id (the route a tap on a person makes): both photos appear as rows with their face box. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xhdpi")
class PersonPhotosScreenTest {
    @get:Rule val compose = createComposeRule()
    private val id = "c0ffee00-1111-4222-8333-444455556666"
    private val frames = listOf(FrameEntity("f1", 1_000, "/p/f1.jpg", "rokid_glasses", "frame"), FrameEntity("f2", 2_000, "/p/f2.jpg", "rokid_glasses", "frame"))
    private val data: ActivityData = object : ActivityData by FakeActivityData(frames = frames) {
        override suspend fun personPhotos(personId: String) = if (personId == id) listOf(PersonPhotoRef("f2", NormBox(0.5f, 0.5f, 0.2f, 0.2f)), PersonPhotoRef("f1", NormBox(0.1f, 0.2f, 0.3f, 0.4f))) else emptyList()
    }

    private fun source() = RecordListSource(ListKind.PERSON_PHOTOS, listOf(PersonPhotoIds.of(id)), data, { Fixtures.ZONE }, { LocalDate.of(2026, 12, 14) }, onPreview = {})

    @Test fun anIdOnlySourceIsReadWithLoadNotThroughAPagerThatDoesNotExist() {
        val src = source()
        assertEquals(false, src.isPaged)
        assertEquals(true, RecordListSource(ListKind.FRAMES, emptyList(), data, { Fixtures.ZONE }, { LocalDate.of(2026, 12, 14) }, {}, scope = ListScope(com.rokid.context.phone.ui.activity.Period.TODAY, LocalDate.of(2026, 12, 14))).isPaged)
    }

    @Test fun twoPhotosOfThePersonAppearAsTwoRowsWithTheirBoxes() {
        val src = source()
        compose.setContent { PcTheme { ListScreen(src, onBack = {}, onMessage = {}) } }
        compose.waitForIdle()
        compose.onNodeWithTag("list_row_f2").assertExists(); compose.onNodeWithTag("list_row_f1").assertExists()
        compose.onNodeWithTag("list_photo_f2", useUnmergedTree = true).assertExists(); compose.onNodeWithTag("list_photo_f1", useUnmergedTree = true).assertExists()
        compose.onNodeWithText(ListKind.PERSON_PHOTOS.empty).assertDoesNotExist()
        val items = kotlinx.coroutines.runBlocking { src.load() }
        assertEquals(listOf("f2", "f1"), items.map { it.id })
        assertEquals(BoxFraction(0.5f, 0.5f, 0.2f, 0.2f), items[0].photo!!.box); assertNotNull(items[1].photo!!.box)
        assertTrue(items.all { it.photo!!.path != null })
    }

    @Test fun aPersonWithNoPhotosShowsTheEmptyState() {
        val src = RecordListSource(ListKind.PERSON_PHOTOS, listOf(PersonPhotoIds.of("someone-else")), data, { Fixtures.ZONE }, { LocalDate.of(2026, 12, 14) }, onPreview = {})
        compose.setContent { PcTheme { ListScreen(src, onBack = {}, onMessage = {}) } }
        compose.waitForIdle()
        compose.onNodeWithTag("list_row_f1").assertDoesNotExist()
        compose.onNodeWithText(ListKind.PERSON_PHOTOS.empty).assertExists()
    }
}
