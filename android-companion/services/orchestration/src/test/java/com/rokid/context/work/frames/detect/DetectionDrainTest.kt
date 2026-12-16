package com.rokid.context.work.frames.detect

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectionDrainTest {
    private fun res(stop: DetectionRunner.Stop, processed: Int = 8, tagged: Int = 1) = DetectionRunner.Result(processed, tagged, stop)
    private fun drain(script: List<DetectionRunner.Result>, budget: Long = 480_000, tick: Long = 1_000, stopped: () -> Boolean = { false }, calls: MutableList<Int>? = null): DetectionDrain.Outcome {
        var i = 0; var clock = 0L
        return runBlocking { DetectionDrain({ lim -> calls?.add(lim); clock += tick; script[minOf(i++, script.size - 1)] }, { clock }, budget, stopped = stopped).drain() }
    }

    @Test fun itKeepsGoingWhileThereIsMoreAndStopsWhenDone() {
        val o = drain(listOf(res(DetectionRunner.Stop.MORE), res(DetectionRunner.Stop.MORE), res(DetectionRunner.Stop.DONE, 3)))
        assertEquals(3, o.batches); assertEquals(19, o.processed); assertEquals(3, o.tagged); assertEquals(DetectionRunner.Stop.DONE, o.last); assertFalse(o.timeUp)
        assertEquals(DetectionDrain.Next.FINISHED, DetectionDrain.next(o))
    }

    @Test fun theTimeBudgetEndsTheLoopWithMoreLeftAndChainsAFollowUp() {
        val o = drain(listOf(res(DetectionRunner.Stop.MORE)), budget = 5_000, tick = 1_000)
        assertEquals(5, o.batches); assertTrue(o.timeUp); assertEquals(DetectionRunner.Stop.MORE, o.last); assertEquals(DetectionDrain.Next.CHAIN, DetectionDrain.next(o))
    }

    @Test fun aClosedGateEndsTheLoopAtOnceAndNeverChains() {
        val o = drain(listOf(res(DetectionRunner.Stop.MORE), res(DetectionRunner.Stop.NOT_ALLOWED, 2)))
        assertEquals(2, o.batches); assertEquals(DetectionRunner.Stop.NOT_ALLOWED, o.last); assertEquals(DetectionDrain.Next.FINISHED, DetectionDrain.next(o))
    }

    @Test fun missingModelsEndWithoutAnyRetryOrChain() {
        val o = drain(listOf(res(DetectionRunner.Stop.MODELS_MISSING, 0)))
        assertEquals(1, o.batches); assertEquals(DetectionDrain.Next.FINISHED, DetectionDrain.next(o))
    }

    @Test fun aBusyModelOrAFailingFrameAsksForABackedOffRetry() {
        assertEquals(DetectionDrain.Next.RETRY, DetectionDrain.next(drain(listOf(res(DetectionRunner.Stop.MORE), res(DetectionRunner.Stop.BUSY)))))
        assertEquals(DetectionDrain.Next.RETRY, DetectionDrain.next(drain(listOf(res(DetectionRunner.Stop.FAILED, 0)))))
    }

    @Test fun aStoppedWorkerEndsTheLoopAfterTheCurrentBatch() {
        var n = 0
        val o = drain(listOf(res(DetectionRunner.Stop.MORE)), stopped = { ++n >= 2 })
        assertEquals(2, o.batches); assertTrue(o.timeUp); assertEquals(DetectionDrain.Next.CHAIN, DetectionDrain.next(o))
    }

    @Test fun eachBatchIsSmall() {
        val calls = mutableListOf<Int>(); drain(listOf(res(DetectionRunner.Stop.MORE), res(DetectionRunner.Stop.DONE)), calls = calls)
        assertEquals(listOf(8, 8), calls)
    }

    @Test fun aWholeLibraryFinishesAcrossChainedInvocations() {
        var left = 23_013; var invocations = 0
        var clock = 0L
        while (left > 0 && invocations < 1000) {
            invocations++
            val o = runBlocking { DetectionDrain({ lim -> val n = minOf(lim, left); left -= n; clock += 1_500 * n; DetectionRunner.Result(n, 0, if (left > 0) DetectionRunner.Stop.MORE else DetectionRunner.Stop.DONE) }, { clock }).drain() }
            if (DetectionDrain.next(o) != DetectionDrain.Next.CHAIN) break
        }
        assertEquals(0, left); assertTrue("about 8 minutes per invocation, chained: $invocations", invocations in 60..100)
    }

    @Test fun onlyAClosedGateAsksForADelayedRecheck() {
        for (stop in DetectionRunner.Stop.values()) assertEquals(stop.name, stop == DetectionRunner.Stop.NOT_ALLOWED, DetectionDrain.recheck(drain(listOf(res(stop)))))
        assertFalse("no names pass ran", DetectionDrain.recheck(null)); assertEquals(3L, DetectionDrain.RECHECK_DELAY_MIN)
    }

    private fun gate(enabled: Boolean = true, heatOk: Boolean = true, powerSave: Boolean = false, pct: Int = 80, limit: Int = 30, charging: Boolean = false) = DetectionDrain.refusal(enabled, heatOk, powerSave, pct, limit, charging)

    @Test fun theGateSaysWhyItRefused() {
        assertEquals(null, gate()); assertEquals(DetectionDrain.Companion.Refusal.OFF, gate(enabled = false)); assertEquals(DetectionDrain.Companion.Refusal.HEAT, gate(heatOk = false))
        assertEquals(DetectionDrain.Companion.Refusal.POWER_SAVER, gate(powerSave = true)); assertEquals(DetectionDrain.Companion.Refusal.BATTERY_LIMIT, gate(pct = 25))
        assertEquals("charging passes the battery limit", null, gate(pct = 25, charging = true)); assertEquals("no limit set", null, gate(pct = 5, limit = 0))
    }

    @Test fun onlyHeatAndAChangingPersonGetAShortRecheckNeverBatterySaverTheBatteryLimitOrTheSwitch() {
        val r = DetectionDrain.Companion.Refusal.values()
        for (x in r) assertEquals(x.name, x == DetectionDrain.Companion.Refusal.HEAT || x == DetectionDrain.Companion.Refusal.PERSON_CHANGING, DetectionDrain.recheckDelayMin(x, 0) != null)
        assertEquals(null, DetectionDrain.recheckDelayMin(null, 0))
        assertEquals(null, DetectionDrain.recheckDelayMin(gate(powerSave = true), 0)); assertEquals(null, DetectionDrain.recheckDelayMin(gate(pct = 25), 0))
    }

    @Test fun theBackoffIsThreeSixTwelveThenFifteenAndProgressResetsIt() {
        val heat = DetectionDrain.Companion.Refusal.HEAT
        assertEquals(listOf(3L, 6L, 12L, 15L, 15L, 15L), (0..5).map { DetectionDrain.recheckDelayMin(heat, it) })
        var n = 0; val seen = ArrayList<Long?>()
        repeat(4) { seen += DetectionDrain.recheckDelayMin(heat, n); n = DetectionDrain.nextStillClosed(n, progress = false, wanted = true) }
        assertEquals(listOf(3L, 6L, 12L, 15L), seen)
        assertEquals("progress resets", 0, DetectionDrain.nextStillClosed(3, progress = true, wanted = true)); assertEquals("no re-check wanted resets", 0, DetectionDrain.nextStillClosed(3, progress = false, wanted = false))
        assertEquals(3L, DetectionDrain.recheckDelayMin(heat, 0))
    }

    @Test fun housekeepingGetsOnlyAQuarterOfTheNamesBudget() {
        assertEquals(120_000L, DetectionDrain.housekeepingShareMs(DetectionDrain.BUDGET_MS)); assertEquals(0L, DetectionDrain.housekeepingShareMs(-5))
    }
}
