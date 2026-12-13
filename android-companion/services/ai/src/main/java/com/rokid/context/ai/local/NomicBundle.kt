package com.rokid.context.ai.local

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The Nomic Embed v1.5 bundle as ONE embedding space: text (GGUF, 256) and images (ONNX, [NomicVision.STORED_DIMS]). */
object NomicBundle {
    const val VISION_FILE = "nomic-embed-vision-v1.5.model_quantized.onnx"

    /** The engine key of the ONNX text half (model + tokenizer pinned to nomic-embed-text-v1.5 @ e9b6763, int8). A space spec without an engine key is llama. */
    const val ONNX_ENGINE = "onnx-q8@e9b6763"

    /**
     * One space for text (256) and images (imageDims): "nomic-embed-text-v1.5|mean|ln|d=256|l2+nomic-embed-vision-v1.5|cls|l2|d=<imageDims>|l2" for llama ([engine] null);
     * the ONNX text half is "nomic-embed-text-v1.5|onnx-q8@e9b6763|wp512|mean|ln|d=256|l2". The vision half is the same in both.
     */
    fun fingerprint(imageDims: Int = NomicVision.STORED_DIMS, engine: String? = null): String =
        NomicText.fingerprint(NomicText.TEXT_DIMS, engine) + "+" + visionHalf(imageDims)

    /** The vision half of the combined fingerprint (what survives a text engine change). */
    fun visionHalf(imageDims: Int = NomicVision.STORED_DIMS): String = NomicVision.fingerprint(imageDims)

    /** The ONNX text model beside the GGUF anchor: the `baseUrl` of an ONNX-engine space spec. */
    fun textOnnxPath(textModelPath: String): File = File(File(textModelPath).parentFile, OnnxTextAssets.MODEL_FILE)

    /** The vision model sits beside the text GGUF in the models directory. */
    fun visionPath(textModelPath: String): File = File(File(textModelPath).parentFile, VISION_FILE)

    private val embedders = ConcurrentHashMap<Pair<String, Int>, OnnxImageEmbedder>()

    /** The process-wide image embedder for a vision file and width (one ONNX session each, created lazily on first use). */
    fun imageEmbedder(visionPath: String, dims: Int): OnnxImageEmbedder = embedders.getOrPut(visionPath to dims) { OnnxImageEmbedder(visionPath, dims) }
}
