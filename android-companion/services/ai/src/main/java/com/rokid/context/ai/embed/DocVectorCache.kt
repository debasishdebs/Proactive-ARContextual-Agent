package com.rokid.context.ai.embed

import com.rokid.context.ai.EndpointKind
import java.io.File
import java.security.MessageDigest

/** The on-device model file as it is right now: replacing it (same path, other size or time) is a new generation. */
data class LocalArtifact(val path: String, val size: Long, val modifiedAt: Long) {
    companion object {
        fun of(kind: EndpointKind, baseUrl: String): LocalArtifact? =
            if (kind != EndpointKind.LLAMACPP_LOCAL) null else File(baseUrl).takeIf { it.isFile }?.let { LocalArtifact(baseUrl, it.length(), it.lastModified()) }
    }
}

/**
 * ONE identity for "the same embedding computation", shared by the probe memo and the document cache: the full [EmbeddingSpec] fields plus the local artifact generation.
 * [of] is null (nothing may be remembered) for a remote binding without a revision, and for a local model whose file is not there.
 */
data class EmbedIdentity(val spec: EmbeddingSpec, val artifact: LocalArtifact?, /** D7c: the verified ONNX pair generation (path, size, mtime, digest of BOTH files); null for every other engine. */ val pair: String? = null) {
    companion object {
        /** The identity of an ONNX-engine space: only ever built from a pair that was just verified, so no vector is cached or served for files that were not. */
        fun ofVerified(spec: EmbeddingSpec, pair: String): EmbedIdentity? =
            LocalArtifact.of(spec.kind, spec.baseUrl)?.let { EmbedIdentity(spec, it, pair) }

        fun of(spec: EmbeddingSpec): EmbedIdentity? {
            if (spec.textEngine != null) return null // an engine with its own verified files has no identity without the verification ([ofVerified])
            if (spec.kind == EndpointKind.LLAMACPP_LOCAL) return LocalArtifact.of(spec.kind, spec.baseUrl)?.let { EmbedIdentity(spec, it) }
            return if (spec.revision == null) null else EmbedIdentity(spec, null)
        }
    }
}

/**
 * Process-wide memory of recent document vectors: the same text for the same [EmbedIdentity] is embedded at most once while it stays here.
 * Keys hold a SHA-256 of the text, never the text; values are copied on the way in and out. Never used for canaries.
 * [clear] (Delete all) empties it and advances the generation under the same lock, so a [put] from a call that started before it is refused.
 */
class DocVectorCache(private val max: Int = 512) {
    private data class Key(val id: EmbedIdentity, val textHash: String)

    private val map = object : LinkedHashMap<Key, FloatArray>(64, 0.75f, true) { override fun removeEldestEntry(e: MutableMap.MutableEntry<Key, FloatArray>?) = size > max }
    private var generation = 0L

    fun generation(): Long = synchronized(map) { generation }

    fun clear() { synchronized(map) { map.clear(); generation++ } }

    fun key(id: EmbedIdentity, text: String): Any = Key(id, MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) })

    fun get(key: Any): FloatArray? = synchronized(map) { map[key as Key]?.copyOf() }

    /** False (nothing stored) when [gen] is no longer the current generation. */
    fun put(key: Any, v: FloatArray, gen: Long): Boolean = synchronized(map) { if (gen != generation) false else { map[key as Key] = v.copyOf(); true } }

    companion object { val shared = DocVectorCache() }
}
