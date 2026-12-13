package com.rokid.context.phone.ui.settings.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.7: the models page says how the memory limit works and what the downloaded vision models would add up to. */
class LocalModelsMemoryNoteTest {
    @Test fun theNoteStatesTheLimitTheOneAtATimeRuleAndTheSwitch() {
        val n = LocalModelsSource.memoryNote(0)
        assertTrue("1.5 GB" in n && "one at a time" in n && "Use on-device models" in n)
        assertFalse("nothing is downloaded, so no total", "MB if all" in n)
    }

    @Test fun theNoteAddsTheDownloadedTotal() = assertTrue("about 1250 MB if all were loaded together" in LocalModelsSource.memoryNote(1250))

    @Test fun theHeaderDefaultsToNothingDownloaded() = assertEquals(0, LocalModelsHeader().heavyInstalledMb)
}
