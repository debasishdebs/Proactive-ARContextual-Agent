package com.rokid.context.phone.canvas.api

import android.content.Context
import androidx.room.withTransaction
import com.rokid.context.ai.AiGraph
import com.rokid.context.ai.Role
import com.rokid.context.ai.contract.PromptKey
import com.rokid.context.ai.canvas.ExtractComposite
import com.rokid.context.ai.canvas.InterpretableShape
import com.rokid.context.ai.canvas.FlowPlan
import com.rokid.context.ai.canvas.LiveShape
import com.rokid.context.ai.canvas.FrameFact
import com.rokid.context.ai.canvas.InnerFlow
import com.rokid.context.ai.canvas.NodeTypes
import com.rokid.context.ai.canvas.ParamSpec
import com.rokid.context.ai.canvas.PhotoScope
import com.rokid.context.ai.canvas.PipelineDiff
import com.rokid.context.ai.canvas.Problem
import com.rokid.context.ai.canvas.Pipeline
import com.rokid.context.ai.canvas.PipelineFlows
import com.rokid.context.ai.canvas.PipelineJson
import com.rokid.context.ai.canvas.PipelineHash
import com.rokid.context.ai.canvas.PipelineNode
import com.rokid.context.ai.canvas.PipelineValidator
import com.rokid.context.canvas.AbSpec
import com.rokid.context.canvas.AbStarted
import com.rokid.context.canvas.AskDebug
import com.rokid.context.canvas.AskDebugPhotos
import com.rokid.context.canvas.CanvasPublisher
import com.rokid.context.canvas.CanvasRepository
import com.rokid.context.canvas.CanvasRunner
import com.rokid.context.canvas.ConfirmTokens
import com.rokid.context.canvas.Estimate
import com.rokid.context.canvas.Executors
import com.rokid.context.canvas.NodeExecutor
import com.rokid.context.canvas.LiveMode
import com.rokid.context.canvas.ModelLabel
import com.rokid.context.canvas.PhotoLoad
import com.rokid.context.canvas.PhotoSource
import com.rokid.context.canvas.RunContext
import com.rokid.context.canvas.RunUsage
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.frames.FrameImages
import com.rokid.context.memory.db.CanvasDao
import com.rokid.context.memory.db.CanvasMaintenance
import com.rokid.context.memory.db.CanvasPipelineVersionEntity
import com.rokid.context.memory.db.CanvasPublishEntity
import com.rokid.context.memory.db.CanvasRunEntity
import com.rokid.context.memory.db.CanvasScoreEntity
import com.rokid.context.orchestration.AnswerService
import com.rokid.context.orchestration.ExtractSave
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.orchestration.PipelineRecords
import com.rokid.context.phone.canvas.server.CanvasAuth
import com.rokid.context.prompt.LineDiff
import com.rokid.context.prompt.PromptDraft
import com.rokid.context.work.frames.FramePhotos
import com.rokid.context.work.frames.KeyframeGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The wiring of the canvas API to the repository, runner, publisher, DAO, frames and the AI graph.
 * Hold exactly ONE instance per process: [CanvasPublisher] serialises publish and rollback with its own mutex and
 * [CanvasRunner] allows one run at a time, so both are only correct behind a single backend. Use [create].
 */
