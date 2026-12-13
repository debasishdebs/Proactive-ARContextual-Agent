package com.rokid.context.work.frames

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.Modality
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.FrameMetaEntity
import com.rokid.context.memory.db.FrameStateEntity
import com.rokid.context.memory.db.FrameVectorEntity
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.memory.retrieval.SemanticOff
import com.rokid.context.memory.retrieval.VectorCodec
import com.rokid.context.orchestration.AskActions
import com.rokid.context.work.frames.place.PlaceSamplers
import com.rokid.context.work.frames.recall.ImageSearchState
import com.rokid.context.work.frames.recall.PhotoRecall
import com.rokid.context.work.frames.scene.ImageSpaces
import com.rokid.context.work.frames.scene.SceneIndexer
import com.rokid.context.work.frames.scene.SearchSuspendedException
import com.rokid.context.work.frames.scene.SpaceImageSpaces
import com.rokid.context.work.frames.scene.TextPresence
import com.rokid.context.work.frames.scene.WatchListStore
import com.rokid.context.work.frames.scene.WatchVectors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * D7c C6 (every semantic reader): while the text vectors are re-embedded, no image-space READ target exists (recall, place, watch), a read that captured its target before the respec commit publishes
 * nothing, image vectors of new photos are still WRITTEN (through the write targets, without any watch matching), and everything returns when the flag clears.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class SearchOffReadersTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db = DatabaseFactory.inMemory(ctx)
    private val spaces = EmbeddingSpaces(db.embeddingDao()).also { it.recallSince = { 0L } }
    @After fun close() = db.close()

    private var textCalls = 0
    private var duringText: suspend () -> Unit = {}
    private val embedder = object : Embedder {
        override val fingerprint = "fp"
        override val modalities = setOf(Modality.TEXT, Modality.IMAGE)
        override val imageDims = 2
        override suspend fun embedDocuments(texts: List<String>) = texts.map { floatArrayOf(1f, 0f) }
        override suspend fun embedQuery(text: String) = floatArrayOf(1f, 0f)
        override suspend fun embedQueryFull(text: String): FloatArray { textCalls++; duringText(); return floatArrayOf(1f, 0f) }
        override suspend fun embedImages(jpegs: List<ByteArray>) = jpegs.map { floatArrayOf(0f, 1f) }
    }
    private val imageSpaces = SpaceImageSpaces(spaces) { embedder }

    private suspend fun serving(): String {
        db.memoryDao().insert(MemoryEntity("m1", null, "t", "note", "", MemoryTier.SHORT, 0.8, ReviewState.OK, false, 1, false, ""))
        val s = spaces.startBuilding("fp", "{}", 2, "[]", 1, imageDims = 2); spaces.put("m1", s.id, floatArrayOf(1f, 0f)); assertTrue(spaces.swapIfComplete(s.id))
        return s.id
    }
    private suspend fun suspend(id: String) = assertEquals(com.rokid.context.memory.db.RespecOutcome.DONE, spaces.respec(id, "fp", "fp2", "{}", "[]", 2))
    private suspend fun resume() { spaces.put("m1", spaces.current()!!.id, floatArrayOf(1f, 0f)); assertTrue(spaces.completeReembedding(spaces.current()!!)) }

    @Test fun readTargetsAreEmptyWhileSuspendedAndWriteTargetsStayAndAllReturnAfter() = runBlocking {
        val id = serving()
        assertEquals(listOf(id), imageSpaces.targets().map { it.spaceId })
        suspend(id)
        assertTrue("no READ target: recall, place, watch and nudge see no index", imageSpaces.targets().isEmpty())
        val w = imageSpaces.targetsForWrite().single()
        assertEquals(id, w.spaceId); assertTrue(w.active)
        resume()
        assertEquals(listOf(id), imageSpaces.targets().map { it.spaceId })
    }

    @Test fun aTextEmbeddedThroughATargetCapturedBeforeTheCommitIsDropped() = runBlocking {
        val id = serving()
        val captured = imageSpaces.targets().single() // captured before the respec
        suspend(id)
        try { captured.embedQueryFull("milk"); org.junit.Assert.fail("must not be used") } catch (_: SearchSuspendedException) { }
        try { captured.embedQueriesFull(listOf("milk")); org.junit.Assert.fail("must not be used") } catch (_: SearchSuspendedException) { }
    }

    private fun recall(suspended: () -> Boolean) = PhotoRecall(db, imageSpaces, { _, _, _ -> emptyList() }, { 10_000L }, suspended = { suspended() })

    private suspend fun photo(id: String) {
        db.frameDao().insertIgnore(FrameEntity(id, 1, "/$id.jpg", "rokid_glasses"))
        db.frameMetaDao().upsert(FrameMetaEntity(id, null, null, "STILL", false, null, null, null, 640, 0.9f, null, null, null, spaces.current()!!.id, 10, capturedAtMs = null))
        db.frameVectorDao().upsert(listOf(FrameVectorEntity(id, spaces.current()!!.id, VectorCodec.encode(floatArrayOf(1f, 0f)))))
    }

    @Test fun photoRecallSaysRebuildingWhileSuspendedAndWorksAgain() = runBlocking {
        val id = serving(); photo("p1")
        assertEquals(ImageSearchState.RAN, recall { false }.search("milk").imageState)
        suspend(id)
        val r = PhotoRecall(db, imageSpaces, { _, _, _ -> emptyList() }, { 10_000L }, suspended = { spaces.searchSuspended() }).search("milk")
        assertEquals(ImageSearchState.REEMBEDDING, r.imageState); assertTrue(r.image.isEmpty())
        resume()
        val again = PhotoRecall(db, imageSpaces, { _, _, _ -> emptyList() }, { 10_000L }, suspended = { spaces.searchSuspended() }).search("milk")
        assertEquals(ImageSearchState.RAN, again.imageState); assertEquals(listOf("p1"), again.image.map { it.frameId })
    }

    @Test fun aPhotoQueryInFlightAcrossTheRespecCommitPublishesNothing() = runBlocking {
        val id = serving(); photo("p1")
        duringText = { suspend(id) } // the commit lands while the query text is embedded
        val r = PhotoRecall(db, imageSpaces, { _, _, _ -> emptyList() }, { 10_000L }, suspended = { spaces.searchSuspended() }).search("milk")
        assertEquals(ImageSearchState.REEMBEDDING, r.imageState); assertTrue(r.image.isEmpty())
    }

    private val watchStore = WatchListStore(ctx.getSharedPreferences("so_watch_${System.nanoTime()}", Context.MODE_PRIVATE)).also { it.set(listOf("keys")) }

    @Test fun newPhotoVectorsAreStillWrittenButNoWatchMatchingRunsWhileSuspended() = runBlocking {
        val id = serving()
        suspend(id)
        db.frameDao().insertIgnore(FrameEntity("new1", 5, "/new1.jpg", "rokid_glasses"))
        db.frameMetaDao().upsert(FrameMetaEntity("new1", null, null, "STILL", false, null, null, null, null, null, null, null, null, null, 1_000, null))
        db.frameStateDao().insertIgnore(listOf(FrameStateEntity("new1", "PENDING", 0, null, null, null, 0)))
        val ix = SceneIndexer(
            db, object : ImageSpaces { override suspend fun targets() = imageSpaces.targetsForWrite() }, TextPresence { null }, WatchVectors(watchStore), null,
            { ids -> ids.associateWith { byteArrayOf(1) } }, { 2_000L }, foreground = { true }, watchAllowed = { !spaces.searchSuspended() },
        )
        textCalls = 0
        assertEquals(1, ix.routeBatch(force = true).routed)
        assertNotNull("the image vector was written", db.frameVectorDao().get("new1", id))
        assertEquals("no watch text was embedded", 0, textCalls)
        resume()
        db.frameDao().insertIgnore(FrameEntity("new2", 6, "/new2.jpg", "rokid_glasses"))
        db.frameMetaDao().upsert(FrameMetaEntity("new2", null, null, "STILL", false, null, null, null, null, null, null, null, null, null, 1_000, null))
        db.frameStateDao().insertIgnore(listOf(FrameStateEntity("new2", "PENDING", 0, null, null, null, 0)))
        assertEquals(1, ix.routeBatch(force = true).routed)
        assertTrue("watch matching works again", textCalls > 0)
    }

    @Test fun theOfflineGuessEmbeddingAndAskNoticeFollowTheFlag() = runBlocking {
        var off = true; var calls = 0
        val e = object : Embedder {
            override val fingerprint = "x"
            override suspend fun embedDocuments(texts: List<String>): List<FloatArray> { calls++; return texts.map { floatArrayOf(1f) } }
            override suspend fun embedQuery(text: String) = floatArrayOf(1f)
        }
        val t = PlaceSamplers.LocalOnlyTextEmbed({ true }, { e }, suspended = { off })
        assertNull(t.embed(listOf("a"))); assertEquals("the engine is not asked", 0, calls)
        off = false
        assertNotNull(t.embed(listOf("a")))
        // the flag flips during the call: the vectors are dropped
        val flip = object : Embedder {
            override val fingerprint = "x"
            override suspend fun embedDocuments(texts: List<String>): List<FloatArray> { off = true; return texts.map { floatArrayOf(1f) } }
            override suspend fun embedQuery(text: String) = floatArrayOf(1f)
        }
        off = false
        assertNull(PlaceSamplers.LocalOnlyTextEmbed({ true }, { flip }, suspended = { off }).embed(listOf("a")))
        // Ask: the typed reason shows the shared progress line
        val line = "Rebuilding the search index: embedding memories 1 of 2 (50 %) - running"
        assertEquals(AskActions.SEARCH_FALLBACK_PREFIX + line, AskActions.semanticNotice(SemanticOff.INDEX_REEMBEDDING, line))
        assertEquals(AskActions.SEARCH_FALLBACK_PREFIX + SemanticOff.INDEX_REEMBEDDING.text, AskActions.semanticNotice(SemanticOff.INDEX_REEMBEDDING))
        assertEquals(AskActions.SEARCH_FALLBACK_PREFIX + SemanticOff.NO_INDEX.text, AskActions.semanticNotice(SemanticOff.NO_INDEX, line))
        assertFalse(AskActions.semanticNotice(null, line) != null)
    }
}
