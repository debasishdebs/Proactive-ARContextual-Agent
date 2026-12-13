package com.rokid.context.work.frames.place

import android.content.Context
import com.rokid.context.ai.AiGraph
import com.rokid.context.ai.contract.PlaceMatchOutput
import com.rokid.context.ai.contract.PromptKey
import com.rokid.context.ai.run.RoleCall
import com.rokid.context.core.log.PcLog
import com.rokid.context.data.runtime.AppConfigStore
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.model.CallClass
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.orchestration.PipelineRecords
import com.rokid.context.prompt.PromptComposer
import com.rokid.context.prompt.PromptVars
import com.rokid.context.work.frames.FramePhotos
import com.rokid.context.work.frames.KeyframeGraph
import com.rokid.context.memory.db.FrameSourceEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ReviewState
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import com.rokid.context.memory.place.PlaceEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.rokid.context.memory.place.ZoneFence
import com.rokid.context.memory.place.ZoneTicket
import com.rokid.context.memory.place.currentZoneTicket
import com.rokid.context.orchestration.forget.DeveloperFlags
import java.util.Locale

/** Room behind [PlaceFrameStore]. The capture time is `frame_meta.capturedAtMs ?: frame.ts`, never the receive time. */
class RoomPlaceFrameStore(private val db: () -> com.rokid.context.memory.db.ContextDatabase) : PlaceFrameStore {
    override suspend fun newestDwell(sinceReceivedMs: Long): PlaceFrame? {
        val m = db().frameMetaDao().newestDwell(sinceReceivedMs) ?: return null
        val cap = m.capturedAtMs ?: db().frameDao().byIds(listOf(m.frameId)).firstOrNull()?.ts?.takeIf { it > 0 }
        return PlaceFrame(m.frameId, cap, m.motion, m.sessionId)
    }

    override suspend fun movedSince(sinceReceivedMs: Long): Boolean = db().frameMetaDao().movedSince(sinceReceivedMs)

    override suspend fun tombstoned(frameId: String): Boolean = com.rokid.context.provenance.ProvenanceGate(db()).goneFrames(setOf(frameId), requirePresent = false).isNotEmpty()
}

/**
 * The photo liveness the router asks inside its upload permit (after the permit wait, in the upload slot, before every attempt including retries): while a pause zone is active,
 * approaching or unreadable, or the attempt's fence closed, the photo counts as gone, so the call is dropped with nothing sent. The inner check suspends (Room reads), so the fence is asked
 * AGAIN after it: the answer is "live" only if it still holds when the reads are done.
 */
internal class ZoneFencedLiveness(
    private val inner: com.rokid.context.model.PhotoLiveness, private val zoneBlocked: suspend () -> Boolean, private val ticket: ZoneTicket? = null,
) : com.rokid.context.model.PhotoLiveness by inner {
    override suspend fun gone(ids: Set<String>): com.rokid.context.model.GonePhotos {
        val all = com.rokid.context.model.GonePhotos(ids)
        if (ticket?.isOpen() == false || zoneBlocked()) return all
        val g = inner.gone(ids)
        return if (ticket?.isOpen() == false || zoneBlocked()) all else g
    }
}

/**
 * The ONE loaded photo of the attempt in flight, handed to both the model call and the shadow (no second read, no second copy in memory). The first caller loads it IN ITS OWN coroutine (so a fence or close
 * that cancels that caller cancels the read; the other caller then loads it itself), the second waits on the mutex and reuses it. Any failure to load, an Error such as an out-of-memory included, is "no photo"
 * (null, remembered for the frame so it is not retried within the attempt), never a hang. [clear] when the attempt ends; a load that finishes after [clear] is not kept.
 */
internal class SharedPhoto(private val load: suspend (String) -> com.rokid.context.orchestration.ExtractPhoto?) {
    private val mutex = kotlinx.coroutines.sync.Mutex()
    @Volatile private var frameId: String? = null
    @Volatile private var photo: com.rokid.context.orchestration.ExtractPhoto? = null
    @Volatile private var epoch = 0L
    /** Guards the check-and-set of the state against [clear]: a clear can never land between "epoch unchanged" and the store, so a photo is not left held after it. */
    private val state = Any()

    suspend fun get(id: String): com.rokid.context.orchestration.ExtractPhoto? = mutex.withLock {
        synchronized(state) { if (frameId == id) return@withLock photo }
        val e = synchronized(state) { epoch }
        val p = try { load(id) } catch (c: CancellationException) { throw c } catch (_: Throwable) { null }
        synchronized(state) { if (e == epoch) { frameId = id; photo = p } }
        p
    }

    fun clear() { synchronized(state) { epoch++; frameId = null; photo = null } }
}

/** The production wiring of [PlaceSampler]: the pack, the PLACE_MATCH call and the place memory. */
object PlaceSamplers {
    internal val flight = PlaceFlight()

