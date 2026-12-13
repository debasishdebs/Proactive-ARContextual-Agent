package com.rokid.context.canvas.dump

import com.rokid.context.memory.db.AttributionKind
import com.rokid.context.memory.db.CanvasLabelEntity
import com.rokid.context.memory.db.ModelAttributionEntity
import com.rokid.context.memory.db.ContextDatabase
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MomentEntity
import com.rokid.context.memory.db.MomentLocationEntity
import com.rokid.context.memory.db.MomentPartEntity
import com.rokid.context.memory.db.MomentPartKind
import com.rokid.context.memory.db.ObjectDerivedEntity
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.memory.db.SceneEntity
import com.rokid.context.memory.frames.FrameImages
import com.rokid.context.memory.moment.MomentId
import com.rokid.context.memory.moment.ObjectKind
import com.rokid.context.memory.place.UserPlace
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * v1.7 Developer dump API (design 2026-11-26): the READ-ONLY reader behind the `/api/dump` routes. It is the ONE reader allowed to put the saved Moment location (and the pin coordinates) into an answer: the owner asked for them for experiments
 * on his own phone, behind Developer mode, the `devDump` switch and a 10-minute arming. `MomentLocationSourceRulesTest` lists this file explicitly and still forbids every other path (export, logs, prompts, Ask, the canvas routes).
 *
 * Reads only: existing DAOs and the new SELECT-only `DumpDao`. A forgotten (tombstoned) Moment or photo never appears. Never included: SQLCipher keys, pairing tokens, API keys, settings, the embedding space's config JSON.
 * [pinSource] reads the user's pins (prefs `place_pins`, injected so a test needs no Android prefs); [appVersion] and [clock] feed the manifest.
 */
