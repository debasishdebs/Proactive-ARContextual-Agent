package com.rokid.context.glasses.capture.plan

import com.rokid.context.core.model.CameraWake
import com.rokid.context.core.model.CaptureMode
import com.rokid.context.core.model.HudSettings
import com.rokid.context.core.model.PlanMode
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.glasses.capture.motion.GlanceParams
import com.rokid.context.glasses.capture.plan.PlanTestKit.trial
import com.rokid.context.glasses.capture.session.BudgetTier
import com.rokid.context.glasses.capture.session.Rig
import com.rokid.context.glasses.capture.trace.SessionTrace
import com.rokid.context.glasses.capture.trace.TraceInfo
import com.rokid.context.glasses.capture.trace.TraceProfile
import com.rokid.context.glasses.capture.trace.TraceStart
import com.rokid.context.capture.trace.EpisodeCause
import com.rokid.context.capture.trace.EpisodeOutcome
import com.rokid.context.core.model.MotionState
import com.rokid.context.glasses.capture.keyframe.GateParams
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The lock-free plan publication the sampling session's backoff reads (WP-A): one coherent snapshot, an identity that moves with the config, the lock order. */
class PlanGenerationTest {
    private val identity = PlanTestKit.plan()
    private val shifted = PlanTestKit.plan(identity.config.copy(glance = identity.config.glance.copy(noveltyMinRad = 0.5f)), name = "shifted")

    private class Env(val host: FakeHost = FakeHost(), var now: Long = 1_000L) {
        val c = PlanController(MemPersistence(), { now }, { "bc:1" }, { ContextState.UNKNOWN }, {}).also { it.host = host }
    }

    @Test fun trialToTrialWithEqualProfilesButDifferentGlanceChangesTheGeneration() {
        val e = Env()
        e.c.onMessage(trial(1, identity))
        val g1 = e.c.generation()
        val p1 = e.c.active.profile(CameraWake.SETTLE, BudgetTier.T0, ContextState.UNKNOWN)
        e.c.onMessage(trial(2, shifted))
        val p2 = e.c.active.profile(CameraWake.SETTLE, BudgetTier.T0, ContextState.UNKNOWN)
        assertEquals(p1, p2, "the composed profiles are equal")
        assertNotEquals(e.c.active.glance, GlanceParams().copy(noveltyMinRad = 0.30f))
        assertNotEquals(g1, e.c.generation(), "a replacement with another glance block is another plan for the backoff")
    }

    @Test fun anActivationThatChangesNothingKeepsTheGeneration() {
        val e = Env()
        val g0 = e.c.generation()
        e.c.onMessage(PlanTestKit.shadow(1))                                // SHADOW maps to the settings config
        assertEquals(g0, e.c.generation())
        e.c.onMessage(trial(2, identity)); val g = e.c.generation()
        assertNotEquals(g0, g)
        e.c.tick(e.now)
        assertEquals(g, e.c.generation(), "a tick with nothing pending changes nothing")
    }

    @Test fun expiryIsSeenWithNoInstallCallback() {
        val e = Env()
        e.c.onMessage(trial(1, identity, max = 60_000L))
        val live = e.c.generation()
        val installs = e.host.installs.size
        e.now += 61_000L                                                    // past the deadline; nobody ticked
        assertSame(ActiveConfig.SETTINGS, e.c.active)
        assertTrue(!e.c.snapshot().matches(0L) && !e.c.snapshot().matches(5L), "on the expired view no classifier generation matches: the classifier still holds the trial's config")
        assertNotEquals(live, e.c.generation(), "the session's read goes through the same expiry rule as active")
        assertEquals(installs, e.host.installs.size, "no install callback ran")
        e.c.tick(e.now)                                                      // the revert is recorded later: one more identity, never the live one again
        assertNotEquals(live, e.c.generation())
    }

    private class LatchHost : PlanHost {
        @Volatile var gen = 0L
        override fun quiet() = true
        override fun abortBout() = Unit
        override fun install(cfg: ActiveConfig) { gen++ }
        override fun classifierGeneration() = gen
    }

    private class HoldingPersistence : MemPersistence() {
        @Volatile var hold: CountDownLatch? = null
        val reached = CountDownLatch(1)
        override fun commit(s: com.rokid.context.capture.plan.ReceiverState) {
            val h = hold
            if (h != null && s.effective) { reached.countDown(); check(h.await(10, TimeUnit.SECONDS)) }
            super.commit(s)
        }
    }

    /**
     * The handoff held open between the classifier's install and the persisted activation: the plan still reads the EXACT predecessor snapshot (its generation and the classifier
     * generation it expects), a frame observing the classifier's new generation is a mismatch, and once the activation is persisted ONE publication carries the replacement
     * config, its real deadline and the new expected classifier generation.
     */
    @Test fun theHandoffIsOnePublicationAfterInstallAndPersistence() {
        val persist = HoldingPersistence(); val host = LatchHost()
        val c = PlanController(persist, { 1_000L }, { "bc:1" }, { ContextState.UNKNOWN }, {})
        c.attach(host)
        val before = c.snapshot()
        assertEquals(0L, before.generation); assertEquals(host.gen, before.classifierGen)
        val hold = CountDownLatch(1); persist.hold = hold
        val t = Thread { c.onMessage(trial(1, shifted, max = 60_000L)) }
        t.start()
        assertTrue(persist.reached.await(10, TimeUnit.SECONDS), "the activation reached its persistence")
        val mid = c.snapshot()
        assertEquals(before.generation, mid.generation, "the plan is still on the predecessor")
        assertEquals(before.classifierGen, mid.classifierGen)
        assertSame(ActiveConfig.SETTINGS, c.active)
        assertTrue(host.gen > mid.classifierGen && !mid.matches(host.classifierGeneration()), "a frame that saw the new classifier is rejected")
        hold.countDown(); t.join(10_000)
        val after = c.snapshot()
        assertEquals(2L, after.generation, "exactly the replacement")
        assertEquals(host.classifierGeneration(), after.classifierGen)
        assertTrue(after.matches(host.classifierGeneration()))
        assertEquals(0.5f, c.active.glance.noveltyMinRad)
        assertNotEquals(before.generation, after.generation)
    }

