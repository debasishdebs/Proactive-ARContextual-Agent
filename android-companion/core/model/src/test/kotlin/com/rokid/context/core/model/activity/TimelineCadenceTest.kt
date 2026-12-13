package com.rokid.context.core.model.activity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TimelineCadenceTest {
    private fun k(st: String = "REST", cand: String = "REST", rs: Set<String> = emptySet(), src: Map<String, String> = emptyMap()) = TimelineCadence.Key(st, cand, rs, src)

    @Test fun firstEvaluationIsStart() = assertEquals("start", TimelineCadence().decide(1_000, k(), false))

    @Test fun nothingOnEvaluationsWithin60sWhenNothingChanged() {
        val c = TimelineCadence(); c.decide(0, k(), false)
        listOf(10_000L, 20_000, 59_999).forEach { assertNull(c.decide(it, k(), false)) }
        assertEquals("tick", c.decide(60_000, k(), false))
        assertNull(c.decide(70_000, k(), false))
    }

    @Test fun committedChangeIsAlwaysWrittenEvenInsideTheGap() {
        val c = TimelineCadence(); c.decide(0, k(), false)
        assertEquals("change", c.decide(1, k(st = "WALKING"), false))
        assertEquals("change", c.decide(2, k(st = "REST"), false))
    }

    @Test fun reasonFlappingIsLimitedToOnePerFiveSeconds() {
        val c = TimelineCadence(); c.decide(0, k(), false)
        assertNull(c.decide(1_000, k(rs = setOf("STEPS")), false))
        assertNull(c.decide(2_000, k(rs = setOf("PHONE_WALK")), false))
        assertEquals("change", c.decide(5_000, k(rs = setOf("PHONE_WALK")), false)) // the suppressed change is not lost
        assertNull(c.decide(6_000, k(rs = setOf("STEPS")), false))
        assertNull(c.decide(9_999, k(rs = setOf("STEPS")), false))
        assertEquals("change", c.decide(10_000, k(rs = setOf("STEPS")), false))
    }

    @Test fun candidateAndSourceStatusChangesCount() {
        val c = TimelineCadence(); c.decide(0, k(), false)
        assertEquals("change", c.decide(6_000, k(cand = "WALKING"), false))
        assertEquals("change", c.decide(12_000, k(cand = "WALKING", src = mapOf("phone_steps" to "ON")), false))
    }

    @Test fun forceWritesRebuildAndResetStartsAgain() {
        val c = TimelineCadence(); c.decide(0, k(), false)
        assertEquals("rebuild", c.decide(1, k(), true))
        c.reset()
        assertEquals("start", c.decide(2, k(), false))
    }
}
