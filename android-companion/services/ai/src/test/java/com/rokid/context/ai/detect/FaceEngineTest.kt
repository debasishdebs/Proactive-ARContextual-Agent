package com.rokid.context.ai.detect

import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.core.model.ModelGate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class FaceEngineTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeDet(val faces: Int = 1) : FaceDetSession {
        val runs = AtomicInteger(); var closed = false
        override fun run(tensor: FloatArray): Map<String, FloatArray> {
            runs.incrementAndGet()
            val o = hashMapOf("cls_8" to FloatArray(6400), "obj_8" to FloatArray(6400), "bbox_8" to FloatArray(6400 * 4), "kps_8" to FloatArray(6400 * 10),
                "cls_16" to FloatArray(1600), "obj_16" to FloatArray(1600), "bbox_16" to FloatArray(1600 * 4), "kps_16" to FloatArray(1600 * 10),
                "cls_32" to FloatArray(400), "obj_32" to FloatArray(400), "bbox_32" to FloatArray(400 * 4), "kps_32" to FloatArray(400 * 10))
            for (k in 0 until faces) { val i = (10 + k * 20) * 80 + 20 + k * 10; o.getValue("cls_8")[i] = 0.9f; o.getValue("obj_8")[i] = 0.9f; val b = o.getValue("bbox_8"); b[i * 4 + 2] = Math.log(6.0).toFloat(); b[i * 4 + 3] = Math.log(6.0).toFloat() }
            return o
        }
        override fun close() { closed = true }
    }
    private class FakeRec : FaceRecSession {
        val runs = AtomicInteger(); var closed = false
        override fun run(tensor: FloatArray) = FloatArray(128) { 1f }.also { runs.incrementAndGet() }
        override fun close() { closed = true }
    }

    private fun engine(on: () -> Boolean = { true }, det: FakeDet = FakeDet(), rec: FakeRec = FakeRec(), present: Boolean = true, budget: ModelBudget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L, waitTimeoutMs = 200)): Triple<FaceEngine, FakeDet, FakeRec> {
        val d = tmp.newFile("d${System.nanoTime()}.onnx"); val r = tmp.newFile("r${System.nanoTime()}.onnx"); if (!present) r.delete()
        return Triple(FaceEngine(d, r, budget, { ModelGate { on() } }, { det }, { rec }), det, rec)
    }
    private val img = ByteArray(480 * 640 * 3) { 120 }

    @Test fun countsFacesWithoutTouchingTheRecogniser() = runBlocking {
        val (e, det, rec) = engine(det = FakeDet(faces = 2))
        val r = e.faces(img, 480, 640)
        assertEquals(2, r.size); assertNull(r[0].embedding); assertEquals(1, det.runs.get()); assertEquals(0, rec.runs.get())
    }

    @Test fun embeddingsAreNormalisedAndOnlyOnRequest() = runBlocking {
        val (e, _, rec) = engine()
        val f = e.faces(img, 480, 640, withEmbeddings = true).single()
        assertNotNull(f.embedding); assertEquals(1f, FaceDetection.cosine(f.embedding!!, f.embedding!!), 1e-4f); assertEquals(1, rec.runs.get())
    }

    @Test fun refusesWhileOffAndWhenAFileIsMissing() = runBlocking {
        assertEquals(DetectionRefused.Reason.SWITCHED_OFF, (runCatching { engine(on = { false }).first.faces(img, 480, 640) }.exceptionOrNull() as DetectionRefused).reason)
        assertEquals(DetectionRefused.Reason.MODEL_MISSING, (runCatching { engine(present = false).first.faces(img, 480, 640, withEmbeddings = true) }.exceptionOrNull() as DetectionRefused).reason)
    }

    @Test fun offBetweenFacesStopsBeforeTheNextEmbedding() = runBlocking {
        val calls = AtomicInteger()
        val (e, _, rec) = engine(on = { calls.incrementAndGet() <= 5 }, det = FakeDet(faces = 3))   // allowed for the entry checks and the first embedding, then off
        val err = runCatching { e.faces(img, 480, 640, withEmbeddings = true) }.exceptionOrNull()
        assertTrue(err is DetectionRefused); assertTrue(rec.runs.get() < 3)
    }

    @Test fun unloadClosesBothSessions() = runBlocking {
        val budget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L); val (e, det, rec) = engine(budget = budget)
        e.faces(img, 480, 640, withEmbeddings = true); budget.trim(); assertTrue(det.closed && rec.closed)
    }

    @Test fun offDuringDetectionNeverOpensTheRecogniserAndAnEmptyResultDoesNotEither() = runBlocking {
        val calls = AtomicInteger()
        var recCreated = 0
        val d = tmp.newFile("d1.onnx"); val r = tmp.newFile("r1.onnx")
        val e = FaceEngine(d, r, ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L), { ModelGate { calls.incrementAndGet() <= 4 } }, { FakeDet(1) }, { recCreated++; FakeRec() })
        assertTrue(runCatching { e.faces(img, 480, 640, withEmbeddings = true) }.exceptionOrNull() is DetectionRefused); assertEquals(0, recCreated)
        val e2 = FaceEngine(tmp.newFile("d2.onnx"), tmp.newFile("r2.onnx"), ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L), { ModelGate { true } }, { FakeDet(0) }, { recCreated++; FakeRec() })
        assertEquals(0, e2.faces(img, 480, 640, withEmbeddings = true).size); assertEquals(0, recCreated)
    }

    @Test fun aCropIsEmbeddedWholeWithoutTheDetector() = runBlocking {
        val (e, det, rec) = engine()
        val t = e.embedWhole(ByteArray(112 * 112 * 3) { 90 }, 112, 112)
        assertEquals(1f, FaceDetection.cosine(t, t), 1e-4f); assertEquals(0, det.runs.get()); assertEquals(1, rec.runs.get())
    }

    @Test fun embedWholeIsRefusedWhileOffOrWithoutTheRecogniser() = runBlocking {
        assertEquals(DetectionRefused.Reason.SWITCHED_OFF, (runCatching { engine(on = { false }).first.embedWhole(img, 480, 640) }.exceptionOrNull() as DetectionRefused).reason)
        assertEquals(DetectionRefused.Reason.MODEL_MISSING, (runCatching { engine(present = false).first.embedWhole(img, 480, 640) }.exceptionOrNull() as DetectionRefused).reason)
    }
}
