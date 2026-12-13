package com.rokid.context.orchestration

import android.content.Context
import com.rokid.context.ai.AiGraph
import com.rokid.context.ai.embed.Canaries
import com.rokid.context.ai.embed.EmbeddingSpec
import com.rokid.context.ai.local.NomicBundle
import com.rokid.context.ai.local.NomicVision
import com.rokid.context.ai.local.TextEngineFiles
import com.rokid.context.core.log.PcLog
import com.rokid.context.data.models.LocalModelStore
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.IndexTransitions
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.RespecOutcome
import com.rokid.context.memory.db.SpaceState
import kotlin.coroutines.cancellation.CancellationException

/** The ONNX text engine as the respec's target: what the new space row will say. [configJson] is the identity config (the durable `reembedding` flag is added by the transaction). */
class RespecTarget(val embedder: Embedder, val configJson: String, val endpointId: String, val model: String, val imageDims: Int)

enum class RespecStatus {
    DONE,
    /** The ONNX pair is missing or does not verify. */
    FILES_MISSING,
    /** No Nomic on-device embedding binding, or no space to respecify. */
    NOT_APPLICABLE,
    /** The stored fingerprint already is the ONNX one. */
    ALREADY_DONE,
    /** A BUILDING space exists: it finishes (or is discarded) first. */
    BUILDING,
    /** The row changed between the check and the transaction (compare-and-set): nothing was changed. */
    CHANGED,
    /** The target fingerprint belongs to a live space: refused, nothing was changed. */
    TARGET_OWNED,
}

/** What the post-commit steps get: the old and the new fingerprint of the respecified space. */
class RespecDone(val spaceId: String, val oldFingerprint: String, val newFingerprint: String)

/**
 * D7c C5: the ONE-TIME in-place switch of the existing Nomic space to the ONNX text engine (DESIGN-D7C section 4).
 *
 * Under the process-wide [IndexTransitions] lock (shared with every `IndexMaintenance.run`): import and verify the pair, check the preconditions (a serving Nomic space of the bound endpoint and model, no BUILDING row,
 * a different fingerprint), compute the new canaries OUTSIDE the transaction (3 texts through ONNX, uncached), then ONE Room transaction ([EmbeddingSpaces.respec]): compare-and-set, space row (fingerprint, config with the durable
 * `reembedding` flag, canaries), delete of that space's TEXT vectors, scene-centroid re-key. Image vectors (`frame_vector`) are not touched. After the commit [afterCommit] re-keys the place photo vectors (separate DB;
 * idempotent, repeated by every place worker start), clears fingerprint-keyed caches and wakes the backfill; a failure there never undoes the commit.
 */
class TextEngineRespec(
    private val spaces: EmbeddingSpaces,
    private val files: TextEngineFiles,
    private val target: suspend () -> RespecTarget?,
    private val afterCommit: suspend (RespecDone) -> Unit,
) {
    suspend fun run(): RespecStatus = IndexTransitions.withLock {
        files.importIncoming()
        if (files.verified() == null) return@withLock RespecStatus.FILES_MISSING
        val cur = spaces.current()?.takeIf { it.state == SpaceState.ACTIVE || it.state == SpaceState.STALE } ?: return@withLock RespecStatus.NOT_APPLICABLE
        val t = target() ?: return@withLock RespecStatus.NOT_APPLICABLE
        val spec = EmbeddingSpec.fromConfig(cur.configJson) ?: return@withLock RespecStatus.NOT_APPLICABLE
        if (spec.endpointId != t.endpointId || spec.model != t.model) return@withLock RespecStatus.NOT_APPLICABLE
        if (cur.fingerprint == t.embedder.fingerprint) return@withLock RespecStatus.ALREADY_DONE
        if (spaces.building() != null) return@withLock RespecStatus.BUILDING
        val canaries = t.embedder.embedDocumentsUncached(Canaries.TEXTS) // outside the transaction: the only slow step
        when (spaces.respec(cur.id, cur.fingerprint, t.embedder.fingerprint, t.configJson, Canaries.encode(canaries), t.imageDims)) {
            RespecOutcome.CHANGED -> RespecStatus.CHANGED
            RespecOutcome.BUILDING_EXISTS -> RespecStatus.BUILDING
            RespecOutcome.TARGET_OWNED -> RespecStatus.TARGET_OWNED
            RespecOutcome.DONE -> {
                PcLog.milestone(TAG, "text engine respec committed: text vectors deleted, re-embedding starts")
                try { afterCommit(RespecDone(cur.id, cur.fingerprint, t.embedder.fingerprint)) } catch (c: CancellationException) { throw c } catch (_: Exception) { PcLog.w(TAG, "post-commit steps incomplete; the next worker run repairs them") }
                RespecStatus.DONE
            }
        }
    }

    companion object {
        private const val TAG = "TextEngineRespec"

        /** The production wiring: the real files, graph and post-commit steps. */
        fun forApp(context: Context): TextEngineRespec {
            val app = context.applicationContext
            val memory = MemoryGraph.get(app)
            return TextEngineRespec(memory.spaces, TextEngineFiles(LocalModelStore.modelsDir(app)), { onnxTarget(app) }) { done ->
                // each step on its own: the commit stands whatever fails here (the place re-key repeats at every place worker start)
                runCatching { com.rokid.context.work.frames.place.PlaceRefPhotos.rekey(app, com.rokid.context.work.frames.place.PlaceGraph.readyPack(app)) }
                runCatching { com.rokid.context.ai.embed.DocVectorCache.shared.clear() }
                runCatching { com.rokid.context.work.frames.place.ShadowCaches.clearAll() } // pin/pack vectors; the watch vectors are keyed by fingerprint and rebuild by themselves
                runCatching { val clock = PrefsIndexClock(app); clock.recordDiscard(null); clock.markCanary(System.currentTimeMillis()) }
                runCatching { EmbeddingWorker.enqueue(app) }
            }
        }

        suspend fun onnxTarget(app: Context): RespecTarget? {
            val e = AiGraph.get(app).embedders.onnxTarget() ?: return null
            return RespecTarget(e, e.spec.configJson(), e.spec.endpointId, e.spec.model, e.spec.imageDim ?: NomicVision.STORED_DIMS)
        }
    }
}
