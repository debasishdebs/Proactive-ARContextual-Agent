package com.rokid.context.glasses.capture.session

import com.rokid.context.core.model.MotionState
import com.rokid.context.glasses.capture.motion.SensorRate
import com.rokid.context.glasses.capture.motion.MotionClassifier
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class SensorRatePolicyTest {
    private val p = SensorRatePolicy()

    @Test fun lowOnlyAfterTenSecondsInABlockingReason() {
        assertEquals(SensorRate.FULL, p.update("not_worn", 0))
        assertEquals(SensorRate.FULL, p.update("not_worn", 9_999))
        assertEquals(SensorRate.LOW, p.update("not_worn", 10_000))
    }

    @Test fun inTheRestRowTheStillDwellNeverGrowsPastThirtySeconds() {
        val q = SensorRatePolicy(); q.resting = true
        var t = 0L
        fun still(ms: Long) { q.update(null, t, MotionState.STILL); t += ms }
        // three restores in a row: outside the REST row the dwell would reach 60 s
        repeat(3) {
            q.update(null, t, MotionState.STILL); t += 60_000; q.update(null, t, MotionState.STILL) // settles to STILL
            t += 500; q.update(null, t, MotionState.HEAD_MOVING)                                       // restores FULL
            t += 500
        }
        q.update(null, t, MotionState.STILL)
        assertEquals(SensorRate.FULL, q.update(null, t + 29_999, MotionState.STILL))
        assertEquals(SensorRate.STILL, q.update(null, t + 30_000, MotionState.STILL), "30 s, not 60 s, after three restores in the REST row")
    }

    @Test fun outsideTheRestRowTheDwellStillGrowsAfterARestore() {
        val q = SensorRatePolicy()
        q.update(null, 0, MotionState.STILL); assertEquals(SensorRate.STILL, q.update(null, 10_000, MotionState.STILL))
        q.update(null, 10_500, MotionState.HEAD_MOVING); q.update(null, 11_000, MotionState.STILL)
        assertEquals(SensorRate.FULL, q.update(null, 21_000, MotionState.STILL))
        assertEquals(SensorRate.STILL, q.update(null, 41_000, MotionState.STILL))
    }

    @Test fun nullAndOtherReasonsResetToFull() {
        p.update("rest", 0)
        assertEquals(SensorRate.LOW, p.update("rest", 10_000))
        assertEquals(SensorRate.FULL, p.update(null, 10_001))
        assertEquals(SensorRate.FULL, p.update("rest", 10_002))
        assertEquals(SensorRate.FULL, p.update("rest", 20_001))
        assertEquals(SensorRate.LOW, p.update("rest", 20_002))
        assertEquals(SensorRate.FULL, p.update("mode", 20_003))
    }

    @Test fun changeWithinTheSetKeepsTheTimer() {
        p.update("not_worn", 0)
        assertEquals(SensorRate.LOW, p.update("parked", 10_000))
    }

    @Test fun allBlockingReasonsCount() {
        for (r in listOf("not_worn", "parked", "paused", "rest", "battery_budget", "battery", "phone_in_use", "heat")) {
            val q = SensorRatePolicy(); q.update(r, 0)   // 11 Dec: deep pause is on by default: a pause and phone-in-use stop the IMU, every other reason slows it
            assertEquals(if (r in SensorRatePolicy.OFF_REASONS) SensorRate.OFF else SensorRate.LOW, q.update(r, 10_000), r)
            val off = SensorRatePolicy(); off.deepPause = false; off.update(r, 0)
            assertEquals(SensorRate.LOW, off.update(r, 10_000), "$r with deep pause off")
        }
    }

    @Test fun runningAndStillGoesStillAfterTenSeconds() {
        assertEquals(SensorRate.FULL, p.update(null, 0, MotionState.STILL))
        assertEquals(SensorRate.FULL, p.update(null, 9_999, MotionState.STILL))
        assertEquals(SensorRate.STILL, p.update(null, 10_000, MotionState.STILL))
    }

    @Test fun headMovingGoesFullAtOnceAndRestartsTheTimer() {
        p.update(null, 0, MotionState.STILL)
        assertEquals(SensorRate.STILL, p.update(null, 10_000, MotionState.STILL))
        assertEquals(SensorRate.FULL, p.update(null, 10_001, MotionState.HEAD_MOVING))
        assertEquals(SensorRate.FULL, p.update(null, 10_002, MotionState.STILL))
        assertEquals(SensorRate.FULL, p.update(null, 40_001, MotionState.STILL))   // after a STILL->FULL restore the dwell is 30 s, not 10 s
        assertEquals(SensorRate.STILL, p.update(null, 40_002, MotionState.STILL))
    }

    @Test fun aNullStateIsAlwaysFull() {
        assertEquals(SensorRate.FULL, p.update(null, 0))
        assertEquals(SensorRate.FULL, p.update(null, 50_000))
        assertEquals(SensorRate.FULL, p.update(null, 100_000, null))
    }

    @Test fun notWornForTenSecondsIsLowWhateverTheState() {
        for (s in listOf(null, MotionState.STILL, MotionState.WALKING)) {
            val q = SensorRatePolicy()
            q.update("not_worn", 0, s)
            assertEquals(SensorRate.LOW, q.update("not_worn", 10_000, s), "state $s")
        }
    }

    @Test fun unblockedToStillIsFullUntilTenMoreSeconds() {
        p.update("not_worn", 0, MotionState.STILL)
        assertEquals(SensorRate.LOW, p.update("not_worn", 10_000, MotionState.STILL))
        assertEquals(SensorRate.FULL, p.update(null, 10_001, MotionState.STILL))
        assertEquals(SensorRate.FULL, p.update(null, 20_000, MotionState.STILL))
        assertEquals(SensorRate.STILL, p.update(null, 20_001, MotionState.STILL))
    }

    @Test fun anOnsetAloneRestoresFullAndRestartsTheTimer() = runBlocking {
        val k = MotionClassifier { 0L }
        val seen = mutableListOf<MotionState>()
        val job = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { k.movementSignals().collect { seen += it } }
        p.update(null, 0, MotionState.STILL)
        assertEquals(SensorRate.STILL, p.update(null, 10_000, MotionState.STILL))
        // a glance that starts and ends inside one batch: the state ends where it began, only the onset is left
        k.onGyro(2f, 0f, 0f, 20_000); k.onGyro(0f, 0f, 0f, 20_400)
        assertEquals(MotionState.STILL, k.state.value)
        job.cancel()
        assertEquals(MotionState.HEAD_MOVING, seen.first())
        assertEquals(SensorRate.FULL, p.update(null, 10_001, seen.first()))
        assertEquals(SensorRate.FULL, p.update(null, 10_002, MotionState.STILL))
        assertEquals(SensorRate.FULL, p.update(null, 40_001, MotionState.STILL))   // 30 s dwell after the restore
        assertEquals(SensorRate.STILL, p.update(null, 40_002, MotionState.STILL))
    }

    /** Settles to STILL from [from] (dwell [dwell]) and returns the time STILL began. */
    private fun settle(from: Long, dwell: Long): Long {
        p.update(null, from, MotionState.STILL)
        assertEquals(SensorRate.FULL, p.update(null, from + dwell - 1, MotionState.STILL), "dwell $dwell: one ms short")
        assertEquals(SensorRate.STILL, p.update(null, from + dwell, MotionState.STILL), "dwell $dwell")
        return from + dwell
    }

    @Test fun repeatedFlipsLengthenStillDwell() {
        var t = settle(0, 10_000)                                                     // no flip yet: 10 s
        assertEquals(SensorRate.FULL, p.update(null, t + 100, MotionState.HEAD_MOVING)); t += 100       // restore 1
        t = settle(t + 100, 30_000)                                                   // 30 s
        assertEquals(SensorRate.FULL, p.update(null, t + 100, MotionState.HEAD_MOVING)); t += 100       // restore 2 (inside two minutes)
        t = settle(t + 100, 60_000)                                                   // 60 s
        assertEquals(SensorRate.FULL, p.update(null, t + 100, MotionState.HEAD_MOVING)); t += 100       // restore 3
        settle(t + 100, 60_000)                                                       // stays 60 s
    }

    @Test fun duplicateOnsetAndStateSignalCountOnce() {
        val t = settle(0, 10_000)
        assertEquals(SensorRate.FULL, p.update(null, t + 100, MotionState.HEAD_MOVING))
        assertEquals(SensorRate.FULL, p.update(null, t + 101, MotionState.HEAD_MOVING))   // the onset flow and the state flow report the same movement
        assertEquals(SensorRate.FULL, p.update(null, t + 102, MotionState.WALKING))
        settle(t + 200, 30_000)                                                           // one restore only: 30 s, not 60 s
    }

    @Test fun sustainedMovementIsOneRestoreNotMany() {
        val t = settle(0, 10_000)
        for (i in 1..50) assertEquals(SensorRate.FULL, p.update(null, t + i * 1_000L, MotionState.WALKING))
        settle(t + 51_000, 30_000)
    }

    @Test fun quietTwoMinutesRestoresTenSecondDwell() {
        val t = settle(0, 10_000)
        p.update(null, t + 100, MotionState.HEAD_MOVING)                                   // restore at t+100
        val back = t + 100 + 120_000
        assertEquals(SensorRate.FULL, p.update(null, back, MotionState.STILL))             // STILL timer starts here: the window just expired
        assertEquals(SensorRate.STILL, p.update(null, back + 10_000, MotionState.STILL))
    }

    @Test fun lowReasonsUnaffectedByBackoff() {
        val t = settle(0, 10_000)
        p.update(null, t + 100, MotionState.HEAD_MOVING)                                   // a restore lengthens the STILL dwell...
        p.update("not_worn", t + 200); assertEquals(SensorRate.LOW, p.update("not_worn", t + 10_200))   // ...but LOW still comes after 10 s
        assertEquals(SensorRate.FULL, p.update(null, t + 10_300, MotionState.STILL))                    // LOW->FULL is not a STILL restore
        settle(t + 10_300, 30_000)                                                          // still the one restore: 30 s
    }

    @Test fun resetForgetsTheRestores() {
        val t = settle(0, 10_000)
        p.update(null, t + 100, MotionState.HEAD_MOVING)
        p.reset()
        settle(t + 200, 10_000)
    }

    /** 11 Dec: a pause by the wearer or the phone being in use stops the IMU (deep pause); other blocking reasons keep it slow because they watch for the wearer moving. */
    @Test fun aPauseStopsTheImuAfterTenSecondsAndOtherReasonsOnlySlowIt() {
        assertEquals(SensorRate.FULL, p.update("paused", 0)); assertEquals(SensorRate.FULL, p.update("paused", 9_999))
        assertEquals(SensorRate.OFF, p.update("paused", 10_000))
        val q = SensorRatePolicy(); q.update("phone_in_use", 0)
        assertEquals(SensorRate.OFF, q.update("phone_in_use", 10_000))
        for (r in listOf("not_worn", "parked", "rest", "battery_budget", "battery", "heat")) { val z = SensorRatePolicy(); z.update(r, 0); assertEquals(SensorRate.LOW, z.update(r, 10_000), r) }
    }

    @Test fun theSettingTurnsDeepPauseOffAndTheEndOfThePauseRestoresFullAtOnce() {
        val s = SensorRatePolicy(); s.deepPause = false; s.update("paused", 0)
        assertEquals(SensorRate.LOW, s.update("paused", 10_000), "deep pause off: the old slow mode")
        s.deepPause = true
        assertEquals(SensorRate.OFF, s.update("paused", 10_001))
        assertEquals(SensorRate.FULL, s.update(null, 10_002), "the pause ended: sensors come back at once")
        assertEquals(SensorRate.FULL, s.update("paused", 10_003), "a new pause starts its own ten seconds")
    }
}
