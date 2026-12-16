package com.rokid.context.phone.ui.settings

import android.app.Application
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.net.ModelPrivacy
import com.rokid.context.core.ui.theme.PcTheme
import com.rokid.context.phone.ui.settings.modelprivacy.ModelPrivacyScreen
import com.rokid.context.phone.ui.settings.modelprivacy.ModelPrivacyUiState
import com.rokid.context.phone.ui.settings.people.PeopleScreen
import com.rokid.context.phone.ui.settings.people.PeopleUiState
import com.rokid.context.work.frames.detect.DetectionProgress
import com.rokid.context.work.frames.detect.ModelLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class ScanProgressTest {
    @get:Rule val compose = createComposeRule()
    private val ready = ModelLine(true, 87)
    private fun p(analysed: Int = 1234, total: Int = 23013, enabled: Boolean = true, v: ModelLine = ready, t: ModelLine = ready, f: ModelLine = ready) = DetectionProgress(analysed, total, enabled, v, t, f)

    @Test fun theLineSaysHowManyPhotosAreAnalysedAndHowManyTagsWereFound() {
        assertEquals("Faces: 1,234 of 23,013 photos analysed · 87 found", ScanProgressModel.line("Faces", p(), ready))
        assertEquals("Faces: 1,234 of 23,013 photos analysed", ScanProgressModel.line("Faces", p(), ModelLine(true, 0)))
        assertEquals("Faces: 1,234 of 23,013 photos analysed · 87 photos with people", ScanProgressModel.line("Faces", p(), ready, "photos with people"))
    }

    @Test fun aMissingModelIsNotDownloadedAndHasNoBar() {
        val m = ModelLine(false, 0)
        assertEquals("Text: not downloaded", ScanProgressModel.line("Text", p(), m)); assertNull(ScanProgressModel.fraction(p(), m))
    }

    @Test fun anEmptyLibraryAndAPausedScanAreSaidInWords() {
        assertEquals("Faces: no photos yet", ScanProgressModel.line("Faces", p(analysed = 0, total = 0), ready)); assertNull(ScanProgressModel.fraction(p(analysed = 0, total = 0), ready))
        assertTrue(ScanProgressModel.line("Faces", p(enabled = false), ready).endsWith("(paused: on-device models are off)"))
    }

    @Test fun theFractionIsClampedAndMatchesTheCursor() {
        assertEquals(0.5f, ScanProgressModel.fraction(p(analysed = 5, total = 10), ready)!!, 0f)
        assertEquals(1f, ScanProgressModel.fraction(p(analysed = 12, total = 10), ready)!!, 0f)
        assertEquals("Faces: 10 of 10 photos analysed · 87 found", ScanProgressModel.line("Faces", p(analysed = 12, total = 10), ready))
    }

    @Test fun thePeopleScreenShowsTheFacesBar() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(), {}, {}, {}, {}, {}, p()) } }
        compose.onNodeWithTag("people_scan_text").assertTextContains("Faces: 1,234 of 23,013 photos analysed", substring = true)
        compose.onNodeWithTag("people_scan_bar").assertExists()
    }

    @Test fun thePeopleScreenShowsNotDownloadedWithoutABarAndNothingBeforeTheFirstRead() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(), {}, {}, {}, {}, {}, p(f = ModelLine(false, 0))) } }
        compose.onNodeWithTag("people_scan_text").assertTextContains("not downloaded", substring = true); compose.onNodeWithTag("people_scan_bar").assertDoesNotExist()
    }

    @Test fun thePeopleScreenShowsNoProgressBeforeTheFirstRead() {
        compose.setContent { PcTheme { PeopleScreen(PeopleUiState(), {}, {}, {}, {}, {}, null) } }
        compose.onNodeWithTag("people_scan_text").assertDoesNotExist()
    }

    @Test fun theVehiclesCardShowsCarsAndTextEachWithItsOwnLine() {
        compose.setContent { PcTheme { ModelPrivacyScreen(ModelPrivacyUiState(ModelPrivacy.AUTO), {}, {}, scan = p(t = ModelLine(false, 0))) } }
        compose.onNodeWithTag("model_privacy_settings").performScrollToNode(androidx.compose.ui.test.hasTestTag("scan_text_text"))
        compose.onNodeWithTag("scan_vehicles_text").assertTextContains("Cars and plates: 1,234 of 23,013", substring = true)
        compose.onNodeWithTag("scan_text_text").assertTextContains("Text in photos: not downloaded", substring = true)
        compose.onNodeWithTag("scan_vehicles_bar").assertExists(); compose.onNodeWithTag("scan_text_bar").assertDoesNotExist()
    }

    @Test fun theNamesPassHasItsOwnLineAndBarOnlyWhileNamingIsInForce() {
        val on = DetectionProgress(1, 2, true, ready, ready, ready, names = com.rokid.context.work.frames.detect.NamesProgress(120, 4600))
        assertEquals("Names: 120 of 4,600 photos with faces", ScanProgressModel.namesLine(on)); assertEquals(120f / 4600f, ScanProgressModel.namesFraction(on)!!, 1e-6f)
        assertEquals("Names: 120 of 4,600 photos with faces (paused: on-device models are off)", ScanProgressModel.namesLine(DetectionProgress(1, 2, false, ready, ready, ready, names = on.names)))
        assertNull(ScanProgressModel.namesLine(p())); assertNull(ScanProgressModel.namesFraction(p()))
        assertEquals("Names: no photos yet", ScanProgressModel.namesLine(DetectionProgress(0, 0, true, ready, ready, ready, names = com.rokid.context.work.frames.detect.NamesProgress(0, 0))))
        compose.setContent { PcTheme { NamesProgressRow(on, "names_row") } }
        compose.onNodeWithTag("names_row_text").assertTextContains("Names: 120 of 4,600", substring = true); compose.onNodeWithTag("names_row_bar").assertExists()
    }
}
