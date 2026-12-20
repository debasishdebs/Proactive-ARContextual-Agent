package com.rokid.context.work.frames.detect

import com.rokid.context.memory.forget.ForgetListeners
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.SecureStore
import com.rokid.context.work.mydetails.StoreRead
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.25: the viewer's read of one photo's face boxes: tri-state, geometry only, read-only. */
class FaceBoxesReadTest {
    private val photo = IndexedPhoto(80, 40, listOf(IndexedFace(8f, 10f, 40f, 30f, 0.9f, floatArrayOf(1f, 0f)), IndexedFace(60f, 0f, 40f, 20f, 0.7f, floatArrayOf(0f, 1f))))
    @After fun tearDown() = ForgetListeners.clearForTests()

    private fun index(store: SecureStore = InMemorySecureStore(), naming: NamingState = NamingState.ON, flag: () -> Boolean = { false }) =
        FaceIndex(store, naming = { naming }, wipeFlagLoad = flag)

    @Test fun anIndexedPhotoGivesItsBoxesAsFractionsWithTheScoreAndNothingElse() = runBlocking {
        val i = index(); i.put("f1", photo, 0); i.flush()
        val r = i.boxes("f1") as FaceBoxesRead.Faces
        assertEquals(2, r.faces.size)
        assertEquals(0.1f, r.faces[0].x, 0.0001f); assertEquals(0.25f, r.faces[0].y, 0.0001f); assertEquals(0.5f, r.faces[0].w, 0.0001f); assertEquals(0.75f, r.faces[0].h, 0.0001f); assertEquals(0.9f, r.faces[0].score, 0.0001f)
        assertEquals("the second box is clipped to the photo", 0.25f, r.faces[1].w, 0.0001f)
        // the result type has no fingerprint member
        assertTrue(FaceGeometry::class.java.declaredFields.none { it.type.isArray || it.name.contains("embedding", true) })
    }

    @Test fun aPhotoNotInTheIndexIsNoneAndNothingIsWritten() = runBlocking {
        val store = InMemorySecureStore(); val i = index(store)
        assertTrue(i.boxes("f9") === FaceBoxesRead.None)
        assertEquals(emptyList<String>(), store.names(""))
    }

    @Test fun namingOffOrUnknownIsUnavailableAndStoresAreUntouched() = runBlocking {
        val store = InMemorySecureStore(); index(store).apply { put("f1", photo, 0); flush() }
        for (n in listOf(NamingState.OFF, NamingState.UNKNOWN)) assertTrue(n.name, index(store, n).boxes("f1") === FaceBoxesRead.Unavailable)
        assertTrue("nothing was wiped by a read", store.names(FaceIndex.PREFIX).isNotEmpty())
    }

    @Test fun aWipeOwedIsUnavailable() = runBlocking {
        val store = InMemorySecureStore(); index(store).apply { put("f1", photo, 0); flush() }
        assertTrue(index(store, flag = { true }).boxes("f1") === FaceBoxesRead.Unavailable)
    }

    @Test fun anUnreadableBucketIsUnavailableNeverNoFacesAndIsNotCachedOrOverwritten() = runBlocking {
        val inner = InMemorySecureStore(); index(inner).apply { put("f1", photo, 0); flush() }
        var broken = true
        val store = object : SecureStore by inner {
            override suspend fun getChecked(name: String): StoreRead = if (broken && name.startsWith("faceindex/") && !name.endsWith("pending") && !name.endsWith("wipeowed")) StoreRead.Unreadable else inner.getChecked(name)
        }
        val i = index(store)
        assertTrue(i.boxes("f1") === FaceBoxesRead.Unavailable)
        broken = false
        assertTrue("the next read tries again", i.boxes("f1") is FaceBoxesRead.Faces)
    }

    @Test fun anUnreadablePendingListIsUnavailable() = runBlocking {
        val inner = InMemorySecureStore(); index(inner).apply { put("f1", photo, 0); flush() }
        val store = object : SecureStore by inner {
            override suspend fun getChecked(name: String): StoreRead = if (name == "faceindex/pending") StoreRead.Unreadable else inner.getChecked(name)
        }
        assertTrue(index(store).boxes("f1") === FaceBoxesRead.Unavailable)
    }

    @Test fun aForgottenPhotoHasNoBoxesAtOnceAndAfterARestart() = runBlocking {
        val store = InMemorySecureStore(); val i = index(store); ForgetListeners.register(i.listener())
        i.put("f1", photo, 0); i.put("f2", photo, 0); i.flush()
        assertTrue(i.boxes("f1") is FaceBoxesRead.Faces)
        ForgetListeners.framesForgotten(listOf("f1"))
        assertTrue(i.boxes("f1") !is FaceBoxesRead.Faces)
        assertTrue("another photo is untouched", i.boxes("f2") is FaceBoxesRead.Faces)
        assertTrue("a fresh process no longer has it", index(store).boxes("f1") === FaceBoxesRead.None)
    }

