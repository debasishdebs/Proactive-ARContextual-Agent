package com.rokid.context.work.frames.place

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.db.AskEntity
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.VisitedCites
import com.rokid.context.memory.db.FrameMetaEntity
import com.rokid.context.memory.db.MomentLocationEntity
import com.rokid.context.memory.db.MomentTombstoneEntity
import com.rokid.context.memory.db.PlaceCardLogEntity
import com.rokid.context.memory.db.PlaceLinkEntity
import com.rokid.context.memory.place.UserPlace
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The production reader over a real in-memory `context.db` (no pack): rows a Forget removed or tombstoned are not read, and the whole list works over them. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DbVisitedDataTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext<Context>())
    @After fun close() = db.close()
    private val pin = UserPlace("user:11111111-1111-1111-1111-111111111111", "Asha's Cafe", "attraction", 12.97, 77.59, momentId = "00000bb8")

    private fun reader(pins: List<UserPlace> = listOf(pin)) = DbVisitedData(db, { null }, { pins })
    private suspend fun seed() {
        db.frameMetaDao().upsert(FrameMetaEntity("f1", null, null, "STILL", false, null, null, null, 640, 0.9f, null, null, null, null, 1))
        db.momentLocationDao().insertIfAbsent(MomentLocationEntity("00000bb9", 3_001_000, "FRAME", "f1", 12.9701, 77.5901, 5.0, 100, "ZONE_STREAM", null, null, 9))
        db.placeCardLogDao().put(PlaceCardLogEntity("c1", 3_000_000, pin.id, "Asha's Cafe", "PIN", null, "f1", null, null, "SENT"))
        db.placeLinkDao().insertIfAbsent(PlaceLinkEntity(pin.id, "00000bb9", 3_001_000, "f1", "CARD", 1))
    }

    @Test fun theListOverRealRowsIsOnePinWithAllItsReasons() = runBlocking {
        seed()
        val r = VisitedPlaces(reader()).list(0, 10_000_000, null)
        val p = r.places.single()
        assertEquals("Asha's Cafe", p.name)
        assertEquals(setOf(VisitWhy.CARD, VisitWhy.MOMENT, VisitWhy.PIN), p.why)
        assertEquals(setOf("f1"), r.frameIds)
        assertEquals("the pin's reference Moment (0xbb8 = 3000 s) is the first time", 3_000_000L, p.firstAt)
    }

    @Test fun aForgottenMomentAndAGonePhotoDropOutOfTheList() = runBlocking {
        seed()
        db.momentDao().insertTombstones(listOf(MomentTombstoneEntity("00000bb8", 1))) // the pin's reference Moment is forgotten: only the link and the card remain
        val tombstonedRef = reader().pinMoments()
        assertEquals(emptyMap<String, Long>(), tombstonedRef)
        db.openHelper.writableDatabase.execSQL("DELETE FROM frame_meta WHERE frameId = 'f1'") // the photo is gone: its Moment location is no longer live
        assertEquals(emptyList<VisitedMoment>(), reader().moments(0, 10_000_000))
        val r = VisitedPlaces(reader()).list(0, 10_000_000, null)
        assertEquals(setOf(VisitWhy.CARD, VisitWhy.MOMENT, VisitWhy.PIN), r.places.single().why) // the card row and its link (a Forget deletes them in its own transaction) are still rows here
    }

    @Test fun aRemovedPinIsNotListedAndAnUnreadablePinListGivesNone() = runBlocking {
        seed()
        assertEquals(emptyList<VisitedPlace>(), VisitedPlaces(reader(emptyList())).list(0, 10_000_000, null).places)
        assertEquals(emptyList<KnownPlace>(), reader(emptyList()).pins())
    }

    @Test fun aVisitThatRestsOnlyOnAPinsLinkedMomentIsRedactedWhenTheLinkIsRemoved() = runBlocking {
        val r = VisitedPlaces(reader()).list(0, 10_000_000, null)
        assertEquals(setOf(VisitedCites.LINK + pin.id + "@3000000", VisitedCites.PIN + pin.id), r.deps)
        db.askDao().upsert(AskEntity("a1", 1, "where", "Asha's Cafe", "[\"${VisitedCites.LINK}${pin.id}@3000000\"]", null, "test", false))
        assertTrue(VisitedPlaces(reader()).stillLive(r.deps))
        assertFalse("the link is gone: the answer cannot be saved", VisitedPlaces(reader(listOf(pin.copy(momentId = null)))).stillLive(r.deps))
        assertFalse("relinked to another Moment: the old timestamp no longer holds", VisitedPlaces(reader(listOf(pin.copy(momentId = "00000bb9")))).stillLive(r.deps))
        db.placeCardLogDao().redactPinLink(pin.id)
        assertTrue(db.askDao().byId("a1")!!.redacted)
    }

    @Test fun anAnswerThatCitesOnlyThePinIsRedactedWhenItsLinkChanges() = runBlocking {
        db.askDao().upsert(AskEntity("a2", 1, "where", "Asha's Cafe", "[\"${VisitedCites.PIN}${pin.id}\"]", null, "test", false))
        db.placeCardLogDao().redactPinLink(pin.id)
        assertTrue(db.askDao().byId("a2")!!.redacted)
    }

    @Test fun aFirstLinkKeepsCardBackedVisitsAndTheNewLinkAnswerSurvivesTheRepeatRedaction() = runBlocking {
        db.askDao().upsert(AskEntity("card", 1, "where", "Asha's Cafe", "[\"${VisitedCites.PIN}${pin.id}\",\"${VisitedCites.CARD}c1\"]", null, "test", false))
        db.askDao().upsert(AskEntity("old", 1, "where", "Asha's Cafe", "[\"${VisitedCites.PIN}${pin.id}\",\"${VisitedCites.LINK}${pin.id}@2000000\"]", null, "test", false))
        db.placeCardLogDao().redactPinLink(pin.id, keepLinkAtMs = null, pinCites = false)   // before the write of a FIRST link
        assertFalse(db.askDao().byId("card")!!.redacted); assertTrue(db.askDao().byId("old")!!.redacted)
        db.askDao().upsert(AskEntity("old2", 1, "where", "x", "[\"${VisitedCites.LINK}${pin.id}@2000000\"]", null, "test", false)) // saved by an in-flight Ask before the write
        db.askDao().upsert(AskEntity("new", 1, "where", "Asha's Cafe", "[\"${VisitedCites.PIN}${pin.id}\",\"${VisitedCites.LINK}${pin.id}@3000000\"]", null, "test", false))
        db.placeCardLogDao().redactPinLink(pin.id, keepLinkAtMs = 3_000_000, pinCites = false)   // after the write
        assertFalse("an answer that already cites the new link stays", db.askDao().byId("new")!!.redacted); assertTrue(db.askDao().byId("old2")!!.redacted)
    }

    @Test fun aCardMarkedWrongAfterTheAskReadItFailsTheCommitCheck() = runBlocking {
        seed()
        val r = VisitedPlaces(reader()).list(0, 10_000_000, null)
        assertTrue(VisitedPlaces(reader()).stillLive(r.deps))
        db.placeCardLogDao().setCardLabel("c1", "WRONG", 5)
        assertFalse(VisitedPlaces(reader()).stillLive(r.deps))
    }

    @Test fun theCardWindowIsHalfOpen() = runBlocking {
        seed()
        assertEquals(1, reader().cards(3_000_000, 3_000_001).size)
        assertEquals(0, reader().cards(3_000_001, 4_000_000).size)
        assertEquals(0, reader().cards(0, 3_000_000).size)
    }
}
