package com.rokid.context.glasses.capture.session

import com.rokid.context.core.model.CameraWake
import com.rokid.context.core.model.CaptureMode
import com.rokid.context.core.model.HudSettings
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.glasses.capture.keyframe.Candidate
import com.rokid.context.glasses.capture.keyframe.ImageHashes
import com.rokid.context.glasses.capture.keyframe.KeyframeGate
import com.rokid.context.glasses.capture.keyframe.Nv21Frame
import com.rokid.context.glasses.capture.motion.GlanceParams
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * L1 + L2 through the real session (A1 design section 3): the still-scene backoff grows on a quiet head looking at the same view, resets only for a real look, and a decision
 * sampled before an invalidation (stop, plan, context, mark, look, onset, unblock) writes nothing when it commits. Frames come from a CHAIN of scenes, each 12-20 bits from the
 * previous one and over 10 bits from every earlier one: every check is a Keep of "the same view" as far as a quiet head can tell.
 */
class SamplingSessionBackoffTest {
    private val chain: List<Int> by lazy {
        fun hashes(id: Int) = Scenes.thumb(id).let { ImageHashes.dHash(it) to ImageHashes.pHash(it) }
        fun dist(a: Pair<Long, Long>, b: Pair<Long, Long>) = minOf(java.lang.Long.bitCount(a.first xor b.first), java.lang.Long.bitCount(a.second xor b.second))
        val out = arrayListOf(1)
        var id = 2
        while (out.size < 10 && id < 5000) {
            val h = hashes(id)
            if (dist(h, hashes(out.last())) in 12..20 && out.dropLast(1).all { dist(h, hashes(it)) > 10 }) out += id
            id++
        }
        assertEquals(10, out.size, "scene chain")
        out
    }

    private fun rig(t: TestScope, wake: CameraWake = CameraWake.SETTLE, encoder: KeyframeEncoder = TagEncoder(), configure: Rig.() -> Unit = {}): Rig =
        Rig(t, HudSettings(captureMode = CaptureMode.SMART), glance = GlanceParams(), encoder = encoder).apply {
            profile = CaptureProfile.of(wake, BudgetTier.T0)
            camera.frames = { at -> Scenes.frame(chain[(camera.opens - 1).coerceIn(0, chain.size - 1)], 1, at) }
            configure()
        }

    /** Both IMU streams at 50 Hz: a still head, plus an accelerometer swing while [swing] is true (a walk). */
    private class Feed { @Volatile var swing = false }
    private fun Rig.feed(f: Feed = Feed()): Feed {
        test.backgroundScope.launch {
            while (isActive) {
                val t = clock()
                motion.onGyro(0f, 0f, 0f, t)
                motion.onLinearAccel(if (f.swing) (2.0 * sin(2 * PI * 2.0 * t / 1000.0)).toFloat() else 0f, 0f, 0f, t)
                delay(20)
            }
        }
        return f
    }

    private suspend fun Rig.turn(ms: Long) { val end = clock() + ms; while (clock() < end) { motion.onGyro(0f, 0f, 3f, clock()); delay(20) } }
    private suspend fun Rig.untilStep(step: Int, limitMs: Long = 400_000) { val end = clock() + limitMs; while (session.stillStep < step) { assertTrue(clock() < end, "step ${session.stillStep} < $step"); delay(100) } }
    private suspend fun Rig.afterNextKeep() { val n = keyframes.size; while (keyframes.size == n) delay(50) }

    // ---- L2: the quiet still spell grows ----

    @Test fun quietStillSpellGrowsOnTheImu() = runTest {
        val r = rig(this); r.feed(); r.session.start()
        r.untilStep(2)
        val d = r.session.diagSnapshot()
        assertTrue(d.imuSame >= 2, "imuSame=${d.imuSame}")
        assertEquals(0, r.session.backoffRejected)
        assertTrue(d.stillStep >= 2)
        assertTrue(r.session.stillGapMs() >= 20_000)
        r.session.stop("test")
    }

    @Test fun vehicleNeverGrowsOnTheImuAlone() = runTest {
        val r = rig(this) { applied = ContextState.VEHICLE_PASSENGER }; r.feed(); r.session.start()
        delay(150_000)
        assertEquals(0, r.session.stillStep)
        assertEquals(0, r.session.diagSnapshot().imuSame)
        assertTrue(r.keyframes.size >= 4, "kept ${r.keyframes.size}")
        r.session.stop("test")
    }

