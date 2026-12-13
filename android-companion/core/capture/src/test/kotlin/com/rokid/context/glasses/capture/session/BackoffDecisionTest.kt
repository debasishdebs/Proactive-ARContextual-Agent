package com.rokid.context.glasses.capture.session

import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.glasses.capture.session.BackoffDecision.Current
import com.rokid.context.glasses.capture.session.BackoffDecision.Frame
import com.rokid.context.glasses.capture.session.BackoffDecision.Outcome
import com.rokid.context.glasses.capture.session.BackoffDecision.Snapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackoffDecisionTest {
    private val prev = 0L to 0L
    /** [bits] low bits differ in both hashes: the distance of the pair is exactly [bits]. */
    private fun at(bits: Int): Pair<Long, Long> { val m = if (bits >= 64) -1L else (1L shl bits) - 1; return m to m }
    private fun snap(
        bits: Int? = 3, ctx: ContextState = ContextState.UNKNOWN, motion: MotionState = MotionState.STILL, quiet: Boolean = true, fresh: Boolean = true,
        timer: Boolean = true, forced: Boolean = false, dwell: Boolean = false, prevHash: Pair<Long, Long>? = prev, imu: Boolean = true,
    ) = Snapshot(
        revision = 5, classifierGen = 2, ctx = ctx, motion = motion, quiet = quiet, motionFresh = fresh, prevHash = prevHash, hash = bits?.let { at(it) },
        hamming = 10, timerCheck = timer, forced = forced, dwellArmed = dwell, offeredSeq = 7, imuGrowth = imu,
    )
    private fun cur(s: Snapshot = snap()) = Current(s.revision, s.classifierGen, s.ctx)
    private fun decide(s: Snapshot, f: Frame, win: Long = 7, c: Current = cur(s)) = BackoffDecision.decide(s, f, win, c)

    @Test fun quietStillSpellGrows() {
        // a view 15 bits away (over the keep threshold 10, within 22) with a quiet head: the same view, so the step grows
        assertEquals(Outcome.Grow(viaImu = true), decide(snap(bits = 15), Frame.OTHER_SKIP))
        assertEquals(Outcome.Grow(viaImu = true), decide(snap(bits = 15), Frame.KEEP))
        // within the old same-scene test the IMU is not needed (and not counted)
        assertEquals(Outcome.Grow(viaImu = false), decide(snap(bits = 8, quiet = false), Frame.OTHER_SKIP))
    }

    @Test fun lookResets() {
        assertEquals(Outcome.Reset(BackoffCause.NOT_SAME), decide(snap(bits = 15, quiet = false), Frame.OTHER_SKIP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 15, quiet = false), Frame.KEEP))
        // a head that is not still gives no growth on the IMU (and a timer check outside STILL is not judged at all)
        assertEquals(Outcome.Unchanged, decide(snap(bits = 15, motion = MotionState.HEAD_MOVING), Frame.OTHER_SKIP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 15, motion = MotionState.HEAD_MOVING), Frame.KEEP))
    }

    @Test fun notSameResets() {
        assertEquals(Outcome.Reset(BackoffCause.NOT_SAME), decide(snap(bits = 30), Frame.OTHER_SKIP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 30), Frame.KEEP))
        assertEquals(Outcome.Reset(BackoffCause.NOT_SAME), decide(snap(bits = 23), Frame.OTHER_SKIP))
        assertEquals(Outcome.Grow(viaImu = true), decide(snap(bits = 22), Frame.OTHER_SKIP))
    }

    @Test fun cappedLeavesStepButAdvancesHash() {
        // Unchanged = the step stays and the caller stores the hash (a capped frame is no evidence either way); only a stale update is Rejected
        assertEquals(Outcome.Unchanged, decide(snap(bits = 30), Frame.CAPPED))
        assertEquals(Outcome.Unchanged, decide(snap(bits = 3), Frame.CAPPED))
        assertEquals(Outcome.Rejected, decide(snap(bits = 3), Frame.CAPPED, c = Current(6, 2, ContextState.UNKNOWN)))
    }

    @Test fun forcedOrDwellArmedKeepResets() {
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 3, forced = true, timer = false), Frame.KEEP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 3, dwell = true, timer = false), Frame.KEEP))
        // even a frame the caller still calls a timer check: the frame-level flag wins
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 3, forced = true), Frame.KEEP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 3, dwell = true), Frame.KEEP))
        // a non-timer frame (dwell check, no keep) does nothing to the step
        assertEquals(Outcome.Unchanged, decide(snap(bits = 30, dwell = true, timer = false), Frame.OTHER_SKIP))
    }

    @Test fun winnerSequenceMismatchResets() {
        // the gate returned a moving-window winner, not the frame offered: it is a keep of another frame, never a grow
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 3), Frame.KEEP, win = 6))
        assertEquals(Outcome.Grow(viaImu = true), decide(snap(bits = 3), Frame.KEEP, win = 7))
    }

    @Test fun vehicleAndFlightNeverGrowOnImuAlone() {
        for (c in listOf(ContextState.VEHICLE_PASSENGER, ContextState.VEHICLE_DRIVING, ContextState.FLIGHT)) {
            assertEquals(Outcome.Reset(BackoffCause.NOT_SAME), decide(snap(bits = 15, ctx = c), Frame.OTHER_SKIP), "$c")
            assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 15, ctx = c), Frame.KEEP), "$c")
            // the old same-scene test still applies there
            assertEquals(Outcome.Grow(viaImu = false), decide(snap(bits = 6, ctx = c), Frame.OTHER_SKIP), "$c")
        }
        // REST and WALKING and UNKNOWN may grow on a quiet head
        for (c in listOf(ContextState.REST, ContextState.WALKING, ContextState.UNKNOWN)) assertEquals(Outcome.Grow(viaImu = true), decide(snap(bits = 15, ctx = c), Frame.OTHER_SKIP), "$c")
    }

    @Test fun staleMotionSampleNoGrowth() {
        assertEquals(Outcome.Reset(BackoffCause.NOT_SAME), decide(snap(bits = 15, fresh = false), Frame.OTHER_SKIP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 15, fresh = false), Frame.KEEP))
        // the old rule needs no motion sample at all
        assertEquals(Outcome.Grow(viaImu = false), decide(snap(bits = 4, fresh = false), Frame.OTHER_SKIP))
    }

    @Test fun nullPrevHashOnlyStores() {
        assertEquals(Outcome.Unchanged, decide(snap(prevHash = null), Frame.OTHER_SKIP))
        assertEquals(Outcome.Unchanged, decide(snap(bits = null), Frame.OTHER_SKIP))
        // an ordinary STILL timer keep with no previous check only stores its hash: there is nothing to compare, and it is not a look
        assertEquals(Outcome.Unchanged, decide(snap(prevHash = null), Frame.KEEP))
        // the earlier resets still win over "no previous hash"
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(prevHash = null, forced = true), Frame.KEEP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(prevHash = null, dwell = true), Frame.KEEP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(prevHash = null), Frame.KEEP, win = 6))
        // a keep outside a STILL timer check is still a plain keep
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(prevHash = null, timer = false), Frame.KEEP))
    }

    @Test fun staleRevisionClassifierOrContextIsRejected() {
        val s = snap(bits = 15)
        assertEquals(Outcome.Rejected, decide(s, Frame.OTHER_SKIP, c = Current(6, 2, ContextState.UNKNOWN)))
        assertEquals(Outcome.Rejected, decide(s, Frame.KEEP, c = Current(5, 3, ContextState.UNKNOWN)))
        assertEquals(Outcome.Rejected, decide(s, Frame.OTHER_SKIP, c = Current(5, 2, ContextState.WALKING)))
    }

    @Test fun aPlanHandoffInFlightRejectsTheUpdate() {
        val s = snap(bits = 15).copy(planConsistent = false)
        assertEquals(Outcome.Rejected, decide(s, Frame.OTHER_SKIP, c = Current(s.revision, s.classifierGen, s.ctx)))
        val ok = snap(bits = 15)
        assertEquals(Outcome.Rejected, decide(ok, Frame.OTHER_SKIP, c = Current(ok.revision, ok.classifierGen, ok.ctx, planConsistent = false)))
    }

    @Test fun nonTimerOrMovingFramesLeaveTheStepAlone() {
        assertEquals(Outcome.Unchanged, decide(snap(bits = 30, timer = false), Frame.OTHER_SKIP))
        assertEquals(Outcome.Unchanged, decide(snap(bits = 30, motion = MotionState.WALKING), Frame.OTHER_SKIP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 3, motion = MotionState.HEAD_MOVING), Frame.KEEP))
    }

    @Test fun legacyRuleNeverGrowsOnImu() {
        assertEquals(Outcome.Reset(BackoffCause.NOT_SAME), decide(snap(bits = 15, imu = false), Frame.OTHER_SKIP))
        assertEquals(Outcome.Reset(BackoffCause.KEEP), decide(snap(bits = 15, imu = false), Frame.KEEP))
        assertEquals(Outcome.Grow(viaImu = false), decide(snap(bits = 10, imu = false), Frame.OTHER_SKIP))
    }

    @Test fun resetCountsFormatAndAccumulate() {
        var c = ResetCounts()
        for (x in listOf(BackoffCause.DWELL_OPEN, BackoffCause.DWELL_SKIP, BackoffCause.DWELL_SKIP, BackoffCause.KEEP, BackoffCause.NOT_SAME, BackoffCause.CTX, BackoffCause.MARK)) c = c.plus(x)
        assertEquals("dwellOpen:1,dwellSkip:2,keep:1,notSame:1,ctx:1,mark:1", c.format())
        assertTrue(BackoffDecision.canGrow(10_000, 2, 60_000) && !BackoffDecision.canGrow(10_000, 3, 60_000))
    }
}
