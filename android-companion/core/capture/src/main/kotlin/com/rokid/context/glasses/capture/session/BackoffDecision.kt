package com.rokid.context.glasses.capture.session

import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.glasses.capture.keyframe.KeyframeGate

/** Why the still-scene backoff step was reset (or, for [DWELL_SKIP], deliberately left alone): the heartbeat's `rst=` counters. */
enum class BackoffCause { DWELL_OPEN, DWELL_SKIP, KEEP, NOT_SAME, CTX, MARK }

/**
 * Reset-cause counts since the previous heartbeat (counts only). [ctx] also holds the other invalidations (plan, profile, resting, motion-onset in MOTION wake, unblock);
 * [dwellSkip] counts glances that left the step alone (not admitted, or admitted without a real look).
 */
data class ResetCounts(val dwellOpen: Int = 0, val dwellSkip: Int = 0, val keep: Int = 0, val notSame: Int = 0, val ctx: Int = 0, val mark: Int = 0) {
    fun plus(c: BackoffCause): ResetCounts = when (c) {
        BackoffCause.DWELL_OPEN -> copy(dwellOpen = dwellOpen + 1)
        BackoffCause.DWELL_SKIP -> copy(dwellSkip = dwellSkip + 1)
        BackoffCause.KEEP -> copy(keep = keep + 1)
        BackoffCause.NOT_SAME -> copy(notSame = notSame + 1)
        BackoffCause.CTX -> copy(ctx = ctx + 1)
        BackoffCause.MARK -> copy(mark = mark + 1)
    }

    fun format(): String = "dwellOpen:$dwellOpen,dwellSkip:$dwellSkip,keep:$keep,notSame:$notSame,ctx:$ctx,mark:$mark"
}

/**
 * The still-scene backoff decision of a brief-check frame (A1 design, section 3: L1 + L2). PURE: one [Snapshot] taken at SAMPLE time (plus the hashes and flags
 * known when the gate was offered) and the gate's outcome in, one [Outcome] out; the caller applies it. Shared by `SamplingSession` and `CaptureSimulator`, so a
 * replay cannot drift from the live rule.
 *
 * Order (the design's steps 1-5):
 *  0. [Snapshot.revision], classifier generation or applied-context identity differ from [Current] => [Outcome.Rejected] (the caller writes NOTHING: neither the step nor `lastCheckHash`).
 *  1. A CAPPED skip is no evidence either way: [Outcome.Unchanged] (the caller still stores the hash).
 *  2. A Keep with a frame-level `forced` or `dwellArmed` flag, or whose winner is not the offered sequence, resets. A Keep from a timer/resv check while STILL, with an IMU-quiet
 *     head and a view within [Snapshot.backoffHamming] of the previous check, GROWS (a keep of the same view is not a look); any other Keep resets.
 *  3. A non-Keep timer/resv check while STILL grows on the old same-scene test, or on IMU-quiet within [Snapshot.backoffHamming]; else it resets (not the same view).
 *  4. A missing previous or current hash only stores. Anything else leaves the step alone.
 * IMU-quiet growth is off in VEHICLE_* and FLIGHT (a still head says nothing there) and needs a fresh motion sample in every context.
 */
object BackoffDecision {
    /** The reach of "the same view" for an IMU-quiet head: the gate's `bigChange` default (22 of 64 bits). */
    const val BACKOFF_HAMMING = KeyframeGate.BIG_CHANGE
    /** Both sensor streams must have delivered within this long before the frame, or the quiet test is not trusted (STILL batches report up to 1 s late). */
    const val FRESH_MS = 3_000L

    fun imuGrowthAllowed(ctx: ContextState): Boolean =
        ctx != ContextState.VEHICLE_PASSENGER && ctx != ContextState.VEHICLE_DRIVING && ctx != ContextState.FLIGHT

    /** What the gate said about the offered frame. */
    enum class Frame { CAPPED, KEEP, OTHER_SKIP }

    /** Everything one decision reads, frozen. [quiet] is the net rotation since the last mark and the walked flag taken BEFORE any markPose. */
    data class Snapshot(
        val revision: Long,
        val classifierGen: Long,
        /** The plan snapshot's expected classifier generation matched the observation (false = a plan handoff was in flight, or a TRIAL ran out under the classifier's config). */
        val planConsistent: Boolean = true,
        val ctx: ContextState,
        val motion: MotionState,
        val quiet: Boolean,
        val motionFresh: Boolean,
        val prevHash: Pair<Long, Long>?,
        val hash: Pair<Long, Long>?,
        val hamming: Int,
        val backoffHamming: Int = BACKOFF_HAMMING,
        /** A timer/resv episode's frame that is neither forced nor a dwell frame. */
        val timerCheck: Boolean,
        val forced: Boolean,
        val dwellArmed: Boolean,
        val offeredSeq: Long,
        /** False = the pre-L2 rule (replay BASELINE): no IMU-quiet growth. */
        val imuGrowth: Boolean = true,
    )

    /** What is true when the update is about to be committed (the session re-reads it under its lock). */
    data class Current(val revision: Long, val classifierGen: Long, val ctx: ContextState, val planConsistent: Boolean = true)

    sealed interface Outcome {
        /** The step grows (the caller applies the profile cap). [viaImu]: the old same-scene test alone would not have grown it. */
        data class Grow(val viaImu: Boolean) : Outcome
        data class Reset(val cause: BackoffCause) : Outcome
        /** The step stays; the caller stores the hash. */
        object Unchanged : Outcome
        /** Stale: nothing may be written. */
        object Rejected : Outcome
    }

    fun decide(s: Snapshot, frame: Frame, winnerSeq: Long, cur: Current): Outcome {
        if (s.revision != cur.revision || s.classifierGen != cur.classifierGen || s.ctx != cur.ctx || !s.planConsistent || !cur.planConsistent) return Outcome.Rejected
        if (frame == Frame.CAPPED) return Outcome.Unchanged
        val prev = s.prevHash
        val h = s.hash
        val dist = if (prev != null && h != null) minOf(java.lang.Long.bitCount(h.first xor prev.first), java.lang.Long.bitCount(h.second xor prev.second)) else null
        val still = s.motion == MotionState.STILL
        val imuOk = s.imuGrowth && imuGrowthAllowed(s.ctx) && s.quiet && s.motionFresh && still
        if (frame == Frame.KEEP) {
            if (s.forced || s.dwellArmed || winnerSeq != s.offeredSeq) return Outcome.Reset(BackoffCause.KEEP)
            if (s.timerCheck && still && dist == null) return Outcome.Unchanged   // an ordinary timer keep with no previous check only stores its hash
            if (s.timerCheck && still && imuOk && dist != null && dist <= s.backoffHamming) return Outcome.Grow(viaImu = true)
            return Outcome.Reset(BackoffCause.KEEP)
        }
        if (!(s.timerCheck && still) || dist == null) return Outcome.Unchanged
        if (dist <= s.hamming) return Outcome.Grow(viaImu = false)
        if (imuOk && dist <= s.backoffHamming) return Outcome.Grow(viaImu = true)
        return Outcome.Reset(BackoffCause.NOT_SAME)
    }

    /** The base gap doubled [step] times stays under the cap: another step may be taken. */
    fun canGrow(baseMs: Long, step: Int, capMs: Long): Boolean = (baseMs shl step) < capMs
}
