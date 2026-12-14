package com.rokid.context.orchestration.retrieval

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** The "which places did I visit" intent by words, with a fixed clock (Sat 14 Dec 2026, 10:00, Kolkata). */
class VisitedIntentTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val now = LocalDateTime.parse("2026-12-14T10:00:00").atZone(zone).toInstant().toEpochMilli()
    private fun ask(q: String) = VisitedIntent.parse(q, now, zone)
    private fun day(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()

    @Test fun theOwnersFirstSentenceIsTheIntentWithYesterdayAndNoRegion() {
        val a = ask("which places did I visit yesterday")!!
        assertEquals("2026-12-13", day(a.window!!.fromMs)); assertEquals("2026-12-14", day(a.window!!.toMs))
        assertNull(a.region)
    }

    @Test fun theOwnersSecondSentenceIsTheIntentWithARegionAndNoWindow() {
        val a = ask("did I visit in Sikkim")!!
        assertNull(a.window); assertEquals("sikkim", a.region)
    }

    @Test fun otherPhrasingsAreTheIntent() {
        listOf(
            "Which places did I visit yesterday?", "what places did we visit last week", "which temples did I visit in Darjeeling", "where did I go yesterday", "where all did I go last month",
            "where have I been", "where have I been this week?", "list the places I visited today", "places I've been to", "places I visited in Gangtok", "which places have I been to", "which sites did I stop at",
            "did I visit Rumtek Monastery", "have I been to Gangtok", "did I ever visit the Mirror Wall", "Which places did I explore on Monday?", "visited places yesterday",
        ).forEach { assertNotNull(it, ask(it)) }
    }

    @Test fun otherQuestionsAreNot() {
        listOf(
            "where did I park my car", "where is my passport", "when did I last visit the dentist", "when did I visit Sikkim", "which places sell good chai", "what did I eat yesterday", "who did I meet in Sikkim",
            "what places are open now", "did I take my pills", "which photos did I take yesterday", "what is the name of the temple", "where did I leave my keys", "how was my day", "note that the car is on level 3",
        ).forEach { assertNull(it, ask(it)) }
    }

    @Test fun aNoteOrReminderCommandIsNeverThisQuestionEvenWhenItMentionsPlacesVisited() {
        listOf(
            "Note that the places I visited today were closed", "note that the places I visited yesterday were great", "Make a note: which places did I visit in Sikkim", "remember that I visited Gangtok yesterday",
            "Remind me which places I visited last week", "add a note about the places I visited", "take a note: places I've been to", "jot down the places I visited today", "write this down: places I visited yesterday",
            "Please note the places I visited", "set a reminder about the places I visited", "Remember to list the places I visited",
        ).forEach { assertNull(it, ask(it)) }
        assertNotNull(ask("which places did I visit yesterday")); assertNotNull(ask("did I visit in Sikkim"))
    }

    @Test fun theRegionIsThePlaceNameAfterInAroundNearOrAtOrAfterVisit() {
        assertEquals("darjeeling", ask("which places did I visit in Darjeeling yesterday")!!.region)
        assertEquals("darjeeling", ask("which places did I visit in Darjeeling last week?")!!.region)
        assertEquals("gangtok", ask("where did I go around Gangtok")!!.region)
        assertEquals("east sikkim", ask("places I visited near East Sikkim")!!.region)
        assertEquals("gangtok", ask("did I visit Gangtok yesterday?")!!.region)
        assertEquals("mirror wall", ask("did I ever visit the Mirror Wall")!!.region)
        assertEquals("sri lanka", ask("which places did I go to in Sri Lanka")!!.region)
    }

    @Test fun timeWordsAreNeverARegion() {
        listOf("which places did I visit in the last 3 days", "where did I go in the morning", "which places did I visit at night", "where did I go in the afternoon yesterday",
            "which places did I visit this month", "where have I been so far", "places I visited in total", "where did I go on Monday", "which places did I visit in my city").forEach {
            val a = ask(it); assertNotNull(it, a); assertNull("$it -> ${a!!.region}", a.region)
        }
    }

    @Test fun theWindowIsTheOneTheQuestionNamedAndNoneWhenAbsent() {
        assertNotNull(ask("which places did I visit last week")!!.window)
        assertNull(ask("which places did I visit")!!.window)
        assertTrue(ask("which places did I visit yesterday")!!.window!!.toMs <= now)
    }
}