    /** [fix] is the phone's fresh foreground fix; [zoneBlocked] is true while a pause zone is active, approaching or unreadable. */
    fun create(
        app: Context, scope: CoroutineScope, fix: suspend () -> PlaceFix?, zoneBlocked: suspend () -> Boolean, zones: suspend () -> List<com.rokid.context.core.model.zone.PauseZone>?, onCard: (PlaceCard) -> Unit,
        fence: ZoneFence = PlaceGraph.fence,
        /** V2b: the on-device captioner (the phone module owns the native engine); null = no offline tier in this build. */
        offlineCaptioner: (() -> com.rokid.context.core.model.vision.OfflineCaptioner)? = null,
        /** V2b: the captioner model files are downloaded (both files, exact size). */
        offlineModelReady: () -> Boolean = { false },
        /** WP-E: the typed fix request (the same call as [fix], with the access refusal) and the per-attempt access report; defaults keep the older callers unchanged. */
        fixTyped: (suspend () -> PlaceFixResult)? = null,
        onFixAccess: (noFgType: Boolean) -> Unit = {},
    ): PlaceSampler {
        val keyframes = KeyframeGraph.get(app)
        clearTierPhoto(app.cacheDir)
        val share = SharedPhoto { id -> FramePhotos.load(app, listOf(id)).photos.singleOrNull() } // ONE loaded photo for the model call and the shadow
        val shadowOf by lazy { shadowCompareFor(app, zoneBlocked, share::get) }
        val layer1 by lazy { photoLayerFor(app, zoneBlocked, share::get) } // Layer 1 of the layered confirmation: ON by default (Developer switch placeL1Photo, the kill switch)
        val tier = offlineCaptioner?.let { cap -> offlineTierFor(app, cap, offlineModelReady) }
        return PlaceSampler(
            scope = scope, store = RoomPlaceFrameStore { MemoryGraph.get(app).db }, fix = fix, fixTyped = fixTyped, onFixAccess = onFixAccess,
            candidates = { lat, lon, up ->
                // Roaming data saver: on a costly network a stored seeded or partial cell is used as it is, and a cell fetch (a text request) happens only when text is allowed there.
                val costly = keyframes.dataGate.costlyNow()
                val fetchOk = up && keyframes.dataGate.decide(com.rokid.context.core.net.DataKind.SMALL).allowed
                withContext(Dispatchers.IO) { PlaceGraph.readyPack(app).candidates(lat, lon, fetchOk, costly) }
            },
            match = { id, lines -> matchCall(app, id, lines, zoneBlocked, currentZoneTicket(), share::get) },
            saveMemory = { PlaceMemory.save(app, it, pending = true) }, reveal = { id, gen -> PlaceMemory.reveal(app, id, gen).also { if (it) com.rokid.context.orchestration.proactive.ProactiveTrigger.onPlaceArrival(app) } }, onRollbackFailed = { PlaceRecovery.ensure(app) }, onCard = onCard, clock = System::currentTimeMillis,
            elapsed = android.os.SystemClock::elapsedRealtime, cards = PlaceGraph.port, deleteMemory = { PlaceMemory.delete(app, it) },
            enabled = { PlaceGuideSettings.of(app).enabled }, zoneBlocked = zoneBlocked, networkUp = keyframes::networkUp, backend = { PlaceResolvers.choose(app) },
            admit = keyframes::admitPlaceCall, admitWhy = keyframes::admitPlaceWhy, photoAllowed = keyframes::dataSaverAllowsPhoto, pipelineOn = { AppConfigStore.isPipelineEnabled(app) },
            generation = { MemoryWipe.generation.get() }, flight = flight, zones = zones, fence = fence, ledger = PlaceMemory.ledger(app),
            log = { PcLog.i(TAG, it) }, // literal text and an outcome name only
            // LAZY: with the flag off the shadow, its caches and the reference-vector cache are never allocated (the lambda is only reached behind shadowEnabled()).
            shadow = { id, hits, live -> shadowOf.score(id, hits, live) }, // Nomic, plus SigLIP 2 beside it only behind its own Developer flag (default OFF)
            shadowEnabled = { com.rokid.context.orchestration.forget.DeveloperFlags.placeShadowScore(app).also { on -> if (!on) ShadowCaches.clearShadow() } }, // the flag going OFF empties the SHADOW's in-memory vectors at the next attempt (the setter does it at once); Layer 1's reference vectors are kept (their own switch)
            onAttemptEnd = share::clear,
            history = { e -> PlaceGraph.history(app).add(e) }, historyOn = { DeveloperFlags.placeCardHistory(app) }, historyAuthority = { PlaceGraph.history(app).capture() },
            seedRecent = { since -> PlaceGraph.existingHistory(app)?.seedRecent(since)?.map { PlaceSeed(it.placeId, it.at, it.kind, it.members?.split(',')?.filter { m -> m.isNotEmpty() }.orEmpty(), it.delivery) }.orEmpty() },
            pinFirstOn = { DeveloperFlags.placePinFirst(app) }, fixReuseOn = { DeveloperFlags.placeFixReuse(app) },
            dedupeV2On = { DeveloperFlags.placeDedupeV2(app) }, retryOn = { DeveloperFlags.placeRetryOnPin(app) },
            offlineGuess = tier?.let { t -> { id, hits -> offlineGuessOf(app, t, id, hits, zoneBlocked, share::get) } },
            photoLayer = { id, hits, live -> layer1.score(id, hits, live) },
            matchPlaces = { id, places -> matchPlacesCall(app, id, places, zoneBlocked, currentZoneTicket(), share::get) },
            refPlaceIds = { places -> PlaceL2Refs.placesWithRefs(app, places) },
            policy = { PlaceGuideSettings.of(app).policy(l1 = DeveloperFlags.placeL1Photo(app), l2 = DeveloperFlags.placeL2Vision(app)) },
            offlineAvailable = { tier?.isEnabled() == true },
        )
    }

