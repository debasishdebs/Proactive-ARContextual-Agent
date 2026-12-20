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

    // ---- "Not them" (v1.26) ----
    private fun withNegatives(p: EnrolledPerson, vararg deg: Double) = p.withNegatives(deg.map { vec(it) })

    @Test fun aLookAlikeTheOwnerRejectedIsNoLongerNamedButAnotherPhotoOfThePersonStillIs() {
        val lookAlike = face(50.0)     // cosine 0.64 with Asha: named confidently before the correction
        assertEquals("p1", FaceMatcher.match(listOf(lookAlike), listOf(asha)).single().person.id)
        val corrected = withNegatives(asha, 50.0)
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(lookAlike), listOf(corrected)))
        assertEquals("p1", FaceMatcher.match(listOf(face(5.0)), listOf(corrected)).single().person.id)     // 0.996 with Asha, 0.71 with the negative
    }

    @Test fun aFaceNearTheNegativeButClearlyCloserToThePersonIsKept() {
        // negative at 15 degrees; the face at 5 is cos 0.996 with Asha and 0.985 with the negative (within the margin): vetoed. At 0 it is 1.0 vs 0.966: kept.
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(face(5.0)), listOf(withNegatives(asha, 15.0))))
        assertEquals("p1", FaceMatcher.match(listOf(face(0.0)), listOf(withNegatives(asha, 15.0))).single().person.id)
    }

    @Test fun theNegativesOfAnotherPersonAreIrrelevant() {
        val m = FaceMatcher.match(listOf(face(30.0)), listOf(asha, withNegatives(ravi, 30.0))).single()
        assertEquals("p1", m.person.id)
    }

    @Test fun theRunnerUpIsNamedOnlyWhenItClearsItsOwnBars() {
        // face at 40: Asha 0.77 (top), Ravi at 90 0.64. Asha rejected: Ravi is alone and clears the confident bar
        assertEquals("p2", FaceMatcher.match(listOf(face(40.0)), listOf(withNegatives(asha, 40.0), person("p2", "Ravi", 90.0))).single().person.id)
        // face at 55: Asha 0.57 rejected; Ravi at 150 is cos 0.09: nobody is named
        assertEquals(emptyList<Any>(), FaceMatcher.match(listOf(face(55.0)), listOf(withNegatives(asha, 55.0), person("p2", "Ravi", 150.0))))
    }

    @Test fun aNegativeFromAnotherModelSizeIsNeverCompared() {
        val odd = asha.withNegatives(listOf(floatArrayOf(1f, 0f, 0f)))
        assertEquals("p1", FaceMatcher.match(listOf(face(5.0)), listOf(odd)).single().person.id)
    }

    // the margin is over the people who stay eligible: a person the owner ruled out is no competitor, in either order
    private fun at(cos: Double) = Math.toDegrees(Math.acos(cos))
    @Test fun aRuledOutPersonBelowTheWinnerDoesNotBlockItsMargin() {
        val bob = person("b", "Bob", at(0.80)); val carol = withNegatives(person("c", "Carol", at(0.78)), 0.0); val dave = person("d", "Dave", at(0.60))
        assertEquals("b", FaceMatcher.match(listOf(face(0.0)), listOf(bob, carol, dave)).single().person.id)
        val notRuledOut = person("c", "Carol", at(0.78))
        assertEquals("without the veto Carol is a real competitor", emptyList<Any>(), FaceMatcher.match(listOf(face(0.0)), listOf(bob, notRuledOut, dave)))
    }
    @Test fun aRuledOutPersonAboveTheWinnerIsNotACompetitorEither() {
        val bob = person("b", "Bob", at(0.80)); val carol = withNegatives(person("c", "Carol", at(0.90)), 0.0); val dave = person("d", "Dave", at(0.60))
        assertEquals("b", FaceMatcher.match(listOf(face(0.0)), listOf(carol, bob, dave)).single().person.id)
    }
    @Test fun sameFaceIsTheIdenticalOrNearlyIdenticalFingerprint() {
        assertTrue(FaceMatcher.sameFace(vec(0.0), vec(0.0))); assertTrue(FaceMatcher.sameFace(vec(0.0), vec(5.0))); assertTrue(!FaceMatcher.sameFace(vec(0.0), vec(20.0)))
    }
}
