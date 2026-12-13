package com.rokid.context.work.mydetails

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceEnrolment
import com.rokid.context.ai.detect.InMemoryFaceVault
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FaceFromDetailsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val details = MyDetailsStore(ctx, InMemorySecureStore())
    private val vault = InMemoryFaceVault()
    private val calls = mutableListOf<Pair<String, Int>>()
    private var verdicts = HashMap<String, FaceEnrolment.Status>()

    private fun pack(vararg names: String) = ParsedPack(emptyList(), names.map { ParsedPerson(it, listOf(byteArrayOf(1), byteArrayOf(2))) }, emptyList(), emptyList(), emptyList())
    private fun uc() = FaceFromDetails(details, vault) { name, photos ->
        calls += name to photos.size
        val st = verdicts[name] ?: FaceEnrolment.Status.OK
        if (st == FaceEnrolment.Status.OK) FaceEnrolment.Result(st, EnrolledPerson("id-${name.lowercase()}", name, listOf(floatArrayOf(1f)), null), used = photos.size) else FaceEnrolment.Result(st)
    }
    @Before fun clear() { calls.clear(); verdicts.clear() }

    @Test fun everyPackPersonIsEnrolledFromTheirPhotos() = runBlocking {
        details.import(pack("Asha", "Ravi"))
        assertEquals(2, uc().pending())
        val s = uc().run()
        assertEquals(2, s.enrolled); assertEquals(0, s.skipped); assertEquals(0, s.remaining)
        assertEquals(listOf("Asha" to 2, "Ravi" to 2), calls); assertEquals(listOf("Asha", "Ravi"), vault.people().map { it.name }); assertEquals(0, uc().pending())
    }

    @Test fun aPersonWhoseNameIsAlreadyEnrolledIsSkippedNotRedone() = runBlocking {
        vault.save(EnrolledPerson("x", "asha", listOf(floatArrayOf(1f)), null))
        details.import(pack("Asha", "Ravi"))
        assertEquals(1, uc().pending())
        val s = uc().run()
        assertEquals(1, s.enrolled); assertEquals(1, s.skipped); assertEquals(listOf("Ravi" to 2), calls)
    }

    @Test fun failuresAreCountedByReasonAndStayPending() = runBlocking {
        details.import(pack("Asha", "Ravi", "Meera", "Kiran"))
        verdicts["Ravi"] = FaceEnrolment.Status.NO_FACE; verdicts["Meera"] = FaceEnrolment.Status.FACE_TOO_SMALL; verdicts["Kiran"] = FaceEnrolment.Status.NAME_INVALID
        val s = uc().run()
        assertEquals(1, s.enrolled); assertEquals(1, s.noFace); assertEquals(1, s.tooSmall); assertEquals(1, s.other); assertEquals(0, s.remaining)
        assertEquals(3, uc().pending())
    }

    @Test fun whenTheModelsStopTheRestIsLeftPending() = runBlocking {
        details.import(pack("Asha", "Ravi", "Meera"))
        verdicts["Ravi"] = FaceEnrolment.Status.MODELS_UNAVAILABLE
        val s = uc().run()
        assertEquals(1, s.enrolled); assertEquals(1, s.other); assertEquals(1, s.remaining); assertEquals(listOf("Asha", "Ravi"), calls.map { it.first })
    }

    @Test fun oneRunDoesAtMostABatchAndTheNextRunContinues() = runBlocking {
        details.import(pack(*Array(30) { "Person${'a' + it % 26}${it}" }))
        val s = uc().run(); assertEquals(FaceFromDetails.MAX_PER_RUN, s.enrolled); assertEquals(30 - FaceFromDetails.MAX_PER_RUN, s.remaining)
        val t = uc().run(); assertEquals(6, t.enrolled); assertEquals(0, t.remaining); assertEquals(30, vault.people().size); assertTrue(calls.size == 30)
    }

    @Test fun anEmptyPackDoesNothing() = runBlocking {
        val s = uc().run(); assertEquals(0, s.enrolled + s.skipped + s.remaining); assertEquals(0, calls.size)
    }
}