    @Test fun withoutAFreshMotionSampleThereIsNoImuGrowth() = runTest {
        val r = rig(this); r.session.start()                                      // no sensor feed at all
        delay(150_000)
        assertEquals(0, r.session.stillStep)
        r.session.stop("test")
    }

    @Test fun emitPoseResetDoesNotBumpRevision() = runTest {
        val r = rig(this); r.feed(); r.session.start()
        r.untilStep(1)
        val rev = r.session.backoffRevision
        val kept = r.keyframes.size
        r.untilStep(3)                                                              // keeps keep coming; each runs markPose in emit()
        assertTrue(r.keyframes.size > kept, "keeps landed")
        assertEquals(rev, r.session.backoffRevision, "an ordinary keep's pose reset is not an invalidation")
        assertEquals(0, r.session.backoffRejected, "no keep rejected its own growth decision")
        r.session.stop("test")
    }

    @Test fun walkingToStillTransition() = runTest {
        val r = rig(this); val f = r.feed(); r.session.start()
        r.untilStep(2)
        r.session.diagSnapshot()
        f.swing = true; delay(3_500); f.swing = false                              // a walk sets the walked flag until the next keep's pose reset
        delay(1_000)
        val n = r.keyframes.size
        while (r.keyframes.size == n) delay(100)
        val d = r.session.diagSnapshot()
        assertTrue(d.rst.keep >= 1, "the check after the walk is a keep with a not-quiet head: a reset, not a grow: ${d.rst}")
        assertEquals(0, d.imuSame, "no IMU growth for the walked check")
        r.untilStep(1)                                                              // the keep reset the pose: the next check is quiet again
        assertTrue(r.session.diagSnapshot().imuSame >= 1)
        r.session.stop("test")
    }

    // ---- L1: only a real look resets ----

    @Test fun novelSkipGlanceDoesNotReset() = runTest {
        val r = rig(this); r.feed(); r.session.start()
        r.untilStep(2); r.session.diagSnapshot()
        r.afterNextKeep()
        val step = r.session.stillStep
        r.session.onDwell()                                                         // a keep just landed, no net turn: NOVEL_SKIP
        val d = r.session.diagSnapshot()
        assertEquals(step, r.session.stillStep)
        assertEquals(1, d.novelSkips)
        assertEquals(ResetCounts(dwellSkip = 1), d.rst.copy(keep = 0, ctx = 0))
        assertEquals(0, d.rst.dwellOpen)
        r.session.stop("test")
    }

    @Test fun cappedGlanceDoesNotReset() = runTest {
        val r = rig(this); r.feed(); r.session.start()
        r.untilStep(2); r.session.diagSnapshot()
        r.contextCap = 1                                                            // a hard cap of 1 a minute: the last keep fills it
        r.afterNextKeep()
        val step = r.session.stillStep
        r.turn(500)                                                                 // a real turn: not a novelty skip, but the cap refuses it
        r.session.onDwell()
        val d = r.session.diagSnapshot()
        assertTrue(d.capped >= 1, "capped=${d.capped}")
        assertEquals(step, r.session.stillStep)
        assertEquals(0, d.rst.dwellOpen)
        assertTrue(d.rst.dwellSkip >= 1)
        r.session.stop("test")
    }

    @Test fun openedLookResets() = runTest {
        val r = rig(this); r.feed(); r.session.start()
        r.untilStep(2); r.session.diagSnapshot()
        val rev = r.session.backoffRevision
        r.turn(500)                                                                 // net turn well over 0.30 rad
        r.session.onDwell()
        val d = r.session.diagSnapshot()
        assertEquals(0, r.session.stillStep)
        assertEquals(1, d.rst.dwellOpen)
        assertTrue(r.session.backoffRevision > rev)
        r.session.stop("test")
    }

    @Test fun markKeepResets() = runTest {
        val r = rig(this); r.feed(); r.session.start()
        r.untilStep(2); r.session.diagSnapshot()
        val hash = r.session.checkHash
        r.session.onMarkKeep()
        assertEquals(0, r.session.stillStep)
        assertEquals(1, r.session.diagSnapshot().rst.mark)
        assertEquals(hash, r.session.checkHash, "a mark keeps the previous check's hash")
        r.session.stop("test")
    }

