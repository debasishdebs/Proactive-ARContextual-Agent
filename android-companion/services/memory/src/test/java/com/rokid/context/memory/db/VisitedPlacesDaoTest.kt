package com.rokid.context.memory.db

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The three read queries of "which places did I visit": only live rows, the window half-open, the shown-card rule. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class VisitedPlacesDaoTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext<Context>())
    @After fun close() = db.close()

    private fun frame(id: String) = runBlocking { db.frameMetaDao().upsert(FrameMetaEntity(id, null, null, "STILL", false, null, null, null, 640, 0.9f, null, null, null, null, 1)) }
    private fun loc(id: String, at: Long, kind: String = "FRAME", anchor: String = "f-$id") =
        runBlocking { db.momentLocationDao().insertIfAbsent(MomentLocationEntity(id, at, kind, anchor, 10.0, 20.0, 5.0, 100, "ZONE_STREAM", null, null, 9)) }
    private fun mark(id: String, source: String = "tap", frameId: String? = null, at: Long = 5) = runBlocking {
        val epoch = DeletionEpoch("i", 1, 0)
        db.canvasSlice3Dao().insertLabelFenced(CanvasLabelEntity(id, "MOMENT", source, "X", at, frameId = frameId, createdAt = 1), DaoFence(0, epoch, { 0 }, { epoch }))
    }
    private suspend fun located(from: Long = 0, to: Long = 10_000) = db.momentLocationDao().visitedLocated(from, to, 100)

    @Test fun onlyLiveLocationsInTheWindowComeBackAndTheWindowIsHalfOpen() = runBlocking {
        frame("f-a"); frame("f-b"); frame("f-c"); frame("f-d")
        loc("a", 100); loc("b", 200); loc("c", 300); loc("d", 400)
        assertEquals(listOf("a", "b", "c"), located(100, 400).map { it.momentId }) // from inclusive, to exclusive
        assertEquals(listOf("d"), located(400, 401).map { it.momentId })
    }

    @Test fun aForgottenOrMissingPhotoAndATombstonedMomentAreNotListed() = runBlocking {
        frame("f-live"); frame("f-tomb"); frame("f-momtomb")
        loc("live", 1); loc("tomb", 2); loc("nometa", 3); loc("momtomb", 4)
        db.forgetDao().insertTombstone(ForgetTombstoneEntity("f-tomb", 1))
        db.momentDao().insertTombstones(listOf(MomentTombstoneEntity("momtomb", 1)))
        assertEquals(listOf("live"), located().map { it.momentId })
    }

    @Test fun aMarkAnchorNeedsItsMarkAndIsMarked() = runBlocking {
        mark("m1"); loc("x1", 1, "MARK", "m1"); loc("x2", 2, "MARK", "gone")
        val got = located()
        assertEquals(listOf("x1"), got.map { it.momentId })
        assertEquals("m1", got.single().markLabelId); assertEquals("MARK", got.single().anchorKind); assertEquals("m1", got.single().anchorId)
    }

    @Test fun aPhotoIsMarkedOnlyByARealMarkOnIt() = runBlocking {
        frame("f-p"); frame("f-q"); frame("f-r")
        loc("p", 1); loc("q", 2); loc("r", 3)
        mark("m-p", "voice", frameId = "f-p"); mark("m-q", "ask_tap", frameId = "f-q"); mark("m-r:i", "tap", frameId = "f-r") // a tap that only started an Ask and an intent row are not marks
        assertEquals(mapOf("p" to true, "q" to false, "r" to false), located().associate { it.momentId to (it.markLabelId != null) })
    }

    @Test fun placeLinksInTheWindowSkipATombstonedMoment() = runBlocking {
        val d = db.placeLinkDao()
        d.insertIfAbsent(PlaceLinkEntity("user:1", "m1", 100, "f1", "CARD", 1)); d.insertIfAbsent(PlaceLinkEntity("wd:Q2", "m2", 200, "f2", "REF", 1)); d.insertIfAbsent(PlaceLinkEntity("user:1", "m3", 300, "f3", "CARD", 1))
        db.momentDao().insertTombstones(listOf(MomentTombstoneEntity("m3", 1)))
        assertEquals(listOf("m1", "m2"), d.linksIn(100, 300, 10).map { it.momentId })
        assertEquals(listOf("m2"), d.linksIn(101, 300, 10).map { it.momentId })
        assertEquals("f2", d.linksIn(200, 201, 10).single().anchorId)
    }

    @Test fun onlyRowsThatShowedACardAreRead() = runBlocking {
        fun row(id: String, at: Long, kind: String, delivery: String) = PlaceCardLogEntity(id, at, "wd:Q1", "T", kind, null, null, null, null, delivery)
        val d = db.placeCardLogDao()
        d.put(row("shown", 100, "PHOTO", "SENT")); d.put(row("busy", 110, "PIN", "NOT_SENT_BUSY")); d.put(row("held", 120, "NEARBY", "HELD_NOT_CONFIRMED"))
        d.put(row("possible", 130, "POSSIBLE", "NOT_SENT_POSSIBLE")); d.put(row("nomatch", 140, "NO_MATCH", "SENT")); d.put(row("late", 200, "PHOTO", "SENT"))
        d.put(row("zone", 150, "PHOTO", "NOT_SENT_ZONE")); d.put(row("pending", 151, "PHOTO", "PENDING")); d.put(row("wrong", 152, "PHOTO", "SENT")); d.setCardLabel("wrong", "WRONG", 5)
        d.put(row("right", 153, "PHOTO", "SENT")); d.setCardLabel("right", "RIGHT", 5)
        assertEquals(listOf("shown", "right"), d.shownCardLogBetween(100, 200, 10).map { it.id })
        assertFalse(d.shownCardLogBetween(0, 1000, 10).any { it.id in setOf("busy", "zone", "pending", "wrong", "held", "possible", "nomatch") })
        assertEquals(1, d.shownCardLogBetween(0, 1000, 1).size)
    }
}
