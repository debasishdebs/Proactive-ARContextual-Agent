package com.rokid.context.phone.ui.preview

import com.rokid.context.core.ui.components.BoxKind
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.phone.ui.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.rokid.context.core.ui.components.BoxTapKind
import com.rokid.context.work.frames.detect.FaceBoxesRead
import com.rokid.context.work.frames.detect.FaceGeometry
import kotlinx.coroutines.launch
import org.junit.Test

class MomentBoxesTest {
    private fun note(id: String, type: String, text: String, tags: String): MemoryEntity = Fixtures.memory(id, text, Fixtures.NOW, "f1", tags = tags).copy(type = type)

    @Test fun aConfidentNamedFaceIsASolidBoxLabelledWithTheName() {
        val b = MomentBoxes.of("f1", listOf(note("m1", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:0.1000,0.2000,0.3000,0.4000"))).single()
        assertEquals("Asha", b.label); assertEquals(BoxKind.CONFIDENT, b.kind)
        assertEquals(0.1f, b.box.x, 0.0001f); assertEquals(0.4f, b.box.h, 0.0001f)
    }

    @Test fun aPossibleFaceKeepsItsHedge() {
        val b = MomentBoxes.of("f1", listOf(note("m1", "PERSON", "Possibly Ravi is in the photo", "src:face person:ravi tier:possible box:0.1,0.1,0.2,0.2"))).single()
        assertEquals("Possibly Ravi", b.label); assertEquals(BoxKind.POSSIBLE, b.kind)
    }

    @Test fun unnamedFacesAndNotesWithoutAValidBoxDrawNothing() {
        assertTrue(MomentBoxes.of("f1", listOf(
            note("c", "PERSON", "2 people are in the photo", "src:face count:2"),
            note("old", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident"),
            note("bad", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:0.1,abc,0.2,0.2"),
            note("range", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:1.5,0.1,0.2,0.2"),
            note("zero", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:0.1,0.1,0,0.2"),
            note("veh", "VEHICLE", "A car is in the photo", "src:detector cls:car conf:0.90 verdict:unverified"),
            note("ocr", "OCR_TEXT", "Text in the photo: B204", "src:ocr text:b204 box:0.1,0.1,0.2,0.2"),
            note("noname", "PERSON", "Someone", "src:face tier:confident box:0.1,0.1,0.2,0.2"),
        )).isEmpty())
    }

    @Test fun aBoxPastTheEdgeIsClampedInsideThePhoto() {
        val b = MomentBoxes.of("f1", listOf(note("m", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:0.8,0.9,0.5,0.5"))).single().box
        assertEquals(0.2f, b.w, 0.0001f); assertEquals(0.1f, b.h, 0.0001f)
    }

    private val named = MomentBoxes.of("f1", listOf(note("m1", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:0.1,0.1,0.3,0.3")))
    private fun geo(x: Float, y: Float, w: Float, h: Float) = FaceGeometry(x, y, w, h, 0.9f)

    @Test fun anIndexFaceOverlappingANamedBoxIsTheSameFaceAndAnotherOneIsAddedAsFace() {
        val out = MomentBoxes.merge("f1", named, FaceBoxesRead.Faces(listOf(geo(0.11f, 0.1f, 0.3f, 0.3f), geo(0.6f, 0.5f, 0.2f, 0.2f))))
        assertEquals(listOf("Asha", ""), out.map { it.label })
        assertEquals(BoxKind.UNNAMED, out[1].kind)
    }

    @Test fun aSmallOverlapBelowHalfIsAnotherFace() {
        assertEquals(2, MomentBoxes.merge("f1", named, FaceBoxesRead.Faces(listOf(geo(0.3f, 0.3f, 0.3f, 0.3f)))).size)
    }

    @Test fun unavailableOrNoneAddsNothing() {
        assertEquals(named, MomentBoxes.merge("f1", named, FaceBoxesRead.Unavailable))
        assertEquals(named, MomentBoxes.merge("f1", named, FaceBoxesRead.None))
        assertTrue(MomentBoxes.merge("f1", emptyList(), FaceBoxesRead.Unavailable).isEmpty())
    }

    @Test fun tapsCarryTheKindTheIdsAndAStableKey() {
        val n = named.single().tap!!
        assertEquals(BoxTapKind.NAMED, n.kind); assertEquals("asha", n.personId); assertEquals("m1", n.noteId); assertEquals("f1:0.100,0.100,0.300,0.300", n.faceKey)
        val u = MomentBoxes.merge("f1", emptyList(), FaceBoxesRead.Faces(listOf(geo(0.6f, 0.5f, 0.2f, 0.2f)))).single().tap!!
        assertEquals(BoxTapKind.UNNAMED, u.kind); assertNull(u.personId); assertNull(u.noteId); assertEquals("f1:0.600,0.500,0.200,0.200", u.faceKey)
    }

    // F3: the viewer re-reads on an index change with no notes change
    @Test fun theLiveBoxesGoWhenTheIndexChangesWithoutAnyNoteChange() = kotlinx.coroutines.runBlocking {
        val version = kotlinx.coroutines.flow.MutableStateFlow(0L)
        val read = java.util.concurrent.atomic.AtomicReference<FaceBoxesRead>(FaceBoxesRead.Faces(listOf(geo(0.6f, 0.5f, 0.2f, 0.2f))))
        val seen = java.util.concurrent.CopyOnWriteArrayList<List<com.rokid.context.core.ui.components.LabelledBox>>()
        val job = kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            MomentBoxes.live("f1", kotlinx.coroutines.flow.flowOf(Unit), version, { emptyList() }, { read.get() }, debounceMs = 20).collect { seen += it }
        }
        suspend fun until(n: Int) { kotlinx.coroutines.withTimeout(5_000) { while (seen.size < n) kotlinx.coroutines.delay(10) } }
        until(1); assertEquals(1, seen.last().size)
        read.set(FaceBoxesRead.Unavailable); version.value += 1     // the Forget listener removed the entry
        until(2); assertTrue(seen.last().isEmpty())
        job.cancel()
    }

    // G3: unrelated writes must not starve the open photo's removal
    @Test fun aContinuousStreamOfUnrelatedPutsStillLetsTheRemovalOfTheOpenPhotoThrough() = kotlinx.coroutines.runBlocking {
        val version = kotlinx.coroutines.flow.MutableStateFlow(0L)
        val read = java.util.concurrent.atomic.AtomicReference<FaceBoxesRead>(FaceBoxesRead.Faces(listOf(geo(0.6f, 0.5f, 0.2f, 0.2f))))
        val seen = java.util.concurrent.CopyOnWriteArrayList<List<com.rokid.context.core.ui.components.LabelledBox>>()
        val job = kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            MomentBoxes.live("f1", kotlinx.coroutines.flow.flowOf(Unit), version, { emptyList() }, { read.get() }, debounceMs = 100).collect { seen += it }
        }
        val writes = kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Default) { while (true) { version.value += 1; kotlinx.coroutines.delay(10) } }
        kotlinx.coroutines.withTimeout(5_000) { while (seen.isEmpty()) kotlinx.coroutines.delay(10) }
        read.set(FaceBoxesRead.Unavailable)     // the open photo is forgotten while the backfill keeps writing
        kotlinx.coroutines.withTimeout(2_000) { while (seen.last().isNotEmpty()) kotlinx.coroutines.delay(10) }
        writes.cancel(); job.cancel()
    }

    // H1: a read slower than the debounce (Room or the index lock busy) must not be cancelled by unrelated signals
    @Test fun aSlowReadIsNotCancelledByUnrelatedBumpsAndTheRemovalOfTheOpenPhotoStillEndsTheBoxes() = kotlinx.coroutines.runBlocking {
        val version = kotlinx.coroutines.flow.MutableStateFlow(0L)
        val read = java.util.concurrent.atomic.AtomicReference<FaceBoxesRead>(FaceBoxesRead.Faces(listOf(geo(0.6f, 0.5f, 0.2f, 0.2f))))
        val seen = java.util.concurrent.CopyOnWriteArrayList<List<com.rokid.context.core.ui.components.LabelledBox>>()
        val job = kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            MomentBoxes.live("f1", kotlinx.coroutines.flow.flowOf(Unit), version, { emptyList() }, { kotlinx.coroutines.delay(250); read.get() }, debounceMs = 20).collect { seen += it }
        }
        val writes = kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Default) { while (true) { version.value += 1; kotlinx.coroutines.delay(10) } }
        kotlinx.coroutines.withTimeout(5_000) { while (seen.isEmpty()) kotlinx.coroutines.delay(10) }
        read.set(FaceBoxesRead.Unavailable)     // the open photo's entry is cleared while reads are slow and the backfill keeps signalling
        kotlinx.coroutines.withTimeout(5_000) { while (seen.last().isNotEmpty()) kotlinx.coroutines.delay(10) }
        writes.cancel(); job.cancel()
    }
}
