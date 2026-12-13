package com.rokid.context.memory.retrieval

import com.rokid.context.core.log.PcLog
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.SpaceEmbedderProvider
import com.rokid.context.memory.SpaceFlags
import com.rokid.context.memory.db.SpaceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** spec §4.6 `SemanticRetriever`: embeds the query with the ACTIVE space's own config; never reads BUILDING vectors. */
class SemanticRetriever(
    private val spaces: EmbeddingSpaces,
    private val index: VectorIndex,
    private val embedders: SpaceEmbedderProvider,
) {
    /**
     * Codex r9 P2-6: whether an EMBED binding exists (no index + no binding = [SemanticOff.NO_MODEL]; no index + a binding = [SemanticOff.NO_INDEX]).
     * A property, not a constructor parameter, so callers that pass [embedders] as a trailing lambda keep compiling. Default: bound.
     */
    var embedBound: suspend () -> Boolean = { true }

    /**
     * null = unavailable, so callers use lexical (R-51): no ACTIVE space, no embedder, a vault/Keystore failure, a
     * failed or wrong-size or unusable (zero / non-finite) query vector, or an index failure. Cancellation propagates.
     */
    suspend fun search(query: String, limit: Int, minConfidence: Double = 0.0, notAfterMs: Long? = null): List<Hit>? =
        searchOrOff(query, limit, minConfidence, notAfterMs).hits

    /** As [search], with the reason when it is unavailable (2026-11-08 quality fix: the reason is shown, never a silent degrade). */
    suspend fun searchOrOff(query: String, limit: Int, minConfidence: Double = 0.0, notAfterMs: Long? = null, window: EventWindow? = null): SemanticSearch = try {
        val current = spaces.current()
        val space = current?.takeIf { it.state == SpaceState.ACTIVE }
        // D7c: while the text vectors are rebuilt ALL semantic search is off (one flag, no partial or flaky results); the caller serves keyword results.
        if (current != null && SpaceFlags.reembedding(current.configJson)) {
            SemanticSearch(null, SemanticOff.INDEX_REEMBEDDING)
        } else if (space == null) {
            SemanticSearch(null, when {
                current?.state == SpaceState.BUILDING || spaces.building() != null -> SemanticOff.INDEX_BUILDING // a first build or a rebuild
                current == null -> if (embedBound()) SemanticOff.NO_INDEX else SemanticOff.NO_MODEL
                else -> SemanticOff.INDEX_STALE
            })
        } else {
            // forSpace reads the endpoint key from the vault (Keystore decryption): IO, never the caller's thread.
            val embedder = withContext(Dispatchers.IO) { embedders.forSpace(space) }
            if (embedder == null) SemanticSearch(null, SemanticOff.MODEL_CHANGED)
            else {
                val q = embedder.embedQuery(query)
                // Codex P2 "gate live callers": the embedder was captured BEFORE a respec commit may have swapped the engine and emptied the text vectors; the query must not scan the new rows.
                if (!stillServes(space)) SemanticSearch(null, reasonNow())
                else if (q.size != space.dim || !VectorMath.usable(q)) SemanticSearch(null, SemanticOff.QUERY_FAILED)
                else {
                    val hits = when {
                        window != null -> index.searchWindow(space.id, q, limit, minConfidence, notAfterMs, window)
                        notAfterMs == null -> index.search(space.id, q, limit, minConfidence)
                        else -> index.searchUntil(space.id, q, limit, minConfidence, notAfterMs)
                    }
                    if (stillServes(space)) SemanticSearch(hits, null, space.id) else SemanticSearch(null, reasonNow()) // a respec that committed during the scan publishes nothing
                }
            }
        }
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        PcLog.i(TAG, "semantic search unavailable (${e.javaClass.simpleName}); using lexical")
        SemanticSearch(null, SemanticOff.QUERY_FAILED)
    }

    /** D7c: [space] is still the ACTIVE row, with the same fingerprint, and not being re-embedded (revalidated after inference and before results are published). */
    private suspend fun stillServes(space: com.rokid.context.memory.db.EmbeddingSpaceEntity): Boolean {
        val now = spaces.current() ?: return false
        return now.id == space.id && now.fingerprint == space.fingerprint && now.state == SpaceState.ACTIVE && !SpaceFlags.reembedding(now.configJson)
    }

    private suspend fun reasonNow(): SemanticOff = if (spaces.searchSuspended()) SemanticOff.INDEX_REEMBEDDING else SemanticOff.MODEL_CHANGED

    /** Which of [ids] have a vector in [spaceId] (R4); null = unknown or a failure, so the caller keeps today's scoring. Cancellation propagates. */
    suspend fun embeddedAmong(spaceId: String, ids: Collection<String>): Set<String>? = try {
        if (ids.isEmpty()) emptySet() else if (spaces.searchSuspended()) null else index.embeddedAmong(spaceId, ids)
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        PcLog.i(TAG, "embedded-id lookup failed (${e.javaClass.simpleName})")
        null
    }

    private companion object { const val TAG = "SemanticRetriever" }
}

/** [hits] null = unavailable, and then [off] says why. */
data class SemanticSearch(val hits: List<Hit>?, val off: SemanticOff?, val spaceId: String? = null)

/**
 * Why semantic search could not run (fixed words only: no exception text, no endpoint names). [text] is what the user reads after
 * "Semantic search is off: ".
 */
enum class SemanticOff(val text: String) {
    /** No Embeddings model is bound (and so no index was ever built): the next step is to set one up. */
    NO_MODEL("no Embeddings model is set. Download Nomic Embed in Settings > AI > On-device models and use it for Embeddings, or bind an embeddings endpoint in Settings > Model endpoints > Embeddings"),
    /** An Embeddings model is bound but no index exists yet: the first build has not run, or its first probe of the model failed (codex r9 P2-6). */
    NO_INDEX("the search index is not built yet. It builds in the background (on-device: only while charging or above the battery level set in Settings > Capture); if it never appears, test the Embeddings endpoint in Settings > Model endpoints > Embeddings"),
    INDEX_BUILDING("the search index is still being built (on-device: only while charging or above the battery level set in Settings > Capture)"),
    INDEX_STALE("the search index needs a rebuild (Settings > Retrieval > Rebuild)"),
    MODEL_CHANGED("the Embeddings endpoint changed since the index was built; it rebuilds in the background"),
    QUERY_FAILED("the Embeddings model or the search index failed for this question"),
    /** D7c: the text vectors are being rebuilt after the text engine change; ALL semantic search (text, photos, places, watches) is off until it finishes. */
    INDEX_REEMBEDDING("the search index is being rebuilt after the text engine change (on the charger); keyword search is used meanwhile"),
}
