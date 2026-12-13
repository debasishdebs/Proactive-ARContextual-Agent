package com.rokid.context.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BatterySaverTest {
    private val levels = SaverLevel.entries.filter { it != SaverLevel.OFF }

    @Test fun offLeavesEverythingAlone() {
        assertEquals(GlassesSaverValues.UNTOUCHED, BatterySaver.glasses(SaverLevel.OFF))
        assertNull(BatterySaver.glasses(SaverLevel.OFF).restStillSec)
    }

    @Test fun everyValueIsOneTheSettingsAccept() {
        for (l in levels) {
            val v = BatterySaver.glasses(l)
            assertTrue(v.restStillSec in REST_STILL_SEC_ALLOWED, "$l restStillSec ${v.restStillSec}")
            assertTrue(v.imuBatchMs in IMU_BATCH_MS_ALLOWED, "$l imuBatchMs ${v.imuBatchMs}")
            assertTrue(v.uploadBacklogRestSec in UPLOAD_BACKLOG_SEC_ALLOWED, "$l uploadBacklogRestSec ${v.uploadBacklogRestSec}")
        }
    }

    @Test fun contextIsOffInLowAndOnFromMedium() {
        assertEquals(false, BatterySaver.glasses(SaverLevel.LOW).adjustToContext)
        for (l in listOf(SaverLevel.MEDIUM, SaverLevel.HIGH, SaverLevel.EXTREME)) assertEquals(true, BatterySaver.glasses(l).adjustToContext, "$l")
    }

    @Test fun aHigherLevelNeverSavesLess() {
        val v = levels.map { BatterySaver.glasses(it) }
        for ((a, b) in v.zipWithNext()) {
            assertTrue(b.restStillFrac!! <= a.restStillFrac!!, "rest cut-off never rises")
            assertTrue(b.restStillSec!! <= a.restStillSec!!, "rest entry time never rises")
            assertTrue(b.imuBatchMs!! >= a.imuBatchMs!!, "batching never shrinks")
            assertTrue(b.uploadBacklogRestSec!! >= a.uploadBacklogRestSec!!, "upload hold never shrinks")
        }
    }

    @Test fun thePhotoHintCutoffNeverExceedsTheRestCutoff() {
        for (l in levels) { val v = BatterySaver.glasses(l); assertTrue(v.restStillFracWithImage!! <= v.restStillFrac!!, "$l") }
    }

    @Test fun onlyExtremeTurnsTheCardWakeOff() {
        for (l in levels) assertEquals(l == SaverLevel.EXTREME, BatterySaver.glasses(l).wakeForCards == false, "$l")
    }

    @Test fun photosPerHourStartsAreAllowedValuesAndNeverRiseWithTheLevel() {
        val v = levels.map { BatterySaver.glasses(it).photosPerHour!! }
        for (x in v) assertTrue(x in PHOTOS_PER_HOUR_ALLOWED, "$x")
        fun lim(x: Int) = if (x == 0) Int.MAX_VALUE else x
        for ((a, b) in v.zipWithNext()) assertTrue(lim(b) <= lim(a), "a higher level never allows more photos")
    }

    @Test fun logsAreThinnedOnlyAtHighAndExtreme() {
        for (l in levels) assertEquals(l == SaverLevel.HIGH || l == SaverLevel.EXTREME, BatterySaver.glasses(l).thinLogs, "$l")
    }

    @Test fun theLevelIsRememberedInTheSettingsAndStaysInRange() {
        assertEquals(0, HudSettings().normalized().saverLevel)
        assertEquals(4, HudSettings(saverLevel = 99).normalized().saverLevel)
        assertEquals(0, HudSettings(saverLevel = -3).normalized().saverLevel)
    }

    @Test fun deepPauseStaysOnAtEveryLevel() { for (l in levels) assertEquals(true, BatterySaver.glasses(l).pauseStopsSensors, "$l") }
}