    /**
     * Layer 1 (design 2026-11-27): the dwell photo against the reference vectors of the candidates. ONE [PinReferenceVectors] (in memory, registered as a KEPT cache so every deletion path empties it, the shadow flag does not),
     * the centroid reader of the centroid shadow as the OWN_CENTROID source, the stored frame vectors for the other frames of the glance. Settings and Developer switches are read per attempt.
     */
    internal fun photoLayerFor(app: Context, zoneBlocked: suspend () -> Boolean, photoOf: suspend (String) -> com.rokid.context.orchestration.ExtractPhoto?): PhotoLayer {
        val db = { MemoryGraph.get(app).db }
        val gate = { com.rokid.context.provenance.ProvenanceGate(db()) }
        val spaces by lazy { com.rokid.context.work.frames.scene.SpaceImageSpaces(MemoryGraph.get(app).spaces, AiGraph.get(app).embedders) }
        val pinMoments = { PlaceGraph.pins(app).pins().mapNotNull { p -> p.momentId?.let { p.id to it } }.toMap() }
        val refs = PinReferenceVectors(
            pinMoments = pinMoments,
            momentFrame = { momentId -> db().momentDao().photoFrameOf(momentId)?.id?.takeIf { gate().goneFrames(setOf(it), requirePresent = false).isEmpty() } },
            photo = { id -> FramePhotos.load(app, listOf(id)).photos.singleOrNull()?.let { android.util.Base64.decode(it.image.base64Data, android.util.Base64.DEFAULT) } },
            mayEmbed = { KeyframeGraph.get(app).power.mayRunBackground(com.rokid.context.work.budget.BackgroundWork.IMAGE_VECTORS) },
            zoneBlocked = zoneBlocked, generation = { MemoryWipe.generation.get() }, scope = refScope, elapsed = android.os.SystemClock::elapsedRealtime,
        )
        ShadowCaches.registerKept(ShadowCaches.DERIVED_ITEMS[0], refs::clear)
        val centroids = PinSceneCentroids(db(), pinMoments)
        // The layer speaks in space FINGERPRINTS (centroids, place_image); frame_vector rows are keyed by the space row id.
        suspend fun frameSpace(fingerprint: String): String = frameSpaceId(spaces.targets(), fingerprint)
        return PhotoLayer(
            embedder = { spaces.targets().firstOrNull { it.active }?.let { ImageSpaceTargetImageText(it) } },
            photo = { id ->
                if (zoneBlocked() || gate().goneFrames(setOf(id), requirePresent = false).isNotEmpty()) null
                else photoOf(id)?.let { android.util.Base64.decode(it.image.base64Data, android.util.Base64.DEFAULT) }
            },
            ownRefs = refs::vectorsForAll, refsStillValid = refs::stillValid,
            centroids = { space, ids -> centroids.read(space, ids).byPin },
            storedVector = { id, space -> db().frameVectorDao().get(id, frameSpace(space))?.let { runCatching { com.rokid.context.memory.retrieval.VectorCodec.decode(it.blob) }.getOrNull() } },
            webRefs = { space, ids -> PlaceGraph.pack(app).imageVectorsFor(ids, space) },
            glanceRefs = { space, ids ->
                PlaceGraph.history(app).refFrames(ids).mapValues { (_, frames) ->
                    frames.filter { gate().goneFrames(setOf(it), requirePresent = false).isEmpty() }
                        .mapNotNull { f -> db().frameVectorDao().get(f, frameSpace(space))?.let { runCatching { com.rokid.context.memory.retrieval.VectorCodec.decode(it.blob) }.getOrNull() } }
                }
            },
            glance = { id, space, windowMs -> glanceOf(db(), gate(), id, frameSpace(space), windowMs) },
            config = { PlaceGuideSettings.of(app).photoMatch },
            multiFrame = { if (!DeveloperFlags.placeMultiFrame(app)) null else com.rokid.context.memory.retrieval.MultiFrameConfig(mode = if (PlaceGuideSettings.of(app).bestOfK) com.rokid.context.memory.retrieval.QueryMode.BEST_OF_K else com.rokid.context.memory.retrieval.QueryMode.MEAN) },
            mayEmbed = { KeyframeGraph.get(app).power.mayRunBackground(com.rokid.context.work.budget.BackgroundWork.IMAGE_VECTORS) },
            scope = refScope,
        )
    }

    /** frame_vector is keyed by the embedding-space row id; the photo layer knows the fingerprint. Unknown fingerprint: kept as is (finds nothing, never a wrong space). */
    internal fun frameSpaceId(targets: List<com.rokid.context.work.frames.scene.ImageSpaceTarget>, fingerprint: String): String =
        targets.firstOrNull { it.fingerprint == fingerprint }?.spaceId ?: fingerprint

