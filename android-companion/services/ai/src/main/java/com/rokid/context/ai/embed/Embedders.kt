package com.rokid.context.ai.embed

import com.rokid.context.ai.Endpoint
import com.rokid.context.ai.EndpointKind
import com.rokid.context.ai.EndpointRepository
import com.rokid.context.ai.OfflineOnlyGuard
import com.rokid.context.ai.Role
import com.rokid.context.ai.RoleBindingRepository
import com.rokid.context.ai.UrlNormalizer
import com.rokid.context.ai.local.NomicBundle
import com.rokid.context.ai.local.NomicText
import com.rokid.context.ai.local.OnnxTextEngine
import com.rokid.context.ai.local.NomicVision
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.SpaceEmbedderProvider
import com.rokid.context.memory.db.EmbeddingSpaceEntity
import kotlinx.coroutines.sync.withLock

/** Turns the EMBED binding (or a stored space's config) into an [EndpointEmbedder]. */
class Embedders(
    private val endpoints: EndpointRepository,
    private val bindings: RoleBindingRepository,
    private val client: EmbeddingClient = EmbeddingClient(),
    /** Gaps G6: the phone's power, for the on-device (LLAMACPP_LOCAL) gate. */
    private val power: () -> PowerState = { PowerState.UNGATED },
    /** Model privacy, read at every call (a reader that throws counts as Offline only); AUTO by default for tests. */
    private val privacy: () -> com.rokid.context.core.net.ModelPrivacy = { com.rokid.context.core.net.ModelPrivacy.AUTO },
    /** D7a: vectors of texts already embedded; the process-wide one, which Delete all clears. */
    private val docVectors: DocVectorCache = DocVectorCache.shared,
    /** D7c: the current ACTIVE/STALE space row, the source of truth for which text engine the on-device Nomic space uses (null = no space yet). */
    private val currentSpace: suspend () -> EmbeddingSpaceEntity? = { null },
    /** D7c: the ONNX text engine (verified files). */
    private val textEngine: OnnxTextEngine = OnnxTextEngine.shared,
) : SpaceEmbedderProvider {
    /** D7a: the probe's vector width per (endpoint, model, revision, file stamp): a binding that already answered is not run through the model again on every worker run. */
    private val probedDims = java.util.concurrent.ConcurrentHashMap<EmbedIdentity, Int>()
    private val probeLock = kotlinx.coroutines.sync.Mutex()

    /** Whether the EMBED binding is the on-device model (no network, no probe): the reindex battery gate. */
    suspend fun bindingIsLocal(): Boolean {
        val b = bindings.get(Role.EMBED) ?: return false
        return endpoints.byId(b.endpointId)?.kind == EndpointKind.LLAMACPP_LOCAL
    }

    /** The EMBED binding as a full spec (one probe call for the dimension). null when unbound; network errors propagate. */
    suspend fun forBinding(): EndpointEmbedder? {
        val b = bindings.get(Role.EMBED) ?: return null
        val e = endpoints.byId(b.endpointId) ?: return null
        // Offline only FIRST: a remote endpoint is refused before its key is read from the vault (and before any probe).
        OfflineOnlyGuard.require(privacy, e)
        // Gaps G6: even the probe is an on-device model run.
        if (e.kind == EndpointKind.LLAMACPP_LOCAL && !LocalModelPower.bulkAllowed(power())) throw LocalModelPausedException()
        val key = endpoints.keyFor(e)
        val revision = client.revision(e, b.model) // a failed lookup is an error, never a silently different fingerprint
        val (doc, query) = PrefixRules.forModel(b.model)
        // The on-device Nomic bundle is stored at 256 after LayerNorm (NomicText); its native vectors are raw pooled 768.
        val nomic = e.kind == EndpointKind.LLAMACPP_LOCAL && NomicText.isNomic(b.model)
        // D7c: the text engine comes from the current space ROW (an absent key = llama); with no row for this endpoint and model it is ONNX when the verified pair exists, else llama.
        val engine = if (nomic) (engineFor(e, b.model) ?: return null).id else null // D7c: a NEW Nomic space needs the verified ONNX pair and the vision file; without them there is no usable binding yet (never a fresh llama index)
        if (engine != null) return EndpointEmbedder(onnxSpec(e, b.model, revision, doc, query), e, key, client, docCache = docVectors, textEngine = textEngine) // no probe: the width is the model's and the engine verifies its files itself
        val doDim = if (nomic) NomicText.TEXT_DIMS else 0
        // One identity (full spec fields + local file generation) for the probe memo; null (remote without revision, file missing) = probe afresh every time.
        val identity = EmbedIdentity.of(EmbeddingSpec(e.id, e.kind, e.baseUrl, e.apiVersion, b.model, revision, null, doDim, true, doc, query, MAX_INPUT_CHARS, imageDim = if (nomic) NomicVision.STORED_DIMS else null))
        suspend fun probe() = client.embed(e, b.model, key, listOf(query + Canaries.TEXTS[0]), normalize = !nomic).single().size
        val width = if (identity == null) probe() else probedDims[identity] ?: probeLock.withLock { probedDims[identity] ?: probe().also { probedDims[identity] = it } }
        val spec = EmbeddingSpec(e.id, e.kind, e.baseUrl, e.apiVersion, b.model, revision, null, if (nomic) NomicText.TEXT_DIMS else width, true, doc, query, MAX_INPUT_CHARS, imageDim = if (nomic) NomicVision.STORED_DIMS else null)
        return EndpointEmbedder(spec, e, key, client, docCache = docVectors, textEngine = textEngine)
    }

    private class Engine(val id: String?)

    /** The engine of the current space ROW (an absent key = llama, kept for existing legacy rows); for a NEW space ONNX when the verified pair and the vision file exist, else null = refuse (owner-visible: a fresh Nomic index waits for the ONNX files). */
    private suspend fun engineFor(e: Endpoint, model: String): Engine? {
        val row = currentSpace()?.let { EmbeddingSpec.fromConfig(it.configJson) }?.takeIf { it.endpointId == e.id && it.model == model }
        if (row != null) return Engine(row.textEngine)
        return if (textEngine.pairVerified(NomicBundle.textOnnxPath(e.baseUrl).path) && NomicBundle.visionPath(e.baseUrl).isFile) Engine(NomicBundle.ONNX_ENGINE) else null
    }

    private fun onnxSpec(e: Endpoint, model: String, revision: String?, doc: String, query: String) =
        EmbeddingSpec(e.id, e.kind, NomicBundle.textOnnxPath(e.baseUrl).path, e.apiVersion, model, revision, null, NomicText.TEXT_DIMS, true, doc, query, MAX_INPUT_CHARS, imageDim = NomicVision.STORED_DIMS, textEngine = NomicBundle.ONNX_ENGINE)

    /**
     * D7c: the ONNX engine's embedder for the bound on-device Nomic endpoint, whatever the current space row says (the respec's target); null when EMBED is not bound to
     * the on-device Nomic bundle. Never probes and never reads the files: the caller verifies them.
     */
    suspend fun onnxTarget(): EndpointEmbedder? {
        val b = bindings.get(Role.EMBED) ?: return null
        val e = endpoints.byId(b.endpointId) ?: return null
        if (e.kind != EndpointKind.LLAMACPP_LOCAL || !NomicText.isNomic(b.model)) return null
        OfflineOnlyGuard.require(privacy, e)
        val (doc, query) = PrefixRules.forModel(b.model)
        return EndpointEmbedder(onnxSpec(e, b.model, client.revision(e, b.model), doc, query), e, endpoints.keyFor(e), client, docCache = docVectors, textEngine = textEngine)
    }

    /** [e] as bulk work may use it: gated by battery when it is the on-device model (Gaps G6). */
    fun gated(e: EndpointEmbedder): Embedder = if (e.spec.kind == EndpointKind.LLAMACPP_LOCAL) PowerGatedEmbedder(e, power) else e

    /**
     * Serves the space only while the endpoint still points where the space was built (same kind, same normalised
     * address): after a move this returns null, so retrieval falls back to lexical and no text reaches the old host.
     * null too if the endpoint is gone.
     */
    override suspend fun forSpace(space: EmbeddingSpaceEntity): Embedder? {
        val spec = EmbeddingSpec.fromConfig(space.configJson) ?: return null
        val e = endpoints.byId(spec.endpointId) ?: return null
        if (!sameTarget(e.kind, e.baseUrl, spec.kind, spec.baseUrl) && !onnxTarget(e, spec)) return null
        // Offline only FIRST: a refused (remote) endpoint is unavailable like a moved one (lexical fallback), and its key is never read.
        if (runCatching { OfflineOnlyGuard.require(privacy, e) }.isFailure) return null
        return gated(EndpointEmbedder(spec, e.copy(apiVersion = spec.apiVersion), endpoints.keyFor(e), client, docCache = docVectors))
    }

    /** D7c: the ONNX pair of [space]'s engine verifies right now (spaces of other engines have no files to lose). */
    suspend fun engineVerified(space: EmbeddingSpaceEntity): Boolean {
        val spec = EmbeddingSpec.fromConfig(space.configJson) ?: return true
        return if (spec.textEngine == NomicBundle.ONNX_ENGINE) textEngine.pairVerified(spec.baseUrl) else true
    }

    private companion object {
        const val MAX_INPUT_CHARS = 2_000
        fun norm(url: String, kind: EndpointKind) = UrlNormalizer.normalize(url, kind).getOrNull() ?: url.trim().trimEnd('/')
        fun sameTarget(k1: EndpointKind, u1: String, k2: EndpointKind, u2: String) = k1 == k2 && norm(u1, k1) == norm(u2, k2)

        /** D7c: an ONNX-engine spec points at the ONNX file beside the endpoint's GGUF anchor (an older build compares the two strings literally and so refuses it: s62 never queries ONNX vectors with llama). */
        fun onnxTarget(e: com.rokid.context.ai.Endpoint, spec: EmbeddingSpec) =
            spec.textEngine == NomicBundle.ONNX_ENGINE && e.kind == EndpointKind.LLAMACPP_LOCAL && spec.kind == e.kind && norm(spec.baseUrl, spec.kind) == norm(NomicBundle.textOnnxPath(e.baseUrl).path, e.kind)
    }
}
