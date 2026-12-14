package com.rokid.context.phone.ui.settings.ai

import com.rokid.context.ai.local.LocalModel
import com.rokid.context.ai.local.LocalModels
import com.rokid.context.data.models.LocalModelState
import android.app.Application
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.room.Room
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.MemoryMaintenance
import com.rokid.context.memory.db.ContextDatabase
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.AiGraph
import com.rokid.context.ai.Capability
import com.rokid.context.ai.Endpoint
import com.rokid.context.ai.EndpointKind
import com.rokid.context.ai.ProviderConfigException
import com.rokid.context.ai.Role
import com.rokid.context.ai.RoleBinding
import com.rokid.context.core.ui.theme.PcTheme
import com.rokid.context.phone.ui.TestGraph
import com.rokid.context.phone.ui.list.ActionResult
import com.rokid.context.phone.ui.list.ItemStatus
import com.rokid.context.phone.ui.settings.SettingsRootScreen
import com.rokid.context.phone.ui.settings.SettingsRootUiState
import com.rokid.context.phone.ui.settings.TestSettings
import com.rokid.context.phone.ui.shell.Routes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Records every store call; [onDelete] runs inside delete(), so a test can look at the world at that moment. */
private class FakeGateway(private val dir: File) : LocalModelGateway {
    val events = mutableListOf<String>()
    val states = mutableMapOf<String, MutableStateFlow<LocalModelState>>()
    var onDelete: () -> Unit = {}
    var fileName: (LocalModel) -> String = { it.file }

    fun flow(m: LocalModel) = states.getOrPut(m.id) { MutableStateFlow(LocalModelState.Absent) }
    fun set(m: LocalModel, s: LocalModelState) { flow(m).value = s; if (s == LocalModelState.Ready) fileFor(m).apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1)) } }

    override fun fileFor(model: LocalModel) = File(dir, fileName(model))
    override fun state(model: LocalModel): Flow<LocalModelState> = flow(model)
    override fun enqueue(model: LocalModel, allowMetered: Boolean) { events += "enqueue:${model.id}:metered=$allowMetered"; flow(model).value = LocalModelState.Downloading(0f) }
    override fun setAllowMetered(model: LocalModel, allowMetered: Boolean) { events += "network:${model.id}:metered=$allowMetered" }
    override fun cancel(model: LocalModel) { events += "cancel:${model.id}"; flow(model).value = LocalModelState.Absent }
    override fun delete(model: LocalModel) { onDelete(); events += "delete:${model.id}"; fileFor(model).delete(); flow(model).value = LocalModelState.Absent }
}

