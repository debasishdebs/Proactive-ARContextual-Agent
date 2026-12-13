package com.rokid.context.work.frames.place

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.db.ContextDatabase
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.FrameMetaEntity
import com.rokid.context.memory.moment.MomentId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** "Add another photo": a hand-picked Moment becomes one more reference photo (a REF link) of a pin; capped, deduplicated, never for a Forgotten Moment. Synthetic ids only. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PlaceManualRefTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val db: ContextDatabase = DatabaseFactory.inMemory(ctx)
    private val history = PlaceCardHistory(db, clock = { 1_000_000_000_000L })
    private val pin = "user:00000000-0000-0000-0000-00000000000a"
    private val base = 1_761_000_100L

    @After fun close() { db.close() }

    /** A Moment [n] seconds after [base] with one photo frame; returns the Moment id. */
    private suspend fun moment(n: Int): String {
        val sec = base + n; val frame = "fr$n"
        db.frameDao().insertIgnore(FrameEntity(frame, sec * 1000, "/p/$frame.jpg", "rokid_glasses", phash = "p$frame"))
        db.frameMetaDao().upsert(FrameMetaEntity(frame, null, null, "STILL", false, null, null, null, null, null, null, null, null, null, 1, capturedAtMs = sec * 1000))
        return MomentId.format(sec)
    }

    @Test fun aMomentBecomesAReferencePhotoOfThePin() = runBlocking {
        val m = moment(1)
        val o = history.addManualRef(pin, m)
        assertEquals(ExtraRef.ADDED, o.result); assertEquals(1, o.count)
        assertEquals(listOf(m), db.placeLinkDao().momentIdsOf(pin))
        assertEquals("REF", db.placeLinkDao().roleOf(pin, m))
        assertEquals(listOf("fr1"), PlaceGraphLinksProbe.refFrames(history, pin))
    }

    @Test fun theSameMomentTwiceIsOneLink() = runBlocking {
        val m = moment(1); history.addManualRef(pin, m)
        val again = history.addManualRef(pin, m)
        assertEquals(ExtraRef.ALREADY, again.result); assertEquals(1, again.count); assertEquals(1, db.placeLinkDao().count())
    }

    @Test fun aMomentTheCardAlreadyLinkedBecomesCardRef() = runBlocking {
        val m = moment(1)
        db.placeLinkDao().insertIfAbsent(com.rokid.context.memory.db.PlaceLinkEntity(pin, m, (base + 1) * 1000, "fr1", PlaceCardHistory.ROLE_CARD, 1))
        assertEquals(ExtraRef.ADDED, history.addManualRef(pin, m).result)
        assertEquals("CARD_REF", db.placeLinkDao().roleOf(pin, m))
    }

    @Test fun atMostFiveExtraPhotosAndAnOlderOneIsNeverDropped() = runBlocking {
        val ids = (1..6).map { moment(it) }
        ids.take(5).forEach { assertEquals(ExtraRef.ADDED, history.addManualRef(pin, it).result) }
        val sixth = history.addManualRef(pin, ids[5])
        assertEquals(ExtraRef.FULL, sixth.result); assertEquals(5, sixth.count)
        assertEquals(ids.take(5).toSet(), db.placeLinkDao().momentIdsOf(pin).toSet())
    }

    @Test fun aPhotoWithoutACaptureTimeUsesItsOwnTime() = runBlocking {
        val sec = base + 50; val frame = "frNoCapture"
        db.frameDao().insertIgnore(FrameEntity(frame, sec * 1000, "/p/$frame.jpg", "rokid_glasses", phash = "p$frame"))
        // a metadata row whose capture time is unknown (an imported photo): a frame with NO metadata row at all is picked up by the keyframe pipeline's background drain and poisons the next test of the JVM
        db.frameMetaDao().upsert(FrameMetaEntity(frame, null, null, "STILL", false, null, null, null, null, null, null, null, null, null, 1, capturedAtMs = null))
        assertEquals(null, db.placeLinkDao().capturedAtOf(frame))
        assertEquals(ExtraRef.ADDED, history.addManualRef(pin, MomentId.format(sec)).result)
    }

    @Test fun simultaneousAddsNeverExceedTheCap() = runBlocking {
        val ids = (1..8).map { moment(it) }
        ids.take(4).forEach { assertEquals(ExtraRef.ADDED, history.addManualRef(pin, it).result) }
        val outcomes = coroutineScope { ids.drop(4).map { m -> async(Dispatchers.Default) { history.addManualRef(pin, m) } }.awaitAll() }
        assertEquals("exactly one of the four late adds fits", 1, outcomes.count { it.result == ExtraRef.ADDED })
        assertEquals(PlaceCardHistory.REF_CAP, db.placeLinkDao().refLinksOf(pin).size)
        assertEquals(3, outcomes.count { it.result == ExtraRef.FULL })
    }

    @Test fun aMissingForgottenOrNonPinTargetLinksNothing() = runBlocking {
        assertEquals("a Moment with no photo", ExtraRef.GONE, history.addManualRef(pin, MomentId.format(base + 99)).result)
        val m = moment(2); db.openHelper.writableDatabase.execSQL("INSERT INTO moment_tombstone (momentId, createdAt) VALUES ('$m', 1)")
        assertEquals("a tombstoned Moment", ExtraRef.GONE, history.addManualRef(pin, m).result)
        assertEquals("a seeded place is not a pin", ExtraRef.NOT_A_PIN, history.addManualRef("wd:Q1", moment(3)).result)
        assertEquals(0, db.placeLinkDao().count())
    }

    @Test fun aPinBeingRemovedOrNoLongerActiveTakesNoNewPhoto() = runBlocking {
        val m = moment(1)
        val removing = mutableSetOf(pin)
        val leaving = PlaceCardHistory(db, clock = { 1_000_000_000_000L }, removing = removing)
        assertEquals("a pin in the middle of its removal", ExtraRef.NOT_A_PIN, leaving.addManualRef(pin, m).result)
        val gone = PlaceCardHistory(db, clock = { 1_000_000_000_000L }, pinActive = { false })
        assertEquals("a pin the store no longer has", ExtraRef.NOT_A_PIN, gone.addManualRef(pin, m).result)
        assertEquals(0, db.placeLinkDao().count())
        removing.clear()
        assertEquals("and the same pin is fine once it is not leaving", ExtraRef.ADDED, leaving.addManualRef(pin, m).result)
    }
}

/** The frames the online check would read for the pin's extra photos (the production reader of the same rows). */
private object PlaceGraphLinksProbe {
    suspend fun refFrames(h: PlaceCardHistory, pin: String): List<String> = h.refFrames(listOf(pin))[pin].orEmpty()
}
