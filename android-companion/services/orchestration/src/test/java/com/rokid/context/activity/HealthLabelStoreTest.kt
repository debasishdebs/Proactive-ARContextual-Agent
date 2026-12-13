package com.rokid.context.activity

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class HealthLabelStoreTest {
    private lateinit var dir: File
    private val ist = ZoneId.of("Asia/Kolkata")
    private fun store() = HealthLabelStore(dir, { ist })
    private fun ms(day: String, hm: String) = java.time.LocalDateTime.parse("${day}T$hm:00").atZone(ist).toInstant().toEpochMilli()

    @Before fun setUp() { dir = File(Files.createTempDirectory("hl").toFile(), "health_labels") }
    @After fun tearDown() { dir.parentFile.deleteRecursively() }

    @Test fun minutesAndSessionsAreFiledUnderTheirLocalDayAndReadBack() {
        val s = store()
        val m1 = ms("2026-12-10", "23:59") / 60_000; val m2 = ms("2026-12-11", "00:01") / 60_000     // either side of LOCAL midnight (IST), the same UTC day
        val days = s.replace(listOf(StepMinute(m1, 40), StepMinute(m2, 55), StepMinute(m2 + 1, 0)), listOf(ExerciseSession(ms("2026-12-10", "19:28"), ms("2026-12-10", "19:36"), "WALKING")), ms("2026-12-10", "00:00"), ms("2026-12-11", "12:00"))
        assertEquals(listOf(LocalDate.parse("2026-12-10"), LocalDate.parse("2026-12-11")), days)
        val (st10, se10) = s.read(LocalDate.parse("2026-12-10")); val (st11, se11) = s.read(LocalDate.parse("2026-12-11"))
        assertEquals(listOf(StepMinute(m1, 40)), st10); assertEquals(1, se10.size); assertEquals("WALKING", se10[0].kind)
        assertEquals(listOf(StepMinute(m2, 55)), st11); assertTrue(se11.isEmpty())
    }

    @Test fun aSecondReadOfTheSameWindowReplacesTheDayAndNeverDoublesAMinute() {
        val s = store(); val m = ms("2026-12-10", "12:00") / 60_000
        repeat(3) { s.replace(listOf(StepMinute(m, 30), StepMinute(m + 1, 20)), emptyList(), ms("2026-12-10", "00:00"), ms("2026-12-10", "23:00")) }
        assertEquals(listOf(StepMinute(m, 30), StepMinute(m + 1, 20)), s.read(LocalDate.parse("2026-12-10")).first)
        assertEquals(1, dir.listFiles()!!.count { it.name.endsWith(".ndjson") }); assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun aDayThatBecomesEmptyInTheWindowLosesItsStaleFile() {
        val s = store(); val m = ms("2026-12-10", "12:00") / 60_000
        s.replace(listOf(StepMinute(m, 30)), emptyList(), ms("2026-12-10", "00:00"), ms("2026-12-10", "23:00"))
        s.replace(emptyList(), emptyList(), ms("2026-12-10", "00:00"), ms("2026-12-10", "23:00"))
        assertTrue(s.days().isEmpty())
    }

    @Test fun daysOutsideTheWindowAreLeftAlone() {
        val s = store(); val old = ms("2026-12-08", "14:30") / 60_000
        s.replace(listOf(StepMinute(old, 90)), emptyList(), ms("2026-12-08", "00:00"), ms("2026-12-08", "23:00"))
        s.replace(listOf(StepMinute(ms("2026-12-10", "12:00") / 60_000, 30)), emptyList(), ms("2026-12-10", "00:00"), ms("2026-12-10", "23:00"))
        assertEquals(listOf(LocalDate.parse("2026-12-08"), LocalDate.parse("2026-12-10")), s.days())
    }

    @Test fun wipeRemovesTheFolder() {
        val s = store(); s.replace(listOf(StepMinute(ms("2026-12-10", "12:00") / 60_000, 30)), emptyList(), ms("2026-12-10", "00:00"), ms("2026-12-10", "23:00"))
        assertTrue(dir.exists()); assertTrue(s.wipe()); assertFalse(dir.exists()); assertTrue(s.days().isEmpty())
    }
}
