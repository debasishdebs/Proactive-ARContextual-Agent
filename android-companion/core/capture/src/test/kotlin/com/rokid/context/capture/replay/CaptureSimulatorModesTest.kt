package com.rokid.context.capture.replay

import com.rokid.context.capture.plan.PlanResolver
import com.rokid.context.capture.plan.PlanState
import com.rokid.context.capture.plan.TimerPhotoGaps
import com.rokid.context.capture.replay.ReplayFixtures.LEAD
import com.rokid.context.capture.replay.ReplayFixtures.START
import com.rokid.context.capture.trace.EpisodeCause
import com.rokid.context.capture.trace.TraceEvent
import com.rokid.context.core.model.context.ContextState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A1 design section 5: the BASELINE and CANDIDATE modes of the backoff replay. Expected values are plain arithmetic from the scheduler's documented rules. */
class CaptureSimulatorModesTest {
    private val end = START + 120_000L

    private fun run(body: List<TraceEvent>, cand: ReplayCandidate? = null, initial: List<TraceEvent> = ReplayFixtures.initial()) =
        CaptureSimulator.replay(ReplayFixtures.trace(body, endMs = end, initial = initial).asSequence(), ReplayFixtures.manifest(endMs = end), cand)

    /** A still scene seen by every timer check: the first frame is a keep, each later one a duplicate, so the step is the number of closes minus one (at most 4). */
    private fun stillSceneBody(): List<TraceEvent> {
        val o = ReplayFixtures.timerOracle(untilMs = START + 110_000L) { k -> minOf(maxOf(k - 1, 0), 4) }
        val frames = o.opens.withIndex().flatMap { (i, open) ->
            listOf(ReplayFixtures.score(open + 500, i + 1L, scene = 1), if (i == 0) ReplayFixtures.keep(open + 520, 1) else ReplayFixtures.skip(open + 520, i + 1L, "DUPLICATE"))
        }
        return o.events + frames
    }

    @Test fun baselineReproducesRecordedSteps() {
        val r = run(stillSceneBody())
        assertEquals(ReplayMode.BASELINE, r.backoff.mode)
        assertTrue(r.backoff.stepsReproduced >= 3, "reproduced=${r.backoff.stepsReproduced}")
        assertEquals(0, r.backoff.stepsMismatched, "the pre-L1/L2 rule recomputed from the frames equals the recorded steps")
        // a recording whose steps the old rule cannot produce is reported, not hidden
        val lying = stillSceneBody().map { if (it is TraceEvent.Backoff) it.copy(stillStep = it.stillStep + 1) else it }
        assertTrue(run(lying).backoff.stepsMismatched > 0)
    }

    @Test fun candidateIgnoresRecordedBackoff() {
        val recordedHigh = listOf<TraceEvent>(TraceEvent.Backoff(START + 1, 4))
        val base = run(recordedHigh, ReplayCandidate("b"))                                    // BASELINE: the recorded step 4 = a 60 s gap
        assertEquals(START + 60_000 - LEAD, base.opens.first().atMs)
        val cand = run(recordedHigh, ReplayCandidate("c", mode = ReplayMode.CANDIDATE))      // CANDIDATE: no frame ever grew it, so the 5 s base gap stays
        val gaps = cand.opens.zipWithNext { a, b -> b.atMs - a.atMs }
        assertTrue(cand.opens.size >= 15, "opens=${cand.opens.size}")
        assertTrue(gaps.all { it == 5_000L + 700 - LEAD }, "gaps=$gaps")
        assertEquals(ReplayMode.CANDIDATE, cand.backoff.mode)
        assertEquals(0, cand.backoff.finalStep)
    }

    private val rest = listOf(TraceEvent.Ctx(START, ContextState.REST))
    private val restInitial = ReplayFixtures.initial().filter { it !is TraceEvent.Ctx } + rest
    private fun table20() = ReplayCandidate.policyTable(mapOf(PlanState.REST to PlanResolver.defaults().policy.getValue(PlanState.REST).copy(capPerMin = null, timerPhotoGapsMs = TimerPhotoGaps(20_000, 0, 0, 0))))
    private fun cand(mode: ReplayMode) = ReplayCandidate("c20", table = table20(), mode = mode)

    /** The candidate opens at START+19465, +39630, ... : a recorded timer episode at +30000 has no twin, so the frame it delivered never reaches the candidate. */
    @Test fun candidateSkipsScoresOfUnopenedEpisodes() {
        val episode = ReplayFixtures.timerEpisode(START + 30_000)
        val frame = ReplayFixtures.score(START + 30_500, 1, scene = 5)
        val asRecorded = run(episode + frame, cand(ReplayMode.BASELINE), restInitial)
        assertEquals(1, asRecorded.keeps)
        val c = run(episode + frame, cand(ReplayMode.CANDIDATE), restInitial)
        assertEquals(0, c.keeps, "the candidate did not open that episode")
        assertEquals(1, c.backoff.suppressedScores)
        assertEquals(0, c.backoff.forcedOpens)
    }