private class FakeMobileData(var on: Boolean = false) : MobileDataSetting {
    override fun allowed() = on
    override fun set(allowed: Boolean) { on = allowed }
}

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class LocalModelsPageTest {
    @get:Rule val compose = createComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val bge = LocalModels.byId("bge-small-en-v1.5-q8")!!
    private val endpointId = LocalModelsSource.endpointIdFor(bge)
    private lateinit var ai: AiGraph
    private lateinit var graph: MemoryGraph
    private lateinit var gateway: FakeGateway
    private val mobile = FakeMobileData()
    private var reindexes = 0

    /**
     * This test's own Room executor, so [tearDown] can wait out a query already running when the page is disposed. The default
     * (the process-wide arch_disk_io pool) cannot be drained, and a query that started before the dispose could still reach the
     * connection pool after [TestGraph.close]: "connection pool has been closed", surfacing in this or a later test.
     */
    private val roomExecutor: ExecutorService = Executors.newFixedThreadPool(4)

    @Before fun setUp() {
        val db = Room.inMemoryDatabaseBuilder(ctx, ContextDatabase::class.java).allowMainThreadQueries().addCallback(MemoryMaintenance.openCheck)
            .setQueryExecutor(roomExecutor).setTransactionExecutor(roomExecutor).build()
        MemoryGraph.resetForTests(db); graph = MemoryGraph.get(ctx); ai = TestSettings.ai(ctx)
        gateway = FakeGateway(File(ctx.filesDir, "models_test").apply { deleteRecursively() })
    }

    /** Flipped off in [tearDown] so the composition really leaves the tree (a second compose.setContent throws, so it cannot dispose). */
    private val shown = mutableStateOf(true)
    private var pageShown = false

    /**
     * 1. Dispose the page, so its LaunchedEffects (a reload per gateway state emission, each reading Room) are cancelled: no new query
     *    starts after this. Only when a page was shown: with no compose view yet in the sandbox, GlobalSnapshotManager is not running,
     *    nobody applies a global-snapshot write, and waitForIdle spun 60 s on the pending change (AppNotIdleException; e2a8b265).
     *    The write goes through its own applied snapshot, so it never leaves a pending global change behind.
     * 2. Wait out any query that was already running, then close the DB.
     */
    @After fun tearDown() {
        if (pageShown) {
            Snapshot.withMutableSnapshot { shown.value = false }
            compose.waitForIdle()
        }
        roomExecutor.shutdown()
        assertTrue("a Room query still running 10 s after the page was disposed", roomExecutor.awaitTermination(10, TimeUnit.SECONDS))
        TestGraph.close(ctx)
    }

    private fun source(abi: Boolean = true, failures: LoadFailures = LoadFailures.None) =
        LocalModelsSource(listOf(bge), gateway, ai, { reindexes++ }, mobile, abiSupported = abi, loadFailures = failures)

    private fun row(s: LocalModelsSource) = runBlocking { s.load() }.single()

    private fun show(s: LocalModelsSource) {
        pageShown = true
        compose.setContent { if (shown.value) PcTheme { LocalModelsRoute(s, onBack = {}) } }
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(bge.title)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun texts(n: SemanticsNode): List<String> = buildList {
        n.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
        n.config.getOrNull(SemanticsProperties.ContentDescription)?.let { addAll(it) }
        n.children.forEach { addAll(texts(it)) }
    }

    @Test fun rowsShowSizeLanguagesRamAndState() = runBlocking {
        val s = source()
        row(s).let {
            assertEquals("bge-small (English)", it.title)
            assertEquals("37 MB \u00b7 English \u00b7 ~90 MB RAM", it.subtitle)
            assertEquals("Download", it.trailingText)
            assertEquals(ItemStatus.ActionNeeded, it.status)
        }
        gateway.set(bge, LocalModelState.Downloading(0.42f))
        row(s).let { assertEquals("Downloading 42 %", it.trailingText); assertEquals(ItemStatus.InProgress, it.status) }
        gateway.set(bge, LocalModelState.Ready)
        row(s).let { assertEquals("Downloaded", it.trailingText); assertEquals(ItemStatus.Done, it.status) }
        s.useForEmbeddings(bge)
        row(s).let { assertEquals("In use", it.trailingText); assertEquals(ItemStatus.Done, it.status) }
        gateway.set(bge, LocalModelState.Failed("Download didn't verify \u2014 try again"))
        assertEquals("Download didn't verify \u2014 try again", row(s).trailingText)
        show(s)
        compose.onNodeWithText("37 MB \u00b7 English \u00b7 ~90 MB RAM").assertExists()
        Unit
    }

    @Test fun downloadConfirmShowsSizeAndRam() {
        val s = source()
        show(s)
        compose.onNodeWithText("Downloads use Wi-Fi only", substring = true).assertExists()
        compose.onNodeWithTag("list_row_${bge.id}").performClick()
        compose.onNodeWithText("37 MB download over Wi-Fi", substring = true).assertExists()
        compose.onNodeWithText("~90 MB of RAM", substring = true).assertExists()
        compose.onNodeWithTag("list_confirm").performClick()
        compose.waitUntil(5_000) { gateway.events.isNotEmpty() }
        assertEquals(listOf("enqueue:${bge.id}:metered=false"), gateway.events)
        compose.onNodeWithTag("list_progress_cancel").assertExists()
        gateway.set(bge, LocalModelState.Ready)
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Downloaded")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun mobileDataSwitchAllowsMeteredDownload() {
        val s = source()
        show(s)
        compose.onNodeWithTag("local_models_mobile_data").performClick()
        compose.waitForIdle()
        assertTrue(mobile.on)
        compose.onNodeWithTag("list_row_${bge.id}").performClick()
        compose.onNodeWithTag("list_confirm").performClick()
        compose.waitUntil(5_000) { gateway.events.isNotEmpty() }
        assertEquals(listOf("enqueue:${bge.id}:metered=true"), gateway.events)
        compose.onNodeWithTag("list_progress_cancel").performClick()
        compose.waitUntil(5_000) { "cancel:${bge.id}" in gateway.events }
    }

    /** Final review I3: flipping the switch reaches a download already queued or running, both ways; other rows are untouched. */
    @Test fun mobileDataSwitchReachesARunningDownload() = runBlocking {
        val s = source()
        gateway.set(bge, LocalModelState.Downloading(0.4f))
        s.load()
        s.setAllowMetered(true)
        s.setAllowMetered(false)
        assertEquals(listOf("network:${bge.id}:metered=true", "network:${bge.id}:metered=false"), gateway.events)
        assertEquals(false, mobile.on)

        gateway.events.clear()
        gateway.set(bge, LocalModelState.Ready)
        s.load()
        s.setAllowMetered(true)
        assertTrue("a downloaded model has no download to change", gateway.events.isEmpty())
    }

    @Test fun useForEmbeddingsCreatesEndpointAndBindsEmbed() = runBlocking {
        gateway.set(bge, LocalModelState.Ready)
        val s = source()
        val action = s.actionFor(row(s))!!
        assertEquals("Use for Embeddings", action.confirmLabel)
        assertTrue(action.run {} !is ActionResult.Failed)
        assertEquals("local_bge-small-en-v1_5-q8", endpointId)
        val e = ai.endpoints.byId(endpointId)!!
        assertEquals("On-device \u00b7 bge-small (English)", e.name)
        assertEquals(EndpointKind.LLAMACPP_LOCAL, e.kind)
        assertEquals(gateway.fileFor(bge).absolutePath, e.baseUrl)
        assertEquals(listOf(bge.id), e.models)
        assertEquals(setOf(Capability.EMBEDDINGS), e.capabilities)
        val b = ai.bindings.get(Role.EMBED)!!
        assertEquals(endpointId, b.endpointId)
        assertEquals(bge.id, b.model)
        assertEquals(1, reindexes)
    }

    private val nomic = LocalModels.byId("nomic-embed-v1.5")!!

    private fun nomicSource() = LocalModelsSource(listOf(bge, nomic), gateway, ai, { reindexes++ }, mobile, abiSupported = true)

    @Test fun useForEmbeddingsNeedsBothBundleFiles() = runBlocking {
        val s = nomicSource()
        gateway.set(nomic, LocalModelState.Ready) // writes the text GGUF only
        val vision = File(gateway.fileFor(nomic).parentFile, nomic.files[1].file)
        assertFalse(vision.exists())
        assertTrue(s.useForEmbeddings(nomic) is ActionResult.Failed)
        assertNull("no binding without the vision file", ai.bindings.get(Role.EMBED))
        assertEquals(0, reindexes)
        vision.writeBytes(byteArrayOf(1))
        assertTrue(s.useForEmbeddings(nomic) !is ActionResult.Failed)
        assertEquals(nomic.id, ai.bindings.get(Role.EMBED)!!.model)
        assertEquals(1, reindexes)
    }

    @Test fun siglipOffersDeleteNeverUseForEmbeddings() = runBlocking {
        val sig = LocalModels.byId("siglip2-base-p16-224")!!
        val s = LocalModelsSource(listOf(bge, nomic, sig), gateway, ai, { reindexes++ }, mobile, abiSupported = true)
        gateway.set(sig, LocalModelState.Ready)
        val item = s.load().first { it.id == sig.id }
        val action = s.actionFor(item)!!
        assertTrue(action.confirmTitle!!.startsWith("Delete"))
        assertTrue(s.moreActionsFor(item).isEmpty())
        assertTrue(s.useForEmbeddings(sig) is ActionResult.Failed)
        assertNull(ai.bindings.get(Role.EMBED))
        assertEquals(0, reindexes)
        assertEquals("${(sig.totalBytes + 500_000) / 1_000_000} MB", LocalModelsSource.size(sig))
        assertEquals("382 MB", LocalModelsSource.size(sig))
    }

    /** Roll back after a Nomic swap: bge is rebound and reactivated, the Nomic space is retired (its vectors kept for the grace). */
    @Test fun rollbackAfterNomicSwapRebindsBge() = runBlocking {
        val s = nomicSource()
        gateway.set(bge, LocalModelState.Ready); gateway.set(nomic, LocalModelState.Ready)
        File(gateway.fileFor(nomic).parentFile, nomic.files[1].file).writeBytes(byteArrayOf(1))
        s.useForEmbeddings(bge)
        val bgeSpec = com.rokid.context.ai.embed.EmbeddingSpec(endpointId, EndpointKind.LLAMACPP_LOCAL, gateway.fileFor(bge).absolutePath, null, bge.id, null, null, 384, true, "", "", 2_000)
        val nomicId = LocalModelsSource.endpointIdFor(nomic)
        val nomicSpec = com.rokid.context.ai.embed.EmbeddingSpec(nomicId, EndpointKind.LLAMACPP_LOCAL, gateway.fileFor(nomic).absolutePath, null, nomic.id, null, null, 256, true, "search_document: ", "search_query: ", 2_000, 768)
        val spaces = com.rokid.context.memory.EmbeddingSpaces(graph.db.embeddingDao(), com.rokid.context.memory.InMemoryRetiredClock(), { 1_000L })
        graph.memories.add(com.rokid.context.memory.db.MemoryEntity("m1", null, "t", "note", "", com.rokid.context.memory.db.MemoryTier.SHORT, 0.8, com.rokid.context.memory.db.ReviewState.OK, false, 1, false, ""))
        val a = spaces.startBuilding(bgeSpec.fingerprint, bgeSpec.configJson(), 384, "[]", 1); spaces.put("m1", a.id, FloatArray(384) { 1f }); assertTrue(spaces.swapIfComplete(a.id))
        s.useForEmbeddings(nomic)
        assertEquals(nomic.id, ai.bindings.get(Role.EMBED)!!.model)
        val b = spaces.startBuilding(NomicBundleFp, nomicSpec.configJson(), 256, "[]", 2, imageDims = 768); spaces.put("m1", b.id, FloatArray(256) { 1f }); assertTrue(spaces.swapIfComplete(b.id))
        var reindexed = false
        val swap = SpacesSwapRollback(spaces, AiEmbedRebinder(ai)) { reindexed = true }
        assertTrue(swap.available())
        assertTrue(swap.rollBack())
        assertEquals("EMBED is back on bge", bge.id, ai.bindings.get(Role.EMBED)!!.model)
        assertTrue(reindexed)
        assertEquals(a.id, spaces.current()?.id)
        assertEquals("the Nomic space is retired, not deleted", com.rokid.context.memory.db.SpaceState.RETIRED, graph.db.embeddingDao().space(b.id)?.state)
    }

    private val NomicBundleFp get() = com.rokid.context.ai.local.NomicBundle.fingerprint()

    @Test fun rebindDuringReindexStartsANewGeneration() = runBlocking {
        // EMBED already on a cloud endpoint, its reindex still running (the callback only enqueues the swap).
        ai.endpoints.save(Endpoint("ol", "Ollama", EndpointKind.OLLAMA, "http://localhost:11434", null, listOf("nomic-embed-text"), setOf(Capability.EMBEDDINGS), 2), null).getOrThrow()
        ai.bindings.set(RoleBinding(Role.EMBED, "ol", "nomic-embed-text")).getOrThrow()
        gateway.set(bge, LocalModelState.Ready)
        val s = source()
        s.useForEmbeddings(bge)
        assertEquals(endpointId, ai.bindings.get(Role.EMBED)!!.endpointId)
        assertEquals(1, reindexes)
        s.useForEmbeddings(bge)
        assertEquals("the same binding again is no change: no new generation", 1, reindexes)
        gateway.fileName = { "moved_${it.file}" }
        gateway.set(bge, LocalModelState.Ready)
        s.useForEmbeddings(bge)
        assertEquals("a new model file is a new space", 2, reindexes)
        assertEquals(gateway.fileFor(bge).absolutePath, ai.endpoints.byId(endpointId)!!.baseUrl)
    }

    @Test fun deleteWhileBoundUnbindsThenDeletes() = runBlocking {
        gateway.set(bge, LocalModelState.Ready)
        val s = source()
        s.useForEmbeddings(bge)
        val file = gateway.fileFor(bge)
        var boundAtDelete: RoleBinding? = null
        var endpointAtDelete: Endpoint? = null
        gateway.onDelete = { runBlocking { boundAtDelete = ai.bindings.get(Role.EMBED); endpointAtDelete = ai.endpoints.byId(endpointId) } }
        val action = s.actionFor(row(s))!!
        assertEquals("Delete", action.confirmLabel)
        assertTrue(action.run {} !is ActionResult.Failed)
        assertNull("EMBED is unbound before the file goes", boundAtDelete)
        assertNull("the endpoint is gone before the file goes", endpointAtDelete)
        assertEquals(listOf("delete:${bge.id}"), gateway.events)
        assertFalse(file.exists())
        assertNull(ai.bindings.get(Role.EMBED))
        assertEquals("bind + unbind", 2, reindexes)
        assertEquals("Download", row(s).trailingText)
    }

    @Test fun deleteWhileBoundWarnsKeywordsOnly() {
        gateway.set(bge, LocalModelState.Ready)
        val s = source()
        val unbound = s.moreActionsFor(row(s)).single()
        assertEquals("Delete", unbound.label)
        assertFalse(unbound.action.confirmMessage.contains("keywords only"))
        runBlocking { s.useForEmbeddings(bge) }
        show(s)
        compose.onNodeWithText("In use").assertExists()
        compose.onNodeWithTag("list_row_${bge.id}").performClick()
        compose.onNodeWithText("Search will use keywords only until you pick another embeddings model", substring = true).assertExists()
    }

    @Test fun nonArm64DisablesDownload() {
        val s = source(abi = false)
        assertNull(s.actionFor(row(s)))
        show(s)
        compose.onNodeWithText("On-device models need a 64-bit ARM phone").assertExists()
        compose.onNodeWithTag("list_row_${bge.id}").performClick()
        compose.waitForIdle()
        assertTrue(compose.onAllNodes(hasText("Download?", substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(gateway.events.isEmpty())
    }

    @Test fun loadFailureBannerIsUserSafe() {
        gateway.set(bge, LocalModelState.Ready)
        val raw = ProviderConfigException("llama.cpp native runtime not available in current APK build")
        val s = source(failures = { id -> if (id == bge.id) LoadFailure(2, raw) else null })
        assertEquals("Couldn't load \u2014 re-download", row(s).trailingText)
        show(s)
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("On-device model couldn't load", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val shown = compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().flatMap(::texts)
        assertTrue(shown.toString(), shown.none { it.contains("llama.cpp") || it.contains("Exception") || it.contains("APK") })
    }

    /** Spec §F.2: Roll back appears only while a retired index is inside its 7-day grace. */
    @Test fun rollBackShownOnlyInGrace() {
        var t = 1_000L
        val day = 24 * 60 * 60 * 1000L
        val spaces = com.rokid.context.memory.EmbeddingSpaces(graph.db.embeddingDao(), com.rokid.context.memory.InMemoryRetiredClock(), { t })
        runBlocking {
            graph.memories.add(com.rokid.context.memory.db.MemoryEntity("m1", null, "t", "note", "", com.rokid.context.memory.db.MemoryTier.SHORT, 0.8, com.rokid.context.memory.db.ReviewState.OK, false, 1, false, ""))
            val a = spaces.startBuilding("fpA", "{}", 2, "[]", 1); spaces.put("m1", a.id, floatArrayOf(1f, 0f)); spaces.swapIfComplete(a.id)
            val b = spaces.startBuilding("fpB", "{}", 2, "[]", 2); spaces.put("m1", b.id, floatArrayOf(1f, 0f)); spaces.swapIfComplete(b.id)
        }
        t += 3 * day
        val inGrace = LocalModelsSource(listOf(bge), gateway, ai, {}, mobile, abiSupported = true, swap = SpacesSwapRollback(spaces) {})
        show(inGrace)
        compose.onNodeWithTag("local_models_roll_back").assertExists()
        compose.onNodeWithTag("local_models_roll_back").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Rolled back", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("local_models_roll_back").assertDoesNotExist()
    }

    /** Review B I-1: EMBED is rebound to the target space's model BEFORE the reindex callback; unavailable model = no Roll back. */
    @Test fun rollBackRebindsBeforeTheReindexAndNeedsTheModel() {
        val spaces = com.rokid.context.memory.EmbeddingSpaces(graph.db.embeddingDao(), com.rokid.context.memory.InMemoryRetiredClock(), { 1_000L })
        runBlocking {
            graph.memories.add(com.rokid.context.memory.db.MemoryEntity("m1", null, "t", "note", "", com.rokid.context.memory.db.MemoryTier.SHORT, 0.8, com.rokid.context.memory.db.ReviewState.OK, false, 1, false, ""))
            val a = spaces.startBuilding("fpA", "{}", 2, "[]", 1); spaces.put("m1", a.id, floatArrayOf(1f, 0f)); spaces.swapIfComplete(a.id)
            val b = spaces.startBuilding("fpB", "{}", 2, "[]", 2); spaces.put("m1", b.id, floatArrayOf(1f, 0f)); spaces.swapIfComplete(b.id)
            val events = mutableListOf<String>()
            var available = false
            val rebinder = object : EmbedRebinder {
                override suspend fun available(space: com.rokid.context.memory.db.EmbeddingSpaceEntity) = available
                override suspend fun rebind(space: com.rokid.context.memory.db.EmbeddingSpaceEntity): Boolean { events += "rebind:${space.fingerprint}"; return true }
            }
            val swap = SpacesSwapRollback(spaces, rebinder) { events += "reindex" }
            assertFalse(swap.available())
            assertFalse(swap.rollBack())
            assertTrue(events.isEmpty())
            available = true
            assertTrue(swap.available())
            assertTrue(swap.rollBack())
            assertEquals(listOf("rebind:fpA", "reindex"), events)
        }
    }

    @Test fun rollBackHiddenAfterGraceAndDialogCarriesTheCounts() {
        var t = 1_000L
        val spaces = com.rokid.context.memory.EmbeddingSpaces(graph.db.embeddingDao(), com.rokid.context.memory.InMemoryRetiredClock(), { t })
        runBlocking {
            graph.memories.add(com.rokid.context.memory.db.MemoryEntity("m1", null, "t", "note", "", com.rokid.context.memory.db.MemoryTier.SHORT, 0.8, com.rokid.context.memory.db.ReviewState.OK, false, 1, false, ""))
            val a = spaces.startBuilding("fpA", "{}", 2, "[]", 1); spaces.put("m1", a.id, floatArrayOf(1f, 0f)); spaces.swapIfComplete(a.id)
            val b = spaces.startBuilding("fpB", "{}", 2, "[]", 2); spaces.put("m1", b.id, floatArrayOf(1f, 0f)); spaces.swapIfComplete(b.id)
        }
        t += 8 * 24 * 60 * 60 * 1000L
        show(LocalModelsSource(listOf(bge), gateway, ai, {}, mobile, abiSupported = true, swap = SpacesSwapRollback(spaces) {}))
        compose.onNodeWithTag("local_models_roll_back").assertDoesNotExist()
        assertEquals("2 photos will be searchable by text only\n1 photos will no longer be findable at all\nBoth can be recovered with Roll back for 7 days.",
            LocalModelsSource.impactText(com.rokid.context.memory.SwapImpact(2, 1)).trim())
        assertEquals("", LocalModelsSource.impactText(com.rokid.context.memory.SwapImpact(0, 0)))
    }

    @Test fun settingsAiRowSitsAfterAgentFlows() {
        val opened = mutableListOf<String>()
        compose.setContent { PcTheme { SettingsRootScreen(SettingsRootUiState("Linked", "Every 5 min"), live = Routes.LIVE_SETTINGS, onOpen = { opened += it }) } }
        compose.onNodeWithTag("settings_list").performScrollToNode(hasText("On-device models"))
        compose.onNodeWithText("Run search models on your phone").assertExists()
        val flows = compose.onNodeWithText("Agent flows").getUnclippedBoundsInRoot().top
        val local = compose.onNodeWithText("On-device models").getUnclippedBoundsInRoot().top
        val endpoints = compose.onNodeWithText("Model endpoints").getUnclippedBoundsInRoot().top
        assertTrue(local > flows && local < endpoints)
        compose.onNodeWithText("On-device models").performClick()
        assertEquals(listOf(Routes.SETTINGS_LOCAL_MODELS), opened)
    }

    // ---- D7c C5: the one-time "Use ONNX text engine" button ----

    private class FakeMigration(var state: com.rokid.context.orchestration.TextEngineButtonState, var result: com.rokid.context.orchestration.RespecStatus = com.rokid.context.orchestration.RespecStatus.DONE) : TextEngineMigrationGateway {
        var runs = 0
        override suspend fun button() = state
        override suspend fun migrate(): com.rokid.context.orchestration.RespecStatus { runs++; return result }
    }

    private fun migrating(m: TextEngineMigrationGateway) = LocalModelsSource(listOf(bge, nomic), gateway, ai, { reindexes++ }, mobile, abiSupported = true, textEngine = m)

    @Test fun theOnnxButtonIsOfferedOnTheNomicRowOnlyWhenEnabledWithTheRealCountInTheConfirm() = runBlocking {
        val enabled = FakeMigration(com.rokid.context.orchestration.TextEngineButtonState.Enabled(59_000))
        val s = migrating(enabled); gateway.set(nomic, LocalModelState.Ready); File(gateway.fileFor(nomic).parentFile, nomic.files[1].file).writeBytes(byteArrayOf(1))
        val items = s.load()
        val onnx = s.moreActionsFor(items.first { it.id == nomic.id }).single { it.label == LocalModelsSource.USE_ONNX }.action
        assertTrue("Search (text and photos) is off until 59,000 memories are re-embedded on the charger (about 50 min)." in onnx.confirmMessage)
        assertTrue("never on another row", s.moreActionsFor(items.first { it.id == bge.id }).none { it.label == LocalModelsSource.USE_ONNX })
        assertEquals(0, enabled.runs)
        assertTrue(onnx.run { } is ActionResult.Message); assertEquals(1, enabled.runs)

        for (reason in com.rokid.context.orchestration.TextEngineButtonState.Reason.entries) {
            enabled.state = com.rokid.context.orchestration.TextEngineButtonState.Disabled(reason)
            val again = s.load()
            assertTrue("disabled (${reason.text}): no action", s.moreActionsFor(again.first { it.id == nomic.id }).none { it.label == LocalModelsSource.USE_ONNX })
            assertEquals(reason, (s.header.value.textEngine as com.rokid.context.orchestration.TextEngineButtonState.Disabled).reason)
        }
        enabled.state = com.rokid.context.orchestration.TextEngineButtonState.Hidden
        assertTrue(s.moreActionsFor(s.load().first { it.id == nomic.id }).none { it.label == LocalModelsSource.USE_ONNX })
    }

    @Test fun aRefusedSwitchSaysSoAndChangesNothing() = runBlocking {
        val m = FakeMigration(com.rokid.context.orchestration.TextEngineButtonState.Enabled(1), com.rokid.context.orchestration.RespecStatus.FILES_MISSING)
        val s = migrating(m)
        assertTrue(s.migrateText() is ActionResult.Failed)
        m.result = com.rokid.context.orchestration.RespecStatus.CHANGED
        assertTrue(s.migrateText() is ActionResult.Failed)
    }

    @Test fun theOnnxEngineRowRepairsItsOwnFilesAndNeverBinds() = runBlocking {
        val engine = LocalModels.byId("nomic-embed-text-onnx-v1.5")!!
        val s = LocalModelsSource(listOf(bge, nomic, engine), gateway, ai, { reindexes++ }, mobile, abiSupported = true)
        gateway.set(engine, LocalModelState.Ready)
        val item = s.load().first { it.id == engine.id }
        assertTrue(s.actionFor(item)!!.confirmTitle!!.startsWith("Delete"))
        assertTrue(s.useForEmbeddings(engine) is ActionResult.Failed)
        assertNull(ai.bindings.get(Role.EMBED)); assertEquals(0, reindexes)
    }

    // ---- v1.9: the "Photo search model" row ----

    private class FakePhotoSearch(var state: com.rokid.context.orchestration.PhotoSearchState, var freed: Int = 0) : com.rokid.context.orchestration.PhotoSearchControl {
        val chosen = mutableListOf<com.rokid.context.ai.embed.siglip.PhotoSearchChoice>(); var frees = 0
        override suspend fun state() = state
        override suspend fun choose(choice: com.rokid.context.ai.embed.siglip.PhotoSearchChoice): Boolean {
            if (choice == com.rokid.context.ai.embed.siglip.PhotoSearchChoice.SIGLIP2 && !state.filesVerified) return false
            chosen += choice; state = state.copy(selected = choice, effective = choice); return true
        }
        override suspend fun freeOld(): Int { frees++; return freed }
    }
    private fun photoState(effective: com.rokid.context.ai.embed.siglip.PhotoSearchChoice, verified: Boolean = true, indexed: Int = 0, total: Int = 0, canFree: Boolean = false) =
        com.rokid.context.orchestration.PhotoSearchState(effective, effective, filesPresent = verified, filesVerified = verified, indexed = indexed, total = total, canFreeOld = canFree)

    /** The header is the first list item; with these extra lines the first model row can sit below the fold, so wait for the photo row itself. */
    private fun showHeader(s: LocalModelsSource) {
        pageShown = true
        compose.setContent { if (shown.value) PcTheme { LocalModelsRoute(s, onBack = {}) } }
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag("local_models_photo_model")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun withPhoto(p: FakePhotoSearch) = LocalModelsSource(listOf(bge), gateway, ai, { reindexes++ }, mobile, abiSupported = true, photoSearch = p)

    @Test fun thePhotoRowShowsTheChoiceTheFilesAndTheIndexProgress() = runBlocking<Unit> {
        val p = FakePhotoSearch(photoState(com.rokid.context.ai.embed.siglip.PhotoSearchChoice.SIGLIP2, indexed = 1200, total = 5000))
        val s = withPhoto(p); s.load()
        assertEquals("Photo index: 1,200 of 5,000 with SigLIP 2", s.header.value.photoSearch.progressLine())
        showHeader(s)
        compose.onNodeWithTag("local_models_photo_model").assertExists()
        compose.onNodeWithText("Photo search model: SigLIP 2").assertExists()
        compose.onNodeWithText("SigLIP 2 files: present and verified").assertExists()
        compose.onNodeWithText("Photo index: 1,200 of 5,000 with SigLIP 2").assertExists()
        compose.onNodeWithTag("local_models_photo_use_siglip").assertDoesNotExist()
        compose.onNodeWithTag("local_models_photo_free_old").assertDoesNotExist()
    }

    @Test fun withoutTheFilesTheRowSaysNomicAndOffersNoSwitchToSigLip() = runBlocking<Unit> {
        val p = FakePhotoSearch(photoState(com.rokid.context.ai.embed.siglip.PhotoSearchChoice.NOMIC, verified = false))
        showHeader(withPhoto(p))
        compose.onNodeWithText("Photo search model: Nomic").assertExists()
        compose.onNodeWithText("SigLIP 2 files: not downloaded (download SigLIP 2 below)").assertExists()
        compose.onNodeWithTag("local_models_photo_use_siglip").assertDoesNotExist()
        compose.onNodeWithTag("local_models_photo_index").assertDoesNotExist()
        assertTrue("a switch to SigLIP 2 without its files is refused", withPhoto(p).choosePhotoSearch(com.rokid.context.ai.embed.siglip.PhotoSearchChoice.SIGLIP2) is ActionResult.Failed)
    }

    @Test fun theSwitchChangesTheChoiceAndTheRowFollows() = runBlocking<Unit> {
        val p = FakePhotoSearch(photoState(com.rokid.context.ai.embed.siglip.PhotoSearchChoice.SIGLIP2))
        showHeader(withPhoto(p))
        compose.onNodeWithTag("local_models_photo_use_nomic").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Photo search model: Nomic")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(com.rokid.context.ai.embed.siglip.PhotoSearchChoice.NOMIC), p.chosen)
        compose.onNodeWithTag("local_models_photo_use_siglip").assertExists()
    }

    @Test fun freeingOldVectorsIsOfferedOnlyWhenTheControlSaysSo() = runBlocking<Unit> {
        val p = FakePhotoSearch(photoState(com.rokid.context.ai.embed.siglip.PhotoSearchChoice.SIGLIP2, indexed = 9, total = 9, canFree = true), freed = 7)
        val s = withPhoto(p)
        showHeader(s)
        compose.onNodeWithTag("local_models_photo_free_old").assertExists()
        assertEquals("Freed 7 old photo vectors", (s.freeOldPhotoVectors() as ActionResult.Message).text)
        assertEquals(1, p.frees)
    }

    /** The photo index grows in the background: a refresh re-reads its progress (the destination calls this every few seconds while the page is open; owner: the number only updated after leaving and returning). */
    @Test fun refreshingThePhotoSearchReadsTheNewIndexProgress() = runBlocking<Unit> {
        val p = FakePhotoSearch(photoState(com.rokid.context.ai.embed.siglip.PhotoSearchChoice.SIGLIP2, indexed = 2, total = 23_013))
        val s = withPhoto(p); s.load()
        assertEquals("Photo index: 2 of 23,013 with SigLIP 2", s.header.value.photoSearch.progressLine())
        p.state = photoState(com.rokid.context.ai.embed.siglip.PhotoSearchChoice.SIGLIP2, indexed = 664, total = 23_013)      // the worker stored photos meanwhile
        s.refreshPhotoSearch()
        assertEquals("Photo index: 664 of 23,013 with SigLIP 2", s.header.value.photoSearch.progressLine())
    }
}
