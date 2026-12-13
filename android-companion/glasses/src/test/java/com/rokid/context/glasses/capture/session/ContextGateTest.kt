package com.rokid.context.glasses.capture.session

import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.core.model.context.MotionContextMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ContextGateTest {
    private fun msg(s: ContextState, apply: Boolean = true, reasons: List<String> = emptyList()) = MotionContextMessage(state = s, atMs = 1, apply = apply, reasons = reasons)
    private fun ContextGate.eff(now: Long, local: MotionState = MotionState.STILL, walk: Long? = null, off: List<String> = emptyList()) = effective(now, local, walk, off)

    @Test fun noMessageIsUnknown() { assertEquals(ContextState.UNKNOWN, ContextGate().eff(0)); assertNull(ContextGate().raw()) }

    @Test fun freshPassengerIsItselfUntilTheTtlRunsOut() {
        val g = ContextGate(); g.onMessage(msg(ContextState.VEHICLE_PASSENGER), 1_000)
        assertEquals(ContextState.VEHICLE_PASSENGER, g.eff(2_000))
        assertEquals(ContextState.VEHICLE_PASSENGER, g.eff(181_000))
        assertEquals(ContextState.UNKNOWN, g.eff(181_001))
    }

    @Test fun applyFalseAndPhoneMotionOffGiveUnknownButRawStays() {
        val g = ContextGate(); g.onMessage(msg(ContextState.VEHICLE_PASSENGER, apply = false), 0)
        assertEquals(ContextState.UNKNOWN, g.eff(1)); assertEquals(ContextState.VEHICLE_PASSENGER, g.raw())
        g.onMessage(msg(ContextState.REST), 0)
        assertEquals(ContextState.UNKNOWN, g.eff(1, off = listOf("phone_motion")))
        assertEquals(ContextState.REST, g.eff(1, off = listOf("watch_livefit")))
    }

    @Test fun localWalkingNowVetoesAndCounts() {
        val g = ContextGate(); g.onMessage(msg(ContextState.REST), 0)
        assertEquals(ContextState.UNKNOWN, g.eff(1_000, local = MotionState.WALKING))
        assertEquals(1, g.takeVetoes()); assertEquals(0, g.takeVetoes())
    }

    @Test fun recentWalkVetoWindowIsFifteenSeconds() {
        val g = ContextGate(); g.onMessage(msg(ContextState.VEHICLE_DRIVING), 0)
        assertEquals(ContextState.UNKNOWN, g.eff(30_000, walk = 16_000))
        assertEquals(ContextState.VEHICLE_DRIVING, g.eff(30_000, walk = 14_000))
        assertEquals(ContextState.VEHICLE_DRIVING, g.eff(30_000, walk = 15_000))
    }

    @Test fun theVetoAppliesWhateverTheReasons() {
        val g = ContextGate(); g.onMessage(msg(ContextState.VEHICLE_PASSENGER, reasons = listOf("SPEED", "AR_VEHICLE", "ANDROID_AUTO")), 0)
        assertEquals(ContextState.UNKNOWN, g.eff(10_000, walk = 5_000))
        g.onMessage(msg(ContextState.FLIGHT, reasons = listOf("SPEED")), 0)
        assertEquals(ContextState.UNKNOWN, g.eff(10_000, walk = 5_000))
    }

    @Test fun aWalkingMessageIsNeverVetoed() {
        val g = ContextGate(); g.onMessage(msg(ContextState.WALKING), 0)
        assertEquals(ContextState.WALKING, g.eff(1_000, local = MotionState.WALKING))
        assertEquals(0, g.takeVetoes())
    }

    @Test fun resetGivesUnknownAndAgeIsFromReceipt() {
        val g = ContextGate(); g.onMessage(msg(ContextState.REST), 1_000)
        assertEquals(4_000L, g.ageMs(5_000))
        g.onMessage(null, 6_000)
        assertEquals(ContextState.UNKNOWN, g.eff(6_001)); assertNull(g.ageMs(7_000)); assertNull(g.raw())
    }

    @Test fun aLongVetoSpellCountsOnce() {
        val g = ContextGate(); g.onMessage(msg(ContextState.REST), 0)
        repeat(5) { g.eff(1_000L + it, local = MotionState.WALKING) }
        assertEquals(1, g.takeVetoes())
    }

    // ---- 9 Dec: the glasses' own classifier can put capture in REST (slow while sitting, normal while moving)
    private fun ContextGate.still(from: Long, to: Long) { var t = from; while (t <= to) { onLocalMotion(MotionState.STILL, t); t += 1_000 } }

    private fun tenSecGate() = ContextGate().apply { restAfterMs = 10_000L }

    @Test fun theDefaultStillTimeIsThirtySecondsAndItIsAdjustable() {
        val g = ContextGate(); g.still(0, 29_000)
        assertEquals(ContextState.UNKNOWN, g.eff(29_100)); g.onLocalMotion(MotionState.STILL, 30_000)
        assertEquals(ContextState.REST, g.eff(30_100))
        val h = ContextGate().apply { restAfterMs = 60_000L }; h.still(0, 59_000)
        assertEquals(ContextState.UNKNOWN, h.eff(59_100)); h.onLocalMotion(MotionState.STILL, 60_000)
        assertEquals(ContextState.REST, h.eff(60_100))
    }

    @Test fun tenSecondsOfUninterruptedStillLatchRestWithNoPhoneMessage() {
        val g = tenSecGate(); g.still(0, 9_000)
        assertEquals(ContextState.UNKNOWN, g.eff(9_500))
        g.onLocalMotion(MotionState.STILL, 10_000)
        assertEquals(ContextState.REST, g.eff(10_100))
        assertEquals(1, g.takeLocalRests()); assertEquals(0, g.takeLocalRests())
    }

    /** Codex: nine seconds of STILL then a nudge must NOT enter REST at second ten on the old timer. */
    @Test fun anyNonStillReportClearsAnUnfinishedEntry() {
        val g = tenSecGate(); g.still(0, 9_000); g.onLocalMotion(MotionState.HEAD_MOVING, 10_000); g.still(11_000, 12_000)
        assertEquals(ContextState.UNKNOWN, g.eff(12_100))
        g.still(13_000, 20_000); assertEquals(ContextState.UNKNOWN, g.eff(20_100)); g.onLocalMotion(MotionState.STILL, 21_000)
        assertEquals(ContextState.REST, g.eff(21_100), "a new ten-second run was needed")
    }

    @Test fun aLatchedRestEndsAfterThreeSecondsOfMotionNotTwo() {
        val g = tenSecGate(); g.still(0, 20_000)
        g.onLocalMotion(MotionState.HEAD_MOVING, 21_000); g.onLocalMotion(MotionState.HEAD_MOVING, 22_000)
        assertEquals(ContextState.REST, g.eff(22_100))
        g.onLocalMotion(MotionState.HEAD_MOVING, 24_000)
        assertEquals(ContextState.UNKNOWN, g.eff(24_100))
        g.still(25_000, 34_000); assertEquals(ContextState.UNKNOWN, g.eff(34_100))   // a short walk must not bring REST back on the old timer
        g.onLocalMotion(MotionState.STILL, 35_000); assertEquals(ContextState.REST, g.eff(35_100))
    }

    @Test fun aStillSecondInsideMotionCancelsTheExitCount() {
        val g = tenSecGate(); g.still(0, 20_000)
        g.onLocalMotion(MotionState.HEAD_MOVING, 21_000); g.onLocalMotion(MotionState.STILL, 22_000); g.onLocalMotion(MotionState.HEAD_MOVING, 23_000); g.onLocalMotion(MotionState.HEAD_MOVING, 24_000)
        assertEquals(ContextState.REST, g.eff(24_100))
    }

    @Test fun aWalkingReportEndsRestAtOnce() {
        val g = tenSecGate(); g.still(0, 20_000)
        g.onLocalMotion(MotionState.WALKING, 21_000)
        assertEquals(ContextState.UNKNOWN, g.eff(21_100))
        g.still(22_000, 30_000); assertEquals(ContextState.UNKNOWN, g.eff(30_100))
    }

    /** A stalled sensor or a stopped caller must not keep capture slow: reports older than five seconds end it, and a late report restarts the run. */
    @Test fun missingReportsEndRestAndALateReportStartsOver() {
        val g = tenSecGate(); g.still(0, 20_000)
        assertEquals(ContextState.REST, g.eff(25_000)); assertEquals(ContextState.UNKNOWN, g.eff(25_001))
        g.onLocalMotion(MotionState.STILL, 40_000)
        assertEquals(ContextState.UNKNOWN, g.eff(40_100))
        g.still(41_000, 50_000); assertEquals(ContextState.REST, g.eff(50_100))
    }

    @Test fun anOutOfOrderReportIsIgnored() {
        val g = tenSecGate(); g.still(0, 20_000)
        g.onLocalMotion(MotionState.WALKING, 5_000)
        assertEquals(ContextState.REST, g.eff(20_100))
    }

    @Test fun anIncorrectPhoneWalkingLabelDoesNotStopLocalRestButAVehicleStateWins() {
        val g = tenSecGate(); g.still(0, 20_000)
        g.onMessage(msg(ContextState.WALKING), 15_000); assertEquals(ContextState.REST, g.eff(20_000))
        g.onMessage(msg(ContextState.VEHICLE_DRIVING), 15_000); assertEquals(ContextState.VEHICLE_DRIVING, g.eff(20_000))
        g.onMessage(msg(ContextState.FLIGHT), 15_000); assertEquals(ContextState.FLIGHT, g.eff(20_000))
    }

    @Test fun localWalkingBlocksRestAndTheKillSwitchTurnsItOff() {
        val g = tenSecGate(); g.still(0, 20_000)
        assertEquals(ContextState.UNKNOWN, g.eff(20_500, local = MotionState.WALKING))
        assertEquals(ContextState.UNKNOWN, g.eff(20_500, off = listOf("local_rest")))
        assertEquals(ContextState.REST, g.eff(20_500))
    }

    @Test fun anAppliedPhoneRestIsStillRestAndResetForgetsTheStillStretch() {
        val g = tenSecGate(); g.onMessage(msg(ContextState.REST), 0)
        assertEquals(ContextState.REST, g.eff(1_000))
        val h = tenSecGate(); h.still(0, 20_000); h.resetLocal()
        assertEquals(ContextState.UNKNOWN, h.eff(20_500))
    }

    @Test fun withoutAnyLocalReportNothingChanges() {
        assertEquals(ContextState.UNKNOWN, tenSecGate().eff(100_000, local = MotionState.STILL))
    }

    /** Codex re-review: a missed beat counts toward neither timer. */
    @Test fun aMissedBeatDropsAnUnfinishedEntry() {
        val g = tenSecGate(); g.onLocalMotion(MotionState.STILL, 0); g.onLocalMotion(MotionState.STILL, 1_000); g.onLocalMiss()
        g.onLocalMotion(MotionState.STILL, 4_000); g.onLocalMotion(MotionState.STILL, 5_000)
        assertEquals(ContextState.UNKNOWN, g.eff(5_100)); g.still(6_000, 13_000)
        assertEquals(ContextState.UNKNOWN, g.eff(13_100), "the run restarted at 4 s, not at 0 s")
        g.onLocalMotion(MotionState.STILL, 14_000)
        assertEquals(ContextState.REST, g.eff(14_100), "a fresh uninterrupted ten seconds after the miss")
    }

    @Test fun aMissedBeatDropsAnUnfinishedExitCountButNotALatchedRest() {
        val g = tenSecGate(); g.still(0, 20_000)
        g.onLocalMotion(MotionState.HEAD_MOVING, 21_000); g.onLocalMiss(); g.onLocalMotion(MotionState.HEAD_MOVING, 24_000)
        assertEquals(ContextState.REST, g.eff(24_100))
        g.onLocalMiss(); assertEquals(ContextState.REST, g.eff(24_200))
    }
}
