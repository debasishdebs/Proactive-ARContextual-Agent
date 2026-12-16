package com.rokid.context.phone.ui.preview

import com.rokid.context.core.ui.components.BoxKind
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.phone.ui.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentBoxesTest {
    private fun note(id: String, type: String, text: String, tags: String): MemoryEntity = Fixtures.memory(id, text, Fixtures.NOW, "f1", tags = tags).copy(type = type)

    @Test fun aConfidentNamedFaceIsASolidBoxLabelledWithTheName() {
        val b = MomentBoxes.of(listOf(note("m1", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:0.1000,0.2000,0.3000,0.4000"))).single()
        assertEquals("Asha", b.label); assertEquals(BoxKind.CONFIDENT, b.kind)
        assertEquals(0.1f, b.box.x, 0.0001f); assertEquals(0.4f, b.box.h, 0.0001f)
    }

    @Test fun aPossibleFaceKeepsItsHedge() {
        val b = MomentBoxes.of(listOf(note("m1", "PERSON", "Possibly Ravi is in the photo", "src:face person:ravi tier:possible box:0.1,0.1,0.2,0.2"))).single()
        assertEquals("Possibly Ravi", b.label); assertEquals(BoxKind.POSSIBLE, b.kind)
    }

    @Test fun vehiclesAreLabelledByKindAndVerdict() {
        val boxes = MomentBoxes.of(listOf(
            note("v1", "VEHICLE", "A car is in the photo", "src:detector cls:car conf:0.90 verdict:unverified box:0.1,0.1,0.5,0.5"),
            note("v2", "VEHICLE", "x", "src:detector cls:car conf:0.90 verdict:verified plate:23bh4235a box:0.2,0.2,0.3,0.3"),
            note("v3", "VEHICLE", "x", "src:detector cls:truck conf:0.90 verdict:probable plate:23bh4235a box:0.2,0.2,0.3,0.3"),
        ))
        assertEquals(listOf("Car", "Your car", "Possibly your truck"), boxes.map { it.label }); assertTrue(boxes.all { it.kind == BoxKind.VEHICLE })
    }

    @Test fun unnamedFacesAndNotesWithoutAValidBoxDrawNothing() {
        assertTrue(MomentBoxes.of(listOf(
            note("c", "PERSON", "2 people are in the photo", "src:face count:2"),
            note("old", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident"),
            note("bad", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:0.1,abc,0.2,0.2"),
            note("range", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:1.5,0.1,0.2,0.2"),
            note("zero", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:0.1,0.1,0,0.2"),
            note("ocr", "OCR_TEXT", "Text in the photo: B204", "src:ocr text:b204 box:0.1,0.1,0.2,0.2"),
            note("noname", "PERSON", "Someone", "src:face tier:confident box:0.1,0.1,0.2,0.2"),
        )).isEmpty())
    }

    @Test fun aBoxPastTheEdgeIsClampedInsideThePhoto() {
        val b = MomentBoxes.of(listOf(note("m", "PERSON", "Asha is in the photo", "src:face person:asha tier:confident box:0.8,0.9,0.5,0.5"))).single().box
        assertEquals(0.2f, b.w, 0.0001f); assertEquals(0.1f, b.h, 0.0001f)
    }
}