    // ---- invalidations from the context, the plan and the profile ----

    @Test fun contextIdentityChangeResetsStepAndHash() = runTest {
        val r = rig(this) { applied = ContextState.WALKING }; r.feed(); r.session.start()
        r.untilStep(2); r.session.diagSnapshot()
        assertNotNull(r.session.checkHash)
        val rev = r.session.backoffRevision
        r.applied = ContextState.UNKNOWN                                            // equal profiles in this rig: the IDENTITY is what changed
        delay(600)
        assertEquals(0, r.session.stillStep)
        assertTrue(r.session.backoffRevision > rev)
        assertTrue(r.session.diagSnapshot().rst.ctx >= 1)
        r.session.stop("test")
    }

    @Test fun vetoOrExpiryToUnknownBumpsRevision() = runTest {
        val r = rig(this) { applied = ContextState.REST }; r.feed(); r.session.start()
        r.untilStep(1)
        val rev = r.session.backoffRevision
        r.applied = ContextState.UNKNOWN                                            // ContextGate.effective() fell back with no message
        delay(600)
        assertTrue(r.session.backoffRevision > rev)
        r.session.stop("test")
    }

    @Test fun planActivationAndExpiryReset() = runTest {
        val r = rig(this); r.feed(); r.session.start()
        r.untilStep(2)
        var rev = r.session.backoffRevision
        r.planGen = 2L                                                              // an activation
        delay(600)
        assertEquals(0, r.session.stillStep); assertTrue(r.session.backoffRevision > rev)
        r.untilStep(1)
        rev = r.session.backoffRevision
        r.planGen = 3L                                                              // the TRIAL ran out with no callback (the odd, expired identity)
        delay(600)
        assertEquals(0, r.session.stillStep); assertTrue(r.session.backoffRevision > rev)
        r.session.stop("test")
    }

    // ---- a decision sampled before an invalidation writes nothing ----

    private enum class Phase { COPY, ENCODE }
    private enum class Hash { SAME, CLEARED, ANY }
    private class Probe { var armed = false; var fired = false; var hashAfter: Pair<Long, Long>? = null; var hook: () -> Unit = {} }

    private class HookEncoder(private val p: Probe) : KeyframeEncoder {
        override fun encode(frame: Nv21Frame): EncodedKeyframe? { if (p.armed && !p.fired) p.hook(); return EncodedKeyframe(frame.data.copyOf(), 640, 480) }
    }

    /** Runs a steady quiet spell to step 2, arms [trigger] for the next frame ([phase]) and checks the commit wrote nothing. [countsAsRejected] false: the frame never reaches its commit. */
    private suspend fun TestScope.stale(phase: Phase, wake: CameraWake = CameraWake.SETTLE, countsAsRejected: Boolean = true, hash: Hash = Hash.SAME, start: Rig.() -> Unit = {}, trigger: (Rig) -> Unit) {
        val p = Probe()
        val r = rig(this, wake, encoder = HookEncoder(p), configure = start)
        val prior = r.camera.frames
        if (phase == Phase.COPY) r.camera.frames = { at -> if (p.armed && !p.fired) p.hook(); prior(at) }
        p.hook = { p.fired = true; trigger(r); p.hashAfter = r.session.checkHash }
        r.feed(); r.session.start()
        r.untilStep(2)
        val rejected = r.session.backoffRejected
        val rev = r.session.backoffRevision
        p.armed = true
        val end = r.clock() + 200_000
        while (!p.fired) { assertTrue(r.clock() < end, "the trigger never fired"); delay(100) }
        delay(1_000)
        assertEquals(0, r.session.stillStep, "the stale update did not grow it")
        when (hash) {
            Hash.SAME -> assertEquals(p.hashAfter, r.session.checkHash, "the stale update did not store its hash")
            Hash.CLEARED -> assertNull(r.session.checkHash, "a context / plan identity change dropped the previous check's hash and the stale update did not put one back")
            Hash.ANY -> Unit   // a dwell or onset also arms a check of its own right away, whose frame is a fresh decision
        }
        assertTrue(r.session.backoffRevision > rev)
        if (countsAsRejected) assertEquals(rejected + 1, r.session.backoffRejected)
        r.session.stop("test")
    }

