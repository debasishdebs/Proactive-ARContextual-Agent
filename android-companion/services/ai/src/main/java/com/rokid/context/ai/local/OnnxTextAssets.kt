package com.rokid.context.ai.local

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The ONNX text model and its vocabulary, both verified against the pinned digests for the exact (size, mtime) they were hashed at. */
class VerifiedTextAssets internal constructor(val model: File, val vocab: File, val key: String)

/** Why [OnnxTextAssets] refused a file. Fixed tokens only (no paths in messages). */
class OnnxTextAssetsException(val file: String, val reason: Reason) : RuntimeException("text engine file $file invalid: ${reason.name}") {
    enum class Reason { MISSING, WRONG_LENGTH, WRONG_DIGEST,
        /** The file's size or time changed while it was being hashed (a writer is still active): never a verdict. */
        CHANGED }
}

/**
 * Requires BOTH pinned SHA-256 digests and exact lengths before the embedder may open the files (DESIGN-D7C 3.2). The streaming hash runs on [io], never
 * on the caller's thread; results (also negative ones) are cached per (path, size, mtime, expected digest), so a replaced or altered file is re-hashed
 * and an unchanged one is not.
 */
class OnnxTextAssets(
    private val modelBytes: Long = MODEL_BYTES,
    private val modelSha256: String = MODEL_SHA256,
    private val vocabBytes: Long = VOCAB_BYTES,
    private val vocabSha256: String = VOCAB_SHA256,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val verifyFile: (File, Long, String) -> Boolean = ModelFileVerifier::verify,
) {
    private class Verdict(val reason: OnnxTextAssetsException.Reason?)
    private data class Key(val path: String, val size: Long, val mtime: Long, val sha: String)

    private val cache = ConcurrentHashMap<Key, Verdict>()

    /** Cheap identity of the two files as they are right now (no hashing): changes whenever size or mtime change. */
    fun currentKey(model: File, vocab: File): String = "${keyOf(model, modelSha256)}|${keyOf(vocab, vocabSha256)}"

    suspend fun verify(model: File, vocab: File): VerifiedTextAssets {
        val km = check(model, modelBytes, modelSha256, "model")
        val kv = check(vocab, vocabBytes, vocabSha256, "vocab")
        // Codex C3-C5 P2: the generation is EXACTLY the stamps that were hashed. A file replaced while the other one was being verified (or after) is no verdict for either.
        if (keyOf(model, modelSha256) != km || keyOf(vocab, vocabSha256) != kv) throw OnnxTextAssetsException("pair", OnnxTextAssetsException.Reason.CHANGED)
        return VerifiedTextAssets(model, vocab, "$km|$kv")
    }

    private suspend fun check(f: File, bytes: Long, sha: String, label: String): Any {
        if (!f.isFile) throw OnnxTextAssetsException(label, OnnxTextAssetsException.Reason.MISSING)
        val k = keyOf(f, sha)
        val reason = (cache[k] ?: run {
            val r = when {
                f.length() != bytes -> OnnxTextAssetsException.Reason.WRONG_LENGTH
                !withContext(io) { verifyFile(f, bytes, sha) } -> OnnxTextAssetsException.Reason.WRONG_DIGEST
                else -> null
            }
            // D7c Codex P2: a file that changed while it was hashed has NO verdict (neither accepted nor cached).
            if (keyOf(f, sha) != k) Verdict(OnnxTextAssetsException.Reason.CHANGED) else Verdict(r).also { cache[k] = it }
        }).reason
        if (reason != null) throw OnnxTextAssetsException(label, reason)
        return k
    }

    private fun keyOf(f: File, sha: String) = Key(f.absolutePath, f.length(), f.lastModified(), sha)

    /**
     * [staged] was verified and has been renamed to [published] (a rename keeps size and time): the positive verdict follows the bytes, so the published
     * file is not hashed a second time. Nothing is adopted unless both files are in exactly the state that was verified.
     */
    fun adoptModel(staged: File, stagedStamp: Stamp, published: File) = adopt(staged, stagedStamp, published, modelSha256)
    fun adoptVocab(staged: File, stagedStamp: Stamp, published: File) = adopt(staged, stagedStamp, published, vocabSha256)

    private fun adopt(staged: File, stamp: Stamp, published: File, sha: String) {
        val v = cache[Key(staged.absolutePath, stamp.size, stamp.mtime, sha)] ?: return
        if (v.reason != null || published.length() != stamp.size || published.lastModified() != stamp.mtime) return
        cache[keyOf(published, sha)] = v
    }

    /** The (size, mtime) a file had when it was looked at. */
    data class Stamp(val size: Long, val mtime: Long) { companion object { fun of(f: File) = Stamp(f.length(), f.lastModified()) } }

    companion object {
        /** The process-wide instance: importer, downloader, verification cache and session opening all share ONE verdict cache (one verified generation). */
        val shared: OnnxTextAssets by lazy { OnnxTextAssets() }

        /** The two published file names (the catalog entry `nomic-embed-text-onnx-v1.5` uses the same). */
        const val MODEL_FILE = "nomic-embed-text-v1.5.model_quantized.onnx"
        const val VOCAB_FILE = "nomic-embed-text-v1.5.vocab.txt"
        const val MODEL_BYTES = 137_296_292L
        const val MODEL_SHA256 = "b4342336debaea79de872370664b0aaeb67dea4605513d00ee236ea871a81f27"
        const val VOCAB_BYTES = 231_508L
        const val VOCAB_SHA256 = "07eced375cec144d27c900241f3e339478dec958f92fddbc551f295c992038a3"
    }
}
