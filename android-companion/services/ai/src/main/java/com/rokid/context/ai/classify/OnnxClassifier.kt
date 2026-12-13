package com.rokid.context.ai.classify

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.rokid.context.ai.budget.BudgetRefused
import com.rokid.context.ai.budget.BudgetedModel
import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.budget.ModelBudgets
import com.rokid.context.ai.detect.DetectionRefused
import com.rokid.context.core.model.ModelGate
import com.rokid.context.core.model.ModelGates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.FloatBuffer

/** `meta.json` of a classifier artifact (contract: PCA-experiments/data/classifier-contract.md). */
class ClassifierMeta(val name: String, val version: String, val labels: List<String>, val featureNames: List<String>, val accept: Float, val margin: Float)

/** The answer: [label] is null ("unknown") unless the top class was confident and clear of the runner-up; [top] and [probability] are the best class either way. */
class Classification(val label: String?, val top: String, val probability: Float)

object ClassifierArtifact {
    const val MAX_META_BYTES = 64 * 1024L
    const val MAX_MODEL_BYTES = 50L * 1024 * 1024
    const val MAX_LABELS = 1_000
    const val MAX_FEATURES = 1_000

    /** Null for anything that is not a valid v1 meta file: no labels, no features, thresholds outside 0..1. */
    fun parse(json: String): ClassifierMeta? = runCatching {
        val o = Json.parseToJsonElement(json).jsonObject
        if (o["v"]?.jsonPrimitive?.doubleOrNull != 1.0) return null
        val labels = o.getValue("labels").jsonArray.map { it.jsonPrimitive.content }; val names = o.getValue("featureNames").jsonArray.map { it.jsonPrimitive.content }
        val accept = o.getValue("accept").jsonPrimitive.doubleOrNull?.toFloat() ?: return null; val margin = o.getValue("margin").jsonPrimitive.doubleOrNull?.toFloat() ?: return null
        if (labels.size !in 2..MAX_LABELS || names.size !in 1..MAX_FEATURES || accept !in 0f..1f || margin !in 0f..1f) return null
        ClassifierMeta(o.getValue("name").jsonPrimitive.content, o.getValue("version").jsonPrimitive.content, labels, names, accept, margin)
    }.getOrNull()

    /** The decision rule shared with the Python trainer: accept the top class only when its probability is at least [ClassifierMeta.accept] AND it beats the runner-up by at least [ClassifierMeta.margin]. */
    fun decide(probabilities: FloatArray, meta: ClassifierMeta): Classification {
        require(probabilities.size == meta.labels.size) { "probabilities do not match the labels" }
        if (probabilities.any { !it.isFinite() }) return Classification(null, "", 0f)    // a broken model output is never a confident answer
        val order = probabilities.indices.sortedByDescending { probabilities[it] }
        val top = probabilities[order[0]]; val second = if (order.size > 1) probabilities[order[1]] else 0f
        val ok = top >= meta.accept && top - second >= meta.margin
        return Classification(if (ok) meta.labels[order[0]] else null, meta.labels[order[0]], top)
    }

    /** The feature vector in the artifact's order; a missing feature is 0 (the trainer's default), a non-finite one is 0 too. */
    fun vector(features: Map<String, Float>, meta: ClassifierMeta): FloatArray = FloatArray(meta.featureNames.size) { i -> features[meta.featureNames[i]]?.takeIf { it.isFinite() } ?: 0f }
}

interface ClassifierSession : AutoCloseable { fun run(features: FloatArray): FloatArray }

/**
 * A trained classifier or router (v1.5): a folder with `model.onnx` and `meta.json`, run over ONNX Runtime behind the master switch and the shared model budget (a small model, so it is not "heavy": it may sit beside another model
 * and is trimmed on memory pressure). A missing or invalid artifact is [DetectionRefused.Reason.MODEL_MISSING]. Features are numbers; the answer is "unknown" unless confident (see [ClassifierArtifact.decide]).
 */
class OnnxClassifier(
    dir: File,
    /** The only folder artifacts may live under (`files/models/classifiers`): [dir] must resolve inside it, symlinks included. */
    private val root: File,
    private val budget: ModelBudget = ModelBudgets.shared,
    private val gate: () -> ModelGate = { ModelGates.onDevice },
    private val sessionFactory: (String) -> ClassifierSession = ::OrtClassifierSession,
) : BudgetedModel {
    private val dir: File = dir
    private fun inside(f: File) = runCatching { f.canonicalPath.startsWith(root.canonicalPath + File.separator) && f.canonicalPath == f.absoluteFile.normalize().path.let { p -> if (p.startsWith(root.canonicalPath)) p else f.canonicalPath } }.getOrDefault(false)
    private val meta: ClassifierMeta? by lazy {
        val f = File(dir, "meta.json")
        if (!inside(dir) || !inside(f) || !f.isFile || f.length() > ClassifierArtifact.MAX_META_BYTES) null else ClassifierArtifact.parse(f.readText())
    }
    override val name get() = "classifier-${meta?.name ?: dir.name}"
    override val heavy = false
    override val estimatedBytes = 20_000_000L

    private val lock = Mutex()
    private var session: ClassifierSession? = null

    suspend fun classify(features: Map<String, Float>): Classification {
        if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
        val m = meta; val model = File(dir, "model.onnx")
        if (m == null || !inside(model) || !model.isFile || model.length() > ClassifierArtifact.MAX_MODEL_BYTES) throw DetectionRefused(DetectionRefused.Reason.MODEL_MISSING)
        try {
            return budget.lease(this) {
                if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
                withContext(Dispatchers.Default) {
                    val s = lock.withLock { if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF); session ?: sessionFactory(model.path).also { session = it } }
                    val vector = ClassifierArtifact.vector(features, m)
                    if (!gate().allowed()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)   // OFF while the session was created or the features built: no inference starts
                    ClassifierArtifact.decide(s.run(vector), m)
                }
            }
        } catch (e: BudgetRefused) { throw DetectionRefused(DetectionRefused.Reason.BUSY) }
    }

    override suspend fun unload() { lock.withLock { session?.close(); session = null } }
}

class OrtClassifierSession(modelPath: String) : ClassifierSession {
    private val env = OrtEnvironment.getEnvironment()
    private val ort: OrtSession = OrtSession.SessionOptions().use { o -> o.setIntraOpNumThreads(1); env.createSession(modelPath, o) }
    override fun run(features: FloatArray): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(features), longArrayOf(1, features.size.toLong())).use { input ->
            ort.run(mapOf("features" to input)).use { r -> val t = r.get("probabilities").get() as OnnxTensor; val b = t.floatBuffer; return FloatArray(b.remaining()).also { b.get(it) } }
        }
    }
    override fun close() = ort.close()
}
