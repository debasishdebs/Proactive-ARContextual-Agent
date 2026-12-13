package com.rokid.context.ai.detect

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.rokid.context.ai.budget.BudgetRefused
import com.rokid.context.ai.budget.BudgetedModel
import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.budget.ModelBudgets
import com.rokid.context.core.model.ModelGate
import com.rokid.context.core.model.ModelGates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer

/** Detector inference: the CHW tensor of a [h] x [w] input in, the h x w probability map out. */
interface TextDetSession : AutoCloseable { fun run(tensor: FloatArray, h: Int, w: Int): FloatArray }

/** Recogniser inference: the 3 x 48 x [w] tensor in, the steps x classes probabilities out (steps and classes reported by the model). */
interface TextRecSession : AutoCloseable {
    class Out(val probs: FloatArray, val steps: Int, val classes: Int)
    /** The recogniser's character list with the CTC blank at index 0 and the space last. */
    val chars: List<String>
    fun run(tensor: FloatArray, w: Int): Out
}

/**
 * On-device text reading (v1.3.1): the simplified PP-OCR of [OcrPostprocess] over ONNX Runtime. Behind the master switch (asked again inside the lock) and the shared model budget (one heavy model at a time, idle and
 * memory-pressure unload). The model files are the catalog bundle `ppocr-v3-text`; a missing file is [DetectionRefused.Reason.MODEL_MISSING]. Reads horizontal text only. Nothing here logs text.
 */
class OcrEngine(
    private val detFile: File, private val recFile: File,
    private val budget: ModelBudget = ModelBudgets.shared,
    private val gate: () -> ModelGate = { ModelGates.onDevice },
    private val detFactory: (String) -> TextDetSession = ::OrtTextDetSession,
    private val recFactory: (String) -> TextRecSession = ::OrtTextRecSession,
) : BudgetedModel {
    override val name = "ppocr-v3-text"
    override val heavy = true
    /** Measured on the phone before release (plan Task 3 step 6): two small models, but the detector input is about 736 x 992. */
    override val estimatedBytes = 200_000_000L

    private val lock = Mutex()
    private var det: TextDetSession? = null
    private var rec: TextRecSession? = null

    /** [rgb] is width*height*3 (R,G,B per pixel). Lines are in original pixels, reading order; only lines with a non-empty text are returned. */
    suspend fun read(rgb: ByteArray, width: Int, height: Int): List<OcrLine> {
        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
        if (!detFile.isFile || !recFile.isFile) throw DetectionRefused(DetectionRefused.Reason.MODEL_MISSING)
        try {
            return budget.lease(this) {
                if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                withContext(Dispatchers.Default) {
                    val (d, r) = lock.withLock {
                        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                        val dd = det ?: detFactory(detFile.path).also { det = it }
                        // OFF while the detector session was being created: no recogniser is opened, and what was opened is dropped by the budget's unload
                        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                        val rr = rec ?: try { recFactory(recFile.path).also { rec = it } } catch (t: Throwable) { det?.close(); det = null; throw t }
                        dd to rr
                    }
                    recognise(rgb, width, height, d, r)
                }
            }
        } catch (e: BudgetRefused) { throw DetectionRefused(DetectionRefused.Reason.BUSY) }
    }

    private fun recognise(rgb: ByteArray, width: Int, height: Int, d: TextDetSession, r: TextRecSession): List<OcrLine> {
        val (dh, dw) = OcrPostprocess.detSize(height, width)
        val tensor = OcrPostprocess.detTensor(OcrPostprocess.resizeBgr(rgb, width, height, dw, dh), dh, dw)
        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF) // OFF during preprocessing: no native run starts
        val prob = d.run(tensor, dh, dw)
        val boxes = OcrPostprocess.boxes(prob, dh, dw, width, height, sy = height.toFloat() / dh, sx = width.toFloat() / dw)
        val lines = ArrayList<OcrLine>()
        for (b in boxes) {
            if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF) // OFF mid-image: stop before the next recognition
            val cw = b[2] - b[0]; val ch = b[3] - b[1]
            val crop = ByteArray(cw * ch * 3)
            for (y in 0 until ch) System.arraycopy(rgb, ((b[1] + y) * width + b[0]) * 3, crop, y * cw * 3, cw * 3)
            val rw = OcrPostprocess.recInputWidth(ch, cw)
            val out = r.run(OcrPostprocess.recTensor(OcrPostprocess.resizeBgr(crop, cw, ch, rw, OcrPostprocess.REC_HEIGHT), OcrPostprocess.REC_HEIGHT, rw), rw)
            val (text, conf) = OcrPostprocess.ctcDecode(out.probs, out.steps, out.classes, r.chars)
            if (text.isNotEmpty()) lines += OcrLine(text, conf, b[0], b[1], b[2], b[3])
        }
        return lines
    }

    override suspend fun unload() { lock.withLock { det?.close(); rec?.close(); det = null; rec = null } }
}

class OrtTextDetSession(modelPath: String) : TextDetSession {
    private val env = OrtEnvironment.getEnvironment()
    private val ort: OrtSession = OrtSession.SessionOptions().use { o -> o.setIntraOpNumThreads(2); env.createSession(modelPath, o) }
    private val inputName = ort.inputNames.first()
    override fun run(tensor: FloatArray, h: Int, w: Int): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor), longArrayOf(1, 3, h.toLong(), w.toLong())).use { input ->
            ort.run(mapOf(inputName to input)).use { r -> val b = (r[0] as OnnxTensor).floatBuffer; return FloatArray(b.remaining()).also { b.get(it) } }
        }
    }
    override fun close() = ort.close()
}

class OrtTextRecSession(modelPath: String) : TextRecSession {
    private val env = OrtEnvironment.getEnvironment()
    private val ort: OrtSession = OrtSession.SessionOptions().use { o -> o.setIntraOpNumThreads(2); env.createSession(modelPath, o) }
    private val inputName = ort.inputNames.first()
    override val chars: List<String> = try {
        listOf("blank") + (ort.metadata.customMetadata["character"] ?: error("the recogniser has no character list")).lines() + listOf(" ")
    } catch (t: Throwable) { ort.close(); throw t }   // a recogniser whose list cannot be read is never left open
    override fun run(tensor: FloatArray, w: Int): TextRecSession.Out {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor), longArrayOf(1, 3, OcrPostprocess.REC_HEIGHT.toLong(), w.toLong())).use { input ->
            ort.run(mapOf(inputName to input)).use { r ->
                val t = r[0] as OnnxTensor; val shape = t.info.shape; val b = t.floatBuffer
                return TextRecSession.Out(FloatArray(b.remaining()).also { b.get(it) }, shape[1].toInt(), shape[2].toInt())
            }
        }
    }
    override fun close() = ort.close()
}
