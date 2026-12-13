package com.rokid.context.ai.classify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShadowStatsTest {
    private fun c(label: String?) = Classification(label, label ?: "a", 0.9f)

    @Test fun countsAgreementDisagreementModelOnlyAndUnknown() {
        val s = ShadowStats()
        s.record("walking", c("walking")); s.record("walking", c("vehicle")); s.record(null, c("still")); s.record("still", c(null))
        assertEquals(1, s.agree); assertEquals(1, s.disagree); assertEquals(1, s.modelOnly); assertEquals(1, s.modelUnknown); assertEquals(4, s.total)
        assertEquals(0.5, s.agreement(), 1e-9); assertEquals(0.75, s.answeredShare(), 1e-9)
    }

    @Test fun promotionNeedsSamplesCoverageAndAgreement() {
        val s = ShadowStats(minSamples = 10, minAnswered = 0.6, minAgreement = 0.9, minComparable = 5)
        repeat(9) { s.record("a", c("a")) }; assertFalse("too few samples", s.promotable())
        s.record("a", c("a")); assertTrue(s.promotable())
        val low = ShadowStats(minSamples = 10, minComparable = 5); repeat(10) { low.record("a", c(null)) }; assertFalse("never confident", low.promotable())
        val bad = ShadowStats(minSamples = 10, minComparable = 5); repeat(5) { bad.record("a", c("a")) }; repeat(5) { bad.record("a", c("b")) }; assertFalse("disagrees with the rule", bad.promotable())
    }

    @Test fun anEmptyRunHasNoNumbersAndIsNotPromotable() { val s = ShadowStats(); assertEquals(0.0, s.agreement(), 0.0); assertFalse(s.promotable()) }

    @Test fun oneAgreementAndManyModelOnlyAnswersDoNotPromote() {
        val s = ShadowStats(minSamples = 200); s.record("a", c("a")); repeat(199) { s.record(null, c("b")) }
        assertEquals(200, s.total); assertFalse("the model-only answers are unproven", s.promotable())
    }

    @Test fun modelOnlyAnswersNeverRaiseTheCoverageTheGateReads() {
        val s = ShadowStats(minSamples = 20, minComparable = 5)
        repeat(5) { s.record("a", c("a")) }; repeat(5) { s.record("a", c(null)) }; repeat(30) { s.record(null, c("b")) }
        assertEquals("5 of the 10 rule cases", 0.5, s.coverageOnRuleCases(), 1e-9); assertFalse(s.promotable())
    }
}