    @Test fun forcedFrameInsideSuppressedTimerEpisodeIsKept() {
        val episode = ReplayFixtures.timerEpisode(START + 30_000)
        val frame = ReplayFixtures.score(START + 30_500, 1, scene = 5, force = true)
        val c = run(episode + frame, cand(ReplayMode.CANDIDATE), restInitial)
        assertEquals(1, c.keeps, "the explicit request is replayed even though the episode is suppressed")
        assertEquals(0, c.backoff.suppressedScores)
        assertEquals(1, c.backoff.forcedOpens)
        assertTrue(c.opens.any { it.atMs == START + 30_000 && it.cause == EpisodeCause.NOW }, "the manual open is counted: ${c.opens}")
        assertEquals(1, c.backoff.resets.keep, "a forced keep resets the backoff")
        // the manual open moves the next timer decision: from its recorded close (+30800), not from the candidate's earlier check at +19465
        val after = c.opens.first { it.atMs > START + 30_000 }
        assertEquals(START + 30_800 + 20_000 - LEAD, after.atMs)
    }

    @Test fun candidateRecomputesGrowthFromTheFrames() {
        // two timer episodes of the same scene the candidate itself opens (at its own times): the second finds the same view and grows the step
        val first = START + 20_000 - LEAD
        val second = first + 20_000 + 700 - LEAD
        val ev = ReplayFixtures.timerEpisode(first) + ReplayFixtures.timerEpisode(second) +
            ReplayFixtures.score(first + 500, 1, scene = 3) + ReplayFixtures.score(second + 500, 2, scene = 3)
        val c = run(ev, cand(ReplayMode.CANDIDATE), restInitial)
        assertEquals(0, c.backoff.suppressedScores)
        assertTrue(c.backoff.grows >= 1 || c.backoff.resets.keep >= 1, "grows=${c.backoff.grows} resets=${c.backoff.resets}")
        assertEquals(1, c.keeps)
    }

    /** A recorded bind failure of an episode the candidate did not open is a fact of the recording, not of the candidate: it must not hold the candidate's own check back. */
    @Test fun aSuppressedFailedBindDoesNotDelayTheNextEligibleTimerOpen() {
        val open = START + 37_900
        val failed = listOf(
            TraceEvent.Episode(open, true, EpisodeCause.TIMER),
            TraceEvent.Episode(open + 800, false, EpisodeCause.TIMER, openedAtMs = open + 50, outcome = com.rokid.context.capture.trace.EpisodeOutcome.OPEN_FAILED),
        )
        val c = run(failed, cand(ReplayMode.CANDIDATE), restInitial)
        // the candidate's own checks: +19465, +39630 (the failed bind's 1 s back-off, up to +40700, would have held it 70 ms)
        assertTrue(c.opens.any { it.atMs == START + 39_630 }, "opens=${c.opens.map { it.atMs }}")
        assertEquals(0, c.backoff.suppressedScores)
        assertTrue(c.backoff.candidateOnlyOpens >= 2, "candidate-only opens are estimates: ${c.backoff.candidateOnlyOpens}")
    }

    /** A recorded Profile event that leaves the recomposed candidate profile as it was does not make the candidate forget the previous check's hash. */
    @Test fun aRecordedProfileChangeThatLeavesTheCandidateProfileUnchangedKeepsTheHash() {
        val first = START + 20_000 - LEAD
        val second = first + 20_000 + 700 - LEAD
        val noisy = TraceEvent.Profile(first + 2_000, com.rokid.context.core.model.CameraWake.MOTION, 7_000, 15_000, null, ReplayFixtures.STILL_CAP, 333,
            com.rokid.context.glasses.capture.session.BudgetTier.T0, lowPower = false, heatSlow = false, quickLookMs = 3000, ctxCap = null, hard = false)   // a recorded gap the table's row overrides
        val ev = ReplayFixtures.timerEpisode(first) + ReplayFixtures.timerEpisode(second) + noisy +
            ReplayFixtures.score(first + 500, 1, scene = 3) + ReplayFixtures.score(second + 500, 2, scene = 3)
        val c = run(ev, cand(ReplayMode.CANDIDATE), restInitial)
        assertEquals(0, c.backoff.resets.ctx, "the candidate's profile did not change: ${c.backoff.resets}")
        assertTrue(c.backoff.joint.keys.any { it.contains("dist=le10") }, "the second check compared against the first: ${c.backoff.joint}")
    }

    @Test fun recomputedStepsNoRecordedEventAnswersAreCountedAtTheEnd() {
        val o = ReplayFixtures.timerOracle(untilMs = START + 110_000L)        // no recorded Backoff events at all
        val frames = o.opens.withIndex().flatMap { (i, open) ->
            listOf(ReplayFixtures.score(open + 500, i + 1L, scene = 1), if (i == 0) ReplayFixtures.keep(open + 520, 1) else ReplayFixtures.skip(open + 520, i + 1L, "DUPLICATE"))
        }
        val r = run(o.events + frames)
        assertTrue(r.backoff.unmatchedRecomputed >= 2, "unmatched=${r.backoff.unmatchedRecomputed}")
        assertEquals(r.backoff.unmatchedRecomputed, r.backoff.stepsMismatched)
        assertTrue(r.backoff.joint.isNotEmpty() && r.backoff.joint.keys.all { it.startsWith("dist=") && it.contains(",ring=") && it.contains(",rot=") && it.contains(",out=") })
    }
}