    /** The recent frames of the dwell frame's glasses session that already have a vector in [space] (no extra embed), and whether the glasses moved meanwhile. Forgotten frames are never used. */
    internal suspend fun glanceOf(db: com.rokid.context.memory.db.ContextDatabase, gate: com.rokid.context.provenance.ProvenanceGate, frameId: String, space: String, windowMs: Long): Glance? {
        val meta = db.frameMetaDao().byIds(listOf(frameId)).firstOrNull() ?: return null
        val session = meta.sessionId ?: return null
        val at = meta.capturedAtMs ?: db.frameDao().byIds(listOf(frameId)).firstOrNull()?.ts?.takeIf { it > 0 } ?: return null
        val vecs = db.frameVectorDao().window(space, at - windowMs, at).filter { it.frameId != frameId }
        if (vecs.isEmpty()) return Glance(at, emptyList(), db.frameMetaDao().movedSince(meta.createdAt - windowMs))
        val ids = vecs.map { it.frameId }
        val sameSession = db.frameMetaDao().byIds(ids).filter { it.sessionId == session }.map { it.frameId }.toSet()
        val ts = db.frameDao().byIds(ids).associate { it.id to it.ts }
        val gone = gate.goneFrames(sameSession, requirePresent = false)
        val frames = vecs.filter { it.frameId in sameSession && it.frameId !in gone && ts[it.frameId] != null }.mapNotNull { v ->
            val vec = runCatching { com.rokid.context.memory.retrieval.VectorCodec.decode(v.blob) }.getOrNull() ?: return@mapNotNull null
            com.rokid.context.memory.retrieval.MultiFrameQuery.Frame(v.frameId, ts.getValue(v.frameId), vec)
        }
        return Glance(at, frames, db.frameMetaDao().movedSince(meta.createdAt - windowMs))
    }

    /** The process-wide offline tier (one rate limit for every sampler the hub makes), created on first use. */
    @Volatile private var tierRef: OfflineTier? = null
    private fun offlineTierFor(app: Context, cap: () -> com.rokid.context.core.model.vision.OfflineCaptioner, ready: () -> Boolean): OfflineTier = tierRef ?: synchronized(this) {
        tierRef ?: OfflineTier(
            captioner = LazyCaptioner(cap), embedder = BoundTextEmbed(app),
            // all four must hold: the Developer flag of the tier, the Developer flag of the captioner, the user's switch, the downloaded model
            enabled = { DeveloperFlags.offlineTier(app) && DeveloperFlags.offlineCaption(app) && PlaceGuideSettings.of(app).offlineGuess && ready() },
            cutoff = { PlaceGuideSettings.of(app).maybeCutoff }, elapsed = android.os.SystemClock::elapsedRealtime,
        ).also { tierRef = it }
    }

    /** Creates the captioner only when a caption is first asked for (nothing at app start). */
    private class LazyCaptioner(private val make: () -> com.rokid.context.core.model.vision.OfflineCaptioner) : com.rokid.context.core.model.vision.OfflineCaptioner {
        private val c by lazy(make)
        override suspend fun caption(jpegPath: String) = c.caption(jpegPath)
        override suspend fun release() = c.release()
    }

    /** The configured EMBED model (bge-small by default) over the caption and the candidate texts, as documents on both sides (no query prefix: that is how the Mac test ranked). Null while it is unbound, paused or refused (Offline only refuses a remote one). */
    private class BoundTextEmbed(private val app: Context) : TextEmbed by LocalOnlyTextEmbed(
        isLocal = { AiGraph.get(app).embedders.bindingIsLocal() },
        embedder = { AiGraph.get(app).embedders.forBinding() },
        suspended = { MemoryGraph.get(app).spaces.searchSuspended() }, // D7c: the offline guess is a semantic read of the text engine; off while its vectors are rebuilt
    )

    /** Offline guess text (a photo caption, a place name and note) goes only to an ON-DEVICE embedder: a remote EMBED binding gets nothing (null, the tier says it could not guess). */
    internal class LocalOnlyTextEmbed(
        private val isLocal: suspend () -> Boolean, private val embedder: suspend () -> com.rokid.context.memory.Embedder?,
        /** D7c: true while semantic search is suspended; the engine is not even asked (the binding probe is skipped too), and a result computed across the switch is dropped. */
        private val suspended: suspend () -> Boolean = { false },
    ) : TextEmbed {
        override suspend fun embed(texts: List<String>): List<FloatArray>? {
            if (!isLocal()) return null
            if (suspended()) return null
            val e = embedder() ?: return null
            val out = e.embedDocuments(texts)
            return if (suspended()) null else out
        }
    }

    /** Removes a temp photo copy a dead process left behind (called when a sampler is made, i.e. at every process start that uses the guide). */
    internal fun clearTierPhoto(cacheDir: java.io.File) { runCatching { java.io.File(cacheDir, TIER_PHOTO).delete() } }

    /**
     * One offline guess (V2b): the candidates from the pack's list, the photo from the attempt's one loaded copy written to a temp file for the captioner (deleted at once), and the tier's answer. Nothing is read when the tier is
     * off or rate limited. Never throws except for cancellation.
     */
    internal suspend fun offlineGuessOf(
        app: Context, tier: OfflineTier, frameId: String, hits: List<Pair<PlaceEntity, Double>>, zoneBlocked: suspend () -> Boolean,
        photoOf: suspend (String) -> com.rokid.context.orchestration.ExtractPhoto?,
    ): OfflineTierResult {
        if (!tier.isEnabled()) return OfflineTierResult.OFF
        val cands = OfflineTier.select(emptyList(), hits.map { (p, d) -> p to (d - p.radiusM).coerceAtLeast(0.0) }, PlaceGuideSettings.of(app).candidateRadiusM)
        if (cands.isEmpty()) return OfflineTierResult.NO_CANDIDATES
        if (tier.rateLimited()) return OfflineTierResult.RATE_LIMITED
        val gate = com.rokid.context.provenance.ProvenanceGate(MemoryGraph.get(app).db)
        if (zoneBlocked() || gate.goneFrames(setOf(frameId), requirePresent = false).isNotEmpty()) return OfflineTierResult.failed()
        val photo = photoOf(frameId) ?: return OfflineTierResult.failed()
        val file = java.io.File(app.cacheDir, TIER_PHOTO)
        return try {
            val ok = withContext(Dispatchers.IO) { runCatching { file.writeBytes(android.util.Base64.decode(photo.image.base64Data, android.util.Base64.DEFAULT)) }.isSuccess }
            if (!ok) OfflineTierResult.failed() else tier.guess(file.path, cands)
        } finally { withContext(NonCancellable) { file.delete() } }
    }

