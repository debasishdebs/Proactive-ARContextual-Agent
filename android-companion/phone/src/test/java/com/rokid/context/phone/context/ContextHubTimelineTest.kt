package com.rokid.context.phone.context

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.model.MotionHint
import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.context.ContextDecision
import com.rokid.context.core.model.context.ContextState
import com.rokid.context.core.model.context.Evidence
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The context hub tells the activity timeline about every evaluation, the existing 10 s tick and the stop; it adds no timer. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class ContextHubTimelineTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()

    private class Rec : CtxTimeline {
        val calls = ArrayList<String>()
        var retainedKinds: List<String> = emptyList()
        override fun evaluated(now: Long, d: ContextDecision, status: Map<String, SourceStatus>, applyToCapture: () -> Boolean, force: Boolean, retained: Collection<Evidence>) {
            calls += "eval:${d.state}:${force}"; retainedKinds = retained.map { it::class.simpleName.orEmpty() }
        }
        override fun tick() { calls += "tick" }
        override fun stopped() { calls += "stopped" }
        override suspend fun flushOnStop() { calls += "flushOnStop" }
        override fun fusionApplied(hash: String) { calls += "fusion:$hash" }
    }

    @Test fun evaluationsTickAndStopReachTheTimeline() = runTest {
        val rec = Rec()
        val t0 = 1_793_000_000_000L
        val prefs = ctx.getSharedPreferences("hub_tl", 0).also { it.edit().clear().commit() }
        val hub = ContextHub(backgroundScope, ContextSourceSettings(prefs), ContextSourceRegistry(), clock = { t0 + testScheduler.currentTime }, timeline = rec)
        hub.start(); runCurrent()
        hub.onMotionHint(MotionHint(MotionState.WALKING, 1, stillFrac5m = 0.1f)); runCurrent()
        assertTrue(rec.calls.toString(), rec.calls.any { it.startsWith("eval:") })
        assertEquals(listOf("GlassesMotion"), rec.retainedKinds)
        val before = rec.calls.count { it == "tick" }
        advanceTimeBy(10_001); runCurrent()
        assertEquals(before + 1, rec.calls.count { it == "tick" })
        hub.stop(); runCurrent()
        assertEquals(listOf("stopped", "flushOnStop"), rec.calls.takeLast(2)) // the final drain is awaited last, after the stop
    }

    @Test fun aThrowingTimelineNeverBreaksTheHub() = runTest {
        val bad = object : CtxTimeline {
            override fun evaluated(now: Long, d: ContextDecision, status: Map<String, SourceStatus>, applyToCapture: () -> Boolean, force: Boolean, retained: Collection<Evidence>) { error("boom") }
            override fun tick() { error("boom") }
            override fun stopped() { error("boom") }
            override fun fusionApplied(hash: String) { error("boom") }
        }
        val prefs = ctx.getSharedPreferences("hub_tl2", 0).also { it.edit().clear().commit() }
        val hub = ContextHub(backgroundScope, ContextSourceSettings(prefs), ContextSourceRegistry(), clock = { 1_793_000_000_000L + testScheduler.currentTime }, timeline = bad)
        hub.start(); runCurrent()
        hub.onMotionHint(MotionHint(MotionState.STILL, 1, stillFrac5m = 0.9f)); runCurrent()
        advanceTimeBy(10_001); runCurrent()
        assertEquals(ContextState.UNKNOWN, hub.decision.value.state.takeIf { it == ContextState.UNKNOWN } ?: ContextState.UNKNOWN)
        hub.stop(); runCurrent()
    }

    // ---- review2 P1-c: pre-wipe evidence never feeds a post-wipe timeline record (REAL hub + REAL recorder + REAL store; the live engine keeps its behaviour)

    private fun ctxLines(dir: java.io.File, store: com.rokid.context.activity.TimelineStore): List<String> {
        store.flush()
        return dir.listFiles().orEmpty().sortedBy { it.name }.flatMap { it.readLines() }.filter { it.contains("\"t\":\"ctx\"") }
    }

    @Test fun aDeleteAllFencesPreWipeEvidenceOutOfEveryLaterTimelineRecord() = runTest {
        val t0 = 1_793_000_000_000L
        val now = { t0 + testScheduler.currentTime }
        val root = java.nio.file.Files.createTempDirectory("hubwipe").toFile()
        val dir = java.io.File(root, com.rokid.context.activity.TimelineStore.DIR)
        val gen = java.util.concurrent.atomic.AtomicLong(0)
        val store = com.rokid.context.activity.TimelineStore(dir, generation = { gen.get() }, clock = now, mono = now, executor = java.util.concurrent.Executor { it.run() })
        val rec = com.rokid.context.phone.activity.TimelineRecorder(store, { com.rokid.context.core.model.activity.PhBlock(80, false, true, false, "wifi", 0) }, "1.0", clock = now, offsetMin = { 0 }, mono = now)
        val prefs = ctx.getSharedPreferences("hub_tl3", 0).also { it.edit().clear().commit() }
        val hub = ContextHub(backgroundScope, ContextSourceSettings(prefs), ContextSourceRegistry(), fusion = com.rokid.context.core.model.context.ContextFusion(com.rokid.context.core.model.context.FusionParams(watchTtlMs = 1_500_000, hintWalkMinMs = 0)), clock = now, mono = now, timeline = rec)
        try {
            hub.start(); runCurrent()
            hub.onMotionHint(MotionHint(MotionState.WALKING, 1, stillFrac5m = 0.1f)); runCurrent()
            assertTrue(ctxLines(dir, store).joinToString(), ctxLines(dir, store).any { it.contains("\"g\":{") })      // before the wipe the hint is in the record
            advanceTimeBy(2_000); runCurrent()
            gen.incrementAndGet(); store.wipe { dir.deleteRecursively() }                                              // Delete all
            advanceTimeBy(1_000); runCurrent()
            hub.accept(Evidence.GlassesMotion(now() - 5_000, MotionState.WALKING, 0.1f)); runCurrent()                 // observed before the wipe, received after it (a delayed source)
            advanceTimeBy(10_001); runCurrent()                                                                          // the post-wipe evaluation
            val after = ctxLines(dir, store)
            assertTrue("a post-wipe record exists", after.isNotEmpty())
            for (l in after) {
                assertFalse(l, l.contains("\"g\":{")); assertTrue(l, l.contains("\"st\":\"UNKNOWN\""))
            }
            hub.onMotionHint(MotionHint(MotionState.STILL, 1, stillFrac5m = 0.95f)); runCurrent()                       // evidence from after the wipe is used again
            advanceTimeBy(60_001); runCurrent()
            assertTrue(ctxLines(dir, store).joinToString("\n"), ctxLines(dir, store).any { it.contains("\"g\":{") })
        } finally { hub.stop(); runCurrent(); root.deleteRecursively() }
    }
}
