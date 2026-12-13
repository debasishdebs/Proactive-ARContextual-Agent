package com.rokid.context.ai.detect

import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.core.model.ModelGate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class OcrEngineTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeDet(val blob: Boolean = true) : TextDetSession {
        val runs = AtomicInteger(); var closed = false
        override fun run(tensor: FloatArray, h: Int, w: Int): FloatArray {
            runs.incrementAndGet(); val p = FloatArray(h * w)
            if (blob) for (y in h / 4 until h / 4 + 40) for (x in w / 8 until w / 2) p[y * w + x] = 0.9f
            return p
        }
        override fun close() { closed = true }
    }

    /** Always reads "B204": the classes are blank + a, b, c ... with the steps spelling B, 2, 0, 4 as chars 1..4. */
    private class FakeRec : TextRecSession {
        val runs = AtomicInteger(); var closed = false
        override val chars = listOf("blank", "B", "2", "0", "4")
        override fun run(tensor: FloatArray, w: Int): TextRecSession.Out {
            runs.incrementAndGet(); val steps = 8; val classes = 5; val p = FloatArray(steps * classes)
            val seq = intArrayOf(1, 0, 2, 0, 3, 0, 4, 0)
            seq.forEachIndexed { t, k -> p[t * classes + k] = 0.9f }
            return TextRecSession.Out(p, steps, classes)
        }
        override fun close() { closed = true }
    }

    private fun engine(on: () -> Boolean = { true }, det: FakeDet = FakeDet(), rec: FakeRec = FakeRec(), present: Boolean = true, budget: ModelBudget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L, waitTimeoutMs = 200)): Triple<OcrEngine, FakeDet, FakeRec> {
        val d = tmp.newFile("d${System.nanoTime()}.onnx"); val r = tmp.newFile("r${System.nanoTime()}.onnx")
        if (!present) r.delete()
        return Triple(OcrEngine(d, r, budget, { ModelGate { on() } }, { det }, { rec }), det, rec)
    }
    private val image = ByteArray(480 * 640 * 3) { 200.toByte() }

    @Test fun readsALineAndReportsItsBoxInOriginalPixels() = runBlocking {
        val (e, det, rec) = engine()
        val lines = e.read(image, 480, 640)
        assertEquals(1, lines.size); assertEquals("B204", lines[0].text); assertTrue(lines[0].confidence > 0.85f)
        assertTrue(lines[0].x1 >= 0 && lines[0].x2 <= 480 && lines[0].y1 >= 0 && lines[0].y2 <= 640 && lines[0].x2 > lines[0].x1)
        assertEquals(1, det.runs.get()); assertEquals(1, rec.runs.get())
    }

    @Test fun noTextGivesNoLines() = runBlocking {
        val (e, _, rec) = engine(det = FakeDet(blob = false))
        assertEquals(emptyList<OcrLine>(), e.read(image, 480, 640)); assertEquals(0, rec.runs.get())
    }

    @Test fun refusesWhileTheSwitchIsOffAndNeverRuns() = runBlocking {
        val (e, det, _) = engine(on = { false })
        assertEquals(DetectionRefused.Reason.SWITCHED_OFF, (runCatching { e.read(image, 480, 640) }.exceptionOrNull() as DetectionRefused).reason); assertEquals(0, det.runs.get())
    }

    @Test fun aMissingModelFileIsARefusal() = runBlocking {
        val (e, _, _) = engine(present = false)
        assertEquals(DetectionRefused.Reason.MODEL_MISSING, (runCatching { e.read(image, 480, 640) }.exceptionOrNull() as DetectionRefused).reason)
    }

    @Test fun unloadClosesBothSessions() = runBlocking {
        val budget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L)
        val (e, det, rec) = engine(budget = budget)
        e.read(image, 480, 640); budget.trim()
        assertTrue(det.closed && rec.closed)
    }
}