    private const val TIER_PHOTO = "offline-tier-photo.jpg"

    /** F5b: the quoted-sign matcher over the user's own pins. It shares the sampler's process-wide [flight] (the last good fix, the once-per-place and visit state). */
    fun createTextMatch(app: Context, scope: CoroutineScope, zoneBlocked: suspend () -> Boolean, onCard: (PlaceCard) -> Unit, fence: ZoneFence = PlaceGraph.fence): PlaceTextMatch =
        PlaceTextMatch(
            scope = scope, flight = flight, store = RoomPlaceFrameStore { MemoryGraph.get(app).db },
            captured = { ids -> withContext(Dispatchers.IO) { MemoryGraph.get(app).db.frameMetaDao().byIds(ids).associate { it.frameId to (it.capturedAtMs ?: it.createdAt) } } },
            pins = { withContext(Dispatchers.IO) { PlaceGraph.pins(app).pins().map { it.toEntity() } } },
            enabled = { PlaceGuideSettings.of(app).enabled }, textOn = { DeveloperFlags.placeTextMatch(app) }, zoneBlocked = zoneBlocked,
            clock = System::currentTimeMillis, elapsed = android.os.SystemClock::elapsedRealtime, generation = { MemoryWipe.generation.get() }, pipelineOn = { AppConfigStore.isPipelineEnabled(app) },
            cards = PlaceGraph.port, dedupeV2On = { DeveloperFlags.placeDedupeV2(app) }, onCard = onCard, history = { e -> PlaceGraph.history(app).add(e) }, historyOn = { DeveloperFlags.placeCardHistory(app) }, historyAuthority = { PlaceGraph.history(app).capture() }, fence = fence,
            log = { PcLog.i(TAG, it) },
        )

    /** One shadow scorer plus the reference-vector cache it owns (so a caller can register both for the eager clears). */
    internal class Built(val shadow: PlaceShadow, val refs: PinReferenceVectors)

    private fun build(app: Context, zoneBlocked: suspend () -> Boolean, photoOf: suspend (String) -> com.rokid.context.orchestration.ExtractPhoto?, countMoments: Boolean = true, centroid: Boolean = false, embedder: suspend () -> com.rokid.context.memory.ImageTextEmbedder?): Built {
        val db = { MemoryGraph.get(app).db }
        val gate = { com.rokid.context.provenance.ProvenanceGate(db()) }
        // One reference-vector cache per shadow, in memory only (see PinReferenceVectors). The shadow itself is created lazily by [create], so with the flag off none of this is ever allocated.
        val refs = PinReferenceVectors(
            pinMoments = { PlaceGraph.pins(app).pins().mapNotNull { p -> p.momentId?.let { p.id to it } }.toMap() },
            momentFrame = { momentId -> db().momentDao().photoFrameOf(momentId)?.id?.takeIf { gate().goneFrames(setOf(it), requirePresent = false).isEmpty() } },
            photo = { id -> FramePhotos.load(app, listOf(id)).photos.singleOrNull()?.let { android.util.Base64.decode(it.image.base64Data, android.util.Base64.DEFAULT) } },
            mayEmbed = { KeyframeGraph.get(app).power.mayRunBackground(com.rokid.context.work.budget.BackgroundWork.IMAGE_VECTORS) },
            zoneBlocked = zoneBlocked, generation = { MemoryWipe.generation.get() }, scope = refScope, elapsed = android.os.SystemClock::elapsedRealtime,
        )
        // WP12b: the centroid shadow (Nomic side only; flag placeShadowCentroid, default OFF). Counts-only `place shadow3` line, nothing else.
        val centroidShadow = if (!centroid) null else CentroidShadow(
            enabled = { com.rokid.context.orchestration.forget.DeveloperFlags.placeShadowCentroid(app) },
            centroids = PinSceneCentroids(db(), { PlaceGraph.pins(app).pins().mapNotNull { p -> p.momentId?.let { p.id to it } }.toMap() })::read,
            log = { PcLog.i(TAG, it) },
        )
        val shadow = PlaceShadow(
            centroid = centroidShadow,
            packMoments = { com.rokid.context.orchestration.forget.DeveloperFlags.packMoments(app) },
            onMoments = { total, n -> if (countMoments) { PackMomentStats.record(total, n); PcLog.i(TAG, "place pack moments v=1 pack=$total pin=$n") } },
            embedder = embedder,
            photo = { id ->
                if (zoneBlocked() || gate().goneFrames(setOf(id), requirePresent = false).isNotEmpty()) null
                else photoOf(id)?.let { android.util.Base64.decode(it.image.base64Data, android.util.Base64.DEFAULT) }
            },
            imageRefs = refs::vectorsForAll, refsStillValid = refs::stillValid,
            elapsed = android.os.SystemClock::elapsedRealtime, generation = { MemoryWipe.generation.get() },
        )
        return Built(shadow, refs)
    }

