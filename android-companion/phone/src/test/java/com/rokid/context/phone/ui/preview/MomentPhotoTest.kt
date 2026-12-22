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
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import org.junit.Assert.assertTrue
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
        LabelledBox(BoxFraction(0.1f, 0.1f, 0.3f, 0.3f), "Asha", BoxKind.CONFIDENT, com.rokid.context.core.ui.components.BoxTap(com.rokid.context.core.ui.components.BoxTapKind.NAMED, "asha", "m1", "f1:asha")),
        LabelledBox(BoxFraction(0.5f, 0.5f, 0.3f, 0.3f), "Possibly Ravi", BoxKind.POSSIBLE, com.rokid.context.core.ui.components.BoxTap(com.rokid.context.core.ui.components.BoxTapKind.NAMED, "ravi", "m2", "f1:ravi")),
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
        compose.onNode(hasTestTag("frame_box_label") and hasText("Asha")).assertExists()
        // the note is corrected, and another face is written
        live.value = listOf(boxes[0].copy(label = "Ravi"), boxes[1])
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("frame_box").fetchSemanticsNodes().size == 2 }
        compose.onNode(hasTestTag("frame_box_label") and hasText("Ravi")).assertExists(); compose.onAllNodesWithText("Asha").assertCountEquals(0)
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
        compose.onAllNodesWithTag("frame_box_label").assertCountEquals(2)     // the unnamed face has no name on its box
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
        compose.onAllNodesWithTag("frame_box").assertCountEquals(2); compose.onAllNodesWithTag("person_thumb").assertCountEquals(2)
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

    private fun waitStrip(n: Int) = compose.waitUntil(5_000) { compose.onAllNodesWithTag("person_thumb").fetchSemanticsNodes().size == n }

    @Test fun theStripShowsOneThumbnailPerFaceNamedFirstWithTheRightCaptions() {
        show(withUnnamed); waitStrip(3)
        compose.onAllNodesWithTag("person_thumb").assertCountEquals(3)
        listOf("Asha", "Possibly Ravi", "Unnamed").forEachIndexed { i, t -> compose.onAllNodesWithTag("person_thumb")[i].assertTextContains(t) }
        compose.onAllNodesWithTag("person_add_badge", useUnmergedTree = true).assertCountEquals(0)     // no naming action in this build: no "+" and no "Add name"
    }

    @Test fun theEyeHidesAndShowsTheStripWithTheBoxes() {
        show(withUnnamed); waitStrip(3)
        compose.onNodeWithContentDescription("Hide boxes").performClick()
        compose.onAllNodesWithTag("people_strip").assertCountEquals(0)
        compose.onNodeWithContentDescription("Show boxes").performClick(); waitStrip(3)
    }

    @Test fun noFacesNoStrip() {
        show(listOf(LabelledBox(BoxFraction(0.1f, 0.1f, 0.3f, 0.3f), "Car", BoxKind.VEHICLE)))
        compose.onAllNodesWithTag("people_strip").assertCountEquals(0)
    }

    @Test fun fullScreenHasItsOwnStrip() {
        show(withUnnamed); waitStrip(3)
        compose.onNodeWithTag("fullscreen_open").performClick()
        waitStrip(6)
    }

    @Test fun aTapOnAThumbnailAndOnTheBoxReportTheSameFace() {
        val path = photo(); val taps = mutableListOf<com.rokid.context.core.ui.components.BoxTap>()
        compose.setContent { PcTheme { Box { MomentPhoto(path, withUnnamed, true, {}, Modifier.fillMaxWidth().height(260.dp), onBoxTap = { taps += it }) } } }
        waitStrip(3)
        compose.onAllNodesWithTag("person_thumb")[0].performClick()      // Asha
        compose.onAllNodesWithTag("frame_box")[0].performClick()         // her box
        assertEquals(2, taps.size)
        assertEquals(taps[0], taps[1]); assertEquals(com.rokid.context.core.ui.components.BoxTapKind.NAMED, taps[0].kind)
        compose.onAllNodesWithTag("person_thumb")[2].performClick()
        assertEquals(com.rokid.context.core.ui.components.BoxTapKind.UNNAMED, taps[2].kind); assertEquals(null, taps[2].personId)
    }

    @Test fun theStripStoresNothing() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val path = photo()
        fun files() = (ctx.filesDir.walkTopDown() + ctx.cacheDir.walkTopDown()).filter { it.isFile }.map { it.absolutePath to it.length() }.toSet()
        val before = files()
        compose.setContent { PcTheme { Box { MomentPhoto(path, withUnnamed, true, {}, Modifier.fillMaxWidth().height(260.dp)) } } }
        waitStrip(3)
        assertEquals(before, files())
    }

    @Test fun switchingPhotosNeverShowsTheFacesOfThePreviousOne() {
        val path = photo(); val a = withUnnamed; val b = listOf(LabelledBox(BoxFraction(0.2f, 0.2f, 0.2f, 0.2f), "Ravi", BoxKind.CONFIDENT))
        var current by mutableStateOf(a)
        compose.setContent { PcTheme { Box { androidx.compose.runtime.key(current) { MomentPhoto(path, current, true, {}, Modifier.fillMaxWidth().height(260.dp)) } } } }
        waitStrip(3)
        current = b; waitStrip(1)
        compose.onAllNodesWithTag("frame_box").assertCountEquals(1)
    }

    @Test fun aForgetWhileTheViewerIsOpenRemovesTheBoxesAndTheThumbnails() {
        val path = photo(); val live = kotlinx.coroutines.flow.MutableStateFlow(withUnnamed)
        val host = PreviewHost(com.rokid.context.phone.ui.memory.MemoryDetailUiState(), framePath = { path }, frameBoxes = { live })
        compose.setContent { PcTheme { PreviewSection.ImageSection(listOf("f1"), "f1").Content(host) } }
        waitStrip(3)
        live.value = emptyList()     // the photo was forgotten: its notes are gone and the index reads Unavailable
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("frame_box").fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithTag("person_thumb").fetchSemanticsNodes().isEmpty() }
    }

    // F2: faces on screen stay out of Recents
    private class FakeGuard : FaceScreenGuard {
        val log = mutableListOf<String>()
        override fun hideFromRecents(): () -> Unit { log += "hide"; return { log += "restore" } }
        override fun secure(window: android.view.Window?): () -> Unit { log += "secure:${window != null}"; return { log += "unsecure" } }
    }

    private fun showGuarded(guard: FakeGuard, on: androidx.compose.runtime.MutableState<Boolean>, list: List<LabelledBox> = withUnnamed) {
        val path = photo()
        compose.setContent { PcTheme { androidx.compose.runtime.CompositionLocalProvider(LocalFaceScreenGuard provides guard) { Box { MomentPhoto(path, list, on.value, { on.value = it }, Modifier.fillMaxWidth().height(260.dp)) } } } }
        waitStrip(3)
    }

    @Test fun facesShownDisableTheSnapshotAndHidingThemRestoresIt() {
        val g = FakeGuard(); val on = mutableStateOf(true); showGuarded(g, on)
        assertEquals(listOf("hide"), g.log)
        compose.onNodeWithContentDescription("Hide boxes").performClick(); compose.waitForIdle()
        assertEquals(listOf("hide", "restore"), g.log)
        compose.onNodeWithContentDescription("Show boxes").performClick(); compose.waitForIdle()
        assertEquals(listOf("hide", "restore", "hide"), g.log)
    }

    @Test fun leavingCompositionRestoresTheSnapshot() {
        val g = FakeGuard(); val show = mutableStateOf(true); val path = photo()
        compose.setContent { PcTheme { androidx.compose.runtime.CompositionLocalProvider(LocalFaceScreenGuard provides g) { if (show.value) Box { MomentPhoto(path, withUnnamed, true, {}, Modifier.fillMaxWidth().height(260.dp)) } } } }
        waitStrip(3); show.value = false; compose.waitForIdle()
        assertEquals(listOf("hide", "restore"), g.log)
    }

    @Test fun aPhotoWithoutFacesNeverTouchesTheSnapshot() {
        val g = FakeGuard(); showGuardedNoFaces(g)
        assertEquals(emptyList<String>(), g.log)
    }

    private fun showGuardedNoFaces(g: FakeGuard) {
        val path = photo(); val list = listOf(LabelledBox(BoxFraction(0.1f, 0.1f, 0.3f, 0.3f), "Car", BoxKind.VEHICLE))
        compose.setContent { PcTheme { androidx.compose.runtime.CompositionLocalProvider(LocalFaceScreenGuard provides g) { Box { MomentPhoto(path, list, true, {}, Modifier.fillMaxWidth().height(260.dp)) } } } }
        compose.waitForIdle()
    }

    @Test fun theFullScreenDialogWindowIsSecuredToo() {
        val g = FakeGuard(); showGuarded(g, mutableStateOf(true))
        compose.onNodeWithTag("fullscreen_open").performClick(); compose.waitForIdle()
        assertTrue(g.log.toString(), "secure:true" in g.log)
        compose.onNodeWithContentDescription("Close full screen").performClick(); compose.waitForIdle()
        assertEquals("unsecure", g.log.last { it == "unsecure" })
    }
}
