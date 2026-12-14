package com.rokid.context.orchestration

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.MemoryTier
import com.rokid.context.memory.db.ReviewState
import com.rokid.context.memory.db.SearchNormalizer
import com.rokid.context.work.mydetails.RelationLookup
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** v1.17 evidence cards: entity extraction, the keyword channel by tag token, the card text, and the ranking. Fakes only (Asha, Ravi, sister, wife). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EvidenceCardsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db get() = MemoryGraph.get(ctx).db
    private val asha = NamedPerson("p1", "Asha")
    private val ravi = NamedPerson("p2", "Ravi")
    private val people = PersonNames { listOf(asha, ravi) }
    private val relations = object : RelationLookup {
        override suspend fun relationOf(personId: String) = mapOf("p1" to "sister", "p2" to "wife")[personId]
        override suspend fun personIdsForRelation(relation: String) = when (relation) { "sister" -> listOf("p1"); "wife" -> listOf("p2"); else -> emptyList() }
    }

    @Before fun setUp() { MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)) }
    @After fun tearDown() { db.close(); MemoryGraph.resetForTests(null) }

    private fun cards(embedder: Embedder? = null, rel: RelationLookup = relations) =
        EvidenceCards(MemoryGraph.get(ctx), people, rel, { embedder }, { java.time.ZoneOffset.UTC })

    private suspend fun frame(id: String, ts: Long, place: String? = null) { db.frameDao().insertIgnore(FrameEntity(id, ts, "/x/$id.jpg", "rokid_glasses", placeLabel = place)) }
    private suspend fun mem(id: String, frame: String?, text: String, type: String = "CAPTION", tags: String = "", at: Long = 1_000) {
        db.memoryDao().insert(MemoryEntity(id, frame, text, type, tags, MemoryTier.SHORT, 0.9, ReviewState.OK, true, at, false, SearchNormalizer.normalize("$text $tags")))
    }
    private suspend fun person(id: String, frame: String, p: NamedPerson, tier: String = "confident") =
        mem(id, frame, "${p.name} is in the photo", DetectionTags.PERSON, "src:face person:${p.name.lowercase()} tier:$tier", 1_001)

    @Test fun extractionFindsNamesRelationsAndContentWords() = runBlocking<Unit> {
        val e = QuestionEntities.extract("Where was Asha sitting with my wife near the fountain?", people, relations)
        assertEquals(listOf("p1", "p2"), e.personIds)
        assertTrue("fountain" in e.words && "sitting" in e.words)
        assertFalse("asha" in e.words || "wife" in e.words || "where" in e.words)
        assertTrue(QuestionEntities.extract("what is on the table", PersonNames.None, RelationLookup.None).personIds.isEmpty())
    }

    @Test fun relationWordsResolveThroughTheLookupOnlyAndTwoWordRelationsMatchFirst() = runBlocking<Unit> {
        val calls = ArrayList<String>()
        val rel = object : RelationLookup {
            override suspend fun relationOf(personId: String): String? = null
            override suspend fun personIdsForRelation(relation: String): List<String> { calls += relation; return if (relation == "best friend") listOf("p2") else emptyList() }
        }
        val e = QuestionEntities.extract("was that my best friend", people, rel)
        assertEquals(listOf("p2"), e.personIds)
        assertTrue("best friend" in calls)
        assertEquals(emptyList<String>(), QuestionEntities.extract("was that my sister", people, RelationLookup.None).personIds)
    }

    @Test fun keywordChannelFindsAPhotoByPersonTokenWithoutAnyRecall() = runBlocking<Unit> {
        frame("f1", 5_000); frame("f2", 6_000)
        mem("c1", "f1", "a woman sits on a bench"); person("n1", "f1", asha)
        mem("c2", "f2", "a man stands by a door")
        val built = cards().build("where was Asha sitting", emptyList())
        assertEquals(1, built.cards.size)
        assertEquals(1, built.keywordCards)
        assertTrue(built.cards[0].contains("a woman sits on a bench"))
        assertEquals(setOf("c1", "n1"), built.memories.map { it.id }.toSet())
    }

    @Test fun keywordChannelFindsByRelationWordOcrAndObjectTokens() = runBlocking<Unit> {
        frame("f1", 5_000); frame("f2", 6_000); frame("f3", 7_000)
        mem("c1", "f1", "a room"); person("n1", "f1", asha)
        mem("o2", "f2", "Text in the photo: ROLL OF HONOUR", DetectionTags.OCR_TEXT, "src:ocr text:roll", 6_001)
        mem("v3", "f3", "A truck is in the photo", DetectionTags.VEHICLE, "src:detector cls:truck verdict:unverified", 7_001)
        assertEquals(setOf("f1"), cards().build("was that my sister", emptyList()).memories.mapNotNull { it.frameId }.toSet())
        assertEquals(setOf("f2"), cards().build("which photo showed the roll", emptyList()).memories.mapNotNull { it.frameId }.toSet())
        assertEquals(setOf("f3"), cards().build("did I see a truck", emptyList()).memories.mapNotNull { it.frameId }.toSet())
    }

    @Test fun cardCombinesWhenPlacePeopleObjectsTextAndAllCaptionsAndShowsRelationOnlyForPresentPeople() = runBlocking<Unit> {
        frame("f1", 1_700_000_000_000L, "Garden Cafe")
        mem("c1", "f1", "a woman at a table"); mem("c2", "f1", "a cup of tea", at = 1_002)
        person("n1", "f1", asha); mem("v1", "f1", "A bicycle is in the photo", DetectionTags.VEHICLE, "src:detector cls:bicycle", 1_003)
        mem("o1", "f1", "Text in the photo: OPEN", DetectionTags.OCR_TEXT, "src:ocr text:open", 1_004)
        val card = cards().build("who was at the cafe", emptyList()).cards.single()
        assertTrue(card, card.startsWith("card"))
        assertTrue(card, card.contains("place Garden Cafe") && card.contains("when ") && card.contains("2023"))
        assertTrue(card, card.contains("people present: Asha (sister)"))
        assertFalse("Ravi is not in the photo, so no relation of his shows", card.contains("Ravi") || card.contains("wife"))
        assertTrue(card, card.contains("a woman at a table") && card.contains("a cup of tea") && card.contains("A bicycle is in the photo") && card.contains("OPEN"))
        assertTrue(card, card.contains("ids c1") && card.contains("n1"))
    }

    @Test fun anUnnamedPersonIsNeverGivenANameOrRelation() = runBlocking<Unit> {
        frame("f1", 5_000)
        mem("c1", "f1", "a woman on a bench"); mem("p1", "f1", "2 people are in the photo", DetectionTags.PERSON, "src:face count:2", 1_001)
        val card = cards().build("who sat there", db.memoryDao().forFrames(listOf("f1"), 10)).cards.single()
        assertTrue(card, card.contains("people: 2 not identified"))
        assertFalse(card, card.contains("Asha") || card.contains("sister") || card.contains("Ravi"))
    }

    @Test fun keywordCardsComeBeforeSimilarOnesAndForgottenPhotosHaveNoCard() = runBlocking<Unit> {
        frame("f1", 5_000); frame("f2", 6_000); frame("f3", 7_000)
        mem("c1", "f1", "a sunny park"); mem("c2", "f2", "a bench"); person("n2", "f2", ravi); mem("c3", "f3", "ravi-free kitchen")
        val embedder = object : Embedder {
            override val fingerprint = "t"
            override suspend fun embedDocuments(texts: List<String>) = texts.map { floatArrayOf(if ("sunny" in it) 1f else 0f, if ("kitchen" in it) 0.5f else 0f, 0.1f) }
            override suspend fun embedQuery(text: String) = floatArrayOf(1f, 0.4f, 0f)
        }
        val recalled = db.memoryDao().forFrames(listOf("f1", "f3"), 10)
        val built = cards(embedder).build("what about Ravi", recalled)
        assertEquals("keyword match (Ravi) first, then by similarity", listOf("f2", "f1", "f3"), built.cards.map { c -> listOf("f1", "f2", "f3").first { f -> c.contains("ids c${f.last()}") } })
        db.frameDao().deleteByIds(listOf("f2"))
        val after = cards(embedder).build("what about Ravi", recalled)
        assertEquals(2, after.cards.size)
        assertFalse(after.cards.any { it.contains("a bench") })
    }

    @Test fun theShortlistKeepsThirtyCards() = runBlocking<Unit> {
        for (i in 1..40) { frame("f$i", 1_000L * i); mem("c$i", "f$i", "scene $i", at = 1_000L * i) }
        val built = cards().build("anything", db.memoryDao().forFrames((1..40).map { "f$it" }, 100))
        assertTrue(built.cards.size <= EvidenceCards.SHORTLIST)
    }

    @Test fun aMemoryWithoutAPhotoGetsNoCardAndKeepsItsNormalLineInTheAskPrompt() = runBlocking<Unit> {
        frame("f1", 5_000); mem("c1", "f1", "milk carton on the shelf"); mem("note1", null, "milk is bought on fridays")
        val built = cards().build("milk", db.memoryDao().recent(10))
        assertEquals(1, built.cards.size)
        assertFalse(built.memories.any { it.id == "note1" })
        val ai = TestAi.graph(ctx) { "{}" }.also { TestAi.bindAll(it) }
        val s = AnswerService(MemoryGraph.get(ctx), ai.runner, ai.retriever, { com.rokid.context.memory.retrieval.RetrievalSettings(mode = com.rokid.context.memory.retrieval.RetrievalMode.LEXICAL) }, evidence = cards())
        val r = s.retrieve("milk", 1_000_000)
        assertTrue(r.vars.retrievedMemories, r.vars.retrievedMemories.contains("card") && r.vars.retrievedMemories.contains("id=note1"))
        assertEquals(setOf("c1", "note1"), r.memories.map { it.id }.toSet())
        com.rokid.context.ai.AiGraph.resetForTests(null)
    }
}
