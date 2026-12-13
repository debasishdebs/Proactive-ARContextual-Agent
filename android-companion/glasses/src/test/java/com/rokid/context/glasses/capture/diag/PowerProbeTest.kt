package com.rokid.context.glasses.capture.diag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PowerProbeTest {
    @Test fun aStatLineWithSpacesAndParenthesesInTheNameIsParsed() {
        val line = "1234 (Binder:1234_(2)) S 1 1234 0 0 -1 4194560 100 0 0 0 150 50 0 0 20 0 30 0 1000 1000000 500"
        assertEquals("Binder:1234_(2)" to 200L, ThreadCpu.parseStat(line))
        assertNull(ThreadCpu.parseStat("garbage")); assertNull(ThreadCpu.parseStat("1 (x) S 1 2"))
    }

    @Test fun cpuIsADeltaPerNameWithPoolWorkersAddedTogetherAndTheTopFiveKept() {
        fun stat(tid: Int, name: String, ticks: Int) = "$tid ($name) S 1 1 0 0 -1 0 0 0 0 0 $ticks 0 0 0 20 0 1 0 1 1 1"
        var phase = 0
        val t = ThreadCpu { if (phase == 0) mapOf("1" to stat(1, "motion-sensors", 100), "2" to stat(2, "DefaultDispatch1", 10), "3" to stat(3, "DefaultDispatch2", 10), "4" to stat(4, "main", 5))
                            else mapOf("1" to stat(1, "motion-sensors", 130), "2" to stat(2, "DefaultDispatch1", 15), "3" to stat(3, "DefaultDispatch2", 18), "4" to stat(4, "main", 5), "5" to stat(5, "newthread", 9)) }
        assertTrue(t.take().isEmpty(), "the first read only sets the baseline")
        phase = 1
        val r = t.take()
        assertEquals(listOf("motion-sensors" to 300L, "DefaultDispatch" to 130L), r, "a thread that appeared mid-window is counted from its first sighting, idle threads are left out")
    }

    @Test fun burstsCountGapsOverOneHundredMillisecondsAndTakeResets() {
        val before = ProbeCounters.take(0L)
        ProbeCounters.onSample(true, 1_000_000_000L); ProbeCounters.onSample(false, 1_020_000_000L); ProbeCounters.onSample(true, 1_040_000_000L)   // one burst
        ProbeCounters.onSample(true, 2_000_000_000L); ProbeCounters.onSample(false, 2_010_000_000L)                                                  // a second burst
        ProbeCounters.onLinkTx(120); ProbeCounters.onLinkTx(80); ProbeCounters.onLinkRx(40)
        val s = ProbeCounters.take(0L)
        assertEquals(3L, s.gyro); assertEquals(2L, s.accel); assertEquals(2L, s.bursts)
        assertEquals(2L, s.tx); assertEquals(200L, s.txChars); assertEquals(1L, s.rx); assertEquals(40L, s.rxChars)
        assertEquals(0L, ProbeCounters.take(0L).gyro)
        check(before.gyro >= 0)
    }

    @Test fun cameraBusyTimeCountsAnyCameraAndSplitsAcrossTakes() {
        ProbeCounters.take(0L)
        ProbeCounters.onCamera("0", available = false, nowMs = 1_000); ProbeCounters.onCamera("1", available = false, nowMs = 1_500)
        assertEquals(2_000L, ProbeCounters.take(3_000L).camBusyMs, "still held at the take: counted up to now")
        ProbeCounters.onCamera("0", true, 3_500); ProbeCounters.onCamera("1", true, 4_000)
        assertEquals(1_000L, ProbeCounters.take(5_000L).camBusyMs, "3000..4000 only")
        assertEquals(0L, ProbeCounters.take(6_000L).camBusyMs)
    }

    @Test fun theProbeLineShowsAwakePercentFromUptimeOverElapsedAndEveryField() {
        var up = 1_000L; var el = 1_000L
        val p = PowerProbe({ up }, { el }, ThreadCpu { emptyMap() }) { ProbeCounters.Snapshot(250, 250, 40, 3, 900, 1, 30, 750) }
        up += 45_000; el += 60_000
        val line = p.take(ProbeExtra(running = true, reason = null, sensors = "full", ctx = "REST", wear = true, doze = false, powerSave = false, interactive = false, importance = 125, diagRecord = true))
        assertTrue("spanS=60 awakePct=75 " in line, line)
        assertTrue("gyroEv=250 accelEv=250 bursts=40 camBusyMs=750 linkTx=3/900 linkRx=1/30 doze=0 psave=0 inter=0 imp=125 diagRec=1 running=true reason=- sensors=full ctx=REST wear=1" in line, line)
        up += 60_000; el += 60_000
        assertTrue("awakePct=100 " in p.take(ProbeExtra(false, "paused", "low", "UNKNOWN", true, true, false, false, 400, false)))
    }
}
