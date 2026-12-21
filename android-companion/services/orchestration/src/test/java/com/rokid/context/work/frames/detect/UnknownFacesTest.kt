package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.DetectionRefused
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceBox
import com.rokid.context.ai.detect.FaceResult
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.ListResult
import com.rokid.context.work.mydetails.SecureFaceVault
import com.rokid.context.work.mydetails.SecureStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** v1.29: saved faces that stay unreadable pause naming only for a bounded time; afterwards the readable people are named (CONFIDENT only) and nothing is deleted. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class UnknownFacesTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = ctx.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE)
    private val asha = EnrolledPerson("p1", "Asha", listOf(floatArrayOf(1f, 0f)), null)
    private val ravi = EnrolledPerson("p2", "Ravi", listOf(floatArrayOf(0f, 1f)), null)
    private val one = setOf("p1")
    private val min = 60_000L

    @Before fun setUp() { prefs.edit().clear().commit() }

    /** A vault where p1's meta is missing from the listing (p1 unknown, p2 readable). [broken] false = everything reads. */
    private fun vault(inner: InMemorySecureStore, broken: () -> Boolean): SecureFaceVault {
        val store = object : SecureStore by inner {
            override suspend fun listChecked(prefix: String) = if (broken()) ListResult(inner.names(prefix).filter { it != "faces/p1/meta" }, 1, 0) else inner.listChecked(prefix)
        }
        var now = 0L
        val v = SecureFaceVault(store, clock = { now += 15 * min; now })
        return v
    }

    private suspend fun seeded(): Pair<InMemorySecureStore, SecureFaceVault> {
        val inner = InMemorySecureStore(); SecureFaceVault(inner).also { it.save(asha); it.save(ravi) }
        val v = vault(inner) { true }
        repeat(4) { v.peopleChecked() }     // lets the unreadable meta settle as 'unknown' (as the vault's own timing requires)
        return inner to v
    }

    private fun refused(block: suspend () -> Unit) = try { runBlocking { block() }; fail("must be BUSY") } catch (e: DetectionRefused) { assertEquals(DetectionRefused.Reason.BUSY, e.reason) }

    @Test fun underThirtyMinutesIsBusyExactlyAsBefore() = runBlocking {
        val (_, v) = seeded(); val t0 = 1_000_000L
        assertFalse(UnknownFaces.degraded(ctx, one, t0))
        refused { FaceNamesPass.peopleOrRefuse(v) { UnknownFaces.degraded(ctx, it, t0 + 29 * min) } }
        refused { FaceNamesPass.peopleOrRefuse(v) }     // no gate at all: unchanged
    }

    @Test fun atThirtyMinutesTheReadablePeopleAreNamedConfidentOnlyAndNothingIsDeleted() = runBlocking {
        val (inner, v) = seeded(); val t0 = 1_000_000L; UnknownFaces.degraded(ctx, one, t0)
        val before = inner.names("faces/")
        val people = FaceNamesPass.peopleOrRefuse(v) { UnknownFaces.degraded(ctx, it, t0 + 30 * min) }
        assertEquals(listOf("p2"), people.map { it.id })
        assertTrue(UnknownFaces.isDegraded(ctx, t0 + 30 * min))
        // a face 0.47 from Ravi is POSSIBLE normally and writes nothing in degraded mode; a close one is named
        val possible = FaceResult(FaceBox(0f, 0f, 80f, 80f, 0.9f, FloatArray(10)), floatArrayOf(Math.sqrt(1 - 0.47 * 0.47).toFloat(), 0.47f))
        val close = FaceResult(FaceBox(0f, 0f, 80f, 80f, 0.9f, FloatArray(10)), floatArrayOf(0.2f, 0.98f))
        assertEquals(1, FaceNamesPass.match(listOf(possible), 100, 100, people).size)
        assertEquals(0, FaceNamesPass.match(listOf(possible), 100, 100, people, confidentOnly = true).size)
        assertEquals(1, FaceNamesPass.match(listOf(close), 100, 100, people, confidentOnly = true).size)
        assertEquals("nothing of any saved face was touched", before, inner.names("faces/"))
        assertTrue(inner.names("faces/").containsAll(listOf("faces/p1/meta", "faces/p1/templates")))
    }

    @Test fun theSetClearingChangesTheSignatureAndTheSameSetKeepsIt() {
        val t0 = 5_000_000L
        val plain = ScanState(true, true, true, listOf(ravi), 7).namesSignature
        assertFalse(UnknownFaces.degraded(ctx, one, t0))
        val under = ScanState(true, true, true, listOf(ravi), 7, unknownPart = UnknownFaces.signaturePart(one, false)).namesSignature
        assertEquals("the pause itself does not restart the pass", plain, under)
        val deg = ScanState(true, true, true, listOf(ravi), 7, unknownPart = UnknownFaces.signaturePart(one, true)).namesSignature
        assertTrue(deg != plain); assertTrue(deg.endsWith("d"))
        val other = ScanState(true, true, true, listOf(ravi), 7, unknownPart = UnknownFaces.signaturePart(setOf("p3"), true)).namesSignature
        assertTrue(other != deg)
        assertFalse(UnknownFaces.degraded(ctx, emptySet(), t0 + 31 * min))     // the person reads again
        assertEquals("cleared: back to the default signature, so the pass re-matches the whole library from the index", plain, ScanState(true, true, true, listOf(ravi), 7, unknownPart = UnknownFaces.signaturePart(emptySet(), false)).namesSignature)
        assertFalse(prefs.contains("unknown_since_ms")); assertFalse(prefs.contains("unknown_sig"))
    }

    @Test fun defaultInstallSignatureIsUnchanged() {
        assertEquals("n0f1", ScanState(true, true, true, emptyList(), 7).namesSignature)
        assertEquals(FaceNames.signature(listOf(ravi)) + "f0", ScanState(true, true, false, listOf(ravi), 7).namesSignature)
    }

    @Test fun aDifferentSetRestartsTheTimer() {
        val t0 = 1_000_000L; UnknownFaces.degraded(ctx, one, t0)
        assertFalse(UnknownFaces.degraded(ctx, setOf("p1", "p3"), t0 + 40 * min))     // changed set: new timer
        assertFalse(UnknownFaces.degraded(ctx, setOf("p1", "p3"), t0 + 69 * min))
        assertTrue(UnknownFaces.degraded(ctx, setOf("p1", "p3"), t0 + 70 * min))
    }

    @Test fun theClockGoingBackwardsRestartsTheTimer() {
        val t0 = 9_000_000L; UnknownFaces.degraded(ctx, one, t0)
        assertFalse(UnknownFaces.degraded(ctx, one, t0 - 5 * min))
        assertFalse(UnknownFaces.isDegraded(ctx, t0 - 5 * min + 29 * min))
        assertTrue(UnknownFaces.isDegraded(ctx, t0 - 5 * min + 30 * min))
    }

    @Test fun theTimerSurvivesARestart() {
        val t0 = 1_000_000L; UnknownFaces.degraded(ctx, one, t0)
        // a new process reads the same prefs file: nothing is held in memory
        assertTrue(UnknownFaces.degraded(ctx, one, t0 + 31 * min))
    }

    @Test fun aWholeFailedReadIsBusyWithNoTimeBound() = runBlocking {
        val inner = InMemorySecureStore(); SecureFaceVault(inner).also { it.save(asha) }
        val store = object : SecureStore by inner { override suspend fun listChecked(prefix: String): ListResult = throw java.io.IOException("x") }
        val v = SecureFaceVault(store)
        UnknownFaces.degraded(ctx, one, 0L)
        refused { FaceNamesPass.peopleOrRefuse(v) { UnknownFaces.degraded(ctx, it, 10_000L * min) } }
    }

    @Test fun onlyOpaqueIdsAreStoredNeverNames() {
        UnknownFaces.degraded(ctx, one, 1L)
        assertTrue(prefs.all.values.none { it.toString().contains("Asha") || it.toString().contains("p1") })
    }
}