class DumpReader(
    private val db: ContextDatabase,
    private val pinSource: () -> List<UserPlace> = { emptyList() },
    private val appVersion: String = "",
    private val clock: () -> Long = System::currentTimeMillis,
    private val readPhoto: (String) -> ByteArray? = FrameImages::readBytes,
    /** The activity training timeline's day files (design 2026-12-08); null = none (the activity routes answer empty). */
    private val timeline: com.rokid.context.activity.TimelineReader? = null,
    /** Counters of the store for the activity manifest (write failures, dropped lines, refused records). */
    private val timelineCounters: () -> Triple<Long, Long, Long> = { Triple(0L, 0L, 0L) },
    /** True while a Delete all has not finished its cleanup (the durable wipe-pending marker): the activity day files may still be there and are NEVER served then (review2 P1-d). */
    private val activityBlocked: () -> Boolean = { false },
) : DumpSource {
    private val dump = db.dumpDao()

    override suspend fun manifest(): JsonObject {
        val moments = dump.momentCount(); val scenes = dump.sceneCount(); val marks = dump.markCount(); val frames = dump.momentFrameCount()
        val locations = db.momentLocationDao().count(); val pinList = pinSource(); val attributed = db.modelAttributionDao().count()
        val first = dump.firstMomentId(); val last = dump.lastMomentId()
        val spaces = dump.spaces()
        val memorySpaces = dump.memoryVectorSpaces(); val frameSpaces = dump.frameVectorSpaces()
        val nomicText = memorySpaces.sumOf { dump.memoryVectorCount(it) }
        val nomicImage = frameSpaces.filter { !it.startsWith(SIGLIP) }.sumOf { dump.frameVectorCount(it) }
        val siglip = frameSpaces.filter { it.startsWith(SIGLIP) }.sumOf { dump.frameVectorCount(it) }
        val schema = try { db.openHelper.readableDatabase.version } catch (e: Exception) { -1 }
        // the id names the CONTENT: the same data gives the same id, so a client can resume a folder; counts and the id range, never text
        val dumpId = "dump-" + sha(listOf(moments, scenes, marks, frames, locations, attributed, pinList.size, first, last, nomicText, nomicImage, siglip).joinToString("|")).take(10)
        return buildJsonObject {
            put("dump_id", dumpId); put("generatedAtMs", clock()); put("appVersion", appVersion); put("contextDbSchema", schema)
            put("counts", buildJsonObject {
                put("moments", moments); put("scenes", scenes); put("marks", marks); put("pins", pinList.size); put("frames", frames); put("locations", locations); put("modelAttributions", attributed)
                put("placeAttempts", dump.attemptCount()); put("placeAttemptsLabelled", dump.attemptLabelledCount())
                put("vectors_nomic_text", nomicText); put("vectors_nomic_image", nomicImage); put("vectors_siglip2", siglip)
            })
            put("range", buildJsonObject {
                put("firstMomentId", first); put("lastMomentId", last)
                put("firstMs", first?.let(MomentId::startMs)); put("lastMs", last?.let { MomentId.startMs(it)?.plus(999) })
            })
            put("embeddingSpaces", JsonArray(spaces.map { buildJsonObject { put("id", it.id); put("name", it.fingerprint); put("dim", it.dim); put("state", it.state.name); put("createdAt", it.createdAt) } }))
            put("vectorSpaces", buildJsonObject {
                put("nomic", buildJsonObject { put("textSpaceIds", JsonArray(memorySpaces.map(::JsonPrimitive))); put("imageSpaceIds", JsonArray(frameSpaces.filter { !it.startsWith(SIGLIP) }.map(::JsonPrimitive))); put("dtype", "float32") })
                put("siglip2", buildJsonObject { put("imageSpaceIds", JsonArray(frameSpaces.filter { it.startsWith(SIGLIP) }.map(::JsonPrimitive))); put("dtype", "float32") })
            })
            put("fields", buildJsonObject {
                put("moment", JsonArray(listOf("id", "startMs", "endMs", "type", "text", "transcript", "errorReason", "noPhotoReason", "buildRev", "contentRev", "contentHash", "builtAt", "frames", "memories", "marks", "derived", "reviewState", "placeName", "placeNames", "placeCards", "sceneId", "location").map(::JsonPrimitive)))
                put("location", JsonArray(listOf("lat", "lon", "accuracyM", "source", "speedClass", "method", "atMs", "fixAgeMs").map(::JsonPrimitive)))
                put("scene", JsonArray(listOf("id", "startMs", "endMs", "hourStartMs", "boundaryRule", "startTrigger", "endTrigger", "activity", "membershipRev", "buildRev", "builtAt", "momentIds", "derived", "clusters").map(::JsonPrimitive)))
                put("mark", JsonArray(listOf("id", "atMs", "source", "name", "frameId", "momentId", "photo", "createdAt").map(::JsonPrimitive)))
                put("place_attempt", JsonArray(listOf("id", "atMs", "kind", "placeId", "confPct", "delivery", "shown", "held", "layer", "eval", "label", "labelAt", "frameId", "momentId", "photoGone").map(::JsonPrimitive)))
                put("pin", JsonArray(listOf("id", "name", "kind", "lat", "lon", "radiusM", "parentId", "note", "momentId", "pinnedAt").map(::JsonPrimitive)))
            })
            // not stored in context.db, so not in the dump: the audio transcript always; which model wrote a caption or summary only while no `model_attribution` row exists (v18 WP11a records them from now on; older text has none)
            put("fieldsAbsent", JsonArray((if (attributed == 0) listOf("model_name", "model_version", "transcript_text") else listOf("transcript_text")).map(::JsonPrimitive)))
        }
    }

    override suspend fun moments(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean): List<DumpItem> {
        val fromId = idAtOrNull(fromMs) ?: MIN_ID; val toId = idAtOrNull(toMs) ?: MAX_ID
        val n = limit.coerceIn(1, DumpSource.MAX_PAGE_ITEMS)
        val rows = if (ascending) dump.momentsPage(fromId, toId, after ?: "", n) else dump.momentsPageDesc(fromId, toId, after ?: "~", n)
        return buildMoments(rows)
    }

    /** The same Moment items by id (Forget-tombstoned Moments are left out): the activity join reuses the Moment export. */
    suspend fun momentsByIds(ids: Collection<String>): List<DumpItem> = buildMoments(ids.distinct().chunked(CHUNK).flatMap { dump.momentsByIds(it) })

    private suspend fun buildMoments(rows: List<MomentEntity>): List<DumpItem> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it.momentId }
        val parts = ids.chunked(CHUNK).flatMap { dump.partsOfMoments(it) }.groupBy { it.momentId }
        val frameIds = parts.values.flatten().filter { it.kind == MomentPartKind.FRAME }.map { it.refId }.distinct()
        val memoryIds = parts.values.flatten().filter { it.kind == MomentPartKind.MEMORY }.map { it.refId }.distinct()
        val frames = frameIds.chunked(CHUNK).flatMap { dump.framesByIds(it) }.associateBy { it.id }
        val metas = frameIds.chunked(CHUNK).flatMap { dump.frameMetaByIds(it) }.associateBy { it.frameId }
        val memories = memoryIds.chunked(CHUNK).flatMap { dump.memoriesByIds(it) }.associateBy { it.id }
        val derived = ids.chunked(CHUNK).flatMap { dump.derivedOf(ObjectKind.MOMENT, it) }.groupBy { it.objectId }
        val models = Models(modelsOf(AttributionKind.MEMORY, memoryIds), modelsOf(AttributionKind.DERIVED, derived.values.flatten().map { AttributionKind.derivedRef(it.objectKind, it.objectId, it.field) }))
        val cards = frameIds.chunked(CHUNK).flatMap { dump.cardLogOfFrames(it) }.groupBy { it.frameId }
        val scenes = ids.chunked(CHUNK).flatMap { dump.scenePartsHolding(it) }.associate { it.refId to it.sceneId }
        val locations = db.momentLocationDao().of(ids).associateBy { it.momentId }
        val pinList = pinSource()
        val markRows = ids.flatMap { id -> parts[id].orEmpty().filter { it.kind == MomentPartKind.MARK }.map { it.refId } }.distinct()
        val labels = markRows.chunked(CHUNK).flatMap { dump.labelsByIds(it) }.associateBy { it.labelId }
        val deadRefs = metas.values.mapNotNull { it.nearDupOf }.distinct().chunked(CHUNK).flatMap { dump.tombstonedFrames(it) }.toSet() // a surviving frame never names a forgotten photo
        return rows.map { m ->
            val mp = parts[m.momentId].orEmpty()
            val fIds = mp.filter { it.kind == MomentPartKind.FRAME }.map { it.refId }.filter { it in frames }
            val mems = mp.filter { it.kind == MomentPartKind.MEMORY }.mapNotNull { memories[it.refId] }
            DumpItem(m.momentId, momentJson(m, mp, fIds, frames, metas, mems, derived[m.momentId].orEmpty(), fIds.flatMap { cards[it].orEmpty() }, scenes[m.momentId], locations[m.momentId], pinList, mp.filter { it.kind == MomentPartKind.MARK }.mapNotNull { labels[it.refId] }, models, deadRefs))
        }
    }

    private fun momentJson(
        m: MomentEntity, parts: List<MomentPartEntity>, frameIds: List<String>, frames: Map<String, com.rokid.context.memory.db.FrameEntity>, metas: Map<String, com.rokid.context.memory.db.FrameMetaEntity>,
        mems: List<MemoryEntity>, derived: List<ObjectDerivedEntity>, cards: List<com.rokid.context.memory.db.PlaceCardLogEntity>, sceneId: String?, loc: MomentLocationEntity?, pinList: List<UserPlace>, marks: List<CanvasLabelEntity>, models: Models, deadRefs: Set<String> = emptySet(),
    ): JsonObject {
        val start = MomentId.startMs(m.momentId) ?: 0L
        val review = when { mems.any { it.reviewState == ReviewState.INVALIDATED } -> "INVALIDATED"; mems.any { it.reviewState == ReviewState.NEEDS_REVIEW || it.reviewFlaggedAt != null } -> "NEEDS_REVIEW"; mems.isNotEmpty() -> "OK"; else -> null }
        return buildJsonObject {
            put("id", m.momentId); put("startMs", start); put("endMs", start + 999)
            put("type", m.momentType.name); put("text", m.text); put("transcript", m.transcript); put("errorReason", m.errorReason); put("noPhotoReason", m.noPhotoReason?.name)
            put("buildRev", m.buildRev); put("contentRev", m.contentRev); put("contentHash", m.contentHash); put("builtAt", m.builtAt)
            put("frames", JsonArray(frameIds.map { id ->
                val f = frames.getValue(id); val x = metas[id]
                buildJsonObject {
                    put("id", id); put("wireFrameId", x?.wireFrameId); put("sessionId", x?.sessionId); put("ts", f.ts); put("source", f.source); put("capturedAtMs", x?.capturedAtMs); put("markRef", x?.markRef); put("clusterId", x?.clusterId)
                    put("motion", x?.motion); put("dwell", x?.dwell); put("blur", x?.blur); put("salience", x?.salience); put("width", x?.width); put("phash", f.phash ?: x?.phash); put("dhash", x?.dhash)
                    put("nearDupOf", x?.nearDupOf?.takeIf { it !in deadRefs }); put("intentLabel", x?.intentLabel); put("intentConf", x?.intentConf); put("imageVectorSpace", x?.imageVectorSpace); put("placeLabel", f.placeLabel)
                    put("hasPhoto", f.path.isNotBlank())
                }
            }))
            put("memories", JsonArray(mems.filter { it.reviewState != ReviewState.INVALIDATED }.map { e -> // review2 #2: an invalidated memory's text is obsolete, only its state (above) is reported
                buildJsonObject {
                    put("id", e.id); put("frameId", e.frameId); put("text", e.text); put("type", e.type); put("tags", e.tags); put("tier", e.tier.name); put("confidence", e.confidence)
                    put("reviewState", e.reviewState.name); put("reviewFlaggedAt", e.reviewFlaggedAt); put("imageDelivered", e.imageDelivered); put("derived", e.derived); put("createdAt", e.createdAt)
                    val a = models.memory[e.id]; put("model", a?.model); put("modelVersion", a?.modelVersion) // v18 WP11a: null when no `model_attribution` row exists (older text)
                }
            }))
            put("marks", JsonArray(marks.map { l -> buildJsonObject { put("id", l.labelId); put("source", l.source); put("name", l.name); put("atMs", l.atMs); put("frameId", l.frameId); put("photo", l.photo) } }))
            put("derived", derivedJson(derived, models.derived))
            put("reviewState", review)
            // the resolved place name when one exists, apart from the coordinates: a pin attached to this Moment, a pin a card named, else the card's place title (the pack place the card was made for)
            val names = ArrayList<JsonObject>()
            pinList.filter { it.momentId == m.momentId }.forEach { p -> names += placeName("pin", p.id, p.name) }
            cards.forEach { c -> val pin = pinList.firstOrNull { it.id == c.placeId }; names += if (pin != null) placeName("pin", pin.id, pin.name) else placeName("card", c.placeId, c.title) }
            put("placeName", names.firstOrNull()?.get("name") ?: JsonNull)
            put("placeNames", JsonArray(names.distinct()))
            put("placeCards", JsonArray(cards.map { c -> buildJsonObject { put("id", c.id); put("cardId", c.cardId); put("placeId", c.placeId); put("title", c.title); put("kind", c.kind); put("delivery", c.delivery); put("at", c.at); put("frameId", c.frameId) } }))
            put("sceneId", sceneId)
            put("location", loc?.let { l -> buildJsonObject { put("lat", l.lat); put("lon", l.lon); put("accuracyM", l.accuracyM); put("source", l.source); put("speedClass", l.speedClass); put("method", l.method); put("atMs", l.atMs); put("fixAgeMs", l.fixAgeMs) } } ?: JsonNull)
        }
    }

    /** The attribution rows the dump reads (v18 WP11a), by item: memories by id, derived fields by `objectKind:objectId:field`. Names only. */
    private class Models(val memory: Map<String, ModelAttributionEntity>, val derived: Map<String, ModelAttributionEntity>)

    private suspend fun modelsOf(kind: String, refs: List<String>): Map<String, ModelAttributionEntity> =
        refs.distinct().chunked(CHUNK).flatMap { db.modelAttributionDao().ofRefs(kind, it) }.associateBy { it.refId }

    private fun placeName(source: String, placeId: String, name: String) = buildJsonObject { put("source", source); put("placeId", placeId); put("name", name) }

    /** A derived field with the build revision that wrote it, the model that wrote it (null when no attribution row exists) and whether it is stale; the EMBEDDING row names its space in [ref]. */
    private fun derivedJson(rows: List<ObjectDerivedEntity>, models: Map<String, ModelAttributionEntity>) = JsonArray(rows.map { d ->
        val a = models[AttributionKind.derivedRef(d.objectKind, d.objectId, d.field)]
        buildJsonObject { put("field", d.field); put("value", if (d.staleSince != null) null else d.value) /* review2 #2: a hidden (stale) value is never exported, with forgetV2 off its text is still in the row */; put("embeddingSpace", if (d.field == "EMBEDDING") d.ref else null); put("builtRev", d.builtRev); put("atMs", d.atMs); put("stale", d.staleSince != null); put("model", a?.model); put("modelVersion", a?.modelVersion) }
    })

    override suspend fun scenes(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean): List<DumpItem> {
        val n = limit.coerceIn(1, DumpSource.MAX_PAGE_ITEMS)
        val rows = if (ascending) (splitCursor(after) ?: (Long.MIN_VALUE to "")).let { (k, i) -> dump.scenesPage(fromMs, toMs, k, i, n) }
        else (splitCursor(after) ?: (Long.MAX_VALUE to "\uffff")).let { (k, i) -> dump.scenesPageDesc(fromMs, toMs, k, i, n) }
        if (rows.isEmpty()) return emptyList()
        val sceneIds = rows.map { it.sceneId }
        val parts = sceneIds.chunked(CHUNK).flatMap { db.sceneDao().partsOf(it) }.groupBy { it.sceneId }
        val allMoments = parts.values.flatten().filter { it.kind == "MOMENT" }.map { it.refId }.distinct()
        val dead = allMoments.chunked(CHUNK).flatMap { dump.tombstonedMoments(it) }.toSet()
        val derived = sceneIds.chunked(CHUNK).flatMap { dump.derivedOf(ObjectKind.SCENE, it) }.groupBy { it.objectId }
        val liveMoments = allMoments.filter { it !in dead }
        val momentParts = liveMoments.chunked(CHUNK).flatMap { dump.partsOfMoments(it) }.filter { it.kind == MomentPartKind.FRAME }.groupBy { it.momentId }
        val frameIds = momentParts.values.flatten().map { it.refId }.distinct()
        val liveFrames = frameIds.chunked(CHUNK).flatMap { dump.framesByIds(it) }.map { it.id }.toSet()
        val clusterOfFrame = frameIds.chunked(CHUNK).flatMap { dump.frameMetaByIds(it) }.filter { it.frameId in liveFrames && it.clusterId != null }.associate { it.frameId to it.clusterId!! }
        val clusters = clusterOfFrame.values.distinct().chunked(CHUNK).flatMap { dump.clustersByIds(it) }.associateBy { it.clusterId }
        val clusterMemories = clusters.values.mapNotNull { it.memoryId }.distinct().chunked(CHUNK).flatMap { dump.memoriesByIds(it) }.filter { it.reviewState != ReviewState.INVALIDATED }.associateBy { it.id }
        val models = Models(modelsOf(AttributionKind.MEMORY, clusterMemories.keys.toList()), modelsOf(AttributionKind.DERIVED, derived.values.flatten().map { AttributionKind.derivedRef(it.objectKind, it.objectId, it.field) }))
        return rows.map { s ->
            val members = parts[s.sceneId].orEmpty().filter { it.kind == "MOMENT" }.map { it.refId }.filter { it !in dead }
            val memberFrames = members.flatMap { momentParts[it].orEmpty() }.map { it.refId }
            val cids = memberFrames.mapNotNull { clusterOfFrame[it] }.distinct().filter { it in clusters }
            DumpItem("${s.startMs}:${s.sceneId}", sceneJson(s, members, derived[s.sceneId].orEmpty(), cids.map { clusters.getValue(it) }, clusterMemories, liveFrames, models))
        }
    }

    private fun sceneJson(s: SceneEntity, members: List<String>, derived: List<ObjectDerivedEntity>, clusters: List<com.rokid.context.memory.db.FrameClusterEntity>, memories: Map<String, MemoryEntity>, liveFrames: Set<String>, models: Models) = buildJsonObject {
        put("id", s.sceneId); put("startMs", s.startMs); put("endMs", s.endMs); put("hourStartMs", s.hourStartMs); put("boundaryRule", s.boundaryRule)
        put("startTrigger", s.startTrigger); put("endTrigger", s.endTrigger); put("activity", s.activity); put("membershipRev", s.membershipRev); put("buildRev", s.buildRev); put("builtAt", s.builtAt)
        put("momentIds", JsonArray(members.map(::JsonPrimitive)))
        put("derived", derivedJson(derived, models.derived))
        put("clusters", JsonArray(clusters.map { c ->
            val reps = try { Json.parseToJsonElement(c.repFrameIds).jsonArray.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } } catch (e: Exception) { emptyList() }
            val mem = c.memoryId?.let { memories[it] }
            buildJsonObject {
                put("clusterId", c.clusterId); put("state", c.state); put("openedAt", c.openedAt); put("closedAt", c.closedAt); put("closeReason", c.closeReason); put("motionClass", c.motionClass); put("memberCount", c.memberCount)
                put("medoidFrameIds", JsonArray(reps.filter { it in liveFrames }.map(::JsonPrimitive)))
                put("summary", mem?.text); put("summaryMemoryId", mem?.id); put("summaryReviewState", mem?.reviewState?.name)
                val a = mem?.let { models.memory[it.id] }; put("summaryModel", a?.model); put("summaryModelVersion", a?.modelVersion)
            }
        }))
    }

    override suspend fun marks(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean): List<DumpItem> {
        val n = limit.coerceIn(1, DumpSource.MAX_PAGE_ITEMS)
        val rows = if (ascending) (splitCursor(after) ?: (Long.MIN_VALUE to "")).let { (k, i) -> dump.marksPage(fromMs, toMs, k, i, n) }
        else (splitCursor(after) ?: (Long.MAX_VALUE to "\uffff")).let { (k, i) -> dump.marksPageDesc(fromMs, toMs, k, i, n) }
        if (rows.isEmpty()) return emptyList()
        val moments = rows.map { it.labelId }.chunked(CHUNK).flatMap { dump.momentsOfMarks(it) }.associate { it.refId to it.momentId }
        val liveFrames = rows.mapNotNull { it.frameId }.chunked(CHUNK).flatMap { dump.framesByIds(it) }.map { it.id }.toSet()
        return rows.map { l ->
            DumpItem("${l.atMs}:${l.labelId}", buildJsonObject {
                put("id", l.labelId); put("atMs", l.atMs); put("source", l.source); put("name", l.name); put("frameId", l.frameId?.takeIf { it in liveFrames }); put("momentId", moments[l.labelId]); put("photo", l.photo); put("createdAt", l.createdAt)
            })
        }
    }

    override suspend fun placeAttempts(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean): List<DumpItem> {
        val n = limit.coerceIn(1, DumpSource.MAX_PAGE_ITEMS)
        val rows = if (ascending) (splitCursor(after) ?: (Long.MIN_VALUE to "")).let { (k, i) -> dump.attemptsPage(fromMs, toMs, k, i, n) }
        else (splitCursor(after) ?: (Long.MAX_VALUE to "\uffff")).let { (k, i) -> dump.attemptsPageDesc(fromMs, toMs, k, i, n) }
        if (rows.isEmpty()) return emptyList()
        val frames = rows.filter { it.photoGone == 0 }.mapNotNull { it.frameId }.distinct()
        val metas = frames.chunked(CHUNK).flatMap { dump.frameMetaByIds(it) }.associateBy { it.frameId }
        val momentOf = frames.associateWith { f -> metas[f]?.capturedAtMs?.let { try { MomentId.ofMs(it) } catch (_: IllegalArgumentException) { null } } }
        val dead = momentOf.values.filterNotNull().distinct().chunked(CHUNK).flatMap { dump.tombstonedMoments(it) }.toSet()
        return rows.map { r ->
            val live = r.photoGone == 0 && r.frameId != null
            val moment = if (live) momentOf[r.frameId]?.takeIf { it !in dead } else null
            val eval = r.eval?.let { try { Json.parseToJsonElement(it) as? JsonObject } catch (_: Exception) { null } }
            DumpItem("${r.at}:${r.id}", buildJsonObject {
                put("id", r.id); put("atMs", r.at); put("kind", r.kind); put("placeId", r.placeId); put("confPct", r.confPct)
                put("delivery", r.delivery); put("shown", com.rokid.context.work.frames.place.PlaceEval.shown(com.rokid.context.work.frames.place.HistoryKind.values().firstOrNull { it.name == r.kind }, r.delivery))
                put("held", if (com.rokid.context.work.frames.place.PlaceEval.isHeld(r.delivery)) JsonPrimitive(r.delivery) else JsonNull)
                put("layer", (eval?.get("layer") as? JsonPrimitive)?.takeIf { it.isString }?.content)
                put("eval", eval ?: JsonNull)
                put("label", r.label); put("labelAt", r.labelAt)
                put("frameId", if (live) r.frameId else null); put("momentId", moment); put("photoGone", r.photoGone == 1)
            })
        }
    }

    // ---------------- Activity training export (design 2026-12-08, AL1-AL7) ----------------

    override suspend fun activityManifest(): JsonObject {
        if (activityBlocked()) throw ActivityCleanupPending()
        // `deletionRev` = the durable `frame_forget_rev` counter (canvas_meta): bumped in the transaction of EVERY Forget and of Delete all. The laptop stores it per day and re-fetches a settled day when it changed,
        // because a Forget changes what the phone would export without changing a byte of the day file.
        val rev = db.canvasSlice3Dao().frameForgetRev()
        val labelRev = db.canvasSlice3Dao().labelRev() // a mark-only Forget moves this one (marks are joined into the frame rows) without touching `frame_forget_rev`
        val t = timeline ?: return buildJsonObject { put("schema", com.rokid.context.core.model.activity.TimelineSchema.VERSION); put("deletionRev", rev); put("labelRev", labelRev); put("days", JsonArray(emptyList())) }
        val (fail, dropped, invalid) = timelineCounters()
        val days = t.days()
        return buildJsonObject {
            put("schema", com.rokid.context.core.model.activity.TimelineSchema.VERSION); put("appVersion", appVersion); put("deletionRev", rev); put("labelRev", labelRev)
            put("retentionDays", com.rokid.context.activity.TimelineStore.RETENTION_DAYS); put("capBytes", com.rokid.context.activity.TimelineStore.CAP_BYTES)
            put("totalBytes", days.sumOf { it.bytes })
            put("days", JsonArray(days.map { d ->
                buildJsonObject {
                    put("day", d.day); put("bytes", d.bytes); put("lines", d.lines); put("bad", d.bad); put("firstTs", d.firstTs); put("lastTs", d.lastTs)
                    put("kinds", buildJsonObject { d.kinds.forEach { (k, v) -> put(k, v) } }); put("glassesFeat", d.withFeat)
                }
            }))
            put("writeFail", fail); put("dropped", dropped); put("invalid", invalid)
        }
    }

    private sealed interface FrameJoin {
        data object Gone : FrameJoin
        class Joined(val json: JsonObject?) : FrameJoin
        /** The row's vector payload alone is bigger than the whole page budget: skipped and counted, never loaded (review2 P2-c). */
        data object Oversize : FrameJoin
        /** The vector payloads of the rows before it already fill this batch's budget: the page ends here and the row opens the next one. */
        data object Deferred : FrameJoin
    }

    override suspend fun activityPage(q: ActivityQuery): ActivityPage? {
        if (activityBlocked()) throw ActivityCleanupPending()
        val t = timeline ?: return null
        val chunk = t.read(q.day, q.after, q.limit, q.kinds) ?: return null
        val pins by lazy { pinSource().map { ActivityDerive.Pin(it.id, it.kind, it.lat, it.lon, it.radiusM.toDouble()) } }
        // The page is assembled in small batches, line by line in file order, and the byte budget is enforced HERE (P2-c): a line that would push the page over [ActivityQuery.maxBytes] ends the page and
        // becomes the next page's first line; bad, gone and oversize are counted only for lines BEFORE the returned cursor, so nothing is counted twice across pages.
        val items = ArrayList<ActivityItem>(); var bytes = 0
        var jsonBad = 0; var gone = 0; var oversize = 0
        var cursor = chunk.next; var trimmed = false
        val raws = chunk.lines
        var i = 0
        outer@ while (i < raws.size) {
            val batch = raws.subList(i, minOf(i + BATCH, raws.size)); i += BATCH
            val parsed = batch.map { r -> r to (try { Json.parseToJsonElement(r.line) as? JsonObject } catch (e: Exception) { null }) }
            // Forget filtering comes FIRST and is independent of `include=` (also with -join): a forgotten frame never leaves, whatever is projected.
            val frameRecs = parsed.mapNotNull { (r, j) -> if (j != null && r.kind == "frame") j else null }
            val res = resolve(frameRecs)
            val liveRecs = frameRecs.filter { !res.forgotten(it) }
            val joins = if (q.join) joinFrames(q, liveRecs, res, pins) else emptyMap()
            for ((r, j) in parsed) {
                if (j == null) { jsonBad++; continue }
                val ts = j.lng("ts") ?: 0L; val tz = j.lng("tz")?.toInt() ?: 0
                if (r.kind == "frame" && res.forgotten(j)) { gone++; continue }
                val base = LinkedHashMap<String, JsonElement>(j)
                base["id"] = JsonPrimitive("${q.day}:${r.offset}")
                base["hour"] = JsonPrimitive(ActivityDerive.hour(ts, tz)); base["dow"] = JsonPrimitive(ActivityDerive.dow(ts, tz))
                if (r.kind == "frame") {
                    val unresolvedOld = res.metas[j.str("wid") ?: ""] == null && clock() - ts > GONE_AFTER_MS // never reached the database and too old to be waiting for it
                    if (unresolvedOld) { gone++; continue }
                    if (q.join) when (val f = joins[j.str("wid") ?: ""]) {
                        FrameJoin.Gone -> { gone++; continue }
                        FrameJoin.Oversize -> { oversize++; continue }
                        FrameJoin.Deferred -> { cursor = r.offset; trimmed = true; break@outer }
                        is FrameJoin.Joined -> base["join"] = f.json ?: JsonNull
                        null -> base["join"] = JsonNull
                    }
                }
                val item = ActivityItem(JsonObject(base), r.endOffset)
                val n = item.json.toString().toByteArray(Charsets.UTF_8).size + 1
                if (n > q.maxBytes) {
                    if (items.isNotEmpty()) { cursor = r.offset; trimmed = true; break@outer } // it opens the next page, where it is skipped explicitly
                    oversize++; continue // a single row bigger than the whole budget is never allocated into a page: skipped and counted, the cursor moves past it
                }
                if (items.isNotEmpty() && bytes + n > q.maxBytes) { cursor = r.offset; trimmed = true; break@outer }
                items += item; bytes += n
            }
        }
        val bad = chunk.badEnds.count { it <= cursor } + jsonBad
        return ActivityPage(items, cursor, chunk.eof && !trimmed, bad, gone, oversize)
    }

    /**
     * What the database says about a page of frame records, read ONCE and used both to drop forgotten frames and to join the rest.
     *
     * FORGET RULE (P1-1). A photo Forget deletes `frame_meta` (the only wire-id to photo-id map), so a record can never be judged by its meta alone. A frame record is FORGOTTEN when ANY of these holds:
     *  1. its `frame_meta` row exists and the photo is tombstoned (`forget_tombstone`);
     *  2. it has no `frame_meta` row and a tombstoned photo id ends with `_<wireFrameId>.v2` (the production photo id is the archive file name, which carries the wire id: the identity that survives the meta delete);
     *  3. a Moment tombstone exists for the second of its capture time (the timeline record's own `cap`, and the meta's capture time when there is one), whether or not a Moment row ever existed.
     * A frame that matches none of these but has no `frame_meta` row yet is KEPT (it may just not be ingested; `join` null) for 24 h, then dropped: the record is never exported on a guess younger than the ingest
     * window, and nothing here depends on the requested `include=` words.
     */
    private inner class Resolved(val metas: Map<String, com.rokid.context.memory.db.FrameMetaEntity>, val tombFrames: Set<String>, val tombWires: Set<String>, val deadMoments: Set<String>, val ranges: List<LongRange> = emptyList(), val legacyForgetAt: Long? = null) {
        /** P1-a: the durable Moment Forget range fence (`momentForgetRanges`, the very ranges Moment Forget wrote) applied to every capture instant of the record. A range longer than 3,600 s has no per-second tombstones. */
        fun inForgottenRange(rec: JsonObject): Boolean {
            if (ranges.isEmpty()) return false
            val meta = metas[rec.str("wid") ?: ""]
            return listOfNotNull(meta?.capturedAtMs, rec.lng("cap") ?: rec.lng("ts")).any { at -> ranges.any { at in it } }
        }
        fun momentIds(rec: JsonObject): List<String> {
            val meta = metas[rec.str("wid") ?: ""]
            return listOfNotNull(meta?.capturedAtMs, rec.lng("cap") ?: rec.lng("ts")).mapNotNull { idAtOrNull(it) }.distinct()
        }
        fun forgotten(rec: JsonObject): Boolean {
            val wid = rec.str("wid")
            val meta = wid?.let { metas[it] }
            if (meta != null && meta.frameId in tombFrames) return true
            if (wid != null && wid in tombWires) return true
            // fail CLOSED (review2 P1-b): no `frame_meta` and a legacy photo id (no parseable wire id) was forgotten AFTER this record was written: it may be that photo
            if (meta == null && legacyForgetAt != null && legacyForgetAt >= (rec.lng("ts") ?: 0L)) return true
            if (inForgottenRange(rec)) return true
            return momentIds(rec).any { it in deadMoments }
        }
    }

    private suspend fun resolve(recs: List<JsonObject>): Resolved {
        if (recs.isEmpty()) return Resolved(emptyMap(), emptySet(), emptySet(), emptySet())
        val ranges = db.canvasSlice3Dao().momentForgetRanges()
        val wids = recs.mapNotNull { it.str("wid") }.distinct()
        val metas = wids.chunked(CHUNK).flatMap { dump.frameMetaByWireIds(it) }.filter { it.wireFrameId != null }.associateBy { it.wireFrameId!! }
        val tombFrames = metas.values.map { it.frameId }.chunked(CHUNK).flatMap { dump.tombstonedFrames(it) }.toSet()
        // the FULL receipt identity of every tombstoned photo that could carry the wire id: `[<archiveMs>_]rokid_<rxMs>_<wire>.v2`; a mere suffix match is not enough ('..g17_a123.v2' is not 'a123'),
        // and a candidate that does not parse is treated as the frame (fail closed)
        val tombWires = wids.filter { it !in metas }.filter { w -> dump.tombstonedFramesEndingWith("_$w.v2").any { tid -> receiptWire(tid)?.let { it == w } ?: true } }.toSet()
        val legacyAt = if (wids.any { it !in metas }) dump.newestNonV2TombstoneAt() else null
        val tmp = Resolved(metas, tombFrames, tombWires, emptySet(), ranges, legacyAt)
        val dead = recs.flatMap { tmp.momentIds(it) }.distinct().chunked(CHUNK).flatMap { dump.tombstonedMoments(it) }.toSet()
        return Resolved(metas, tombFrames, tombWires, dead, ranges, legacyAt)
    }

    /** The join of a page of LIVE frame records (design 4.3): by wireFrameId, in chunks, one Moment export, no per-frame query. [res] already excluded the forgotten ones. */
    private suspend fun joinFrames(q: ActivityQuery, recs: List<JsonObject>, res: Resolved, pinList: List<ActivityDerive.Pin>): Map<String, FrameJoin> {
        if (recs.isEmpty()) return emptyMap()
        val now = clock()
        val metas = res.metas.filterKeys { w -> recs.any { it.str("wid") == w } }
        val tombFrames = res.tombFrames; val deadMoments = res.deadMoments
        val frameIds = metas.values.map { it.frameId }
        fun momentIdOf(m: com.rokid.context.memory.db.FrameMetaEntity, rec: JsonObject?): String? = (m.capturedAtMs ?: rec?.lng("cap"))?.let { idAtOrNull(it) }
        val recByWid = recs.associateBy { it.str("wid") ?: "" }
        val momentIds = metas.values.filter { it.frameId !in tombFrames }.mapNotNull { momentIdOf(it, recByWid[it.wireFrameId]) }.distinct()
        val liveMomentIds = momentIds.filter { it !in deadMoments }
        val moments = momentsByIds(liveMomentIds).associate { it.cursor to it.json }
        val photos = frameIds.chunked(CHUNK).flatMap { dump.framesByIds(it) }.associateBy { it.id }
        val scenes = moments.values.mapNotNull { it.str("sceneId") }.distinct().chunked(CHUNK).flatMap { dump.scenesByIds(it) }.associateBy { it.sceneId }
        val pins = pinList
        // owner marks within +-60 s of the page's frames: one query for the whole span
        val caps = recs.mapNotNull { it.lng("cap") ?: it.lng("ts") }
        val marks = if (caps.isEmpty()) emptyList() else dump.marksBetween(caps.min() - MARK_WINDOW_MS, caps.max() + MARK_WINDOW_MS)
        // saved locations for the speed (previous point within 10 minutes), one query for the page's span
        val locAts = moments.values.mapNotNull { it["location"] as? JsonObject }.mapNotNull { it.lng("atMs") }
        val points = if (locAts.isEmpty()) emptyList() else db.momentLocationDao().located(locAts.min() - ActivityDerive.SPEED_WINDOW_MS, locAts.max(), 20_000)
        val memoryIdsOf = { m: JsonObject, frameId: String -> (m["memories"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { it.str("frameId") == frameId } }
        // P2-c: the SIZES of the vector blobs are read first; a row whose payload alone exceeds the page budget is Oversize, and rows after the batch budget is full are Deferred: only the rest is ever loaded and base64-encoded.
        val oversize = HashSet<String>(); val deferred = HashSet<String>(); val vecWids = HashSet<String>()
        if (q.vecImage || q.vecText) {
            val live = metas.values.filter { it.frameId !in tombFrames }
            val imgSizes = if (q.vecImage) live.map { it.frameId }.chunked(CHUNK).flatMap { dump.frameVectorSizes(it) }.groupBy { it.owner } else emptyMap()
            val memIdsOf = live.associate { m -> m.frameId to moments[momentIdOf(m, recByWid[m.wireFrameId])]?.let { mj -> memoryIdsOf(mj, m.frameId).mapNotNull { it.str("id") } }.orEmpty() }
            val txtSizes = if (q.vecText) memIdsOf.values.flatten().distinct().chunked(CHUNK).flatMap { dump.memoryVectorSizes(it) }.groupBy { it.owner } else emptyMap()
            fun b64(n: Int) = (n + 2L) / 3 * 4
            var cum = 0L; var full = false
            for (rec in recs) {
                val wid = rec.str("wid") ?: continue; val m = metas[wid]?.takeIf { it.frameId !in tombFrames } ?: continue
                var est = 0L
                if (q.vecImage) imgSizes[m.frameId]?.let { rows -> (rows.firstOrNull { it.spaceId == m.imageVectorSpace } ?: rows.firstOrNull())?.let { est += b64(it.n) + VEC_ROW_OVERHEAD } }
                if (q.vecText) memIdsOf[m.frameId].orEmpty().forEach { id -> txtSizes[id].orEmpty().forEach { est += b64(it.n) + VEC_ROW_OVERHEAD } }
                when {
                    est > q.maxBytes -> oversize += wid
                    full || (est > 0 && cum + est > q.maxBytes) -> { full = true; deferred += wid }
                    else -> { cum += est; vecWids += wid }
                }
            }
        }
        val fetchFrames = metas.values.filter { it.frameId !in tombFrames && it.wireFrameId in vecWids }
        val imageVecs = if (q.vecImage) fetchFrames.map { it.frameId }.chunked(CHUNK).flatMap { dump.frameVectorsOf(it) }.groupBy { it.frameId } else emptyMap()
        val textVecs = if (q.vecText) {
            val ids = fetchFrames.flatMap { m -> moments[momentIdOf(m, recByWid[m.wireFrameId])]?.let { mj -> memoryIdsOf(mj, m.frameId).mapNotNull { it.str("id") } }.orEmpty() }.distinct()
            ids.chunked(CHUNK).flatMap { dump.memoryVectorsOf(it) }.groupBy { it.memoryId }
        } else emptyMap()
        val deadNear = metas.values.mapNotNull { it.nearDupOf }.distinct().chunked(CHUNK).flatMap { dump.tombstonedFrames(it) }.toSet()
        val b64 = java.util.Base64.getEncoder()

        val out = HashMap<String, FrameJoin>()
        for (rec in recs) {
            val wid = rec.str("wid") ?: continue
            val ts = rec.lng("ts") ?: 0L; val tz = rec.lng("tz")?.toInt() ?: 0
            val meta = metas[wid]
            if (wid in oversize) { out[wid] = FrameJoin.Oversize; continue }
            if (wid in deferred) { out[wid] = FrameJoin.Deferred; continue }
            if (meta == null) { out[wid] = if (now - ts > GONE_AFTER_MS) FrameJoin.Gone else FrameJoin.Joined(null); continue } // not (yet) in the database
            val mid = momentIdOf(meta, rec)
            if (meta.frameId in tombFrames || (mid != null && mid in deadMoments)) { out[wid] = FrameJoin.Gone; continue }
            val mom = mid?.let { moments[it] }
            val loc = mom?.get("location") as? JsonObject
            val lat = loc?.dbl("lat"); val lon = loc?.dbl("lon"); val at = loc?.lng("atMs")
            val cardKind = (mom?.get("placeCards") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.firstOrNull { it.str("frameId") == meta.frameId }?.str("kind")
            val place = ActivityDerive.place(lat, lon, pins, cardKind)
            val speed = if (lat != null && lon != null && at != null) {
                val prev = points.filter { it.atMs < at && it.momentId != mid }.maxByOrNull { it.atMs }
                ActivityDerive.speed(at, lat, lon, prev?.atMs, prev?.lat, prev?.lon, loc.str("speedClass"))
            } else null
            val scene = mom?.str("sceneId")?.let { scenes[it] }
            val capMs = meta.capturedAtMs ?: rec.lng("cap") ?: ts
            val frameMems = mom?.let { memoryIdsOf(it, meta.frameId) }.orEmpty()
            val intent = meta.intentLabel
            val recCtx = rec["ctx"] as? JsonObject; val recPh = rec["ph"] as? JsonObject
            out[wid] = FrameJoin.Joined(buildJsonObject {
                put("frameId", meta.frameId); put("momentId", mid); put("sceneId", mom?.str("sceneId")); put("sceneActivity", scene?.activity)
                put("clusterId", meta.clusterId); put("nearDupOf", meta.nearDupOf?.takeIf { it !in deadNear }); put("salience", meta.salience); put("blur", meta.blur); put("phash", photos[meta.frameId]?.phash ?: meta.phash); put("dhash", meta.dhash)
                put("intent", if (intent != null) buildJsonObject { put("l", intent); put("c", meta.intentConf) } else JsonNull)
                put("imageVectorSpace", meta.imageVectorSpace); put("hasPhoto", photos[meta.frameId]?.path?.isNotBlank() == true)
                put("place", buildJsonObject { put("cls", place.cls); put("pinId", place.pinId); put("src", place.src) })
                put("speed", if (speed != null) buildJsonObject { if (!speed.kmh.isNaN()) put("kmh", speed.kmh); put("cls", speed.cls) } else JsonNull)
                put("hour", ActivityDerive.hour(capMs, tz)); put("dow", ActivityDerive.dow(capMs, tz))
                if (q.text) put("text", mom?.str("text"))
                put("memories", JsonArray(frameMems.map { m -> buildJsonObject { put("id", m.str("id")); put("type", m.str("type")); put("tier", m.str("tier")); put("conf", m.dbl("confidence")); if (q.text) put("text", m.str("text")) } }))
                put("marks", JsonArray(marks.filter { kotlin.math.abs(it.atMs - capMs) <= MARK_WINDOW_MS }.map { l -> buildJsonObject { put("id", l.labelId); put("dtMs", l.atMs - capMs); put("name", l.name) } }))
                put("weak", buildJsonObject {
                    put("ctx", recCtx?.str("st")); put("motion", rec.str("mo")); put("place", place.cls); put("speed", speed?.cls); put("intent", intent); put("sceneActivity", scene?.activity); put("phoneUse", (recPh?.get("use") as? JsonPrimitive)?.content?.toBooleanStrictOrNull())
                })
                put("labels", JsonArray(emptyList()))
                if (q.loc) put("loc", if (lat != null && lon != null) buildJsonObject { put("lat", lat); put("lon", lon); put("accuracyM", loc.dbl("accuracyM")) } else JsonNull)
                if (q.vecImage || q.vecText) put("vec", buildJsonObject {
                    if (q.vecImage) {
                        val row = imageVecs[meta.frameId]?.let { rows -> rows.firstOrNull { it.spaceId == meta.imageVectorSpace } ?: rows.firstOrNull() }
                        put("image", if (row != null) buildJsonObject { put("space", row.spaceId); put("dim", row.blob.size / 4); put("b64", b64.encodeToString(row.blob)) } else JsonNull)
                    }
                    if (q.vecText) put("text", JsonArray(frameMems.mapNotNull { it.str("id") }.flatMap { id -> textVecs[id].orEmpty().map { v -> buildJsonObject { put("memoryId", id); put("space", v.spaceId); put("dim", v.blob.size / 4); put("b64", b64.encodeToString(v.blob)) } } }))
                })
            })
        }
        return out
    }

    /** The wire id of a production photo id (`[<archiveMs>_]rokid_<rxMs>_<wire>.v2`, `RokidFrameInbox.frameIdOf`), or null when the id is not that shape. */
    private fun receiptWire(photoId: String): String? = RECEIPT.matchEntire(photoId)?.groupValues?.get(1)

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun JsonObject.lng(k: String): Long? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.toLongOrNull()
    private fun JsonObject.dbl(k: String): Double? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.toDoubleOrNull()

    override suspend fun pins(): List<JsonObject> {
        val list = pinSource()
        val linked = list.mapNotNull { it.momentId }.distinct()
        val dead = linked.chunked(CHUNK).flatMap { dump.tombstonedMoments(it) }.toSet()
        return list.sortedBy { it.id }.map { p ->
            buildJsonObject {
                put("id", p.id); put("name", p.name); put("kind", p.kind); put("lat", p.lat); put("lon", p.lon); put("radiusM", p.radiusM); put("parentId", p.parentId); put("note", p.note)
                put("momentId", p.momentId?.takeIf { it !in dead }); put("pinnedAt", p.pinnedAt)
            }
        }
    }

    override suspend fun photo(frameId: String): DumpPhoto? {
        val f = dump.framesByIds(listOf(frameId)).firstOrNull() ?: return null // a tombstoned or deleted photo has no row here
        if (f.path.isBlank() || java.io.File(f.path).length() > DumpSource.MAX_PHOTO_BYTES) return null
        val bytes = readPhoto(f.path) ?: return null
        if (bytes.size > DumpSource.MAX_PHOTO_BYTES) return null
        val type = sniff(bytes) ?: return null
        if (dump.framesByIds(listOf(frameId)).isEmpty()) return null // forgotten while the file was read
        return DumpPhoto(bytes, type)
    }

    private fun splitCursor(c: String?): Pair<Long, String>? {
        if (c.isNullOrEmpty()) return null
        val i = c.indexOf(':'); if (i <= 0) return null
        return (c.substring(0, i).toLongOrNull() ?: return null) to c.substring(i + 1)
    }

    private fun idAtOrNull(ms: Long): String? = try { MomentId.ofMs(ms) } catch (e: IllegalArgumentException) { null }

    companion object {
        private const val CHUNK = 400
        private const val BATCH = 25 // frame records joined together: the working set of a page stays small whatever the limit
        private const val MARK_WINDOW_MS = 60_000L
        private const val GONE_AFTER_MS = 24 * 3_600_000L
        private const val SIGLIP = "siglip2"
        private const val MIN_ID = "00000000"
        private const val MAX_ID = "ffffffff"

        private val RECEIPT = Regex("^(?:[0-9]+_)?rokid_[0-9]+_(.+)\\.v2$")
        private const val VEC_ROW_OVERHEAD = 120L
        private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        internal fun sniff(b: ByteArray): String? = when {
            b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "image/jpeg"
            b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> "image/png"
            b.size >= 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
            else -> null
        }
    }
}
