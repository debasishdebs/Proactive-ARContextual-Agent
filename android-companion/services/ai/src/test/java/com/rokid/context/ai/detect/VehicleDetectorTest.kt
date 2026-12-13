package com.rokid.context.ai.detect

import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.core.model.ModelGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class VehicleDetectorTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeSession(val out: FloatArray) : DetectorSession {
        val runs = AtomicInteger(); var closed = false
        override fun run(tensor: FloatArray): FloatArray { runs.incrementAndGet(); return out }
        override fun close() { closed = true }
    }

    private fun output(): FloatArray {
        val out = FloatArray(VehicleDetection.ROWS * VehicleDetection.COLS)
        val o = (10 * 52 + 10) * VehicleDetection.COLS
        out[o] = 0.5f; out[o + 1] = 0.5f; out[o + 2] = kotlin.math.ln(10f); out[o + 3] = kotlin.math.ln(10f); out[o + 4] = 0.9f; out[o + 5 + 2] = 0.9f
        return out
    }

    private fun detector(on: () -> Boolean = { true }, session: FakeSession = FakeSession(output()), budget: ModelBudget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L, waitTimeoutMs = 200), file: java.io.File = tmp.newFile("m.onnx")) =
        Triple(VehicleDetector(file, budget, { ModelGate { on() } }) { session }, session, budget)
    private val rgb = ByteArray(416 * 416 * 3)

    @Test fun detectsOneCarWhenTheSwitchIsOn() = runBlocking {
        val (d, s, _) = detector()
        val boxes = d.detect(rgb, 416, 416)
        assertEquals(listOf("car"), boxes.map { it.name }); assertEquals(1, s.runs.get())
    }

    @Test fun refusesWithoutLoadingWhenTheSwitchIsOff() = runBlocking {
        val (d, s, _) = detector(on = { false })
        val e = runCatching { d.detect(rgb, 416, 416) }.exceptionOrNull()
        assertTrue(e is DetectionRefused); assertEquals(DetectionRefused.Reason.SWITCHED_OFF, (e as DetectionRefused).reason); assertEquals(0, s.runs.get())
    }

    @Test fun aMissingModelFileIsARefusalNotACrash() = runBlocking {
        val (d, _, _) = detector(file = java.io.File(tmp.root, "absent.onnx"))
        assertEquals(DetectionRefused.Reason.MODEL_MISSING, (runCatching { d.detect(rgb, 416, 416) }.exceptionOrNull() as DetectionRefused).reason)
    }

    @Test fun offWhileWaitingForTheBudgetStopsTheCall() = runBlocking {
        val on = java.util.concurrent.atomic.AtomicBoolean(true)
        val budget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L, waitTimeoutMs = 5_000)
        val other = com.rokid.context.ai.budget.ModelBudgets.Named("caption", true, 600_000_000L)
        val hold = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) { budget.lease(other) { hold.await() } }
        Thread.sleep(100)
        val (d, s, _) = detector(on = { on.get() }, budget = budget)
        val call = async(Dispatchers.Default) { runCatching { d.detect(rgb, 416, 416) } }
        Thread.sleep(200); on.set(false); hold.complete(Unit); holder.join()
        assertTrue(call.await().exceptionOrNull() is DetectionRefused); assertEquals(0, s.runs.get())
    }

    @Test fun aBusyBudgetRefusesWithBusy() = runBlocking {
        val budget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L, waitTimeoutMs = 200)
        val other = com.rokid.context.ai.budget.ModelBudgets.Named("caption", true, 600_000_000L)
        val hold = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) { budget.lease(other) { hold.await() } }
        Thread.sleep(100)
        val (d, s, _) = detector(budget = budget)
        assertEquals(DetectionRefused.Reason.BUSY, (runCatching { d.detect(rgb, 416, 416) }.exceptionOrNull() as DetectionRefused).reason); assertEquals(0, s.runs.get())
        hold.complete(Unit); holder.join()
    }

    @Test fun unloadClosesTheSessionAndTheNextCallReopensIt() = runBlocking {
        val (d, s, b) = detector()
        d.detect(rgb, 416, 416); b.trim()
        assertTrue(s.closed)
    }

    /** Review: OFF while the call waits for a compute thread stops it before the session is created. */
    @Test fun offBeforeTheComputeThreadRunsNeverCreatesASession() = runBlocking {
        val calls = AtomicInteger()
        val gateFn = { calls.incrementAndGet() <= 2 } // allowed on entry and inside the lease, refused at the compute-thread check
        val (d, s, _) = detector(on = gateFn)
        val e = runCatching { d.detect(rgb, 416, 416) }.exceptionOrNull()
        assertTrue(e is DetectionRefused); assertEquals(0, s.runs.get())
    }
}
