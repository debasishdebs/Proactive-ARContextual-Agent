package com.rokid.context.ai.detect

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FaceEnrolmentTest {
    /** A "photo" is one byte; the fake decoder turns it into an image of that width, the fake detector reads faces from a table. */
    private fun img(b: ByteArray) = FaceImage(ByteArray(3), b[0].toInt(), 10)
    private fun box(w: Float) = FaceBox(1f, 1f, w, w, 0.9f, FloatArray(10))
    private var whole = 0

    private fun enrolment(faces: (Int) -> List<FaceResult>, refuse: Boolean = false): FaceEnrolment {
        var n = 0
        return FaceEnrolment(
            faces = { _, _, _ -> if (refuse) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF); faces(n++) },
            embedWhole = { _, _, _ -> whole++; floatArrayOf(0f, 1f) },
            decode = { b -> if (b[0].toInt() == 0) null else img(b) },
            thumbnail = { _, bx -> if (bx == null) byteArrayOf(9) else byteArrayOf(bx.w.toInt().toByte()) },
            newId = { "id1" },
        )
    }
    private fun photos(n: Int) = List(n) { byteArrayOf(50) }
    private fun f(w: Float, e: Float = 1f) = FaceResult(box(w), floatArrayOf(e, 0f))

    @Test fun oneTemplatePerUsablePhotoAndAThumbnailFromTheFirstFace() = runBlocking {
        val r = enrolment({ listOf(f(60f)) }).enrol("Asha", photos(3))
        assertEquals(FaceEnrolment.Status.OK, r.status); val p = r.person!!
        assertEquals("Asha", p.name); assertEquals("id1", p.id); assertEquals(3, p.templates.size); assertEquals(3, r.used); assertArrayEquals(byteArrayOf(60), p.thumbnail)
    }

    @Test fun theLargestFaceOfAtLeast40PxIsTaken() = runBlocking {
        val r = enrolment({ listOf(f(45f, 0.3f), f(90f, 0.9f), f(30f, 0.1f)) }).enrol("Asha", photos(1))
        assertEquals(0.9f, r.person!!.templates.single()[0], 0f)
    }

    @Test fun aPhotoWithoutAUsableFaceIsSkippedWhenAnotherWorks() = runBlocking {
        val r = enrolment({ i -> if (i == 0) emptyList() else listOf(f(60f)) }).enrol("Asha", photos(2))
        assertEquals(FaceEnrolment.Status.OK, r.status); assertEquals(1, r.used); assertEquals(1, r.skipped)
    }

    @Test fun noFaceAtAllIsNoFaceAndNothingIsStored() = runBlocking {
        val r = enrolment({ emptyList() }).enrol("Asha", photos(2))
        assertEquals(FaceEnrolment.Status.NO_FACE, r.status); assertNull(r.person)
        assertEquals(FaceEnrolment.Status.NO_FACE, enrolment({ emptyList() }).enrol("Asha", emptyList()).status)
        assertEquals("an unreadable photo is no face", FaceEnrolment.Status.NO_FACE, enrolment({ listOf(f(60f)) }).enrol("Asha", listOf(byteArrayOf(0))).status)
    }

    @Test fun onlyTinyFacesIsFaceTooSmall() = runBlocking {
        assertEquals(FaceEnrolment.Status.FACE_TOO_SMALL, enrolment({ listOf(f(39f)) }).enrol("Asha", photos(2)).status)
        assertEquals(FaceEnrolment.Status.OK, enrolment({ listOf(f(40f)) }).enrol("Asha", photos(1)).status)
    }

    @Test fun nineOrMorePhotosAreRefusedBeforeAnyWork() = runBlocking {
        var ran = false
        val e = FaceEnrolment({ _, _, _ -> ran = true; emptyList() }, { _, _, _ -> floatArrayOf() }, { img(it) })
        assertEquals(FaceEnrolment.Status.TOO_MANY_PHOTOS, e.enrol("Asha", photos(9)).status); assertEquals(false, ran)
        assertEquals(FaceEnrolment.Status.OK, enrolment({ listOf(f(60f)) }).enrol("Asha", photos(8)).status)
    }

    @Test fun badNamesAreRefused() = runBlocking {
        val e = enrolment({ listOf(f(60f)) })
        for (n in listOf("", "   ", "--", "x".repeat(41))) assertEquals(n, FaceEnrolment.Status.NAME_INVALID, e.enrol(n, photos(1)).status)
        assertEquals(FaceEnrolment.Status.OK, e.enrol("  " + "x".repeat(40) + " ", photos(1)).status)
        assertEquals("trimmed", "Asha", enrolment({ listOf(f(60f)) }).enrol("  Asha ", photos(1)).person!!.name)
    }

    @Test fun aSwitchedOffEngineIsATypedResultNotAnException() = runBlocking {
        assertEquals(FaceEnrolment.Status.MODELS_UNAVAILABLE, enrolment({ emptyList() }, refuse = true).enrol("Asha", photos(1)).status)
    }

    @Test fun cropsFallBackToTheWholeImageWhenTheDetectorMisses() = runBlocking {
        whole = 0
        val r = enrolment({ i -> if (i == 0) emptyList() else listOf(f(30f)) }).enrolFromCrops("Asha", photos(2))
        assertEquals(FaceEnrolment.Status.OK, r.status); assertEquals(2, r.person!!.templates.size); assertEquals(1, whole)
        assertArrayEquals("the whole crop is the thumbnail", byteArrayOf(9), r.person!!.thumbnail)
    }

    @Test fun aPhotoNeverFallsBackToTheWholeImage() = runBlocking {
        whole = 0
        assertEquals(FaceEnrolment.Status.NO_FACE, enrolment({ emptyList() }).enrol("Asha", photos(1)).status); assertEquals(0, whole)
    }

    @Test fun theInMemoryVaultKeepsRemovesAndWipes() = runBlocking {
        val v = InMemoryFaceVault(); val a = EnrolledPerson("a", "Asha", listOf(floatArrayOf(1f)), null); val b = EnrolledPerson("b", "Ravi", listOf(floatArrayOf(1f)), null)
        v.save(a); v.save(b); assertEquals(listOf("a", "b"), v.people().map { it.id })
        v.remove("a"); assertEquals(listOf("b"), v.people().map { it.id })
        v.wipe(); assertEquals(0, v.people().size); assertNotNull(v)
    }
}