class CanvasBackendImpl(
    private val app: Context,
    private val ai: AiGraph,
    private val dao: CanvasDao,
    private val repo: CanvasRepository,
    /** The one publisher of the process: the capture-plan publisher shares it, so publish and rollback of every kind are serialised by one lock. */
    val publisher: CanvasPublisher,
    private val runner: CanvasRunner,
    private val scope: CoroutineScope,
    private val auth: CanvasAuth,
    private val lan: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val askDebug: Lazy<AskDebug>,
    /** The read-only retrieval of `POST /api/retrieve/debug` (same Ask retriever, no model). */
    private val retrieveDebug: Lazy<com.rokid.context.canvas.RetrieveDebug>,
    private val thumbnailer: (ByteArray) -> ByteArray? = { FrameImagesHttp.thumbnail(it) },
    /** Slice 3a (Task 28): the capture-plan publisher, read at call time (null until it is composed): Undo latest is group-aware through it. */
    private val plans: () -> com.rokid.context.canvas.plan.CapturePlanPublisher? = { null },
    /** 3b WP6: the helper job port (WP8 builds `py.fn` over it); null when no helper is bound. */
    val helperJobs: com.rokid.context.canvas.helper.HelperJobPort? = null,
    /** Moment-lite: the read-only resolver behind `GET /api/moments` (the runner holds the same one for Moment runs). */
    private val momentResolver: com.rokid.context.canvas.moment.MomentResolver = com.rokid.context.canvas.moment.MomentResolver(
        com.rokid.context.canvas.moment.DaoMomentSource(dao, MemoryGraph.get(app).db.canvasSlice3Dao(), MemoryGraph.get(app).db.momentDao()),
    ),
    /** The one real Ask of `POST /api/ask/eval` (source `canvas_eval`); tests pass a service over their own graph. */
    private val evalAsk: suspend (String) -> com.rokid.context.orchestration.AskOutcome = { q -> com.rokid.context.orchestration.AskActions.askFrom(app, q, com.rokid.context.orchestration.AskActions.EVAL_SOURCE) },
) : CanvasBackend, TestRunPort {
    /** Scenes: the read-only executor behind `GET /api/scenes`. */
    private val sceneExec = com.rokid.context.canvas.moment.SceneInputExecutor(MemoryGraph.get(app).db)
    companion object {
        /** The most frame rows one Test run window reads (the picker then keeps at most 50). */
        const val TEST_RUN_MAX_FRAMES = 2_000

        private val pretty = Json { prettyPrint = true }
        private const val NOT_SET = "not set"
        private const val LIVE_BATCH_NODE = "_batch"
        private const val ASK_LIST_LIMIT = 50
        /** Characters of a memory's text an eval Ask returns per source (enough for the judge; the full text stays on GET /api/frames/:id). */
        private const val EVAL_SNIPPET = 400
        private const val ASK_ANSWER_PREVIEW = 140
        /** Fixed text for a pipeline JSON that cannot be decoded (never the decoder's message, never the input). */
        const val UNDECODABLE = "The pipeline JSON is not valid."
        /** The Ask debug view's template editor names the Answer prompt with this type (it has no pipeline node). */
        const val ASK_ANSWER = "ask.answer"

        internal fun problemJson(p: Problem): JsonObject = buildJsonObject {
            put("text", p.text)
            p.nodeId?.let { put("nodeId", it) }
            p.edge?.let { e -> put("edge", buildJsonObject { put("from", e.from); put("to", e.to); e.`when`?.let { w -> put("when", w) } }) }
        }

        /** `{problems, warnings, callRange:[min,max]}` of the interpreter shape (S33). */
        internal fun interpretableJson(p: Pipeline?): JsonObject {
            if (p == null) return buildJsonObject {
                put("problems", JsonArray(listOf(JsonPrimitive(UNDECODABLE)))); put("warnings", JsonArray(emptyList()))
                put("callRange", JsonArray(listOf(JsonPrimitive(0.0), JsonPrimitive(0.0))))
            }
            val (min, max) = InterpretableShape.callRange(p)
            return buildJsonObject {
                put("problems", JsonArray(InterpretableShape.problems(p).map { JsonPrimitive(it) }))
                put("warnings", JsonArray(InterpretableShape.warnings(p).map { JsonPrimitive(it) }))
                put("callRange", JsonArray(listOf(JsonPrimitive(min), JsonPrimitive(max))))
            }
        }

        /** Frames the runner reads through the same loader as live extraction: archived keyframes, sealed ones opened. */
        fun photoSource(app: Context) = PhotoSource { ids ->
            val l = FramePhotos.load(app, ids)
            PhotoLoad(l.photos, l.gone + l.unseen)
        }

        /** The one place the pieces are built; [photos] and [hot] default to the production readers (tests may pass their own). */
        fun create(
            app: Context,
            ai: AiGraph,
            auth: CanvasAuth,
            lan: () -> Boolean,
            scope: CoroutineScope,
            photos: PhotoSource = photoSource(app),
            hot: () -> Boolean = { KeyframeGraph.get(app).power.severe() },
            clock: () -> Long = System::currentTimeMillis,
            /** The Ask retrieval of the debug view (no backlog extraction: a view must not start model work). Tests pass their own. */
            answers: () -> AnswerService = { AnswerService.forApp(app, extractFirst = false) },
            /** The Ask photo gate of a replay; [AskPhotoBinding] by default, which refuses every photo until a gate is bound. */
            askPhotos: () -> AskDebugPhotos = AskPhotoBinding::current,
            thumbnailer: (ByteArray) -> ByteArray? = { FrameImagesHttp.thumbnail(it) },
            plans: () -> com.rokid.context.canvas.plan.CapturePlanPublisher? = { null },
            /** Task 33: the process's ONE publisher (the plan graph's), so slice 2 publishes and the plan groups share a lock; null builds its own (tests). */
            sharedPublisher: CanvasPublisher? = null,
            /** 3b WP6: the laptop-helper job port the experiment executor (WP8) submits through; null = no helper. Nothing here uses it yet. */
            helperJobs: com.rokid.context.canvas.helper.HelperJobPort? = null,
            /** 3b WP6: extra node executors (WP8's `py.fn`), composed beside the built-in ones; none by default. A type that a built-in already owns is refused. */
            extraExecutors: Map<String, NodeExecutor> = emptyMap(),
            /** 3b WP8: the ONE call-side logger the runner writes its count-only lines to (production: the gated core port). */
            log: com.rokid.context.canvas.helper.CanvasLogSink = com.rokid.context.phone.log.PhoneLogging.canvasPort(),
            /** The eval Ask (see the constructor); null = the production path. */
            evalAsk: (suspend (String) -> com.rokid.context.orchestration.AskOutcome)? = null,
        ): CanvasBackendImpl {
            val dao = MemoryGraph.get(app).db.canvasDao()
            val repo = CanvasRepository(dao, { key -> ai.prompts.active(key).template }, clock)
            val publisher = sharedPublisher ?: CanvasPublisher(dao, ai.prompts, { key, draft -> ai.testBed.compatibility(key, draft) }, clock, CanvasPublisher.inTransaction(MemoryGraph.get(app).db), { com.rokid.context.orchestration.DeliveryEnvironment.caps() })
            val momentResolver = com.rokid.context.canvas.moment.MomentResolver(com.rokid.context.canvas.moment.DaoMomentSource(dao, MemoryGraph.get(app).db.canvasSlice3Dao(), MemoryGraph.get(app).db.momentDao()))
            // Canvas v2.2: the model, classifier, router and rule node types exist only while Developer mode AND the flag canvasModelNodes are on (both default OFF; unreadable = OFF)
            NodeTypes.modelNodesEnabled = {
                val dev = app.getSharedPreferences(com.rokid.context.phone.canvas.DeveloperModeStore.PREFS, android.content.Context.MODE_PRIVATE).getBoolean(com.rokid.context.phone.canvas.DeveloperModeStore.KEY, false)
                dev && com.rokid.context.orchestration.forget.DeveloperFlags.canvasModelNodes(app)
            }
            val runner = CanvasRunner(
                dao, photos, composeExecutors(extraExecutors),
                // codex r10: every photo upload of a run is re-checked live by the router (liveness read at the run's start: a Delete all since then drops it)
                { runId -> RunContext(runId, ai.runner, ai.router, ai.prompts, ai.persona, { role -> ai.bindings.get(role) }, liveness = com.rokid.context.work.frames.FrameLiveness.forApp(app),
                    modelPrivacy = { com.rokid.context.ai.resolve.ModelPrivacyStore.get(app).current() }, boundBackend = { role -> boundBackendOf(ai, role) }) },
                ConfirmTokens(clock), hot, clock, log = log, moments = momentResolver, scenes = com.rokid.context.canvas.moment.DaoSceneRunSource(MemoryGraph.get(app).db, momentResolver),
                // the hub's recent watch values, read at the time of a watch run (null hub = none); no route or page starts a watch run yet
                watch = com.rokid.context.canvas.WatchRunSource { from, to -> com.rokid.context.phone.hub.HubGraph.contextHub?.watchRing?.recent(from, to).orEmpty() },
                preflight = { p -> com.rokid.context.canvas.ModelNodePreflight.reasons(p, { com.rokid.context.ai.resolve.ModelPrivacyStore.get(app).current() }, { role -> boundBackendOf(ai, role) }) },
            )
            val askDebug = lazy {
                AskDebug(dao, answers(), ai.runner, ai.prompts, { ai.persona }, compatibilityOf(ai), photos = LiveBoundPhotos(askPhotos),
                    liveness = { gen -> com.rokid.context.work.frames.FrameLiveness.forApp(app, gen) })
            }
            return CanvasBackendImpl(app, ai, dao, repo, publisher, runner, scope, auth, lan, clock, askDebug, lazy { com.rokid.context.canvas.RetrieveDebug(answers(), live = { ids -> com.rokid.context.memory.forget.ForgetFence.liveIds(MemoryGraph.get(app).db, ids) }) }, thumbnailer, plans, helperJobs, momentResolver, evalAsk ?: { q -> com.rokid.context.orchestration.AskActions.askFrom(app, q, com.rokid.context.orchestration.AskActions.EVAL_SOURCE) })
        }

        /** Canvas v2.2: Offline/online kind of the endpoint [role] is bound to now (null = none or unreadable: fail closed). A local llama.cpp model is OFFLINE; every other kind is ONLINE (the router still refuses remote reach under Offline only). */
        internal suspend fun boundBackendOf(ai: AiGraph, role: Role): com.rokid.context.core.net.Backend? = try {
            ai.bindings.get(role)?.let { b -> ai.endpoints.byId(b.endpointId) }?.let { e ->
                if (e.kind == com.rokid.context.ai.EndpointKind.LLAMACPP_LOCAL) com.rokid.context.core.net.Backend.OFFLINE else com.rokid.context.core.net.Backend.ONLINE
            }
        } catch (c: kotlin.coroutines.cancellation.CancellationException) { throw c } catch (e: Exception) { null }

        /** The built-in executors plus the v2.2 model-node executors (their types resolve only while the flag is on) plus [extra]; an extra executor never replaces a built-in node type. */
        internal fun composeExecutors(extra: Map<String, NodeExecutor>): Map<String, NodeExecutor> {
            val base = Executors.all() + com.rokid.context.canvas.ModelNodeExecutors.all()
            require(extra.keys.none { it in base }) { "an extra executor may not replace a built-in node" }
            return base + extra
        }

        /** The gate is read at every call, so a gate bound after the first Ask view is the one used (and nothing bound is [AskDebugPhotos.Refuse]). */
        private class LiveBoundPhotos(private val source: () -> AskDebugPhotos) : AskDebugPhotos {
            override suspend fun allowed() = source().allowed()
            override suspend fun recall(question: String, nowMs: Long) = source().recall(question, nowMs)
        }

        /** The real TestBed gate (`ai.testBed::compatibility`): a replay whose draft the bound endpoints cannot compile is refused as `incompatible`. */
        internal fun compatibilityOf(ai: AiGraph): suspend (PromptKey, PromptDraft) -> List<String> = { key, draft -> ai.testBed.compatibility(key, draft) }
    }

    /** True while an experiment run is executing (the service's idle rule never stops the server then). */
    fun runActive(): Boolean = runner.active.value != null

    /** Asks the active run (if any) to stop at its next chunk boundary. */
    fun cancelActiveRun() { runner.active.value?.let { runner.cancel(it) } }

    private val startLock = Mutex()
    @Volatile private var started = false

    /**
     * Seeds the built-in pipelines and marks runs a process death left RUNNING as interrupted. Runs once (later calls do nothing);
     * every route that reads or starts canvas data calls it first, so the app may also call it up front when the server starts.
     */
    suspend fun start() {
        if (started) return
        startLock.withLock {
            if (started) return
            repo.ensureBuiltIns()
            runner.recoverAtStart()
            started = true
        }
    }

    // ---- session ----

    override suspend fun session(token: String): JsonObject = buildJsonObject {
        put("lan", lan())
        put("idleTimeoutMs", CanvasAuth.IDLE_MS)
        put("maxAgeMs", CanvasAuth.MAX_AGE_MS)
    }

    override suspend fun logout(token: String) = auth.logout(token)

    // ---- registry ----

    override fun nodeTypes(): JsonArray = JsonArray(NodeTypes.available().map { t ->
        buildJsonObject {
            put("type", t.type)
            put("label", t.label)
            put("version", t.version)
            put("inputs", JsonArray(t.inputs.map { JsonPrimitive(it.name) }))
            put("output", t.output.name)
            put("promptKey", t.promptKey?.name)
            put("branches", JsonArray(t.branches(JsonObject(emptyMap())).map { JsonPrimitive(it) }))
            put("branchesFromCases", t.type == NodeTypes.SWITCH)
            put("params", JsonArray(if (t.params.specs.isEmpty()) paramsOf(t.type) else t.params.specs.map { paramJson(it) }))
            put("short", t.short.ifEmpty { t.type.substringAfterLast('.') })
            put("category", t.category.label)
            put("family", t.family.label) // the palette group: Source, Aggregate, Process, Condition, Outcome
            put("palette", t.palette) // exactly one photo input per pipeline: not offered
            put("domain", t.domain.name)
            put("domainFromParams", t.domainFromParams)
            put("executor", t.executor.name)
            put("root", t.root)
            put("sinceSchema", t.sinceSchema)
            put("liveable", t.liveable)
            put("hint", t.hint)
            t.inner?.let { put("inner", innerJson(it)) }
            put("cost", buildJsonObject { put("modelCalls", t.cost.modelCalls); put("rtOps", t.cost.rtOps); put("cpuClass", t.cost.cpuClass) })
        }
    })

    private fun innerJson(f: InnerFlow): JsonObject = buildJsonObject {
        put("nodes", JsonArray(f.nodes.map { n -> buildJsonObject { put("id", n.id); put("label", n.label); put("kind", n.kind) } }))
        put("wires", JsonArray(f.wires.map { w -> buildJsonObject { put("from", w.from); put("to", w.to); put("port", w.port) } }))
        put("exposed", JsonArray(f.exposed.map { e ->
            buildJsonObject { put("param", e.param); put("node", e.node); if (e.col.isNotEmpty()) { put("row", e.row); put("col", e.col); e.default?.let { put("default", it) } } }
        }))
        if (f.note.isNotEmpty()) put("note", JsonArray(f.note.map { JsonPrimitive(it) }))
    }

    private fun paramJson(s: ParamSpec): JsonObject = buildJsonObject {
        put("name", s.name); put("kind", s.kind.wire)
        if (s.label.isNotEmpty()) put("label", s.label)
        s.min?.let { put("min", num(it)) }
        s.max?.let { put("max", num(it)) }
        s.step?.let { put("step", num(it)) }
        s.default?.let { put("default", it) }
        if (s.options.isNotEmpty()) put("options", JsonArray(s.options.map { JsonPrimitive(it) }))
        if (s.maxLen > 0) put("maxLen", s.maxLen)
        put("sweep", s.sweep)
        s.table?.let { tb ->
            put("table", buildJsonObject {
                put("rows", JsonArray(tb.rows.map { JsonPrimitive(it) }))
                put("cols", JsonArray(tb.cols.map { c ->
                    buildJsonObject {
                        put("name", c.name); put("label", c.label); put("kind", c.kind.wire)
                        c.min?.let { put("min", num(it)) }
                        c.max?.let { put("max", num(it)) }
                        put("blankable", c.blankable); put("allowZero", c.allowZero)
                        c.group?.let { put("group", it) }
                    }
                }))
            })
        }
    }

    /** Whole numbers print as integers, so 4.0 is 4 on the wire. */
    private fun num(d: Double): JsonPrimitive = if (d == Math.floor(d) && Math.abs(d) < 1e12) JsonPrimitive(d.toLong()) else JsonPrimitive(d)

    private fun param(name: String, kind: String, extra: Map<String, Int> = emptyMap()) =
        buildJsonObject { put("name", name); put("kind", kind); extra.forEach { (k, v) -> put(k, v) } }

    /** The slice 2 types keep their editor param descriptors here (their v1 descriptors have no [ParamSchema]). */
    private fun paramsOf(type: String): List<JsonObject> = when (type) {
        NodeTypes.VISION_EXTRACT -> listOf(JsonObject(param("batch", "int", mapOf("min" to 1, "max" to ExtractSave.MAX_BATCH)) + ("default" to JsonPrimitive(ExtractComposite.DEFAULT_BATCH))), param("prompt", "prompt"))
        NodeTypes.CRITIC -> listOf(param("prompt", "prompt"))
        NodeTypes.PROMPT -> listOf(param("role", "role"), param("template", "text"), param("schema", "schema"), param("images", "bool"), param("name", "text"))
        NodeTypes.SWITCH -> listOf(JsonObject(param("field", "text") + ("default" to JsonPrimitive("activity"))), param("cases", "labels"))
        else -> emptyList()
    }

    // ---- pipelines ----

    private fun versionJson(v: CanvasPipelineVersionEntity) = buildJsonObject {
        put("version", v.version); put("hash", v.hash); put("note", v.note); put("frozenAt", v.frozenAt)
    }

    /** A frozen version with its OWN publish-relevant shape (Task 12 fix): the dialog prices the version it publishes, not the draft. */
    private fun versionWithShape(v: CanvasPipelineVersionEntity): JsonObject {
        val p = PipelineJson.decode(v.json).getOrNull()
        return JsonObject(versionJson(v) + mapOf("liveShape" to JsonPrimitive(p != null && LiveShape.matches(p)), "flow" to JsonPrimitive(p != null && FlowPlan.isFlow(p)), "interpretable" to interpretableJson(p)))
    }

    private suspend fun liveJson(id: String): JsonElement =
        dao.activePublishes().firstOrNull { it.kind == CanvasPublisher.KIND_PROMPTS && it.pipelineId == id }?.let { buildJsonObject { put("version", it.version) } } ?: JsonNull

    override suspend fun pipelines(): JsonArray {
        start()
        return JsonArray(repo.list().map { e ->
            buildJsonObject {
                put("id", e.id); put("name", e.name); put("builtIn", e.builtIn); put("draftRev", e.draftRev)
                put("versions", JsonArray(dao.versions(e.id).map(::versionJson)))
                put("live", liveJson(e.id))
            }
        })
    }

    override suspend fun pipeline(id: String): JsonObject? {
        start()
        val e = repo.get(id) ?: return null
        val p = PipelineJson.decode(e.draftJson).getOrNull()
        val detailed = if (p == null) listOf(Problem(UNDECODABLE)) else PipelineValidator.problems(p)
        val problems = detailed.map { it.text }
        val prompts = buildJsonObject {
            p?.nodes?.forEach { n ->
                val key = NodeTypes.byType(n.type)?.promptKey ?: return@forEach
                val a = ai.prompts.active(key)
                put(n.id, buildJsonObject { put("template", a.template); put("schema", a.outputSchema); put("version", a.version) })
            }
        }
        return buildJsonObject {
            put("id", e.id); put("name", e.name)
            put("json", e.draftJson)
            put("draftRev", e.draftRev)
            put("builtIn", e.builtIn)
            put("problems", JsonArray(problems.map { JsonPrimitive(it) }))
            put("problemsDetailed", JsonArray(detailed.map(::problemJson)))
            put("interpretable", interpretableJson(p))
            put("layout", p?.let { runCatching { PipelineFlows.layoutJson(it) }.getOrNull() } ?: emptyLayout)
            put("versions", JsonArray(dao.versions(id).map(::versionWithShape)))
            put("liveShape", p != null && LiveShape.matches(p))
            put("live", liveJson(id))
            put("activePrompts", prompts)
        }
    }

    private val emptyLayout = buildJsonObject { put("layers", 0); put("columns", 0); put("cells", JsonObject(emptyMap())) }

    override suspend fun duplicate(from: String, name: String): String {
        start()
        val id = from.substringBefore('@')
        val version = from.substringAfter('@', "").toIntOrNull()
        return try {
            repo.duplicate(id, version, name)
        } catch (e: IllegalArgumentException) {
            if (e.message == "source_not_found") throw NoSuchElementException("source") else throw e
        }
    }

    override suspend fun saveDraft(id: String, json: String, rev: Int): CanvasRepository.SaveResult {
        start()
        if (repo.get(id) == null) throw NoSuchElementException("pipeline")
        return repo.saveDraft(id, json, rev)
    }

    override suspend fun deletePipeline(id: String): Boolean {
        start()
        if (repo.get(id) == null) throw NoSuchElementException("pipeline")
        return repo.delete(id)
    }

    override suspend fun freeze(id: String, note: String, draftRev: Int?): JsonObject {
        start()
        if (repo.get(id) == null) throw NoSuchElementException("pipeline")
        val v = repo.freeze(id, note, draftRev)
        return buildJsonObject { put("version", v.version); put("hash", v.hash) }
    }

    override suspend fun validate(json: String): JsonObject {
        val p = PipelineJson.decode(json).getOrNull() ?: return buildJsonObject {
            put("problems", JsonArray(listOf(buildJsonObject { put("text", UNDECODABLE) })))
            put("layout", JsonNull)
            put("liveShape", false)
            put("interpretable", interpretableJson(null))
        }
        return buildJsonObject {
            put("problems", JsonArray(PipelineValidator.problems(p).map(::problemJson)))
            put("layout", runCatching { PipelineFlows.layoutJson(p) }.getOrNull() ?: JsonNull)
            put("liveShape", LiveShape.matches(p))
            put("interpretable", interpretableJson(p))
        }
    }

    private suspend fun diffSide(id: String, token: String): Pipeline? {
        val json = if (token == "draft") repo.get(id)?.draftJson else token.toIntOrNull()?.let { dao.version(id, it)?.json }
        return json?.let { PipelineJson.decode(it).getOrNull() }
    }

    override suspend fun diff(id: String, a: String, b: String): JsonObject? {
        start()
        val pa = diffSide(id, a) ?: return null
        val pb = diffSide(id, b) ?: return null
        val d = PipelineDiff.of(pa, pb)
        fun edge(e: com.rokid.context.ai.canvas.PipelineEdge) = buildJsonObject { put("from", e.from); put("to", e.to); e.`when`?.let { put("when", it) } }
        return buildJsonObject {
            put("renamed", d.renamed)
            put("nodes", JsonArray(d.nodes.map { n -> buildJsonObject { put("nodeId", n.nodeId); put("kind", n.kind); put("params", JsonArray(n.params.map { JsonPrimitive(it) })) } }))
            put("edgesAdded", JsonArray(d.edgesAdded.map(::edge)))
            put("edgesRemoved", JsonArray(d.edgesRemoved.map(::edge)))
            put("prompts", JsonArray(d.prompts.map { pd ->
                buildJsonObject {
                    put("nodeId", pd.nodeId); put("part", pd.part)
                    put("lines", JsonArray(pd.lines.map { l -> buildJsonObject { put("op", l.kind.name.lowercase()); put("text", l.text) } }))
                }
            }))
        }
    }

    // ---- publish ----

    override suspend fun publish(id: String, version: Int): CanvasPublisher.Outcome = publisher.publish(id, version)

    /** Trace retention (S44): at most once an hour, on the canvas reads; debug data, so a failure is swallowed. */
    private val maintenance = CanvasMaintenance(dao, clock)
    private suspend fun prune() {
        try { maintenance.pruneTraces() } catch (e: CancellationException) { throw e } catch (e: Exception) { /* history only */ }
    }

    private fun publishJson(p: CanvasPublishEntity) = buildJsonObject {
        put("id", p.id); put("kind", p.kind); put("mode", p.mode); put("pipelineId", p.pipelineId); put("version", p.version); put("publishedAt", p.publishedAt)
        p.groupId?.let { put("groupId", it) }
        p.configHash?.let { put("configHash", it) }
    }

    override suspend fun activePublish(): JsonObject {
        prune()
        val active = dao.activePublishes()
        val p = active.firstOrNull { it.kind == CanvasPublisher.KIND_PROMPTS }
        val i = active.firstOrNull { it.kind == CanvasPublisher.KIND_INTERPRETER }
        return buildJsonObject {
            put("active", p != null)
            if (p != null) { put("publishId", p.id); put("pipelineId", p.pipelineId); put("version", p.version); put("publishedAt", p.publishedAt) }
            put("stack", JsonArray(active.map(::publishJson)))
            put("plan", active.firstOrNull { it.kind == CanvasPublisher.KIND_CAPTURE_PLAN }?.let(::publishJson) ?: JsonNull)
            put("interpreter", if (i == null) JsonNull else JsonObject(publishJson(i) + mapOf(
                "interpreted" to JsonPrimitive(dao.interpretedCount(i.id)), "fallbacks" to JsonPrimitive(dao.recentFallbacks(i.id, Int.MAX_VALUE)),
            )))
        }
    }

    override suspend fun publishInterpreter(id: String, version: Int, mode: LiveMode): CanvasPublisher.Outcome {
        start()
        return publisher.publishInterpreter(id, version, mode)
    }

    override suspend fun publishFlow(id: String, version: Int): CanvasPublisher.Outcome = publisher.publishFlow(id, version)

    override suspend fun publishHistory(limit: Int): JsonArray {
        prune()
        return JsonArray(dao.publishHistory(limit).map { p -> JsonObject(publishJson(p) + mapOf("rolledBackAt" to JsonPrimitive(p.rolledBackAt), "rollbackReason" to JsonPrimitive(p.rollbackReason))) })
    }

    override fun dataGeneration(): Long = com.rokid.context.orchestration.forget.ForgetActions.removals.get()

    override suspend fun live(limit: Int): JsonObject {
        prune()
        val pub = dao.activeInterpreter() ?: return buildJsonObject {
            put("active", false); put("interpreted", 0); put("fallbacks", 0); put("labels", JsonObject(emptyMap())); put("frames", JsonArray(emptyList()))
        }
        // the label of a photo is the branch its first switch took (the switch ids come from the published version)
        val switches = dao.version(pub.pipelineId, pub.version)?.json?.let { PipelineJson.decode(it).getOrNull() }
            ?.nodes?.filter { it.type == NodeTypes.SWITCH }?.map { it.id }.orEmpty()
        val frameIds = dao.traceFrames(pub.id, limit)
        val byFrame = if (frameIds.isEmpty()) emptyMap() else dao.tracesOfFrames(pub.id, frameIds).groupBy { it.frameId }
        val labels = LinkedHashMap<String, Int>()
        val frames = frameIds.map { f ->
            val rows = byFrame[f].orEmpty()
            val batch = rows.firstOrNull { it.nodeId == LIVE_BATCH_NODE }
            val label = switches.firstNotNullOfOrNull { sid -> rows.firstOrNull { it.nodeId == sid && it.status == "OK" }?.branch }
            if (label != null) labels[label] = (labels[label] ?: 0) + 1
            buildJsonObject {
                put("frameId", f)
                put("at", batch?.at ?: rows.maxOfOrNull { it.at } ?: 0L)
                put("label", label)
                put("batch", batch?.status)
                put("nodes", JsonArray(rows.filter { it.nodeId != LIVE_BATCH_NODE }.map { r ->
                    buildJsonObject { put("nodeId", r.nodeId); put("status", r.status); put("branch", r.branch); put("output", r.outputJson); put("error", r.error) }
                }))
            }
        }
        return buildJsonObject {
            put("active", true); put("publishId", pub.id); put("pipelineId", pub.pipelineId); put("version", pub.version); put("mode", pub.mode); put("publishedAt", pub.publishedAt)
            put("interpreted", dao.interpretedCount(pub.id)); put("fallbacks", dao.recentFallbacks(pub.id, Int.MAX_VALUE))
            put("labels", JsonObject(labels.mapValues { JsonPrimitive(it.value) }))
            put("frames", JsonArray(frames))
        }
    }

    /** Undo latest publish (S26): a publish of a group (a capture plan, its ASYNC interpreter) is undone as one unit, ASYNC first; anything else is slice 2's rollback. */
    override suspend fun rollback(expectedId: Long): CanvasPublisher.Outcome {
        val planner = plans()
        val newest = dao.activePublishes().firstOrNull()
        return if (planner != null && newest != null && newest.id == expectedId && (newest.groupId != null || newest.kind == CanvasPublisher.KIND_CAPTURE_PLAN)) planner.undoLatest(expectedId)
        else publisher.rollback(expectedId)
    }

    override suspend fun checkPrompt(nodeType: String, template: String, schema: String?): List<String> {
        // the Ask debug view's template editor (Task 12): the Answer prompt has no pipeline node, only its prompt key
        if (nodeType == ASK_ANSWER) return ai.testBed.compatibility(PromptKey.ANSWER, PromptDraft(template, schema))
        val type = NodeTypes.byType(nodeType) ?: return listOf("Unknown node type")
        type.promptKey?.let { return ai.testBed.compatibility(it, PromptDraft(template, schema)) }
        if (nodeType != NodeTypes.PROMPT) return listOf("This node has no prompt")
        // A free prompt has no contract to refine (no key), so only the schema's shape is checked.
        if (schema.isNullOrBlank()) return emptyList()
        val parsed = runCatching { Json.parseToJsonElement(schema) }.getOrNull()
        return if (parsed is JsonObject) emptyList() else listOf("Schema must be a JSON object")
    }

    // ---- frames ----

    override suspend fun frames(afterMs: Long?, beforeMs: Long, limit: Int, dwellOnly: Boolean): JsonArray =
        JsonArray((if (afterMs == null) dao.recentFrames(beforeMs, dwellOnly, limit) else dao.recentFramesBetween(afterMs, beforeMs, dwellOnly, limit)).map { r ->
            buildJsonObject {
                put("id", r.id); put("ts", r.ts); put("motion", r.motion); put("dwell", r.dwell); put("blur", r.blur); put("state", r.state)
                put("hasLiveMemories", r.liveCount > 0)
            }
        })

    override suspend fun frame(id: String): JsonObject? {
        val f = PipelineRecords.framesByIds(app, listOf(id)).firstOrNull() ?: return null
        val db = MemoryGraph.get(app).db
        val meta = db.frameMetaDao().get(id)
        val state = db.frameStateDao().get(id)
        val live = dao.liveMemories(id)
        return buildJsonObject {
            put("id", f.id); put("ts", f.ts); put("source", f.source)
            put("motion", meta?.motion); put("dwell", meta?.dwell); put("blur", meta?.blur); put("state", state?.state)
            put("hasLiveMemories", live.isNotEmpty())
            put("live", JsonArray(live.map { m -> buildJsonObject { put("id", m.id); put("text", m.text); put("type", m.type) } }))
        }
    }

    override suspend fun frameImage(id: String, thumb: Boolean): FrameImage? {
        val generation = MemoryWipe.generation.get()
        // framesByIds drops a tombstoned (forgotten) frame, an expired or deleted one (no row) and one whose file is gone
        val frame = PipelineRecords.framesByIds(app, listOf(id)).firstOrNull() ?: return null
        val bytes = withContext(Dispatchers.IO) {
            if (File(frame.path).length() > FrameImagesHttp.MAX_IMAGE_BYTES) null else FrameImages.readBytes(frame.path) // opened in memory; nothing is written
        } ?: return null
        if (bytes.size > FrameImagesHttp.MAX_IMAGE_BYTES) return null
        val type = FrameImagesHttp.sniff(bytes) ?: return null
        val image = if (!thumb) FrameImage(bytes, type) else withContext(Dispatchers.Default) { thumbnailer(bytes) }?.let { FrameImage(it, "image/jpeg") } ?: return null
        // like a live Ask (S35), as late as possible (after the decode, right before the answer is built): a Forget or a Delete all that landed
        // while the file was opened or decoded means nothing is served
        if (com.rokid.context.provenance.ProvenanceGate.isWiped(generation) || dao.tombstonedAmong(listOf(id)) > 0 || PipelineRecords.framesByIds(app, listOf(id)).isEmpty()) return null
        return image
    }

    // ---- runs ----

    private suspend fun loadPipeline(id: String, version: Int?): Pipeline? {
        start()
        val json = if (version != null) dao.version(id, version)?.json else repo.get(id)?.draftJson
        return PipelineJson.decode(json ?: throw NoSuchElementException("pipeline")).getOrNull()
    }

    private fun roleOf(n: PipelineNode): Role? {
        NodeTypes.byType(n.type)?.promptKey?.let { return it.role }
        if (n.type == NodeTypes.SUMMARY) return Role.SUMMARIZE // the fixed-text node runs on the same text role as an image-less Prompt
        if (n.type == com.rokid.context.ai.canvas.ModelNodeTypes.CLASSIFY || n.type == com.rokid.context.ai.canvas.ModelNodeTypes.ROUTE) return if ((n.params["images"] as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true") Role.VISION_EXTRACT else Role.SUMMARIZE
        if (n.type != NodeTypes.PROMPT) return null
        val named = (n.params["role"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { s -> Role.entries.firstOrNull { it.name == s } }
        val images = (n.params["images"] as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true"
        return named ?: if (images) Role.VISION_EXTRACT else Role.SUMMARIZE
    }

    private suspend fun label(n: PipelineNode): ModelLabel? {
        val role = roleOf(n) ?: return null
        val b = ai.bindings.get(role) ?: return ModelLabel(n.id, NOT_SET, "")
        return ModelLabel(n.id, ai.endpoints.byId(b.endpointId)?.name ?: NOT_SET, b.model)
    }

    override suspend fun estimate(pipelineId: String, version: Int?, frameIds: List<String>): Estimate {
        val p = loadPipeline(pipelineId, version) ?: return Estimate.Refused(listOf("pipeline is not readable"))
        return runner.estimate(p, scoped(p, frameIds), ::label)
    }

    /** The Photo node's settings narrow the chosen frames (estimate and start alike, so the token binds the same list). At the defaults the ids pass untouched and nothing is read. */
    private suspend fun scoped(p: Pipeline, frameIds: List<String>): List<String> {
        val s = PhotoScope.settingsOf(p)
        if (s.isDefault) return frameIds
        val g = MemoryGraph.get(app)
        val frames = g.frames.byIds(frameIds)
        val marks = if (s.markedOnly) g.db.canvasSlice3Dao().labels() else emptyList()
        val facts = frames.associate { f ->
            f.id to FrameFact(f.id, f.ts, f.source, marks.any { it.frameId == f.id || kotlin.math.abs(it.atMs - f.ts) <= PhotoScope.MARK_LINK_MS })
        }
        return PhotoScope.apply(s, frameIds, facts, clock())
    }

    override suspend fun moments(afterMs: Long, beforeMs: Long, limit: Int): JsonArray =
        JsonArray(momentResolver.window(afterMs, beforeMs - 1, limit).map { m ->
            buildJsonObject { put("id", m.id); put("startMs", m.startMs); put("type", m.type.name); put("photos", m.frames.size); put("memories", m.memories.size); put("marks", m.marks.size); put("text", m.text?.let { JsonPrimitive(it) } ?: JsonNull); put("errorReason", m.errorReason?.let { JsonPrimitive(it) } ?: JsonNull); m.sensor?.let { put("sensor", it.toJson()) } }
        })

    override suspend fun scenes(fromMs: Long, toMs: Long, limit: Int): JsonArray = sceneExec.toJson(sceneExec.run(fromMs, toMs, limit))

    override suspend fun estimateScenes(pipelineId: String, version: Int?, sceneIds: List<String>): Estimate {
        val p = loadPipeline(pipelineId, version) ?: return Estimate.Refused(listOf("pipeline is not readable"))
        return runner.estimateScenes(p, sceneIds, ::label)
    }

    override suspend fun startSceneRun(pipelineId: String, version: Int?, sceneIds: List<String>, token: String): String {
        val p = loadPipeline(pipelineId, version) ?: throw IllegalArgumentException("invalid_pipeline")
        return runner.startScenes(p, pipelineId, version, sceneIds, token, scope)
    }

    override suspend fun estimateMoments(pipelineId: String, version: Int?, momentIds: List<String>): Estimate {
        val p = loadPipeline(pipelineId, version) ?: return Estimate.Refused(listOf("pipeline is not readable"))
        return runner.estimateMoments(p, momentIds, ::label)
    }

    override suspend fun startMomentRun(pipelineId: String, version: Int?, momentIds: List<String>, token: String): String {
        val p = loadPipeline(pipelineId, version) ?: throw IllegalArgumentException("invalid_pipeline")
        return runner.startMoments(p, pipelineId, version, momentIds, token, scope)
    }

    override suspend fun startRun(pipelineId: String, version: Int?, frameIds: List<String>, token: String): String {
        val p = loadPipeline(pipelineId, version) ?: throw IllegalArgumentException("invalid_pipeline")
        return runner.start(p, pipelineId, version, scoped(p, frameIds), token, scope)
    }

    // ---- Canvas v2.1 Test run port (read-only helpers for TestRunRoutes; the routes are Developer-only and default OFF) ----

    override suspend fun facts(pipelineId: String, version: Int?): TestRunPort.Facts? {
        val p = try { loadPipeline(pipelineId, version) } catch (e: NoSuchElementException) { null } ?: return null
        val vision = p.nodes.filter { roleOf(it) == Role.VISION_EXTRACT }
        // fail closed: a vision node whose endpoint cannot be read counts as online
        val online = vision.any { boundBackendOf(ai, Role.VISION_EXTRACT) != com.rokid.context.core.net.Backend.OFFLINE }
        return TestRunPort.Facts(PipelineHash.of(p), online, p.nodes.any { it.type == NodeTypes.PY_FN }, vision.firstOrNull()?.let { label(it)?.endpoint })
    }

    override suspend fun frames(fromMs: Long, toMs: Long): List<com.rokid.context.canvas.window.PickerFrame> {
        val rows = dao.recentFramesBetween(fromMs, toMs, false, TEST_RUN_MAX_FRAMES)
        val live = rows.map { it.id }.chunked(200).flatMap { PipelineRecords.framesByIds(app, it).map { f -> f.id } }.toSet()
        val meta = MemoryGraph.get(app).db.frameMetaDao()
        return rows.map { r ->
            com.rokid.context.canvas.window.PickerFrame(r.id, r.ts, r.dwell == true, meta.get(r.id)?.nearDupOf != null, tombstoned = false, photoPresent = r.id in live)
        }
    }

    override suspend fun traceWindow(traceId: String): Pair<Long, Long>? =
        MemoryGraph.get(app).db.canvasSlice3Dao().readableTrace(traceId)
            // only a trace on the phone clock (an UNMAPPED one is refused: fail closed)
            ?.takeIf { it.clockQuality == com.rokid.context.memory.db.TraceClock.EXACT || it.clockQuality == com.rokid.context.memory.db.TraceClock.OFFSET_ESTIMATED }
            ?.let { t -> t.phoneEndMs?.let { e -> t.phoneStartMs to e } }

    /** The KEEP times are not read here yet (the glasses lane join is counts-only and needs a device check): null makes the e2e answer say so. */
    override suspend fun keeps(traceId: String): List<Long>? = null

    override fun busy(): Boolean = runner.active.value != null
    override fun offlineOnly(): Boolean = com.rokid.context.ai.resolve.ModelPrivacyStore.get(app).current() == com.rokid.context.core.net.ModelPrivacy.OFFLINE_ONLY
    override suspend fun replaySourceAvailable(runId: String): Boolean = com.rokid.context.canvas.window.DaoRecordedSource(dao, runId).available()

    override suspend fun start(pipelineId: String, version: Int?, frameIds: List<String>, token: String, replay: TestRunPort.ReplayAsk?): String {
        if (replay == null) return startRun(pipelineId, version, frameIds, token)
        val p = loadPipeline(pipelineId, version) ?: throw IllegalArgumentException("invalid_pipeline")
        val source = replay.fromRunId?.let { com.rokid.context.canvas.window.DaoRecordedSource(dao, it) }
        // the prompt version and the binding's model are what the executors record on their rows, so they are what a recorded row must have been made with
        val rr = com.rokid.context.canvas.window.RunReplay(source, replay.onMissLive, replay.seed) { n ->
            (NodeTypes.byType(n.type)?.promptKey?.let { ai.prompts.active(it).version }) to roleOf(n)?.let { ai.bindings.get(it)?.model }
        }
        return runner.start(p, pipelineId, version, scoped(p, frameIds), token, scope, rr)
    }

    override suspend fun determinism(replayRunId: String, sourceRunId: String): JsonObject? {
        val src = dao.run(sourceRunId) ?: return null
        dao.run(replayRunId) ?: return null
        val order = PipelineJson.decode(src.pipelineJson).getOrNull()?.let { topoOrder(it) } ?: return null
        val r = com.rokid.context.canvas.window.DeterminismReport.of(dao.items(sourceRunId), dao.items(replayRunId), order)
        return buildJsonObject {
            put("items", r.items); put("identical", r.identical); put("line", r.line)
            put("drifted", buildJsonObject { r.driftedNodes.toSortedMap().forEach { (k, v) -> put(k, v) } })
        }
    }

    /** Kahn order of the pipeline's nodes (ties by listed order): the first node whose row differs is where an item drifted. */
    private fun topoOrder(p: Pipeline): List<String> {
        val indeg = p.nodes.associate { it.id to p.edges.count { e -> e.to == it.id } }.toMutableMap()
        val out = ArrayList<String>(); val ready = ArrayDeque(p.nodes.map { it.id }.filter { indeg[it] == 0 })
        while (ready.isNotEmpty()) { val n = ready.removeFirst(); out += n; for (e in p.edges.filter { it.from == n }) { indeg[e.to] = indeg.getValue(e.to) - 1; if (indeg[e.to] == 0) ready.addLast(e.to) } }
        return out + p.nodes.map { it.id }.filter { it !in out }
    }

    override suspend fun estimateAb(a: PipelineRef, b: PipelineRef, frameIds: List<String>): Estimate {
        val pa = loadPipeline(a.pipelineId, a.version) ?: return Estimate.Refused(listOf("pipeline is not readable"))
        val pb = loadPipeline(b.pipelineId, b.version) ?: return Estimate.Refused(listOf("pipeline is not readable"))
        // each arm over the frames ITS OWN Photo node settings let through (never the other arm's): same photos + different pipelines, or different photos + the same pipeline
        return runner.estimateAb(pa, pb, scoped(pa, frameIds), scoped(pb, frameIds), ::label)
    }

    override suspend fun startAb(a: PipelineRef, b: PipelineRef, frameIds: List<String>, token: String): AbStarted {
        val pa = loadPipeline(a.pipelineId, a.version) ?: throw IllegalArgumentException("invalid_pipeline")
        val pb = loadPipeline(b.pipelineId, b.version) ?: throw IllegalArgumentException("invalid_pipeline")
        return runner.startAb(AbSpec(pa to a.version, a.pipelineId, pb to b.version, b.pipelineId), scoped(pa, frameIds), scoped(pb, frameIds), token, scope)
    }

    // ---- Ask debug: the composed prompt and the replay hold the user's memories. Served on authenticated routes only; nothing here logs them. ----

    override suspend fun asks(): JsonArray {
        start()
        return JsonArray(askDebug.value.list(ASK_LIST_LIMIT).map { a ->
            buildJsonObject {
                put("id", a.id); put("ts", a.ts)
                put("question", if (a.redacted) "" else a.question)
                put("answer", if (a.redacted) "" else a.answer.take(ASK_ANSWER_PREVIEW))
                put("rating", a.rating); put("redacted", a.redacted)
            }
        })
    }

    override suspend fun ask(id: String): JsonObject? {
        start()
        val v = askDebug.value.view(id) ?: return null
        return buildJsonObject {
            put("askId", v.askId); put("ts", v.ts); put("question", v.question); put("answer", v.answer)
            put("cited", JsonArray(v.cited.map { JsonPrimitive(it) })); put("rating", v.rating)
            put("mode", v.mode); put("fallback", v.fallback)
            put("hits", JsonArray(v.hits.map { h ->
                buildJsonObject {
                    put("memoryId", h.memoryId); put("text", h.text); put("frameId", h.frameId)
                    put("lexical", h.lexical); put("semantic", h.semantic); put("fused", h.fused); put("score", h.score)
                    put("cited", h.cited); put("inPrompt", h.inPrompt)
                }
            }))
            put("composedPrompt", v.composedPrompt); put("activeTemplate", v.activeTemplate); put("activeVersion", v.activeVersion)
        }
    }

    override suspend fun replayAsk(id: String, template: String): AskDebug.Replay {
        start()
        return askDebug.value.replay(id, template)
    }

    override suspend fun retrieveDebug(query: String, mode: String?, topK: Int?, notAfterMs: Long?, snippets: Boolean): JsonObject {
        start()
        val m = mode?.let { com.rokid.context.memory.retrieval.RetrievalMode.valueOf(it) }
        return when (val r = retrieveDebug.value.run(query, m, topK, notAfterMs, snippets)) {
            com.rokid.context.canvas.RetrieveDebug.Result.Busy -> throw IllegalStateException("busy")
            is com.rokid.context.canvas.RetrieveDebug.Result.Ok -> buildJsonObject {
                put("mode", r.mode); put("semanticUnavailable", r.semanticUnavailable); put("fallback", r.fallback)
                r.semanticOff?.let { put("semanticOff", it) } // the reason token (2026-11-08); absent when semantic ran
                put("hits", JsonArray(r.hits.map { h ->
                    buildJsonObject {
                        put("memoryId", h.memoryId); put("score", h.score); put("rank", h.rank); put("reviewState", h.reviewState); put("createdAt", h.createdAt)
                        h.snippet?.let { put("snippet", it) }
                    }
                }))
            }
        }
    }

    // ---- Eval Ask (tools/eval_pca.py): a real Ask, Developer mode only; the question and answer are returned, never logged ----

    override suspend fun askEval(question: String): JsonObject {
        start()
        if (!com.rokid.context.phone.canvas.DeveloperModeStore.get(app).enabled.value) throw SecurityException("developer_mode_off")
        val generation = MemoryWipe.generation.get() // before the ask: a Delete all that lands at any point below means nothing is served
        val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
        val started = android.os.SystemClock.elapsedRealtime()
        val outcome = evalAsk(question)
        val latency = android.os.SystemClock.elapsedRealtime() - started
        if (outcome is com.rokid.context.orchestration.AskOutcome.Failed) return buildJsonObject {
            put("status", "failed"); put("answer", outcome.message); put("latencyMs", latency); put("appVersion", version); put("sources", JsonArray(emptyList()))
        }
        val answered = outcome as com.rokid.context.orchestration.AskOutcome.Answered
        val row = dao.ask(answered.askId) ?: throw NoSuchElementException()
        if (row.redacted) throw com.rokid.context.canvas.AskRedacted()
        val cited = com.rokid.context.orchestration.AskSources.parse(row.sourcesJson)
        val photoPrefix = com.rokid.context.memory.forget.PHOTO_CITE_PREFIX
        val (photoCites, memoryCites) = cited.partition { it.startsWith(photoPrefix) }
        // The debug view re-runs the retrieval as of the ask (ranks and scores); it refuses when any hit's photo is gone (also an expired one), and then
        // the cited memories alone are reported. Cited memories the re-run does not rank are appended, so every memory the answer cited is listed; a
        // cited photo (`frame:<id>`) is its own source with no memory.
        val view = try { askDebug.value.view(answered.askId) } catch (e: com.rokid.context.canvas.AskRedacted) { null }
        val ranked = view?.hits.orEmpty()
        val hits = ranked + memoryCites.filter { id -> ranked.none { it.memoryId == id } }.map { id -> AskDebug.Hit(id, "", null, null, null, 0.0, 0.0, true, true) }
        val graph = MemoryGraph.get(app)
        val memories = graph.timeline.memoriesByIds(hits.map { it.memoryId }).associateBy { it.id }
        val citedFrames = photoCites.map { it.removePrefix(photoPrefix) }
        val frameIds = (hits.mapNotNull { it.frameId ?: memories[it.memoryId]?.frameId } + citedFrames + listOfNotNull(answered.photoFrameId)).distinct()
        val frames = PipelineRecords.framesByIds(app, frameIds).associateBy { it.id }
        val momentDao = graph.db.momentDao()
        val partKinds = listOf(com.rokid.context.memory.db.MomentPartKind.MEMORY, com.rokid.context.memory.db.MomentPartKind.FRAME)
        class Source(val memoryId: String?, val rank: Int?, val hit: AskDebug.Hit?, val cited: Boolean, val text: String, val createdAt: Long?, val frameId: String?)
        val gathered = hits.mapIndexed { i, h ->
            Source(h.memoryId, if (i < ranked.size) i + 1 else null, h, h.memoryId in cited, h.text.ifEmpty { memories[h.memoryId]?.text.orEmpty() }, memories[h.memoryId]?.createdAt,
                h.frameId ?: memories[h.memoryId]?.frameId)
        } + citedFrames.map { f -> Source(null, null, null, true, "", null, f) }
        // Validated in ONE transaction right before the reply is built from it: the generation, the ask row (whose answer is the one returned), every
        // stored dependency of the ask (cited or not) and every returned memory and photo cite. Anything gone refuses the whole answer. The Moments
        // and capture times are read inside it too, so a Moment a Forget removed is never named.
        val deps = com.rokid.context.orchestration.AskSources.parseAll(row.sourcesJson)
        val returned = gathered.mapNotNull { it.memoryId } + citedFrames.map { photoPrefix + it }
        class Snapshot(val ask: com.rokid.context.memory.db.AskEntity, val gonePhotos: Set<String>, val moments: List<List<String>>, val momentTypes: List<String?>, val capturedAt: Map<String, Long?>)
        val snap = graph.db.withTransaction {
            if (com.rokid.context.provenance.ProvenanceGate.isWiped(generation)) throw com.rokid.context.canvas.AskRedacted()
            val now = dao.ask(answered.askId)
            if (now == null || now.redacted || now.sourcesJson != row.sourcesJson) throw com.rokid.context.canvas.AskRedacted()
            if (!com.rokid.context.memory.forget.ForgetFence.allLive(graph.db, deps + returned)) throw com.rokid.context.canvas.AskRedacted()
            // a tombstoned (forgotten or expired) photo keeps its memory in the reply but is never named
            val shown = gathered.mapNotNull { it.frameId?.takeIf { f -> f in frames } }.toSet() + listOfNotNull(answered.photoFrameId?.takeIf { it in frames })
            val moments = gathered.map { g -> momentDao.momentIdsHolding(partKinds, listOfNotNull(g.memoryId, g.frameId)) }
            val types = moments.map { m -> m.firstOrNull()?.let { momentDao.moment(it)?.momentType?.name } }
            val captured = graph.db.frameMetaDao().byIds(shown.toList()).associate { it.frameId to it.capturedAtMs }
            Snapshot(now, shown.filter { dao.tombstonedAmong(listOf(it)) != 0 }.toSet(), moments, types, captured)
        }
        val now = snap.ask
        val gonePhotos = snap.gonePhotos
        // How much of the search index exists (a half-built index makes a run unfair: the eval tool flags it). Read after the answer, outside the fence: counts only.
        val suspended = runCatching { graph.spaces.searchSuspended() }.getOrDefault(false) // D7c: the text vectors are being rebuilt: no semantic index serves
        val space = runCatching { graph.spaces.queryable() }.getOrNull()?.takeIf { !suspended }
        val textCov = space?.let { runCatching { graph.spaces.coverage(it.id) }.getOrNull() }
        val imageCov = space?.let { runCatching { graph.spaces.imageCoverage(it.id) }.getOrNull() }
        return buildJsonObject {
            put("index", buildJsonObject {
                put("active", space != null); put("reembedding", suspended)
                put("textEmbedded", textCov?.have); put("textEligible", textCov?.eligible)
                put("imagesEmbedded", imageCov?.have); put("imagesEligible", imageCov?.eligible)
                put("complete", textCov?.complete == true && imageCov?.complete != false)
            })
            put("askId", now.id); put("status", "answered"); put("answer", now.answer); put("notice", answered.notice)
            put("mode", view?.mode ?: "UNKNOWN"); put("fallback", view?.fallback ?: false); put("scores", if (view != null) "rerun" else "none")
            put("latencyMs", latency); put("appVersion", version)
            put("cited", JsonArray(cited.map { JsonPrimitive(it) }))
            put("dependsOn", JsonArray(deps.filter { it !in cited }.map { JsonPrimitive(it) }))
            val photo = answered.photoFrameId?.takeIf { it in frames && it !in gonePhotos }
            put("photoFrameId", photo); put("photoAtMs", photo?.let { snap.capturedAt[it] }) // frame_meta capture time, null when unknown
            put("sources", JsonArray(gathered.mapIndexed { i, g ->
                val frame = g.frameId?.let { frames[it] }?.takeIf { it.id !in gonePhotos }
                buildJsonObject {
                    put("memoryId", g.memoryId); put("rank", g.rank); put("cited", g.cited); put("inPrompt", g.hit?.inPrompt)
                    if (g.rank != null && g.hit != null) { put("score", g.hit.score); put("lexical", g.hit.lexical); put("semantic", g.hit.semantic); put("fused", g.hit.fused) }
                    put("createdAt", g.createdAt)
                    put("frameIds", JsonArray(listOfNotNull(frame?.id).map { JsonPrimitive(it) }))
                    put("capturedAtMs", frame?.let { snap.capturedAt[it.id] }) // frame_meta capture time (null when unknown), not the file time
                    put("place", frame?.placeLabel?.let { buildJsonObject { put("label", it) } } ?: JsonNull)
                    put("momentIds", JsonArray(snap.moments[i].map { JsonPrimitive(it) }))
                    put("momentId", snap.moments[i].firstOrNull()); put("momentType", snap.momentTypes[i])
                    put("snippet", g.text.take(EVAL_SNIPPET))
                }
            }))
        }
    }

    private fun parse(text: String?): JsonElement = text?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } ?: JsonNull

    private fun runJson(r: CanvasRunEntity) = buildJsonObject {
        put("runId", r.runId); put("abGroup", r.abGroup); put("pipelineId", r.pipelineId); put("version", r.version); put("pipelineHash", r.pipelineHash)
        put("status", r.status); put("frameCount", r.frameCount); put("estCalls", r.estCalls); put("calls", r.calls); put("failures", r.failures)
        put("startedAt", r.startedAt); put("finishedAt", r.finishedAt)
        put("models", parse(r.modelsJson).takeIf { it is JsonArray } ?: JsonArray(emptyList()))
    }

    override suspend fun runs(): JsonArray {
        start()
        return JsonArray(dao.runs(CanvasRunner.KEEP_RUNS).map(::runJson))
    }

    override suspend fun run(id: String): JsonObject? {
        start()
        val r = dao.run(id) ?: return null
        val items = dao.items(id)
        val nodes = (PipelineJson.decode(r.pipelineJson).getOrNull()?.nodes?.size ?: 0)
        val total = r.frameCount * nodes
        val usage = RunUsage.of(items)
        return JsonObject(
            runJson(r) + mapOf(
                "abGroup" to JsonPrimitive(r.abGroup),
                "usage" to buildJsonObject {
                    put("calls", usage.calls); put("est", r.estCalls)
                    put("promptTokens", usage.promptTokens); put("completionTokens", usage.completionTokens); put("medianLatencyMs", usage.medianLatencyMs)
                },
                "branches" to RunInsights.branches(items, RunInsights.switchIds(r.pipelineJson)),
                "pipelineJson" to JsonPrimitive(r.pipelineJson),
                "items" to JsonArray(items.map { i ->
                    buildJsonObject {
                        put("frameId", i.frameId); put("nodeId", i.nodeId); put("status", i.status); put("branch", i.branch)
                        put("output", parse(i.outputJson)); put("error", i.error)
                        put("latencyMs", i.latencyMs); put("promptTokens", i.promptTokens); put("completionTokens", i.completionTokens)
                        put("model", i.model); put("promptVersion", i.promptVersion); put("batchId", i.batchId)
                    }
                }),
                "scores" to JsonArray(dao.scores(id).map { s ->
                    buildJsonObject { put("frameId", s.frameId); put("nodeId", s.nodeId); put("score", s.score); put("note", s.note); put("updatedAt", s.updatedAt) }
                }),
                "progress" to buildJsonObject { put("done", minOf(items.size, total)); put("total", total) },
            ),
        )
    }

    override suspend fun cancelRun(id: String): Boolean = runner.cancel(id)

    private val runSave by lazy { com.rokid.context.canvas.CanvasRunSave(app, MemoryGraph.get(app).db) }

    override suspend fun runProposal(id: String): JsonObject? {
        start()
        val p = runSave.proposal(id) ?: return null
        return buildJsonObject {
            put("saveable", p.saveable); put("reason", p.reason?.name); put("message", p.reason?.message); put("saved", p.saved)
            put("memories", JsonArray(p.memories.map { m -> buildJsonObject { put("frameId", m.frameId); put("kind", m.kind); put("text", m.text); put("type", m.type); put("review", m.review) } }))
        }
    }

    override suspend fun saveRun(id: String): JsonObject {
        start()
        val r = runSave.save(id)
        return buildJsonObject {
            put("result", r.code); put("ok", r is com.rokid.context.canvas.CanvasRunSave.Result.Saved || r is com.rokid.context.canvas.CanvasRunSave.Result.AlreadySaved)
            put("saved", (r as? com.rokid.context.canvas.CanvasRunSave.Result.Saved)?.count ?: (r as? com.rokid.context.canvas.CanvasRunSave.Result.AlreadySaved)?.count ?: 0)
            put("message", r.message)
        }
    }

    override suspend fun deleteRun(id: String): Boolean {
        if (runner.isBusy(id)) throw CanvasRunner.Busy() // the active run or either run of a live A/B group (a QUEUED B included)
        if (dao.run(id) == null) return false
        com.rokid.context.orchestration.DataOpGate.shared.delete { dao.deleteRun(id) } // a delete: waits for a running export, else throws ExportInProgress (CanvasApi answers 409); the run stays
        return true
    }

    override suspend fun score(runId: String, frameId: String, nodeId: String, score: Int, note: String) {
        val gen = com.rokid.context.orchestration.MemoryWipe.generation.get()
        if (dao.run(runId) == null) throw NoSuchElementException("item")
        // generation, tombstone and the parent item are rechecked INSIDE the write's transaction (a Forget/Delete all in between must not recreate the note)
        if (!dao.upsertScoreFenced(CanvasScoreEntity(runId, frameId, nodeId, score, note, clock()), gen, com.rokid.context.orchestration.MemoryWipe.generation::get)) throw NoSuchElementException("item")
    }

    override suspend fun compare(a: String, b: String): JsonObject? {
        val ra = dao.run(a) ?: return null
        val rb = dao.run(b) ?: return null
        val ia = dao.items(ra.runId).associateBy { it.frameId to it.nodeId }
        val ib = dao.items(rb.runId).associateBy { it.frameId to it.nodeId }
        val frames = ia.keys.map { it.first }.distinct().filter { f -> ib.keys.any { it.first == f } }
        val switches = (RunInsights.switchIds(ra.pipelineJson) + RunInsights.switchIds(rb.pipelineJson)).distinct()
        return buildJsonObject {
            put("branches", buildJsonObject {
                put("a", RunInsights.branches(ia.values.toList(), RunInsights.switchIds(ra.pipelineJson)))
                put("b", RunInsights.branches(ib.values.toList(), RunInsights.switchIds(rb.pipelineJson)))
            })
            put("agreement", RunInsights.agreement(ia.values.toList(), ib.values.toList(), switches))
            put("scoreSums", RunInsights.scoreSums(dao.scores(ra.runId), dao.scores(rb.runId)))
            put("frames", JsonArray(frames.map { f ->
                buildJsonObject {
                    put("frameId", f)
                    put("nodes", JsonArray(ia.keys.filter { it.first == f && it in ib }.map { k ->
                        val ta = text(ia.getValue(k).outputJson, ia.getValue(k).error)
                        val tb = text(ib.getValue(k).outputJson, ib.getValue(k).error)
                        buildJsonObject {
                            put("nodeId", k.second); put("a", ta); put("b", tb)
                            put("diff", JsonArray(LineDiff.diff(ta, tb).map { l ->
                                buildJsonObject { put("op", l.kind.name.lowercase()); put("text", l.text) }
                            }))
                        }
                    }))
                }
            }))
        }
    }

    private fun text(output: String?, error: String?): String = when {
        output != null -> (parse(output).takeIf { it !is JsonNull })?.let { pretty.encodeToString(JsonElement.serializer(), it) } ?: output
        else -> "error: ${error ?: "none"}"
    }
}
