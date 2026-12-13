package com.rokid.context.ai.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.ProviderResponseException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class OnnxTextEmbedderTest {
    private lateinit var dir: File
    private lateinit var model: File
    private lateinit var vocab: File
    private val tok = NomicWordPiece(mapOf("[PAD]" to 0, "[UNK]" to 7, "[CLS]" to 1, "[SEP]" to 2, "[MASK]" to 3, "a" to 4, "b" to 5, "c" to 6))

    @Before fun setUp() {
        dir = File.createTempFile("onnxtext", "").also { it.delete(); it.mkdirs() }
        model = File(dir, "m.onnx").also { it.writeText("model") }
        vocab = File(dir, "v.txt").also { it.writeText("vocab") }
    }
    @After fun tearDown() { dir.deleteRecursively() }

    /** Verifier that accepts our tiny files (digests/lengths are covered by OnnxTextAssetsTest). */
    private fun assets() = OnnxTextAssets(modelBytes = model.length(), modelSha256 = "x", vocabBytes = vocab.length(), vocabSha256 = "y", io = Dispatchers.Unconfined, verifyFile = { _, _, _ -> true })

    private class Clock(var now: Long = 1_000L) : () -> Long { override fun invoke() = now }

    private class Sched : IdleScheduler {
        class H(val delay: Long, val task: Runnable) : AutoCloseable { var cancelled = false; override fun close() { cancelled = true } }
        val handles = ArrayList<H>()
        override fun schedule(delayMs: Long, task: Runnable): AutoCloseable = H(delayMs, task).also { handles += it }
        fun live() = handles.filter { !it.cancelled }
        fun fireLatest() { live().last().also { it.cancelled = true }.task.run() }
    }

    /** Hidden state row t = (t+1) in every dim unless [fn] says otherwise. */
    private class FakeSession(val fn: (LongArray) -> HiddenStates = { ids -> HiddenStates(longArrayOf(1, ids.size.toLong(), 768), FloatArray(ids.size * 768) { (it / 768 + 1).toFloat() }) }) : NomicTextSession {
        val shapes = ArrayList<Int>(); var closed = false; var failRun = false
        val masks = ArrayList<LongArray>()
        override fun run(ids: LongArray, mask: LongArray): HiddenStates {
            shapes += ids.size; masks += mask
            if (failRun) throw IllegalStateException("boom /secret/path")
            return fn(ids)
        }
        override fun close() { closed = true }
    }

    private fun embedder(
        clock: Clock = Clock(), sched: Sched = Sched(), factory: (File, Int) -> NomicTextSession, idle: Long = 600_000L, threads: Int = 3,
    ) = OnnxTextEmbedder(model, vocab, threads, assets(), factory, { tok }, clock, sched, idle, dispatcher = Dispatchers.Unconfined)

    @Test fun admissionIsAskedInsideTheLockBeforeEveryNativeCallAndStopsAtTheFirstNo() = runBlocking {
        val s = FakeSession()
        val e = embedder(factory = { _, _ -> s })
        var open = true; var asked = 0
        val admission = NativeCallAdmission { asked++; open }
        val out = ArrayList<FloatArray>()
        try {
            kotlinx.coroutines.withContext(admission) {
                for (t in listOf("a", "b", "c")) { out += e.raw(listOf(t)).single(); if (out.size == 2) open = false }
            }
            fail("the third call must be refused")
        } catch (_: NativeCallAdmissionException) { }
        assertEquals("two texts ran, the third never reached the session", 2, s.shapes.size); assertEquals(2, out.size); assertEquals("asked at the lock and again before inference for two texts, once for the refused third", 5, asked)
        // a caller without admission (a search, ordinary indexing) is unaffected
        assertEquals(768, e.raw(listOf("c")).single().size); assertEquals(3, s.shapes.size)
    }

    /** Round-2 P2: the admission is asked again right before inference: it can close during the dispatcher handoff and the cold session setup. */
    @Test fun admissionIsAskedAgainAfterColdSessionSetupJustBeforeInference() = runBlocking {
        val s = FakeSession()
        var open = true
        val e = embedder(factory = { _, _ -> open = false; s }) // the wipe starts while the session is being created
        try {
            kotlinx.coroutines.withContext(NativeCallAdmission { open }) { e.raw(listOf("a")) }
            fail("must be refused before inference")
        } catch (_: NativeCallAdmissionException) { }
        assertEquals("no inference ran", 0, s.shapes.size)
    }

    @Test fun aTextThatWaitedForTheLockIsCheckedAgainWhenItGetsIt() = runBlocking {
        val gate = CompletableDeferred<Unit>(); val inRun = CompletableDeferred<Unit>()
        val s = FakeSession { ids -> inRun.complete(Unit); runBlocking { gate.await() }; HiddenStates(longArrayOf(1, ids.size.toLong(), 768), FloatArray(ids.size * 768) { 1f }) }
        val e = embedder(factory = { _, _ -> s })
        var open = true
        val first = async(Dispatchers.Default) { e.raw(listOf("a")) }
        withTimeout(5_000) { inRun.await() }
        val second = async(Dispatchers.Default + NativeCallAdmission { open }) { try { e.raw(listOf("b")); "ran" } catch (_: NativeCallAdmissionException) { "refused" } }
        delay(100); open = false // unplugged while the second text waits for the lock
        gate.complete(Unit)
        withTimeout(5_000) { first.await() }
        assertEquals("refused", withTimeout(5_000) { second.await() }); assertEquals("only the first reached the session", 1, s.shapes.size)
    }

    @Test fun meanPoolingMatchesHandComputedExample() = runBlocking {
        // "a b" -> [CLS] a b [SEP] = 4 tokens; row t is (t+1) in all dims -> mean (1+2+3+4)/4 = 2.5
        val s = FakeSession()
        val e = embedder(factory = { _, _ -> s })
        val v = e.raw(listOf("a b")).single()
        assertEquals(768, v.size)
        v.forEach { assertEquals(2.5f, it, 1e-6f) }
        assertEquals(listOf(4), s.shapes)
        assertEquals(listOf(1L, 1L, 1L, 1L), s.masks.single().toList())
    }

    @Test fun poolingHonoursMaskWeights() {
        val h = HiddenStates(longArrayOf(1, 3, 768), FloatArray(3 * 768) { (it / 768 + 1).toFloat() * 3f })
        val v = OnnxTextEmbedder.pool(h, longArrayOf(1, 0, 1), 3)
        v.forEach { assertEquals(6f, it, 1e-5f) } // (3 + 9) / 2
    }

    @Test fun batchSizeIsAlwaysOneAndTextsRunSeparately() = runBlocking {
        val s = FakeSession(); var created = 0
        val e = embedder(factory = { _, _ -> created++; s })
        val out = e.raw(listOf("a", "a b", "a b c"))
        assertEquals(3, out.size)
        assertEquals(listOf(3, 4, 5), s.shapes)
        assertEquals(1, created)
    }

    @Test fun threadsArePassedToTheFactory() = runBlocking {
        var seen = -1
        embedder(threads = 2, factory = { _, t -> seen = t; FakeSession() }).raw(listOf("a"))
        assertEquals(2, seen)
        assertEquals(4, OnnxTextEmbedder.defaultThreads(16)); assertEquals(3, OnnxTextEmbedder.defaultThreads(6)); assertEquals(1, OnnxTextEmbedder.defaultThreads(1))
    }

    private suspend fun expectResponseError(e: OnnxTextEmbedder) {
        try { e.raw(listOf("a")); fail("expected ProviderResponseException") } catch (x: ProviderResponseException) { assertTrue(!x.message!!.contains("secret")) }
    }

    @Test fun wrongShapeIsRejected() = runBlocking {
        expectResponseError(embedder(factory = { _, _ -> FakeSession { HiddenStates(longArrayOf(1, 3, 512), FloatArray(3 * 512)) } }))
        expectResponseError(embedder(factory = { _, _ -> FakeSession { HiddenStates(longArrayOf(2, 3, 768), FloatArray(6 * 768)) } }))
        expectResponseError(embedder(factory = { _, _ -> FakeSession { HiddenStates(longArrayOf(1, 3, 768), FloatArray(5)) } })) // data shorter than the shape says
    }

    @Test fun nonFiniteValuesAreRejected() = runBlocking {
        expectResponseError(embedder(factory = { _, _ -> FakeSession { ids -> HiddenStates(longArrayOf(1, ids.size.toLong(), 768), FloatArray(ids.size * 768) { if (it == 5) Float.NaN else 1f }) } }))
        expectResponseError(embedder(factory = { _, _ -> FakeSession { ids -> HiddenStates(longArrayOf(1, ids.size.toLong(), 768), FloatArray(ids.size * 768) { Float.POSITIVE_INFINITY }) } }))
    }

    @Test fun idleUnloadAndLazyRecreateWithInjectedClock() = runBlocking {
        val clock = Clock(); val sched = Sched(); val sessions = ArrayList<FakeSession>()
        val e = embedder(clock, sched, factory = { _, _ -> FakeSession().also { sessions += it } })
        e.raw(listOf("a"))
        assertTrue(e.isLoaded()); assertEquals(1, sessions.size)
        assertEquals(600_000L, sched.live().single().delay)
        // used again 4 min later: the first timer firing at 10 min only re-arms for the remaining 4 min
        clock.now += 240_000; e.raw(listOf("b"))
        clock.now += 360_000; sched.fireLatest()
        assertTrue(e.isLoaded()); assertEquals(240_000L, sched.live().single().delay)
        // really idle
        clock.now += 240_000; sched.fireLatest()
        assertTrue(!e.isLoaded()); assertTrue(sessions[0].closed)
        assertTrue(sched.live().isEmpty())
        // lazily recreated on the next call, not before
        assertEquals(1, sessions.size)
        e.raw(listOf("c"))
        assertEquals(2, sessions.size); assertTrue(e.isLoaded())
    }

    @Test fun trimAndCloseUnload() = runBlocking {
        val sessions = ArrayList<FakeSession>()
        val e = embedder(factory = { _, _ -> FakeSession().also { sessions += it } })
        e.raw(listOf("a")); e.trim()
        assertTrue(!e.isLoaded()); assertTrue(sessions[0].closed)
        e.raw(listOf("a")); assertEquals(2, sessions.size)
        e.close(); assertTrue(sessions[1].closed)
        try { e.raw(listOf("a")); fail() } catch (x: OnnxTextUnavailableException) { assertEquals(0L, x.retryInMs) }
    }

    @Test fun retryScheduleAfterCreateFailures() = runBlocking {
        val clock = Clock(); var attempts = 0; var ok = false
        val e = embedder(clock, factory = { _, _ -> attempts++; if (!ok) throw UnsatisfiedLinkError("no lib /secret") else FakeSession() })
        suspend fun call(): Long? = try { e.raw(listOf("a")); null } catch (x: OnnxTextUnavailableException) { x.retryInMs }
        assertEquals(60_000L, call()); assertEquals(1, attempts)
        clock.now += 59_999; assertEquals(1L, call()); assertEquals(1, attempts) // still backing off: no attempt
        clock.now += 1; assertEquals(600_000L, call()); assertEquals(2, attempts) // 1 min elapsed -> 2nd attempt fails -> next wait 10 min
        clock.now += 599_999; call(); assertEquals(2, attempts)
        clock.now += 1; assertEquals(3_600_000L, call()); assertEquals(3, attempts) // then 60 min
        clock.now += 3_600_000; assertEquals(3_600_000L, call()); assertEquals(4, attempts) // and 60 min again
        ok = true; clock.now += 3_600_000
        assertEquals(null, call()); assertEquals(5, attempts)
        assertEquals(null, call()); assertEquals(5, attempts) // loaded: no more attempts
    }

    @Test fun failureStateIsPerFileNotProcessWide() = runBlocking {
        val clock = Clock(); var fail = true
        val e = embedder(clock, factory = { _, _ -> if (fail) error("x") else FakeSession() })
        try { e.raw(listOf("a")); fail() } catch (_: OnnxTextUnavailableException) {}
        // a replaced model file (new size/mtime) clears the back-off immediately
        fail = false; model.writeText("modeL"); model.setLastModified(model.lastModified() + 5_000)
        e.raw(listOf("a"))
        assertTrue(e.isLoaded())
    }

    @Test fun inferenceFailureClosesSessionAndBacksOff() = runBlocking {
        val clock = Clock(); val sessions = ArrayList<FakeSession>()
        val e = embedder(clock, factory = { _, _ -> FakeSession().also { it.failRun = sessions.isEmpty(); sessions += it } })
        expectResponseError(e)
        assertTrue(sessions[0].closed); assertTrue(!e.isLoaded())
        try { e.raw(listOf("a")); fail() } catch (x: OnnxTextUnavailableException) { assertEquals(60_000L, x.retryInMs) }
        clock.now += 60_000; e.raw(listOf("a")); assertEquals(2, sessions.size)
    }

    @Test fun tokenizerLoadFailureLeaksNoSession() = runBlocking {
        var created = 0
        val e = OnnxTextEmbedder(model, vocab, 1, assets(), { _, _ -> created++; FakeSession() }, { error("bad vocab") }, Clock(), Sched(), dispatcher = Dispatchers.Unconfined)
        try { e.raw(listOf("a")); fail() } catch (_: OnnxTextUnavailableException) {}
        assertEquals(0, created)
    }

    @Test fun invalidFilesNeverOpenASession() = runBlocking {
        var created = 0
        val bad = OnnxTextAssets(modelBytes = 1, modelSha256 = "x", vocabBytes = vocab.length(), vocabSha256 = "y", io = Dispatchers.Unconfined, verifyFile = { _, _, _ -> true })
        val e = OnnxTextEmbedder(model, vocab, 1, bad, { _, _ -> created++; FakeSession() }, { tok }, Clock(), Sched(), dispatcher = Dispatchers.Unconfined)
        try { e.raw(listOf("a")); fail() } catch (x: OnnxTextAssetsException) { assertEquals(OnnxTextAssetsException.Reason.WRONG_LENGTH, x.reason) }
        assertEquals(0, created)
    }

    @Test fun oneInferenceAtATimeAndLockReleasedBetweenTexts() = runBlocking {
        val inFlight = AtomicInteger(); var maxInFlight = 0
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val session = object : NomicTextSession {
            override fun run(ids: LongArray, mask: LongArray): HiddenStates {
                val n = inFlight.incrementAndGet(); synchronized(this) { if (n > maxInFlight) maxInFlight = n }
                if (!started.isCompleted) { started.complete(Unit); runBlocking { gate.await() } } else Thread.sleep(5)
                inFlight.decrementAndGet()
                return HiddenStates(longArrayOf(1, ids.size.toLong(), 768), FloatArray(ids.size * 768) { 1f })
            }
            override fun close() {}
        }
        val e = OnnxTextEmbedder(model, vocab, 1, assets(), { _, _ -> session }, { tok }, Clock(), Sched(), dispatcher = Dispatchers.Default)
        val a = async(Dispatchers.Default) { e.raw(List(3) { "a" }) }
        started.await()
        val b = async(Dispatchers.Default) { e.raw(List(3) { "b" }) }
        delay(50); assertTrue(b.isActive)
        gate.complete(Unit)
        withTimeout(10_000) { a.await(); b.await() }
        assertEquals(1, maxInFlight)
    }

    @Test fun cancellationIsCheckedBetweenTexts() = runBlocking {
        var runs = 0
        val job = async(Dispatchers.Default) {
            val e = embedder(factory = { _, _ -> FakeSession { ids -> runs++; if (runs == 2) throw kotlin.coroutines.cancellation.CancellationException("stop"); HiddenStates(longArrayOf(1, ids.size.toLong(), 768), FloatArray(ids.size * 768) { 1f }) } })
            e.raw(List(50) { "a" })
        }
        try { withTimeout(10_000) { job.await() }; fail() } catch (_: kotlinx.coroutines.CancellationException) {}
        assertTrue(runs < 50)
    }
}