    @Test fun aForgetThatCouldNotRewriteItsBucketStillHidesTheBoxes() = runBlocking {
        val store = InMemorySecureStore(); val i = index(store)
        val mate = (0..1000).map { "m$it" }.first { (it.hashCode() and 0x7fffffff) % FaceIndex.BUCKETS == ("f1".hashCode() and 0x7fffffff) % FaceIndex.BUCKETS }
        i.put("f1", photo, 0); i.put(mate, photo, 0); i.flush()     // a neighbour keeps the bucket non-empty, so the rewrite needs a put
        store.putsBeforeFailure = 1; i.remove(listOf("f1"))
        assertTrue(i.boxes("f1") === FaceBoxesRead.Unavailable)
        assertTrue(index(store).boxes("f1") === FaceBoxesRead.Unavailable)     // a restart reads the persistent pending marker
    }

    @Test fun deleteAllLeavesNothingToRead() = runBlocking {
        val store = InMemorySecureStore(); val i = index(store); i.put("f1", photo, 0); i.flush(); i.wipe()
        assertTrue(i.boxes("f1") === FaceBoxesRead.None)
    }

    @Test fun namingSwitchedOffBetweenTwoReadsMakesTheSecondUnavailableAndWritesNothing() = runBlocking {
        val store = InMemorySecureStore(); var state = NamingState.ON
        val i = FaceIndex(store, naming = { state }); i.put("f1", photo, 0); i.flush()
        assertTrue(i.boxes("f1") is FaceBoxesRead.Faces)
        val before = store.names("")
        state = NamingState.OFF
        assertTrue(i.boxes("f1") === FaceBoxesRead.Unavailable)
        assertEquals("a read never wipes or repairs", before, store.names(""))
    }

    @Test fun aHugeNumberOfFacesIsCappedAtFifty() = runBlocking {
        val many = IndexedPhoto(1000, 1000, List(64) { IndexedFace(it * 10f, 0f, 8f, 8f, 0.5f, floatArrayOf(1f)) })
        val i = index(); i.put("f1", many, 0)
        assertEquals(FaceIndex.MAX_BOX_FACES, (i.boxes("f1") as FaceBoxesRead.Faces).faces.size)
    }

    @Test fun degenerateBoxesAndSizesAreClampedOrDroppedWithoutDividingByZero() = runBlocking {
        val i = index()
        i.put("zero", IndexedPhoto(0, 0, listOf(IndexedFace(1f, 1f, 5f, 5f, 0.9f, floatArrayOf(1f)))), 0)
        assertTrue(i.boxes("zero") === FaceBoxesRead.None)
        i.put("deg", IndexedPhoto(100, 100, listOf(IndexedFace(10f, 10f, 0f, 5f, 0.9f, floatArrayOf(1f)), IndexedFace(500f, 500f, 5f, 5f, 0.9f, floatArrayOf(1f)), IndexedFace(-20f, -20f, 40f, 40f, 0.9f, floatArrayOf(1f)))), 0)
        val r = i.boxes("deg") as FaceBoxesRead.Faces     // zero-width and fully-outside boxes are dropped, the one hanging over the corner is clamped
        assertEquals(1, r.faces.size); assertEquals(0f, r.faces[0].x, 0f); assertTrue(r.faces[0].w <= 1f && r.faces[0].h <= 1f)
    }

    // F1: the same clipping as the stored name boxes, on every side
    @Test fun edgeFacesGetExactlyTheBoxTheNameNoteGetsOnAllFourSidesAndAFullyOutsideFaceIsDropped() = runBlocking {
        val faces = listOf(
            IndexedFace(-6f, 20f, 10f, 10f, 0.9f, floatArrayOf(1f)),     // left edge: [0, 4] of 100
            IndexedFace(96f, 20f, 10f, 10f, 0.9f, floatArrayOf(1f)),     // right edge
            IndexedFace(30f, -6f, 10f, 10f, 0.9f, floatArrayOf(1f)),     // top edge
            IndexedFace(30f, 96f, 10f, 10f, 0.9f, floatArrayOf(1f)),     // bottom edge
            IndexedFace(300f, 300f, 10f, 10f, 0.9f, floatArrayOf(1f)),   // fully outside
        )
        val i = index(); i.put("e", IndexedPhoto(100, 100, faces), 0)
        val r = (i.boxes("e") as FaceBoxesRead.Faces).faces
        assertEquals(4, r.size)
        for ((g, f) in r.zip(faces)) {
            val n = com.rokid.context.ai.detect.NormBox.of(com.rokid.context.ai.detect.FaceBox(f.x, f.y, f.w, f.h, f.score, FloatArray(0)), 100, 100)!!
            assertEquals(n.x, g.x, 0f); assertEquals(n.y, g.y, 0f); assertEquals(n.w, g.w, 0f); assertEquals(n.h, g.h, 0f)
        }
        assertEquals(0.04f, r[0].w, 1e-5f)
    }

