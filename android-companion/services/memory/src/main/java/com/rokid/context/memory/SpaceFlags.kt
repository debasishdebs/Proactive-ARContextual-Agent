package com.rokid.context.memory

import org.json.JSONObject

/**
 * Non-identity flags in `embedding_space.configJson` (D7c). `"reembedding": true` is DURABLE (it lives in the same row as the fingerprint, so one transaction sets both): while it is set the space's text
 * vectors are being rebuilt and semantic search is suspended. Parsers of the identity ignore unknown keys, so the flag never changes a fingerprint.
 */
object SpaceFlags {
    const val REEMBEDDING = "reembedding"

    fun reembedding(configJson: String): Boolean = runCatching { JSONObject(configJson).optBoolean(REEMBEDDING, false) }.getOrDefault(false)

    fun withReembedding(configJson: String, on: Boolean): String = JSONObject(configJson).also { if (on) it.put(REEMBEDDING, true) else it.remove(REEMBEDDING) }.toString()
}
