package com.rokid.context.ai.embed

import com.rokid.context.ai.Endpoint
import com.rokid.context.ai.EndpointKind
import com.rokid.context.ai.local.NomicBundle
import com.rokid.context.ai.local.NomicText
import com.rokid.context.ai.local.NomicVision
import com.rokid.context.ai.local.OnnxImageEmbedder
import com.rokid.context.ai.local.OnnxTextEngine
import com.rokid.context.ai.ProviderConfigException
import com.rokid.context.memory.Modality
import java.io.File
import com.rokid.context.ai.ProviderResponseException
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.retrieval.VectorMath

/** Embeds with exactly [spec]'s config; a changed dimension is an error, never a silently mixed space. */
class EndpointEmbedder(
    val spec: EmbeddingSpec,
    private val endpoint: Endpoint,
    private val key: String?,
    private val client: EmbeddingClient,
    /** The process-wide ONNX image embedder for (vision file, width); a test seam. */
    private val imageEmbedderFor: (String, Int) -> OnnxImageEmbedder = NomicBundle::imageEmbedder,
    /** D7a: document vectors already computed in this process; null = embed every text (tests, one-off tools). */
    private val docCache: DocVectorCache? = null,
    /** D7c: the ONNX text engine (used only when [spec] says ONNX and the verified pair exists); a test seam. */
    private val textEngine: OnnxTextEngine = OnnxTextEngine.shared,
    /** The model budget that counts the Nomic text session as resident while it is loaded. */
    private val budget: com.rokid.context.ai.budget.ModelBudget = com.rokid.context.ai.budget.ModelBudgets.shared,
) : Embedder {
    /** The on-device Nomic bundle: raw pooled 768 from native, then LayerNorm → first [EmbeddingSpec.dim] → L2 (spec F.1). */
    private val nomic = NomicText.isNomic(spec.model) && spec.kind == EndpointKind.LLAMACPP_LOCAL

    /** D7c: the space was built with the ONNX text engine ([EmbeddingSpec.textEngine]); its `baseUrl` is the ONNX model file, the endpoint keeps the GGUF anchor. */
    private val onnx = nomic && spec.textEngine == NomicBundle.ONNX_ENGINE

    private val imageWidth = spec.imageDim ?: NomicVision.STORED_DIMS

    /** Always the combined text+image space for Nomic, whether or not the vision file is present, so it never flips at runtime. */
    override val fingerprint: String = if (nomic) NomicBundle.fingerprint(imageWidth, spec.textEngine) else spec.fingerprint

    private val visionFile: File? get() = if (nomic) NomicBundle.visionPath(endpoint.baseUrl) else null

    private val imageCapable: Boolean get() = visionFile?.isFile == true && !OnnxImageEmbedder.isUnavailable

    override val modalities: Set<Modality> get() = if (imageCapable) setOf(Modality.TEXT, Modality.IMAGE) else setOf(Modality.TEXT)

    override val imageDims: Int? get() = if (imageCapable) imageWidth else null

    /** Decoded and embedded by ONNX; an undecodable photo is an [com.rokid.context.memory.ImageDecodeException], any other failure is retryable. */
    override suspend fun embedImages(jpegs: List<ByteArray>): List<FloatArray> {
        val vision = visionFile?.takeIf { it.isFile } ?: throw ProviderConfigException("On-device image embedding is unavailable")
        return imageEmbedderFor(vision.path, imageWidth).embed(jpegs)
    }

    override suspend fun embedDocuments(texts: List<String>): List<FloatArray> {
        val inputs = texts.map { spec.docPrefix + it.take(spec.maxInputChars) }
        val cache = docCache
        // D7c: for the ONNX engine the files are verified BEFORE any cache lookup, and the identity carries the verified pair generation (a replaced file is a new identity).
        val id = if (cache == null) null else if (onnx) EmbedIdentity.ofVerified(spec, textEngine.require(spec.baseUrl).key) else EmbedIdentity.of(spec.copy(baseUrl = endpoint.baseUrl))
        if (cache == null || id == null) return embed(inputs)
        // D7a: a text this identity already embedded, or twice in one call, is embedded once; the vectors are the ones a second call would return.
        val gen = cache.generation() // a Delete all during this call refuses the puts below
        val keys = inputs.map { cache.key(id, it) }
        val have = HashMap<Any, FloatArray>()
        val todo = LinkedHashMap<Any, String>()
        keys.forEachIndexed { i, k -> if (k !in have && k !in todo) { val hit = cache.get(k); if (hit != null) have[k] = hit else todo[k] = inputs[i] } }
        if (todo.isNotEmpty()) {
            val fresh = embed(todo.values.toList())
            todo.keys.forEachIndexed { j, k -> have[k] = fresh[j]; cache.put(k, fresh[j], gen) }
        }
        return keys.map { have.getValue(it).copyOf() } // every slot its own array
    }

    /** Never cached: canaries and checks must see what the model does now. */
    override suspend fun embedDocumentsUncached(texts: List<String>): List<FloatArray> = embed(texts.map { spec.docPrefix + it.take(spec.maxInputChars) })

    override suspend fun embedQuery(text: String): FloatArray = embed(listOf(spec.queryPrefix + text.take(spec.maxInputChars))).single()

    /** Nomic: the full 768 (LayerNormed, unit length) for shortening per index; everything else has nothing to shorten. */
    override suspend fun embedQueryFull(text: String): FloatArray =
        if (!nomic) embedQuery(text) else NomicText.shorten(NomicText.layerNorm(raw(listOf(spec.queryPrefix + text.take(spec.maxInputChars))).single()), NomicText.FULL_DIMS)

    override suspend fun embedQueriesFull(texts: List<String>): List<FloatArray> =
        if (!nomic) texts.map { embedQueryFull(it) }
        else raw(texts.map { spec.queryPrefix + it.take(spec.maxInputChars) }).map { NomicText.shorten(NomicText.layerNorm(it), NomicText.FULL_DIMS) }

    /** Raw pooled 768 vectors of already prefixed texts, one text per native call (the quantised model's output depends on its batchmates). */
    private suspend fun rawOnnx(inputs: List<String>): List<FloatArray> {
        val verified = textEngine.require(spec.baseUrl) // typed refusal (lexical fallback + Repair); nothing is opened before both files verify
        val embedder = textEngine.embedderFor(verified)
        return budget.lease(textEngine.budgeted) { inputs.chunked(1).flatMap { chunk -> embedder.raw(chunk) } }.onEach { v ->
            if (v.size != NomicText.FULL_DIMS) throw ProviderResponseException("Embedding size changed (expected ${NomicText.FULL_DIMS}, got ${v.size})")
        }
    }

    private suspend fun raw(inputs: List<String>): List<FloatArray> = if (onnx) rawOnnx(inputs) else inputs.chunked(BATCH).flatMap { chunk ->
        client.embed(endpoint, spec.model, key, chunk, spec.dimensions, normalize = !nomic).onEach { v ->
            if (nomic && v.size != NomicText.FULL_DIMS) throw ProviderResponseException("Embedding size changed (expected ${NomicText.FULL_DIMS}, got ${v.size})")
        }
    }

    private suspend fun embed(inputs: List<String>): List<FloatArray> = if (nomic) {
        raw(inputs).map { NomicText.shorten(NomicText.layerNorm(it), spec.dim) }
    } else inputs.chunked(BATCH).flatMap { chunk ->
        client.embed(endpoint, spec.model, key, chunk, spec.dimensions).map { v ->
            if (v.size != spec.dim) throw ProviderResponseException("Embedding size changed (expected ${spec.dim}, got ${v.size})")
            if (spec.l2) VectorMath.l2(v) else v
        }
    }

    private companion object { const val BATCH = 64 }
}
