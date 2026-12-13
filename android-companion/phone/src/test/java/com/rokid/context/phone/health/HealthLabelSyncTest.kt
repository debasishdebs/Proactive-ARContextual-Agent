package com.rokid.context.phone.health

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.activity.ExerciseSession
import com.rokid.context.activity.HealthLabelStore
import com.rokid.context.activity.StepMinute
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId

private class FakeHealth(var avail: HealthAvailability = HealthAvailability.AVAILABLE, var granted: Boolean = true, val steps: List<StepMinute> = emptyList(), val sessions: List<ExerciseSession> = emptyList(), val boom: Boolean = false) : HealthSource {
    var asked: Pair<Long, Long>? = null
    override fun availability() = avail
    override suspend fun permissionsGranted() = granted
    override suspend fun stepMinutes(fromMs: Long, toMs: Long): List<StepMinute> { asked = fromMs to toMs; if (boom) error("boom"); return steps }
    override suspend fun sessions(fromMs: Long, toMs: Long) = sessions
}

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = android.app.Application::class)
class HealthLabelSyncTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var root: File
    private val ist = ZoneId.of("Asia/Kolkata")
    private fun ms(day: String, hm: String) = java.time.LocalDateTime.parse("${day}T$hm:00").atZone(ist).toInstant().toEpochMilli()
    @Before fun setUp() { root = Files.createTempDirectory("hls").toFile() }
    @After fun tearDown() { root.deleteRecursively() }
    private fun store() = HealthLabelStore(File(root, "health_labels"), { ist })

    @Test fun anUnavailableOrUnallowedSourceWritesNothingAndSaysWhy() = runBlocking {
        assertEquals(SyncStatus.NOT_AVAILABLE, HealthLabelSync(FakeHealth(avail = HealthAvailability.NOT_INSTALLED), store(), { ms("2026-12-11", "10:00") }, { ist }).run().status)
        assertEquals(SyncStatus.NO_PERMISSION, HealthLabelSync(FakeHealth(granted = false), store(), { ms("2026-12-11", "10:00") }, { ist }).run().status)
        assertTrue(store().days().isEmpty())
    }

    @Test fun theWindowStartsAtLocalMidnightOfTheOldestDayAndTheFilesHoldWhatWasRead() = runBlocking {
        val src = FakeHealth(steps = listOf(StepMinute(ms("2026-12-10", "13:25") / 60_000, 33), StepMinute(ms("2026-12-11", "09:00") / 60_000, 12)), sessions = listOf(ExerciseSession(ms("2026-12-10", "13:55"), ms("2026-12-10", "14:05"), "WALKING")))
        val r = HealthLabelSync(src, store(), { ms("2026-12-11", "10:00") }, { ist }).run(daysBack = 2)
        assertEquals(SyncStatus.OK, r.status); assertEquals(2, r.days); assertEquals(2, r.stepMinutes); assertEquals(1, r.sessions)
        assertEquals(ms("2026-12-10", "00:00"), src.asked!!.first); assertEquals(ms("2026-12-11", "10:00"), src.asked!!.second)
        assertEquals(1, store().read(LocalDate.parse("2026-12-10")).second.size)
    }

    @Test fun theFirstReadBacksFillThirtyDaysAndLaterReadsCoverTwo() = runBlocking {
        val sp = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>().getSharedPreferences("hl_test", 0).also { it.edit().clear().commit() }
        val prefs = HealthLabelPrefs(sp)
        assertEquals(30, prefs.daysToRead())
        val src = FakeHealth(steps = listOf(StepMinute(ms("2026-11-20", "12:00") / 60_000, 25)))
        val r = HealthLabelSync(src, store(), { ms("2026-12-11", "10:00") }, { ist }).run(prefs.daysToRead())
        prefs.record(r, 1L, 30)
        assertEquals(ms("2026-11-12", "00:00"), src.asked!!.first)            // 30 local days: 12 Nov .. 11 Dec
        assertTrue(prefs.backfilled); assertEquals(2, prefs.daysToRead())
        assertEquals(listOf(LocalDate.parse("2026-11-20")), store().days())
    }

    @Test fun aFailedBackfillIsRetriedAndANoPermissionReadDoesNotCountAsOne() = runBlocking {
        val sp = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>().getSharedPreferences("hl_test2", 0).also { it.edit().clear().commit() }
        val prefs = HealthLabelPrefs(sp)
        prefs.record(SyncResult(SyncStatus.NO_PERMISSION), 1L, 30)
        assertEquals("still 30 until a read succeeds", 30, prefs.daysToRead()); assertTrue(!prefs.backfilled)
        prefs.record(SyncResult(SyncStatus.OK, 3, 100, 1), 2L, 2)
        assertEquals("a 2-day read never counts as the backfill", 30, prefs.daysToRead())
    }

    @Test fun aFailingSourceIsAStatusNotACrashAndLeavesOlderFilesAlone() = runBlocking {
        val s = store(); s.replace(listOf(StepMinute(ms("2026-12-09", "12:00") / 60_000, 40)), emptyList(), ms("2026-12-09", "00:00"), ms("2026-12-09", "23:00"))
        assertEquals(SyncStatus.FAILED, HealthLabelSync(FakeHealth(boom = true), s, { ms("2026-12-11", "10:00") }, { ist }).run().status)
        assertEquals(listOf(LocalDate.parse("2026-12-09")), s.days())
    }

    @Test fun theCardShowsAnAccurateLineForEveryState() {
        fun ui(a: HealthAvailability = HealthAvailability.AVAILABLE, g: Boolean = true, e: Boolean = true, st: SyncStatus? = null) = HealthLabelsUi(a, g, e, st, 0L, 2, 410, 5)
        assertTrue(ui(a = HealthAvailability.NOT_INSTALLED).statusLine.contains("not installed"))
        assertTrue(ui(g = false).statusLine.contains("tap Allow"))
        assertTrue(ui().statusLine.contains("Nothing read yet"))
        assertTrue(ui(st = SyncStatus.OK).statusLine.contains("covered 2 days: 410 minutes with steps, 5 walks"))
        val withStore = HealthLabelsUi(HealthAvailability.AVAILABLE, true, true, SyncStatus.OK, 0L, 2, 410, 5, storedDays = 29, firstDay = "12 Nov 2026", lastDay = "10 Dec 2026").statusLine
        assertTrue(withStore, withStore.startsWith("Stored on this phone: 29 days (12 Nov 2026 to 10 Dec 2026). Last read"))
        assertTrue(ui(st = SyncStatus.NO_PERMISSION).statusLine.contains("removed"))
        assertTrue(ui(st = SyncStatus.FAILED).statusLine.contains("retries"))
    }

    @Test fun theCardOffersAllowOnlyWhenNotAllowedAndReadNowOnlyWhenOn() {
        compose.setContent { com.rokid.context.core.ui.theme.PcTheme { HealthLabelsCardContent(HealthLabelsUi(HealthAvailability.AVAILABLE, granted = false, enabled = false, lastStatus = null, lastAtMs = 0, days = 0, stepMinutes = 0, sessions = 0), {}, {}, {}) } }
        compose.onNodeWithTag("health_labels_allow").assertIsDisplayed(); compose.onNodeWithTag("health_labels_read").assertDoesNotExist()
    }

    @Test fun theCardWithAccessAndTheSwitchOnOffersReadNow() {
        compose.setContent { com.rokid.context.core.ui.theme.PcTheme { HealthLabelsCardContent(HealthLabelsUi(HealthAvailability.AVAILABLE, granted = true, enabled = true, lastStatus = SyncStatus.OK, lastAtMs = 1_000, days = 2, stepMinutes = 3, sessions = 1), {}, {}, {}) } }
        compose.onNodeWithTag("health_labels_read").assertIsDisplayed(); compose.onNodeWithTag("health_labels_allow").assertDoesNotExist()
    }
}
