package com.rokid.context.work.mydetails

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.detect.EnrolledPerson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SecureFaceVaultTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val mem = InMemorySecureStore()
    private val vault = SecureFaceVault(mem)
    private fun person(id: String = "p-1", name: String = "Asha", thumb: ByteArray? = byteArrayOf(7, 8, 9)) = EnrolledPerson(id, name, listOf(floatArrayOf(0.5f, -0.25f, 0.125f), floatArrayOf(1f, 0f, -1f)), thumb)

    @Test fun aPersonRoundTrips() = runBlocking {
        vault.save(person())
        val p = vault.people().single()
        assertEquals("p-1", p.id); assertEquals("Asha", p.name); assertEquals(2, p.templates.size)
        assertArrayEquals(floatArrayOf(0.5f, -0.25f, 0.125f), p.templates[0], 0f); assertArrayEquals(byteArrayOf(7, 8, 9), p.thumbnail)
    }

    @Test fun aPersonWithoutAThumbnailIsFineAndSavingAgainReplaces() = runBlocking {
        vault.save(person(thumb = null)); assertNull(vault.people().single().thumbnail)
        vault.save(person(name = "Asha K", thumb = byteArrayOf(1))); val p = vault.people().single()
        assertEquals("Asha K", p.name); assertArrayEquals(byteArrayOf(1), p.thumbnail)
        vault.save(person(thumb = null)); assertNull("an older thumbnail does not come back", vault.people().single().thumbnail)
    }

    @Test fun aMissingOrTamperedEntryDropsThatPersonOnlyAndNeverThrows() = runBlocking {
        vault.save(person("p-1")); vault.save(person("p-2", "Ravi")); vault.save(person("p-3", "Meera"))
        mem.delete("faces/p-1/templates")                                  // missing
        mem.put("faces/p-2/templates", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 9, 1, 2))   // truncated / wrong size
        mem.put("faces/p-3/meta", "not json".toByteArray())               // corrupt
        assertEquals(emptyList<String>(), vault.people().map { it.id })
        vault.save(person("p-4", "Kiran")); assertEquals(listOf("p-4"), vault.people().map { it.id })
    }

    @Test fun nonFiniteTemplatesAreRefusedOnRead() = runBlocking {
        vault.save(EnrolledPerson("p-1", "Asha", listOf(floatArrayOf(Float.NaN, 1f)), null))
        assertEquals(0, vault.people().size)
    }

    @Test fun removeDeletesOnlyThatPersonAndWipeOnlyFaces() = runBlocking {
        mem.put("g1/vehicles", "[]".toByteArray()); mem.put("current", "1".toByteArray())
        vault.save(person("p-1")); vault.save(person("p-2", "Ravi"))
        vault.remove("p-1"); assertEquals(listOf("p-2"), vault.people().map { it.id }); assertEquals(emptyList<String>(), mem.names("faces/p-1/"))
        vault.wipe(); assertEquals(0, vault.people().size); assertEquals(emptyList<String>(), mem.names("faces/"))
        assertEquals("My details entries stay", listOf("current", "g1/vehicles"), mem.names(""))
    }

    @Test fun aFailedSaveLeavesNoHalfPerson() = runBlocking {
        for (n in 0..2) {
            val m = InMemorySecureStore(); m.putsBeforeFailure = n; val v = SecureFaceVault(m)
            val e = runCatching { v.save(person()) }.exceptionOrNull(); assertTrue("put #$n", e is IOException)
            assertEquals(0, v.people().size); assertEquals(emptyList<String>(), m.names("faces/"))
        }
    }

    @Test fun aFailedReplaceDoesNotMixOldAndNew() = runBlocking {
        vault.save(person(name = "Asha")); mem.putsBeforeFailure = 1
        assertTrue(runCatching { vault.save(person(name = "Asha Two")) }.isFailure)
        assertEquals(0, vault.people().size)
    }

    @Test fun anIdThatCouldCarryAPathIsRefused() = runBlocking {
        assertTrue(runCatching { vault.save(person(id = "../x")) }.isFailure); assertTrue(runCatching { vault.save(EnrolledPerson("p-1", "A", emptyList(), null)) }.isFailure)
        assertEquals(emptyList<String>(), mem.names(""))
    }

    /** The real file store with a test key: neither the name nor any template number can be read from the files on disk. */
    @Test fun nothingReadableSitsInTheFilesOnDisk() = runBlocking {
        val real = SecureFaceVault(KeystoreSecureStore(ctx, InMemoryKeys()))
        real.save(person(name = "Asha Kumar", thumb = "JFIF-thumb-bytes".toByteArray()))
        assertEquals("Asha Kumar", real.people().single().name)
        val files = File(ctx.filesDir, KeystoreSecureStore.DIR).listFiles().orEmpty(); assertTrue(files.isNotEmpty())
        val all = files.map { it.readBytes() }
        for (secret in listOf("Asha", "Kumar", "meta", "faces", "JFIF").map { it.toByteArray() }) assertFalse(String(secret), all.any { indexOf(it, secret) >= 0 })
        val float = java.nio.ByteBuffer.allocate(4).putFloat(0.5f).array()
        assertFalse("template bytes are not visible", all.any { indexOf(it, float + java.nio.ByteBuffer.allocate(4).putFloat(-0.25f).array()) >= 0 })
        real.wipe(); assertEquals(0, real.people().size)
    }

    @Test fun aRelationRoundTripsAndAnEntryFromBeforeRelationsReadsAsNull() = runBlocking {
        vault.save(person("p-1").withRelation("sister")); assertEquals("sister", vault.people().single().relation)
        mem.put("faces/p-1/meta", """{"name":"Asha"}""".toByteArray())   // the shape written before v1.16
        assertNull("read through a new vault: the first one still holds its copy", SecureFaceVault(mem).people().single().relation)
        vault.save(person("p-1").withRelation("   ")); assertNull("blank is not stored", vault.people().single().relation)
    }

    @Test fun removeAndWipeClearTheRelation() = runBlocking {
        vault.save(person("p-1").withRelation("sister")); vault.save(person("p-2", "Ravi").withRelation("mom"))
        vault.remove("p-1"); assertEquals(listOf("mom"), vault.people().map { it.relation })
        assertEquals(emptyList<String>(), mem.names("faces/p-1/"))
        vault.wipe(); assertEquals(emptyList<String>(), mem.names("faces/"))
        assertEquals(0, vault.people().size)
    }

    @Test fun theRelationIsSealedOnDiskAndNotInToString() = runBlocking {
        val real = SecureFaceVault(KeystoreSecureStore(ctx, InMemoryKeys()))
        val p = person().withRelation("sister"); real.save(p)
        assertEquals("sister", real.people().single().relation); assertFalse(p.toString().contains("sister"))
        val all = File(ctx.filesDir, KeystoreSecureStore.DIR).listFiles().orEmpty().map { it.readBytes() }
        assertFalse(all.any { indexOf(it, "sister".toByteArray()) >= 0 })
        real.wipe()
    }

    private fun indexOf(h: ByteArray, n: ByteArray): Int { outer@ for (i in 0..h.size - n.size) { for (j in n.indices) if (h[i + j] != n[j]) continue@outer; return i }; return -1 }

    @Test fun peopleAreReadOnceAndEveryChangeDropsTheCopy() = runBlocking {
        val counting = object : SecureStore by mem { var gets = 0; override suspend fun get(name: String): ByteArray? { gets++; return mem.get(name) } }
        val v = SecureFaceVault(counting)
        v.save(person()); assertEquals(1, v.people().size)
        val reads = counting.gets
        repeat(3) { v.people() }
        assertEquals("further calls come from the copy: no decryption", reads, counting.gets)
        v.save(person(name = "Asha K")); assertEquals("a save shows at once", "Asha K", v.people().single().name)
        v.remove("p-1"); assertTrue("a removal shows at once", v.people().isEmpty())
        v.save(person()); assertEquals(1, v.people().size); v.wipe(); assertTrue("a wipe shows at once", v.people().isEmpty())
    }
}
