package com.rokid.context.ai.local

import java.io.File

/**
 * The process-wide holder of the ONNX text embedder (D7c C4): ONE embedder per verified pair generation, so the session, its idle timer and its failure
 * back-off are shared by every [com.rokid.context.ai.embed.EndpointEmbedder]. The vocabulary lies beside the model file (the ONNX space's `baseUrl`).
 * Nothing is opened before [require] verified both files (pinned lengths and SHA-256, cached per file stamp).
 */
class OnnxTextEngine(
    private val assets: OnnxTextAssets = OnnxTextAssets.shared,
    private val factory: (File, File, OnnxTextAssets) -> OnnxTextEmbedder = { m, v, a -> OnnxTextEmbedder(m, v, assets = a) },
) {
    private val lock = Any()
    private var current: Pair<String, OnnxTextEmbedder>? = null

    /** The verified pair beside [modelPath]; throws [OnnxTextAssetsException] (fixed reason) when a file is missing, of the wrong length or digest, or changed while hashed. */
    suspend fun require(modelPath: String): VerifiedTextAssets {
        val model = File(modelPath)
        return assets.verify(model, File(model.parentFile, OnnxTextAssets.VOCAB_FILE))
    }

    suspend fun pairVerified(modelPath: String): Boolean = try { require(modelPath); true } catch (e: OnnxTextAssetsException) { false }

    /** The embedder of exactly this verified generation; a new generation retires the old embedder (its session closes when the running text ends). */
    fun embedderFor(v: VerifiedTextAssets): OnnxTextEmbedder = synchronized(lock) {
        current?.takeIf { it.first == v.key }?.second ?: factory(v.model, v.vocab, assets).also { fresh -> current?.second?.close(); current = v.key to fresh }
    }

    /** Memory pressure / glasses disconnect / night idle: unload the session now (the embedder stays usable). */
    fun trim() { synchronized(lock) { current?.second }?.trim() }

    companion object { val shared: OnnxTextEngine by lazy { OnnxTextEngine() } }
}
