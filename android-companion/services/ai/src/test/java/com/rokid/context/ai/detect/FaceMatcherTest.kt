package com.rokid.context.ai.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceMatcherTest {
    /** A unit vector in the plane of axes 0 and 1: cosine with [vec]`(0)` is cos(a). */
    private fun vec(deg: Double): FloatArray { val r = Math.toRadians(deg); return floatArrayOf(Math.cos(r).toFloat(), Math.sin(r).toFloat()) }
    private fun person(id: String, name: String, vararg deg: Double) = EnrolledPerson(id, name, deg.map { vec(it) }, null)
    private fun face(deg: Double, width: Float = 80f) = FaceResult(FaceBox(0f, 0f, width, width, 0.9f, FloatArray(10)), vec(deg))

    private val asha = person("p1", "Asha", 0.0)
    private val ravi = person("p2", "Ravi", 90.0)

    @Test fun aCloseFaceIsNamedConfidently() {
        val m = FaceMatcher.match(listOf(face(30.0)), listOf(asha, ravi)).single()   // cosine 0.87
        assertEquals("p1", m.person.id); assertEquals(FaceThresholds.Tier.CONFIDENT, m.tier); assertEquals(0, m.faceIndex)
    }

    @Test fun aWeakerFaceIsPossibleForOneReferencePhoto() {
        val m = FaceMatcher.match(listOf(face(Math.toDegrees(Math.acos(0.47)))), listOf(asha)).single()
        assertEquals(FaceThresholds.Tier.POSSIBLE, m.tier)
    }

    @Test fun confidentOnlyWritesNothingForThePossibleTierAndKeepsTheConfidentOne() {
        val possible = face(Math.toDegrees(Math.acos(0.47)))
        assertEquals(FaceThresholds.Tier.POSSIBLE, FaceMatcher.match(listOf(possible), listOf(asha)).single().tier)
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(possible), listOf(asha), confidentOnly = true))
        assertEquals(FaceThresholds.Tier.CONFIDENT, FaceMatcher.match(listOf(possible, face(30.0)), listOf(asha), confidentOnly = true).single().tier)
    }

    @Test fun theSameScoreIsOnlyUnknownForOneReferenceAndPossibleForSeveral() {
        val f = face(Math.toDegrees(Math.acos(0.42)))
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(f), listOf(asha)))                       // 0.42 < 0.45
        assertEquals(FaceThresholds.Tier.POSSIBLE, FaceMatcher.match(listOf(f), listOf(person("p1", "Asha", 0.0, 0.0))).single().tier)   // >= 0.40
    }

    @Test fun belowThePossibleBarNobodyIsNamed() {
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(face(80.0)), listOf(asha)))
    }

    @Test fun aSmallFaceStaysUnnamed() {
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(face(0.0, width = 39f)), listOf(asha)))
        assertEquals(1, FaceMatcher.match(listOf(face(0.0, width = 40f)), listOf(asha)).size)
    }

    @Test fun aFaceBetweenTwoPeopleIsNotNamedBecauseTheMarginIsTooSmall() {
        val a = person("p1", "Asha", 0.0); val b = person("p2", "Ravi", 40.0)
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(face(20.0)), listOf(a, b)))   // 0.94 vs 0.94
    }

    @Test fun aPersonIsNamedOnceByTheirBestFace() {
        val ms = FaceMatcher.match(listOf(face(25.0), face(5.0)), listOf(asha))
        assertEquals(1, ms.size); assertEquals(1, ms.single().faceIndex)     // the second face is closer
    }

    @Test fun twoPeopleInOnePhotoAreBothNamed() {
        val ms = FaceMatcher.match(listOf(face(5.0), face(88.0)), listOf(asha, ravi))
        assertEquals(listOf("p1", "p2"), ms.map { it.person.id })
    }

    @Test fun nobodyEnrolledOrNoTemplateGivesNothing() {
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(face(0.0)), emptyList()))
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(FaceResult(FaceBox(0f, 0f, 80f, 80f, 0.9f, FloatArray(10)), null)), listOf(asha)))
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(face(0.0)), listOf(EnrolledPerson("p3", "Nobody", emptyList(), null))))
    }

    @Test fun severalTemplatesAreComparedByTheirNormalisedMean() {
        // 0 and 60 degrees average to 30 degrees: a face at 30 is a perfect match, a face at 0 is only cos(30) = 0.87
        val two = person("p1", "Asha", 0.0, 60.0)
        assertEquals(1.0f, FaceDetection.cosine(vec(30.0), FaceDetection.normalize(floatArrayOf(vec(0.0)[0] + vec(60.0)[0], vec(0.0)[1] + vec(60.0)[1]))), 1e-4f)
        assertEquals(FaceThresholds.Tier.CONFIDENT, FaceMatcher.match(listOf(face(30.0)), listOf(two)).single().tier)
    }

    @Test fun thePersonToStringNeverShowsTheNameOrNumbers() {
        assertTrue(!asha.toString().contains("Asha") && !asha.toString().contains("1.0"))
    }

    @Test fun theMatchCarriesTheBoxOfTheFaceThatWasNamed() {
        val near = FaceResult(FaceBox(10f, 20f, 60f, 60f, 0.9f, FloatArray(10)), vec(25.0)); val best = FaceResult(FaceBox(200f, 40f, 80f, 90f, 0.9f, FloatArray(10)), vec(5.0))
        val m = FaceMatcher.match(listOf(near, best), listOf(asha)).single()
        assertEquals(200f, m.box.x, 0f); assertEquals(90f, m.box.h, 0f)
    }
}