    private fun lookNow(r: Rig) { var t = r.clock(); repeat(12) { r.motion.onGyro(0f, 0f, 3f, t); t += 50 }; r.session.onDwell() }

    @Test fun resetDuringCopyRejectsStaleUpdateKeepingStepAndHash() = runTest { stale(Phase.COPY) { it.session.onMarkKeep() } }

    @Test fun dwellDuringEncodeRejectsStaleUpdate() = runTest { stale(Phase.ENCODE, hash = Hash.ANY) { lookNow(it) } }

    @Test fun motionOnsetDuringEncode() = runTest { stale(Phase.ENCODE, wake = CameraWake.MOTION, hash = Hash.ANY) { it.session.onOnset() } }

    @Test fun unblockDuringEncode() = runTest { stale(Phase.ENCODE) { it.paused = true; it.session.tick(); it.paused = false; it.session.tick() } }

    /** The context falls back to UNKNOWN while the frame is encoded and the policy tick has no chance to run: the commit re-reads it under the lock. */
    @Test fun expiryDuringEncodeWithPolicyTickHeld() = runTest { stale(Phase.ENCODE, hash = Hash.CLEARED, start = { applied = ContextState.REST }) { it.applied = ContextState.UNKNOWN } }

    /** Only the effective profile moves (same context, same plan): the update sampled under the old one is rejected, in both phases; the hash stays (same scene). */
    @Test fun aProfileOnlyChangeDuringCopyOrEncodeRejectsTheUpdate() = runTest {
        for (phase in Phase.entries) stale(phase) { it.profile = it.profile.copy(settledCheckMs = it.profile.settledCheckMs + 1_000) }
    }

    /** The plan snapshot expects another classifier generation than the classifier's (the handoff between setConfig and publication, or an expired TRIAL): nothing is written, nothing resets. */
    @Test fun aClassifierMismatchRejectsTheUpdateAndLeavesStepAndHash() = runTest {
        val r = rig(this); r.feed(); r.session.start()
        r.untilStep(2)
        val step = r.session.stillStep; val hash = r.session.checkHash; val rejected = r.session.backoffRejected
        r.planClsGen = -1L
        val n = r.camera.opens
        while (r.camera.opens == n) delay(100)
        delay(1_500)
        assertTrue(r.session.backoffRejected > rejected, "the mismatching frame was rejected")
        assertEquals(step, r.session.stillStep)
        assertEquals(hash, r.session.checkHash)
        r.planClsGen = com.rokid.context.glasses.capture.plan.PlanSnapshot.ANY
        r.session.stop("test")
    }

    @Test fun stopPlanContextExpiryMarkEachInvalidateDuringCopyAndEncode() = runTest {
        for (phase in Phase.entries) {
            stale(phase, countsAsRejected = phase == Phase.ENCODE) { it.session.stop("t") }                    // a stopped session never reaches the commit while copying
            stale(phase, hash = Hash.CLEARED) { it.planGen += 1 }
            stale(phase, hash = Hash.CLEARED) { it.applied = ContextState.WALKING }
            stale(phase) { it.session.onMarkKeep() }
        }
    }

    // ---- a process restart keeps the ring, not the caps ----

    @Test fun processRestartKeepsRingNotCaps() = runTest {
        val r = rig(this); r.feed(); r.session.start()
        delay(25_000)
        r.session.stop("test")
        assertTrue(r.store.lastKeyframes().isNotEmpty() && r.gate.keptInMinute(r.clock()) >= 1)
        val reborn = KeyframeGate(r.store, r.clock)                                  // the same persisted store, a new process: the gate's rolling history starts empty
        assertEquals(0, reborn.keptInMinute(r.clock()))
        assertNull(reborn.timerHoldUntil(4, r.clock()))
        assertEquals(r.store.lastKeyframes(), r.store.lastKeyframes())
        assertNotEquals(0, r.store.lastKeyframes().size)
        reborn.recordKeep(Candidate(0, Scenes.thumb(1), Nv21Frame(640, 480, 0, ByteArray(4))), 1L, 2L, r.clock())
        assertEquals(1, reborn.keptInMinute(r.clock()))
    }
}
