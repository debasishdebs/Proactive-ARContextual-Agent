package com.rokid.context.phone.ui.preview

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.ui.components.BoxFraction
import com.rokid.context.core.ui.components.BoxKind
import com.rokid.context.core.ui.components.LabelledBox
import com.rokid.context.core.ui.theme.PcTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class MomentPhotoTest {
    @get:Rule val compose = createComposeRule()

    private val boxes = listOf(
        LabelledBox(BoxFraction(0.1f, 0.1f, 0.3f, 0.3f), "Asha", BoxKind.CONFIDENT),
        LabelledBox(BoxFraction(0.5f, 0.5f, 0.3f, 0.3f), "Possibly Ravi", BoxKind.POSSIBLE),
    )

    private fun photo(): String {
        val f = File(ApplicationProvider.getApplicationContext<Application>().filesDir, "p.jpg").apply { parentFile?.mkdirs() }
        f.outputStream().use { Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it) }
        return f.absolutePath
    }

    private fun show(list: List<LabelledBox> = boxes) {
        val path = photo()
        compose.setContent { PcTheme { var on by rememberSaveable { mutableStateOf(true) }; Box { MomentPhoto(path, list, on, { on = it }, Modifier.fillMaxWidth().height(260.dp)) } } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("frame_box").fetchSemanticsNodes().size == list.size }
    }

    @Test fun oneBoxPerBoxNoteWithItsLabel() {
        show()
        compose.onAllNodesWithTag("frame_box").assertCountEquals(2)
        compose.onAllNodesWithTag("frame_box_label").assertCountEquals(2)
    }

    @Test fun theEyeHidesAndShowsTheBoxes() {
        show()
        compose.onNodeWithContentDescription("Hide boxes").performClick()
        compose.onAllNodesWithTag("frame_box").assertCountEquals(0)
        compose.onNodeWithContentDescription("Show boxes").performClick()
        compose.onAllNodesWithTag("frame_box").assertCountEquals(2)
    }

    @Test fun aPhotoWithoutBoxesHasNoEyeButStillGoesFullScreen() {
        compose.setContent { PcTheme { MomentPhoto(photo(), emptyList(), true, {}, Modifier.fillMaxWidth().height(260.dp)) } }
        compose.onAllNodesWithTag("toggle_boxes").assertCountEquals(0)
        compose.onNodeWithTag("fullscreen_open").assertExists()
    }

    @Test fun fullScreenOpensWithTheBoxesAndTheCloseButtonReturns() {
        show()
        compose.onNodeWithTag("fullscreen_open").performClick()
        compose.onNodeWithTag("fullscreen_photo").assertExists()
        compose.onNodeWithTag("fullscreen_close").assertExists()
        compose.onNodeWithContentDescription("Close full screen").performClick()
        compose.onAllNodesWithTag("fullscreen_photo").assertCountEquals(0)
        compose.onNodeWithTag("fullscreen_open").assertExists()
    }

    @Test fun theViewerFollowsTheNotesWhileItStaysOpen() {
        val path = photo()
        val live = kotlinx.coroutines.flow.MutableStateFlow(listOf(boxes[0]))
        val host = PreviewHost(com.rokid.context.phone.ui.memory.MemoryDetailUiState(), framePath = { path }, frameBoxes = { live })
        compose.setContent { PcTheme { PreviewSection.ImageSection(listOf("f1"), "f1").Content(host) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("frame_box").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("Asha").assertExists()
        // the note is corrected, and another face is written
        live.value = listOf(boxes[0].copy(label = "Ravi"), boxes[1])
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("frame_box").fetchSemanticsNodes().size == 2 }
        compose.onNodeWithText("Ravi").assertExists(); compose.onAllNodesWithText("Asha").assertCountEquals(0)
        // the full-screen layer reads the same boxes
        compose.onNodeWithTag("fullscreen_open").performClick()
        live.value = emptyList()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("frame_box").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithText("Ravi").assertCountEquals(0)
    }

    private val withUnnamed = MomentBoxes.merge(
        "f1", boxes, com.rokid.context.work.frames.detect.FaceBoxesRead.Faces(listOf(com.rokid.context.work.frames.detect.FaceGeometry(0.1f, 0.6f, 0.2f, 0.2f, 0.9f), com.rokid.context.work.frames.detect.FaceGeometry(0.12f, 0.1f, 0.3f, 0.3f, 0.9f))),
    )

    @Test fun namedAndUnnamedBoxesAreDrawnTheOverlappingIndexFaceOnlyOnce() {
        show(withUnnamed)
        compose.onAllNodesWithTag("frame_box").assertCountEquals(3)
        compose.onAllNodesWithText("Face").assertCountEquals(1)
    }

    @Test fun theEyeHidesTheUnnamedBoxesToo() {
        show(withUnnamed)
        compose.onNodeWithContentDescription("Hide boxes").performClick()
        compose.onAllNodesWithTag("frame_box").assertCountEquals(0)
    }

    @Test fun fullScreenDrawsTheUnnamedBoxesAsWell() {
        show(withUnnamed)
        compose.onNodeWithTag("fullscreen_open").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("frame_box").fetchSemanticsNodes().size == 6 }
    }

    @Test fun anUnavailableIndexDrawsNothingExtra() {
        show(MomentBoxes.merge("f1", boxes, com.rokid.context.work.frames.detect.FaceBoxesRead.Unavailable))
        compose.onAllNodesWithTag("frame_box").assertCountEquals(2); compose.onAllNodesWithText("Face").assertCountEquals(0)
    }

    @Test fun aTapOnABoxReportsItsKindAndKey() {
        val path = photo(); val taps = mutableListOf<com.rokid.context.core.ui.components.BoxTap>()
        val list = MomentBoxes.merge("f1", emptyList(), com.rokid.context.work.frames.detect.FaceBoxesRead.Faces(listOf(com.rokid.context.work.frames.detect.FaceGeometry(0.1f, 0.1f, 0.4f, 0.4f, 0.9f))))
        compose.setContent { PcTheme { Box { MomentPhoto(path, list, true, {}, Modifier.fillMaxWidth().height(260.dp), onBoxTap = { taps += it }) } } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("frame_box").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("frame_box").performClick()
        assertEquals(1, taps.size); assertEquals(com.rokid.context.core.ui.components.BoxTapKind.UNNAMED, taps[0].kind); assertEquals("f1:0.100,0.100,0.400,0.400", taps[0].faceKey)
    }

    @Test fun withoutACallbackABoxTapDoesNothing() {
        show(withUnnamed)
        compose.onAllNodesWithTag("frame_box")[2].performClick()
        compose.onAllNodesWithTag("frame_box").assertCountEquals(3)
    }
}