    // F3: the change signal
    @Test fun theVersionMovesOnPutFlushRemoveAndWipe() = runBlocking {
        val i = index(); var v = i.version.value
        fun moved(what: String) { assertTrue(what, i.version.value > v); v = i.version.value }
        i.put("f1", photo, 0); moved("put"); i.flush(); moved("flush"); i.remove(listOf("f1")); moved("remove"); i.wipe(); moved("wipe")
    }

    // F4: a marker read that fails transiently keeps the start check incomplete
    @Test fun aTransientlyUnreadableWipeMarkerKeepsEverythingRefusedUntilItCanBeReadAndAPresentMarkerThenWins() = runBlocking {
        val inner = InMemorySecureStore(); index(inner).apply { put("f1", photo, 0); flush() }
        inner.put("faceindex/wipeowed", byteArrayOf(1))
        var broken = true; var t = 0L
        val store = object : SecureStore by inner { override suspend fun getChecked(name: String): StoreRead = if (broken && name == "faceindex/wipeowed") StoreRead.Unreadable else inner.getChecked(name) }
        val i = FaceIndex(store, clock = { t })
        assertTrue(i.boxes("f1") === FaceBoxesRead.Unavailable); assertEquals(null, i.get("f1")); assertEquals(false, i.put("f2", photo, 0)); i.flush()
        assertTrue("nothing was wiped or written", inner.names(FaceIndex.PREFIX).any { it.matches(Regex("faceindex/\\d+")) })
        broken = false
        assertTrue("inside the backoff it is still refused", i.boxes("f1") === FaceBoxesRead.Unavailable)
        t += 2_000
        assertTrue("the marker is there: a wipe is owed, so still nothing is served", i.boxes("f1") === FaceBoxesRead.Unavailable)
        assertTrue(i.wipeOwed())
    }

    @Test fun aTransientMarkerFailureThatRecoversWithNoMarkerServesFaces() = runBlocking {
        val inner = InMemorySecureStore(); index(inner).apply { put("f1", photo, 0); flush() }
        var broken = true; var t = 0L
        val store = object : SecureStore by inner { override suspend fun getChecked(name: String): StoreRead = if (broken && name == "faceindex/wipeowed") StoreRead.Unreadable else inner.getChecked(name) }
        val i = FaceIndex(store, clock = { t })
        assertTrue(i.boxes("f1") === FaceBoxesRead.Unavailable)
        broken = false; t += 2_000
        assertTrue(i.boxes("f1") is FaceBoxesRead.Faces)
    }

    // G2: every path that clears or refuses tells the viewer
    @Test fun aNamingOffFlushThatWipesBumpsTheVersionEvenThoughNoNoteChanged() = runBlocking {
        var state = NamingState.ON; val i = FaceIndex(InMemorySecureStore(), naming = { state })
        i.put("f1", photo, 0); i.flush(); val v = i.version.value
        state = NamingState.OFF; i.flush()
        assertTrue(i.version.value > v); assertTrue(i.boxes("f1") === FaceBoxesRead.Unavailable)
    }

    @Test fun theStartCheckFindingAnOwedWipeBumpsTheVersion() = runBlocking {
        val inner = InMemorySecureStore(); inner.put("faceindex/wipeowed", byteArrayOf(1))
        val i = FaceIndex(inner); val v = i.version.value
        i.boxes("f1"); assertTrue(i.version.value > v)
    }

    // G4: the prefs flag alone drives the retry
    @Test fun aWipeOwedByThePrefsFlagProceedsAndCompletesEvenWhileTheMarkerCannotBeRead() = runBlocking {
        val inner = InMemorySecureStore(); index(inner).apply { put("f1", photo, 0); flush() }
        inner.put("faceindex/wipeowed", byteArrayOf(1))
        var flag = true
        val store = object : SecureStore by inner { override suspend fun getChecked(name: String): StoreRead = if (name == "faceindex/wipeowed") StoreRead.Unreadable else inner.getChecked(name) }
        val i = FaceIndex(store, naming = { NamingState.OFF }, wipeFlagLoad = { flag }, wipeFlagSave = { flag = it; true })
        i.flush()
        assertEquals("the buckets are gone", emptyList<String>(), inner.names(FaceIndex.PREFIX))
        assertEquals(false, flag)
        assertEquals(false, i.wipeOwed())
    }

    // G5: a clock that goes backwards does not block the retry
    @Test fun aClockSetBackDoesNotKeepTheStartCheckBlocked() = runBlocking {
        val inner = InMemorySecureStore(); index(inner).apply { put("f1", photo, 0); flush() }
        var broken = true; var t = 100_000L
        val store = object : SecureStore by inner { override suspend fun getChecked(name: String): StoreRead = if (broken && name == "faceindex/wipeowed") StoreRead.Unreadable else inner.getChecked(name) }
        val i = FaceIndex(store, clock = { t })
        assertTrue(i.boxes("f1") === FaceBoxesRead.Unavailable)
        broken = false; t = 5_000L     // the clock jumped back
        assertTrue(i.boxes("f1") is FaceBoxesRead.Faces)
    }
}
