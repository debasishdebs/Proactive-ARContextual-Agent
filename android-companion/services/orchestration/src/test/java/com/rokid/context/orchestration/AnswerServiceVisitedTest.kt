package com.rokid.context.orchestration

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.AiGraph
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameMetaEntity
import com.rokid.context.memory.legacy.LegacyImporter
import com.rokid.context.memory.retrieval.RetrievalSettings
import com.rokid.context.work.frames.place.VisitWhy
import com.rokid.context.work.frames.place.VisitedList
import com.rokid.context.work.frames.place.VisitedPlace
import com.rokid.context.work.frames.place.VisitedResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.ZoneOffset

/** The "which places did I visit" Ask route end to end with a fake list: the list is the whole memory block, no other retrieval, a fallback with a note when empty, and the answer rests on the photos it lists. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AnswerServiceVisitedTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var ai: AiGraph
    private var prompt = ""
    private var reply = """{"answer":"You visited Rumtek Monastery.","sources":[]}"""
    private val now = 1_800_000_000_000L // 2027-01-15 08:00 UTC
    private val zone = ZoneOffset.UTC

    private class Asked { var from = -1L; var to = -1L; var region: String? = "unset"; var calls = 0 }
    private val asked = Asked()

    private fun fake(r: VisitedResult) = VisitedList { f, t, region -> asked.from = f; asked.to = t; asked.region = region; asked.calls++; r }
    private fun place(name: String, at: Long) = VisitedPlace("wd:Q$name", name, at, at, 1, setOf(VisitWhy.CARD, VisitWhy.SEED))
    private fun service(list: VisitedList?) = AnswerService(MemoryGraph.get(ctx), ai.runner, ai.retriever, { RetrievalSettings() }, zone = { zone }, visited = list)

    @Before fun setUp() {
        com.rokid.context.memory.forget.lifecycle.ForgetV2.testOverride = false
        MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx))
        ai = TestAi.graph(ctx) { p -> prompt = p; reply }
        TestAi.bindAll(ai)
    }

    @After fun tearDown() { com.rokid.context.memory.forget.lifecycle.ForgetV2.testOverride = null; AiGraph.resetForTests(null); MemoryGraph.get(ctx).db.close(); MemoryGraph.resetForTests(null) }

    @Test fun theListIsTheWholeMemoryBlockForTheWindowAsAskedAndTheRegion() = runBlocking {
        MemoryGraph.get(ctx).memories.add(LegacyImporter.toMemory("rokid_mem_1", "short_term", 0.9, 10, "A temple with prayer flags")) // a memory that must NOT reach this prompt
        val s = service(fake(VisitedResult(listOf(place("Rumtek Monastery", now - 20 * 3_600_000L)), unplaced = 2)))
        val r = s.answerOrThrow("which places did I visit yesterday in Sikkim", "phone_typed", nowMs = now)
        assertEquals("You visited Rumtek Monastery.", MemoryGraph.get(ctx).asks.byId(r.askId)!!.answer)
        assertEquals("sikkim", asked.region)
        assertEquals("yesterday, half-open, as asked (no widening): 14 Jan 2027 00:00 until 15 Jan 00:00 UTC", 1_799_884_800_000L to 1_799_971_200_000L, asked.from to asked.to)
        assertTrue(prompt, "Rumtek Monastery · " in prompt && "· 1 visit · card shown, seeded place" in prompt)
        assertTrue(prompt, "places visited" in prompt && "2 more saved locations matched no known place" in prompt)
        assertFalse("no free retrieval noise", "prayer flags" in prompt)
    }

    @Test fun anEmptyListFallsBackToTheNormalAskWithANote() = runBlocking {
        MemoryGraph.get(ctx).memories.add(LegacyImporter.toMemory("rokid_mem_1", "short_term", 0.9, 10, "A temple with prayer flags"))
        reply = """{"answer":"Nothing about Sikkim.","sources":["rokid_mem_1"]}"""
        val r = service(fake(VisitedResult(emptyList(), 0))).answerOrThrow("did I visit in Sikkim", "phone_typed", nowMs = now)
        assertNotNull(MemoryGraph.get(ctx).asks.byId(r.askId))
        assertTrue(prompt, "note: no visited places were found for all the history, in sikkim" in prompt)
        assertTrue("the normal retrieval still ran", "prayer flags" in prompt)
    }

    @Test fun anEmptyListWithNoMemoriesIsTheNormalNothingYet() = runBlocking {
        val out = service(fake(VisitedResult(emptyList(), 0))).answer("which places did I visit yesterday", "phone_typed", now)
        assertEquals(AskOutcome.Failed(AskActions.NO_MEMORIES), out)
    }

    @Test fun otherQuestionsNeverTouchTheList() = runBlocking {
        MemoryGraph.get(ctx).memories.add(LegacyImporter.toMemory("rokid_mem_1", "short_term", 0.9, 10, "Milk carton nearly empty"))
        service(fake(VisitedResult(listOf(place("X", now)), 0))).answer("milk?", "phone_typed", now)
        assertEquals(0, asked.calls)
        service(null).answer("which places did I visit yesterday", "phone_typed", now) // no list wired: the normal route
        assertEquals(0, asked.calls)
    }

    @Test fun aListFailureIsTheNormalAsk() = runBlocking {
        MemoryGraph.get(ctx).memories.add(LegacyImporter.toMemory("rokid_mem_1", "short_term", 0.9, 10, "Milk carton nearly empty"))
        val r = service(VisitedList { _, _, _ -> error("db") }).answerOrThrow("which places have I been to", "phone_typed", nowMs = now)
        assertNotNull(MemoryGraph.get(ctx).asks.byId(r.askId)); assertTrue(prompt, "Milk carton" in prompt)
    }

    @Test fun theAnswerCitesThePhotosItRestsOnAndIsRedactedIfOneIsForgottenWhileTheModelAnswers() = runBlocking {
        val db = MemoryGraph.get(ctx).db
        db.frameMetaDao().upsert(FrameMetaEntity("f1", null, null, "STILL", false, null, null, null, 640, 0.9f, null, null, null, null, 1))
        val list = fake(VisitedResult(listOf(place("Rumtek Monastery", now - 3_600_000L)), 0, frameIds = setOf("f1")))
        val r = service(list).answerOrThrow("which places did I visit today", "phone_typed", nowMs = now)
        val row = MemoryGraph.get(ctx).asks.byId(r.askId)!!
        assertFalse(row.redacted); assertTrue(row.sourcesJson, "frame:f1" in AskSources.parse(row.sourcesJson))
        val s2 = service(list)
        s2.testBeforeCommit = { db.openHelper.writableDatabase.execSQL("DELETE FROM frame_meta WHERE frameId = 'f1'") } // the photo is forgotten while the model answers
        val r2 = s2.answerOrThrow("which places did I visit today", "phone_typed", nowMs = now + 1)
        assertTrue("redacted: the answer was built from a forgotten photo", MemoryGraph.get(ctx).asks.byId(r2.askId)!!.redacted)
    }
}
