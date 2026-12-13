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
import java.nio.FloatBuffer

/** One YOLOX inference: the 1x3x416x416 tensor in, the flattened 3549x85 output back. */
interface DetectorSession : AutoCloseable { fun run(tensor: FloatArray): FloatArray }

/** Why a detection was not run: the master switch is off, or the model budget is busy. Fixed names, safe to log. */
class DetectionRefused(val reason: Reason) : Exception(reason.name) { enum class Reason { SWITCHED_OFF, BUSY, MODEL_MISSING } }

/**
 * The on-device vehicle detector (v1.3.0): YOLOX-tiny over ONNX Runtime, behind the master switch "Use on-device models" (checked again with the lease in hand) and under the shared model budget (one heavy model at a time,
 * idle unload, memory-pressure unload). The session is created on the first detection and closed by [unload]. [modelFile] is the catalog download; a missing file is [DetectionRefused.Reason.MODEL_MISSING].
 */
class VehicleDetector(
    private val modelFile: java.io.File,
    private val budget: ModelBudget = ModelBudgets.shared,
    private val gate: () -> ModelGate = { ModelGates.onDevice },
    private val sessionFactory: (String) -> DetectorSession = ::OrtDetectorSession,
) : BudgetedModel {
    override val name = "yolox-tiny-vehicle"
    override val heavy = true
    /** Measured on the phone before the release (plan Task 3 step 6); the model file is 20 MB, the ONNX Runtime arena is the unknown. */
    override val estimatedBytes = 150_000_000L

    private val lock = Mutex()
    private var session: DetectorSession? = null

    /** [rgb] is width*height*3 (R,G,B per pixel). Boxes are in original pixels, one per vehicle. */
    suspend fun detect(rgb: ByteArray, width: Int, height: Int): List<VehicleBox> {
        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
        if (!modelFile.isFile) throw DetectionRefused(DetectionRefused.Reason.MODEL_MISSING)
        try {
            return budget.lease(this) {
                if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF) // OFF while this call waited for the budget
                withContext(Dispatchers.Default) {
                    // asked again on the compute thread, inside the lock, right before any native work: OFF while this block waited for a thread must stop it
                    val s = lock.withLock {
                        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                        session ?: sessionFactory(modelFile.path).also { session = it }
                    }
                    val lb = VehicleDetection.letterbox(rgb, width, height)
                    if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                    VehicleDetection.decode(s.run(lb.tensor), lb.ratio, width, height)
                }
            }
        } catch (e: BudgetRefused) { throw DetectionRefused(DetectionRefused.Reason.BUSY) }
    }

    override suspend fun unload() { lock.withLock { session?.close(); session = null } }
}

class OrtDetectorSession(modelPath: String) : DetectorSession {
    private val env = OrtEnvironment.getEnvironment()
    private val ort: OrtSession = OrtSession.SessionOptions().use { opts -> opts.setIntraOpNumThreads(2); env.createSession(modelPath, opts) } // the options are native objects: closed once the session exists
    private val inputName = ort.inputNames.first()

    override fun run(tensor: FloatArray): FloatArray {
        val shape = longArrayOf(1, 3, VehicleDetection.INPUT.toLong(), VehicleDetection.INPUT.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor), shape).use { input ->
            ort.run(mapOf(inputName to input)).use { r ->
                val buf = (r[0] as OnnxTensor).floatBuffer
                return FloatArray(buf.remaining()).also { buf.get(it) }
            }
        }
    }

    override fun close() = ort.close()
}