    /** The shadow scorer over the ACTIVE image-text space (today only the on-device Nomic bundle, and only when the user bound it); absent space = `shadow=na`. Reads the flag on every attempt. */
    internal fun shadowFor(app: Context, zoneBlocked: suspend () -> Boolean, photoOf: suspend (String) -> com.rokid.context.orchestration.ExtractPhoto?): PlaceShadow {
        val spaces by lazy { com.rokid.context.work.frames.scene.SpaceImageSpaces(MemoryGraph.get(app).spaces, AiGraph.get(app).embedders) }
        val b = build(app, zoneBlocked, photoOf, centroid = true) { spaces.targets().firstOrNull { it.active }?.let { ImageSpaceTargetImageText(it) } }
        ShadowCaches.register(ShadowCaches.DERIVED_ITEMS[0], b.refs::clear)
        ShadowCaches.register(ShadowCaches.DERIVED_ITEMS[1], b.shadow::clear)
        ShadowCaches.register(ShadowCaches.DERIVED_ITEMS[2], PackMomentStats::clear)
        return b.shadow
    }

    /**
     * Nomic (as [shadowFor]) plus SigLIP 2 as a second, separate space behind the `placeShadowSiglip` Developer flag (default OFF). The SigLIP side has its OWN caches (never mixed with Nomic's: different space id)
     * and registers into the SAME [ShadowCaches] items, so every deletion path empties both. Files come from the app's sideload folder only ([com.rokid.context.ai.embed.siglip.SigLipBundle]); nothing is downloaded and
     * nothing leaves the phone, so Offline only changes nothing here.
     */
    internal fun shadowCompareFor(app: Context, zoneBlocked: suspend () -> Boolean, photoOf: suspend (String) -> com.rokid.context.orchestration.ExtractPhoto?): SiglipShadowCompare {
        val nomicSpaces by lazy { com.rokid.context.work.frames.scene.SpaceImageSpaces(MemoryGraph.get(app).spaces, AiGraph.get(app).embedders) }
        val n = build(app, zoneBlocked, photoOf, centroid = true) { nomicSpaces.targets().firstOrNull { it.active }?.let { ImageSpaceTargetImageText(it) } }
        val sigHolder = SiglipHolder(app)
        val s = build(app, zoneBlocked, photoOf, countMoments = false, embedder = { if (MemoryGraph.get(app).spaces.searchSuspended()) null else sigHolder.get() }) // D7c: the SigLIP shadow is a place read too: off with the one flag. One count per attempt: the Nomic side counts
        ShadowCaches.register(ShadowCaches.DERIVED_ITEMS[0]) { n.refs.clear(); s.refs.clear() }
        ShadowCaches.register(ShadowCaches.DERIVED_ITEMS[1]) { n.shadow.clear(); s.shadow.clear() }
        ShadowCaches.register(ShadowCaches.DERIVED_ITEMS[2], PackMomentStats::clear)
        return SiglipShadowCompare(
            nomic = n.shadow::score, siglip = s.shadow::score,
            enabled = { com.rokid.context.orchestration.forget.DeveloperFlags.placeShadowSiglip(app) },
            scope = refScope, log = { PcLog.i(TAG, it) }, // no afterSiglip release: closing an ORT session under an in-flight (non-cancellable) run is unsafe; the towers stay resident while the flag is on
            
            siglipSpace = { sigHolder.peekSpaceId() }, nomicSpace = { "nomic" },
        )
    }

    /** The process-wide SigLIP 2 embedder over the sideloaded files, opened on first use; null (and retried at most every [RETRY_MS]) while the vision file is missing. */
    private class SiglipHolder(private val app: Context) {
        @Volatile private var e: com.rokid.context.ai.embed.siglip.SigLipImageTextEmbedder? = null
        @Volatile private var lastTry = Long.MIN_VALUE
        fun get(): com.rokid.context.memory.ImageTextEmbedder? = e ?: synchronized(this) {
            e ?: run {
                val now = android.os.SystemClock.elapsedRealtime()
                if (lastTry != Long.MIN_VALUE && now - lastTry < RETRY_MS) return null
                lastTry = now
                com.rokid.context.ai.embed.siglip.SigLipBundle.open(com.rokid.context.data.models.LocalModelStore.modelsDir(app)).also { e = it }
            }
        }
        fun peekSpaceId(): String = e?.spaceId ?: "siglip2"
        private companion object { const val RETRY_MS = 60_000L }
    }

