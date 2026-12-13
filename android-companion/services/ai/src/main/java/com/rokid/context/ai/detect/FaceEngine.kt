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

/** YuNet inference: the 1x3x640x640 tensor in, the twelve named output arrays out. */
interface FaceDetSession : AutoCloseable { fun run(tensor: FloatArray): Map<String, FloatArray> }

/** SFace inference: the 1x3x112x112 aligned tensor in, the 128 floats out. */
interface FaceRecSession : AutoCloseable { fun run(tensor: FloatArray): FloatArray }

/** A face and, when embeddings were asked for, its L2-normalised 128-d template (a biometric template: kept in memory only, never logged, never stored as a memory). */
class FaceResult(val box: FaceBox, val embedding: FloatArray?)

/**
 * On-device faces (v1.4): YuNet finds them, SFace turns an aligned face into a template. Behind the master switch (asked again inside the lock and between steps) and the shared model budget. A missing file is
 * [DetectionRefused.Reason.MODEL_MISSING]. v1.4.0 uses only the COUNT; templates are produced only when [withEmbeddings] is true (enrolment and matching, v1.4.1). Nothing here logs.
 */
class FaceEngine(
    private val detFile: File, private val recFile: File,
    private val budget: ModelBudget = ModelBudgets.shared,
    private val gate: () -> ModelGate = { ModelGates.onDevice },
    private val detFactory: (String) -> FaceDetSession = ::OrtFaceDetSession,
    private val recFactory: (String) -> FaceRecSession = ::OrtFaceRecSession,
) : BudgetedModel {
    override val name = "face-yunet-sface"
    override val heavy = true
    /** Measured on the phone before release (plan Task 3 step 6): the recogniser is 38.7 MB. */
    override val estimatedBytes = 120_000_000L

    private val lock = Mutex()
    private var det: FaceDetSession? = null
    private var rec: FaceRecSession? = null

    suspend fun faces(rgb: ByteArray, width: Int, height: Int, withEmbeddings: Boolean = false): List<FaceResult> {
        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
        if (!detFile.isFile || (withEmbeddings && !recFile.isFile)) throw DetectionRefused(DetectionRefused.Reason.MODEL_MISSING)
        try {
            return budget.lease(this) {
                if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                withContext(Dispatchers.Default) {
                    val d = lock.withLock {
                        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                        det ?: detFactory(detFile.path).also { det = it }
                    }
                    val input = FaceDetection.input(rgb, width, height)
                    if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                    val boxes = FaceDetection.decode(d.run(input.tensor), input.ratio)
                    if (!withEmbeddings || boxes.isEmpty()) return@withContext boxes.map { FaceResult(it, null) }
                    val r = lock.withLock {
                        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)   // OFF during detection: the recogniser is never opened
                        rec ?: try { recFactory(recFile.path).also { rec = it } } catch (t: Throwable) { det?.close(); det = null; throw t }
                    }
                    boxes.map { b ->
                        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                        FaceResult(b, FaceDetection.normalize(r.run(FaceDetection.alignCrop(rgb, width, height, b.landmarks))))
                    }
                }
            }
        } catch (e: BudgetRefused) { throw DetectionRefused(DetectionRefused.Reason.BUSY) }
    }

    /** The template of an image that is already a tight face crop (no detection; the enrolment's fallback when the detector misses). Same gate, budget and refusals as [faces]. */
    suspend fun embedWhole(rgb: ByteArray, width: Int, height: Int): FloatArray {
        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
        if (!recFile.isFile) throw DetectionRefused(DetectionRefused.Reason.MODEL_MISSING)
        try {
            return budget.lease(this) {
                if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                withContext(Dispatchers.Default) {
                    val r = lock.withLock {
                        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                        rec ?: recFactory(recFile.path).also { rec = it }
                    }
                    FaceDetection.normalize(r.run(FaceDetection.alignCrop(rgb, width, height, FaceDetection.wholeImageLandmarks(width, height))))
                }
            }
        } catch (e: BudgetRefused) { throw DetectionRefused(DetectionRefused.Reason.BUSY) }
    }

    override suspend fun unload() { lock.withLock { det?.close(); rec?.close(); det = null; rec = null } }
}

class OrtFaceDetSession(modelPath: String) : FaceDetSession {
    private val env = OrtEnvironment.getEnvironment()
    private val ort: OrtSession = OrtSession.SessionOptions().use { o -> o.setIntraOpNumThreads(2); env.createSession(modelPath, o) }
    private val inputName = ort.inputNames.first()
    override fun run(tensor: FloatArray): Map<String, FloatArray> {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor), longArrayOf(1, 3, FaceDetection.SIZE.toLong(), FaceDetection.SIZE.toLong())).use { input ->
            ort.run(mapOf(inputName to input)).use { r ->
                val out = HashMap<String, FloatArray>()
                for (name in ort.outputNames) { val b = (r.get(name).get() as OnnxTensor).floatBuffer; out[name] = FloatArray(b.remaining()).also { b.get(it) } }
                return out
            }
        }
    }
    override fun close() = ort.close()
}

class OrtFaceRecSession(modelPath: String) : FaceRecSession {
    private val env = OrtEnvironment.getEnvironment()
    private val ort: OrtSession = OrtSession.SessionOptions().use { o -> o.setIntraOpNumThreads(2); env.createSession(modelPath, o) }
    private val inputName = "data"
    override fun run(tensor: FloatArray): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor), longArrayOf(1, 3, 112, 112)).use { input ->
            ort.run(mapOf(inputName to input)).use { r -> val b = (r[0] as OnnxTensor).floatBuffer; return FloatArray(b.remaining()).also { b.get(it) } }
        }
    }
    override fun close() = ort.close()
}
