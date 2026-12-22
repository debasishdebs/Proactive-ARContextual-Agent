package com.rokid.context.phone.ui.preview

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.ui.components.BoxFraction
import com.rokid.context.core.ui.components.BoxKind
import com.rokid.context.core.ui.components.BoxTap
import com.rokid.context.core.ui.components.BoxTapKind
import com.rokid.context.core.ui.components.LabelledBox
import com.rokid.context.core.ui.theme.PcTheme
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.phone.ui.Fixtures
import com.rokid.context.phone.ui.Fixtures.TODAY
import com.rokid.context.phone.ui.memory.MemoryDetailUiState
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** Horizontal swipes across the photos of a Moment keep paging wherever they start: the photo edges, over a face box, over the people strip. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class MomentSwipeTest {
    @get:Rule val compose = createComposeRule()

    private val t = Fixtures.at(TODAY, 9)
    private val data = FakeActivityData(mems = listOf(Fixtures.memory("m1", "Keys", t, frameId = "f1")), frames = listOf(Fixtures.frame("f1", t), Fixtures.frame("f2", t + 300_000)))
    private val taps = mutableListOf<BoxTap>()
    private val faces = listOf(
        LabelledBox(BoxFraction(0.3f, 0.2f, 0.4f, 0.5f), "Asha", BoxKind.CONFIDENT, BoxTap(BoxTapKind.NAMED, "asha", "m1", "f1:asha")),
        LabelledBox(BoxFraction(0.0f, 0.2f, 0.2f, 0.5f), "", BoxKind.UNNAMED, BoxTap(BoxTapKind.UNNAMED, null, null, "f1:u")),
    )

    private fun photo(): String {
        val f = File(ApplicationProvider.getApplicationContext<Application>().filesDir, "s.jpg").apply { parentFile?.mkdirs() }
        f.outputStream().use { Bitmap.createBitmap(48, 64, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it) }
        return f.absolutePath
    }

    private fun show() {
        val path = photo()
        val item = runBlocking { Previewables.forRef(RefKind.FRAME).load(listOf("f1"), PreviewCtx(data, Fixtures.ZONE, TODAY, withDay = true)).single() }
        compose.setContent {
            val host = PreviewHost(MemoryDetailUiState(loading = false), framePath = { path }, frameBoxes = { flowOf(faces) })
            PcTheme { PreviewScreen(PreviewUiState(false, item), host, onBack = {}, onForget = {}, onConfirmForget = {}) }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("frame_box").fetchSemanticsNodes().size == faces.size }
        compose.onNodeWithText("1 / 2 · 09:00").assertIsDisplayed()
    }

    private fun swipeFrom(tag: String, x: Float, y: Float) {
        compose.onNodeWithTag(tag).performTouchInput { swipe(Offset(width * x, height * y), Offset(width * x - width * 0.6f, height * y), 300) }
    }

    @Test fun swipingFromTheRightEdgeOfThePhotoPages() { show(); swipeFrom("frame_pager", 0.97f, 0.1f); compose.onNodeWithText("2 / 2 · 09:05").assertIsDisplayed() }
    @Test fun swipingFromTheLeftEdgeBackPages() {
        show(); swipeFrom("frame_pager", 0.97f, 0.1f); compose.onNodeWithText("2 / 2 · 09:05").assertIsDisplayed()
        compose.onNodeWithTag("frame_pager").performTouchInput { swipe(Offset(width * 0.03f, height * 0.1f), Offset(width * 0.7f, height * 0.1f), 300) }
        compose.onNodeWithText("1 / 2 · 09:00").assertIsDisplayed()
    }
    @Test fun swipingStartedOverAFaceBoxPages() { show(); swipeFrom("frame_pager", 0.5f, 0.3f); compose.onNodeWithText("2 / 2 · 09:05").assertIsDisplayed() }
    @Test fun swipingStartedOverTheUnnamedFaceBoxAtTheLeftEdgePages() { show(); swipeFrom("frame_pager", 0.1f, 0.3f); compose.onNodeWithText("2 / 2 · 09:05").assertIsDisplayed() }
    @Test fun swipeLeftAndRightFromTheVeryEdgesOfAPortraitPhotoPage() {
        show(); compose.onNodeWithTag("frame_pager").performTouchInput { swipeLeft() }; compose.onNodeWithText("2 / 2 · 09:05").assertIsDisplayed()
        compose.onNodeWithTag("frame_pager").performTouchInput { swipeRight() }; compose.onNodeWithText("1 / 2 · 09:00").assertIsDisplayed()
    }
    @Test fun swipingStartedOnEachFaceBoxAndEachThumbnailPages() {
        for (tag in listOf("frame_box", "person_thumb")) for (n in 0 until 2) {
            if (n == 0 && tag == "frame_box") show()
            compose.onAllNodesWithTag(tag)[n].performTouchInput { swipe(center, Offset(center.x - 400f, center.y), 300) }
            compose.onNodeWithText("2 / 2 · 09:05").assertIsDisplayed()
            compose.onNodeWithTag("frame_pager").performTouchInput { swipeRight() }; compose.onNodeWithText("1 / 2 · 09:00").assertIsDisplayed()
        }
    }
    /** The 16 dp gutter at the screen edges is part of the pager, so a thumb that starts right at the edge pages too (it did not when the pager sat inside the padding). */
    @Test fun swipingStartedInTheEdgeGutterOfThePhotoPages() {
        show()
        compose.onNodeWithTag("preview_image").performTouchInput { swipe(Offset(width - 2f, height * 0.1f), Offset(width * 0.3f, height * 0.1f), 300) }
        compose.onNodeWithText("2 / 2 · 09:05").assertIsDisplayed()
    }
    @Test fun swipingStartedOverThePeopleStripPages() { show(); swipeFrom("frame_pager", 0.97f, 0.97f); compose.onNodeWithText("2 / 2 · 09:05").assertIsDisplayed() }
}