    // ---- lock order: the traced session tick holds the session lock and reads the plan; a reversion holds the plan lock and asks the host whether it is quiet ----

    private class FakeTrace(val onConfigHook: () -> Unit) : SessionTrace {
        override val recording = true
        override val wantsStart = false
        override val sampleEvery = 1
        override fun start(s: TraceStart) = false
        override fun close(reason: String) = Unit
        override fun onConfig(info: TraceInfo): Boolean { onConfigHook(); return false }   // runs under the session lock, like the real recorder's config check
        override fun onContext(state: ContextState) = Unit
        override fun onResting(on: Boolean) = Unit
        override fun onProfile(p: TraceProfile) = Unit
        override fun onGateParams(g: GateParams) = Unit
        override fun onBlocked(reason: String?) = Unit
        override fun onBackoff(step: Int) = Unit
        override fun onDark(streak: Int) = Unit
        override fun onEpisodeOpen(cause: EpisodeCause) = Unit
        override fun onEpisodeClose(cause: EpisodeCause, firstFrameAtMs: Long?, openedAtMs: Long?, outcome: EpisodeOutcome) = Unit
        override fun onScore(seq: Long, d: Long, p: Long, blur: Float, passedBlur: Boolean, motion: MotionState, dwellArmed: Boolean, force: Boolean, cap: Int?, hard: Boolean, nowMs: Long) = Unit
        override fun onGateKeep(seq: Long, encoded: Boolean, keptAtMs: Long?) = Unit
        override fun onGateSkip(seq: Long, reason: String) = Unit
        override fun onFlush(reason: String, nowMs: Long) = Unit
    }

    /** Delegates to the rig's host; while armed, `quiet()` (called under the plan monitor during a reversion) waits until the session tick is INSIDE its monitor, then asks the session. */
    private class OverlapHost(val inner: PlanHost, val inTickMonitor: AtomicBoolean) : PlanHost {
        @Volatile var armed = false
        override fun quiet(): Boolean {
            if (armed) { val end = System.nanoTime() + 10_000_000_000L; while (!inTickMonitor.get()) check(System.nanoTime() < end) { "tick never overlapped" } }
            return inner.quiet()
        }
        override fun abortBout() = inner.abortBout()
        override fun install(cfg: ActiveConfig) = inner.install(cfg)
        override fun classifierGeneration() = inner.classifierGeneration()
    }

    /**
     * Forces the two monitor paths to OVERLAP every round: thread B holds the plan monitor inside `host.quiet()` (-> `session.episodeOpen()`) at the same moment thread A holds the
     * session monitor inside the traced tick (-> `plan.traceKey()`). With a lock-free `episodeOpen()` both finish; with a synchronized one each waits for the other.
     */
    @Test fun traceEnabledReversionWithAnInterleavedTickDoesNotDeadlock() = runTest {
        lateinit var plan: PlanController
        val inTick = AtomicBoolean(false)
        val r = Rig(this, HudSettings(captureMode = CaptureMode.SMART), glance = GlanceParams(), trace = FakeTrace {
            inTick.set(true)                                    // the session monitor is held here, and the plan is read next
            try { Thread.sleep(1); plan.traceKey() } finally { inTick.set(false) }
        })
        val host = OverlapHost(RigHost(r), inTick)
        plan = PlanController(MemPersistence(), r.clock, { "bc:1" }, { ContextState.UNKNOWN }, {}).also { it.attach(host); r.activePlan = { it.active } }
        val stop = AtomicBoolean(false)
        var failure: Throwable? = null
        var aFailure: Throwable? = null
        var rounds = 0
        val a = Thread { try { while (!stop.get()) r.session.tick() } catch (e: Throwable) { aFailure = e } }
        a.start()
        val b = Thread {
            try {
                for (g in 1L..25L) {
                    host.armed = false
                    plan.onMessage(trial(g, identity)); plan.tick(r.clock())          // activate (not armed: no overlap needed here)
                    host.armed = true
                    plan.revert("test")                                                  // holds the plan monitor in quiet() until a tick is inside the session monitor
                    rounds++
                }
            } catch (e: Throwable) { failure = e } finally { host.armed = false; stop.set(true) }
        }
        b.start()
        b.join(60_000); stop.set(true); a.join(10_000)
        assertTrue(!a.isAlive && !b.isAlive, "deadlock: rounds=$rounds")
        assertEquals(null, aFailure?.toString(), "tick thread")
        assertEquals(null, failure?.toString())
        assertEquals(25, rounds)
    }
}