    /** Where a missing reference vector is embedded (one at a time, bounded by [PinReferenceVectors]); it outlives one attempt so a slow first embed still lands in the cache. */
    private val refScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)

    private const val TAG = "PcPlace"

    private const val L2_REF_CAP = 3

    /**
     * Layer 2, owner spec 28 Nov: ONE PLACE_MATCH call with the camera photo AND up to [PlaceL2Request.PER_CANDIDATE] reference photos per candidate (at most [PlaceL2Request.MAX_REFS] in all) AND each candidate's name, kind and
     * description. A candidate with no photo is still sent, as text. Every image rides the same router checks as the camera photo (Data saver / roaming gate and byte counts, liveness, delivery proof). A provider that cannot
     * take images makes the router answer without them ([PlaceMatchResult.delivered] false), exactly as before. [refsOf] is a seam for tests. Null = the camera photo is gone or the call failed.
     */
    internal suspend fun matchPlacesCall(
        app: Context, frameId: String, places: List<PlaceEntity>, zoneBlocked: suspend () -> Boolean = { false }, ticket: ZoneTicket? = null,
        photoOf: suspend (String) -> com.rokid.context.orchestration.ExtractPhoto? = { FramePhotos.load(app, listOf(it)).photos.singleOrNull() },
        refsOf: suspend (PlaceEntity, Int, String) -> List<L2Image> = { p, n, ref -> PlaceL2Refs.refsFor(app, p, n, ref) },
    ): PlaceMatchResult? {
        val photo = photoOf(frameId) ?: return null
        var budget = PlaceL2Request.MAX_REFS
        val cands = places.map { p -> L2Candidate(p, if (budget <= 0) emptyList() else refsOf(p, minOf(PlaceL2Request.PER_CANDIDATE, budget), frameId).take(PlaceL2Request.PER_CANDIDATE).also { budget -= it.size }) }
        val req = PlaceL2Request.build(L2Image(photo.image.base64Data, frameId), cands)
        val images = req.images.mapIndexed { i, im -> if (i == 0) photo.image.copy(ref = frameId) else com.rokid.context.model.ModelImageInput("image/jpeg", im.base64, detail = "low", ref = im.ref) }
        val r = try {
            AiGraph.get(app).runner.run(RoleCall(PromptKey.PLACE_MATCH, PromptVars(recentContext = PromptComposer.dataBlock("candidates", req.lines)), images = images, callClass = CallClass.EXTRACT,
                liveness = ZoneFencedLiveness(com.rokid.context.work.frames.FrameLiveness.forApp(app, MemoryWipe.generation.get()), zoneBlocked, ticket), sources = com.rokid.context.model.PayloadSources.frames(listOf(frameId))))
        } catch (f: com.rokid.context.ai.PhotoForgottenException) {
            return null
        }
        val out = r.output as? PlaceMatchOutput ?: return null
        return PlaceMatchResult(out, r.imagesDelivered, req.refCount, req.withRefs)
    }

    /**
     * One photo, one PLACE_MATCH call through the same router and choke point as VISION_EXTRACT / INTENT_CLASSIFY (CallClass.EXTRACT, so the AI call pace applies; the photo carries its ref and
     * the liveness the router re-checks inside the permit). The prompt gets the numbered names and kinds inside a data block, no summaries. Null = the photo is gone or the call failed.
     */
    internal suspend fun matchCall(
        app: Context, frameId: String, lines: List<String>, zoneBlocked: suspend () -> Boolean = { false }, ticket: ZoneTicket? = null,
        photoOf: suspend (String) -> com.rokid.context.orchestration.ExtractPhoto? = { FramePhotos.load(app, listOf(it)).photos.singleOrNull() },
    ): PlaceMatchResult? {
        val photo = photoOf(frameId) ?: return null
        val r = try {
            AiGraph.get(app).runner.run(RoleCall(PromptKey.PLACE_MATCH, PromptVars(recentContext = PromptComposer.dataBlock("candidates", lines)), images = listOf(photo.image.copy(ref = frameId)), callClass = CallClass.EXTRACT,
                liveness = ZoneFencedLiveness(com.rokid.context.work.frames.FrameLiveness.forApp(app, MemoryWipe.generation.get()), zoneBlocked, ticket), sources = com.rokid.context.model.PayloadSources.frames(listOf(frameId))))
        } catch (f: com.rokid.context.ai.PhotoForgottenException) {
            return null
        }
        val out = r.output as? PlaceMatchOutput ?: return null
        return PlaceMatchResult(out, r.imagesDelivered)
    }
}

/**
 * Place Guide's model resolver (slice 1.4.3): the PLACE_CONFIRM role over the VISION_EXTRACT binding. Setting first (Model privacy), then the network ([KeyframeGraph.networkState]). Process-wide, so the one
 * cache and the one decision log serve every sampler. Only the ONLINE slot has a factory: under Offline only, and with no network, the offline slot resolves to a typed "unavailable" until slice 1.4.5.
 */
object PlaceResolvers {
    @Volatile private var resolver: com.rokid.context.ai.resolve.ModelResolver? = null

    fun get(app: Context): com.rokid.context.ai.resolve.ModelResolver = resolver ?: synchronized(this) {
        resolver ?: build(app.applicationContext).also { resolver = it }
    }

    private fun build(app: Context): com.rokid.context.ai.resolve.ModelResolver {
        val ai = AiGraph.get(app)
        return create(com.rokid.context.ai.resolve.ModelPrivacyStore.get(app)::current, { KeyframeGraph.get(app).networkState() }, ai.bindings, ai.endpoints)
    }

    /** The production wiring (the PLACE_CONFIRM role over the VISION_EXTRACT binding), with its inputs injectable so a test can drive it from a real store and real repositories. */
    internal fun create(
        mode: () -> com.rokid.context.core.net.ModelPrivacy, net: () -> com.rokid.context.core.net.NetState,
        bindings: com.rokid.context.ai.RoleBindingRepository, endpoints: com.rokid.context.ai.EndpointRepository, log: (String) -> Unit = { PcLog.i("PcPlace", it) }, // literal resolver lines: role, mode, net, backend and reason names, a fixed label
    ) = com.rokid.context.ai.resolve.ModelResolver(
        mode = mode, net = net,
        factories = mapOf((com.rokid.context.ai.resolve.ResolverRole.PLACE_CONFIRM to com.rokid.context.core.net.Backend.ONLINE) to com.rokid.context.ai.resolve.OnlineRouteFactory(com.rokid.context.ai.Role.VISION_EXTRACT, bindings, endpoints)),
        log = log,
    )

