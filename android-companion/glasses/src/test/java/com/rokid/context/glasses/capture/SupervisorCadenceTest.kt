package com.rokid.context.glasses.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SupervisorCadenceTest {
    @Test fun sensorsOffIsTheOnlyIdleBeat() {
        assertEquals(1_000L, SupervisorCadence.stepMs(sensorsOff = false))
        assertEquals(5_000L, SupervisorCadence.stepMs(sensorsOff = true))
    }

    @Test fun theActiveBeatCountsOneByOne() {
        assertEquals(8, SupervisorCadence.nextTick(7, SupervisorCadence.ACTIVE_MS))
        assertEquals(1, SupervisorCadence.nextTick(0, SupervisorCadence.ACTIVE_MS))
    }

    @Test fun theIdleBeatAlignsToFiveAndNeverSkipsASixtySecondBeat() {
        var tick = 58 // entered idle off the grid
        val seen = ArrayList<Int>()
        repeat(30) { tick = SupervisorCadence.nextTick(tick, SupervisorCadence.IDLE_MS); seen += tick }
        assertEquals(60, seen.first())
        assertTrue(seen.filter { it % 60 == 0 }.size >= 2, "every multiple of 60 is visited")
        assertTrue(seen.zipWithNext().all { (a, b) -> b - a == 5 })
    }

    @Test fun leavingIdleResumesTheOneSecondCount() {
        val idle = SupervisorCadence.nextTick(120, SupervisorCadence.IDLE_MS)
        assertEquals(125, idle)
        assertEquals(126, SupervisorCadence.nextTick(idle, SupervisorCadence.ACTIVE_MS))
    }
}