    /** The backend for this attempt. Never throws except for cancellation (the resolver turns a failed load into a typed unavailable). */
    suspend fun choose(app: Context): BackendChoice = choose(get(app))

    internal suspend fun choose(resolver: com.rokid.context.ai.resolve.ModelResolver): BackendChoice = when (val r = resolver.resolve(com.rokid.context.ai.resolve.ResolverRole.PLACE_CONFIRM)) {
        is com.rokid.context.ai.resolve.Resolved.Ready -> BackendChoice(r.backend, com.rokid.context.core.net.ResolveReason.OK, r.mode, r.label)
        is com.rokid.context.ai.resolve.Resolved.Unavailable -> BackendChoice(null, r.reason, r.mode)
    }

    /** The decision alone (nothing is created, nothing is logged), for the Model privacy status line. */
    suspend fun status(app: Context): com.rokid.context.core.net.BackendPick = get(app).peek(com.rokid.context.ai.resolve.ResolverRole.PLACE_CONFIRM)

    fun resetForTests() { synchronized(this) { resolver = null } }
}

/** The one `type="place"` memory per matched photo, through the existing memory writer ([PipelineRecords.appendFact]): no schema change. */
object PlaceMemory {
    const val TYPE = "place"
    fun idFor(frameId: String) = "rokid_place_$frameId"

    fun text(name: String, parent: String?, confidence: Float): String =
        "Looked at $name" + (parent?.let { " ($it)" } ?: "") + " · photo match " + String.format(Locale.ROOT, "%.2f", confidence)

    fun tags(p: com.rokid.context.memory.place.PlaceEntity, parent: String?): List<String> = listOfNotNull("place", p.id.takeIf { it.startsWith("wd:") }, p.kind, parent)

    /** Takes back the memory [save] wrote for [frameId] (and its `frame_source` row), in one transaction. Idempotent. */
    suspend fun delete(app: Context, frameId: String) {
        val g = MemoryGraph.get(app)
        val id = idFor(frameId)
        g.db.withTransaction { g.db.frameSourceDao().deleteForMemory(id); g.memories.deleteByIds(listOf(id)) }
    }

    /** Writes the memory and its `frame_source` row in one transaction (so Forget of the photo cascades). False = nothing written (Delete all, or the photo was forgotten, since the match). */
    suspend fun save(app: Context, r: PlaceMemoryRequest, now: Long = System.currentTimeMillis(), pending: Boolean = false): Boolean {
        val db = MemoryGraph.get(app).db
        val id = idFor(r.frameId)
        return try { db.withTransaction {
            val ok = PipelineRecords.appendFact(
                app, id, r.frameId, text(r.place.name, r.parentName, r.confidence), TYPE, tags(r.place, r.parentName), r.confidence.toDouble(), MemoryTier.LONG, if (pending) ReviewState.INVALIDATED else ReviewState.OK,
                createdAt = now, generation = r.generation, imageDelivered = r.delivered,
            )
            if (ok) {
                db.frameSourceDao().deleteForMemory(id)
                db.frameSourceDao().insertAll(listOf(FrameSourceEntity(id, r.frameId, null, "FACT")))
                // Zone authority is validated INSIDE the transaction, after the writes and before the commit: refused = the whole transaction rolls back, nothing becomes durable.
                if (!r.allowed()) throw NotAllowed()
            }
            ok
        } } catch (_: NotAllowed) { false }
    }

    /**
     * Makes a memory written with `pending = true` readable (INVALIDATED -> OK), only once its card is out. INVALIDATED is the state every read path already excludes (retrieval, FTS search, Activity/Home
     * lists, Ask, export, the embedding index and its vectors), so a committed memory whose rollback failed is never readable. Refused (false) after Delete all ([generation] moved) or when the photo was forgotten.
     */
    suspend fun reveal(app: Context, frameId: String, generation: Long): Boolean {
        val g = MemoryGraph.get(app)
        return g.db.withTransaction {
            if (com.rokid.context.provenance.ProvenanceGate.forGraph(g).check(com.rokid.context.model.PayloadSources.frames(listOf(frameId)), generation) != com.rokid.context.provenance.ProvenanceGate.Verdict.Live) return@withTransaction false
            g.db.memoryViewDao().moveReviewState(idFor(frameId), ReviewState.INVALIDATED.name, ReviewState.OK.name) == 1
        }
    }

    private class NotAllowed : RuntimeException()

    /** The durable [PlaceMemoryLedger]: a key in the existing `place_guide` prefs file (already owned by a Forget family, KEPT by Delete all, excluded from backup and device transfer), committed synchronously so a mark survives the process. Only frame ids. */
    fun ledger(app: Context): PlaceMemoryLedger = PrefsLedger(app.applicationContext.getSharedPreferences(PlaceGuideSettings.PREFS, Context.MODE_PRIVATE))

    internal class PrefsLedger(private val prefs: android.content.SharedPreferences) : PlaceMemoryLedger {
        private val lock = Any()
        override fun mark(frameId: String) { synchronized(lock) { prefs.edit().putStringSet(KEY, (pending() + frameId)).commit() } }
        override fun clear(frameId: String) { synchronized(lock) { val p = pending(); if (frameId in p) prefs.edit().putStringSet(KEY, p - frameId).commit() } }
        override fun pending(): Set<String> = prefs.getStringSet(KEY, emptySet())?.toSet() ?: emptySet()
        private companion object { const val KEY = "pending_memory_takebacks" }
    }
}
