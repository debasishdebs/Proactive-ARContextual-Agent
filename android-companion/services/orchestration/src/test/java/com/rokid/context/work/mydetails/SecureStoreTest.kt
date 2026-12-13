package com.rokid.context.work.mydetails

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SecureStoreTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val dir get() = File(ctx.filesDir, KeystoreSecureStore.DIR)
    private val keys = InMemoryKeys()
    private fun store(k: KeyProvider = keys) = KeystoreSecureStore(ctx, k)

    @Before @After fun clean() { dir.deleteRecursively() }

    @Test fun putGetDeleteAndNames() = runBlocking {
        val s = store()
        s.put("g1/vehicles", "A".toByteArray()); s.put("g1/people/p1/meta", "B".toByteArray()); s.put("current", "1".toByteArray())
        assertArrayEquals("A".toByteArray(), s.get("g1/vehicles"))
        assertNull(s.get("nope"))
        assertEquals(listOf("g1/people/p1/meta", "g1/vehicles"), s.names("g1/"))
        assertEquals(3, s.names().size)
        s.put("g1/vehicles", "A2".toByteArray()); assertArrayEquals("an entry is replaced", "A2".toByteArray(), s.get("g1/vehicles"))
        s.delete("g1/vehicles"); assertNull(s.get("g1/vehicles")); assertEquals(2, s.names().size)
    }

    @Test fun theFilesShowNeitherNamesNorContent() = runBlocking {
        val s = store()
        s.put("people/asha/meta", "Asha 23BH4235A B204".toByteArray())
        val f = dir.listFiles()!!.single()
        assertTrue("the file name is a hash: ${f.name}", Regex("[0-9a-f]{64}").matches(f.name))
        val raw = String(f.readBytes(), Charsets.ISO_8859_1)
        for (secret in listOf("Asha", "23BH4235A", "B204", "people", "meta")) assertFalse("$secret is visible on disk", raw.contains(secret))
        assertTrue("no temp file is left", dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun everySealUsesAFreshIvSoEqualInputsLookDifferent() = runBlocking {
        val s = store()
        s.put("a", "same".toByteArray()); val one = dir.listFiles()!!.single().readBytes()
        s.put("a", "same".toByteArray()); val two = dir.listFiles()!!.single().readBytes()
        assertFalse(one.contentEquals(two))
        assertArrayEquals("same".toByteArray(), s.get("a"))
    }

    @Test fun aTamperedEntryReadsAsNullAndNeverThrows() = runBlocking {
        val s = store(); s.put("a", "secret value".toByteArray())
        val f = dir.listFiles()!!.single(); val b = f.readBytes()
        for (i in listOf(0, 5, 20, b.size / 2, b.size - 1)) {
            val t = b.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }; f.writeBytes(t)
            assertNull("flipped byte $i", s.get("a"))
        }
        f.writeBytes(b.copyOf(10)); assertNull("truncated", s.get("a"))
        f.writeBytes(ByteArray(0)); assertNull("empty", s.get("a"))
        f.writeBytes(b); assertNotNull("restored", s.get("a"))
    }

    @Test fun anEntryCopiedOverAnotherNamesFileIsRefused() = runBlocking {
        fun file(name: String) = File(dir, java.security.MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).joinToString("") { "%02x".format(it) })
        val s = store(); s.put("a", "one".toByteArray()); s.put("b", "two".toByteArray())
        file("b").writeBytes(file("a").readBytes())   // b's file now holds a's sealed entry
        assertNull("the sealed name does not match the asked name", s.get("b"))
        assertArrayEquals("one".toByteArray(), s.get("a"))
        assertEquals("names() skips the copied file", listOf("a"), s.names())
    }

    @Test fun anotherKeyReadsNothing() = runBlocking {
        store().put("a", "x".toByteArray())
        val other = store(InMemoryKeys())
        assertNull(other.get("a")); assertEquals(emptyList<String>(), other.names())
    }

    @Test fun wipeRemovesTheFolder() = runBlocking {
        val s = store(); s.put("a", "x".toByteArray()); s.put("b", "y".toByteArray())
        s.wipe()
        assertFalse(dir.exists()); assertEquals(emptyList<String>(), s.names()); assertNull(s.get("a"))
    }

    @Test fun aKeyThatCannotBeUsedFailsPutWithAnIOExceptionAndReadsAsNull() = runBlocking {
        val broken = object : KeyProvider { override fun key() = error("no keystore") }
        val s = store(broken)
        assertTrue(runCatching { s.put("a", "x".toByteArray()) }.exceptionOrNull() is java.io.IOException)
        assertNull(s.get("a")); assertEquals(emptyList<String>(), s.names())
        assertTrue("nothing half-written", dir.listFiles().orEmpty().isEmpty())
    }

    @Test fun aLargeEntryRoundTrips() = runBlocking {
        val photo = ByteArray(3 * 1024 * 1024) { (it * 31).toByte() }
        val s = store(); s.put("p", photo); assertArrayEquals(photo, s.get("p"))
        assertEquals(listOf("p"), s.names())
    }

    @Test fun theInMemoryFakeKeepsTheSameContract() = runBlocking {
        val s = InMemorySecureStore()
        s.put("g/a", "1".toByteArray()); s.put("h", "2".toByteArray())
        assertEquals(listOf("g/a"), s.names("g/")); assertArrayEquals("1".toByteArray(), s.get("g/a"))
        s.delete("g/a"); assertNull(s.get("g/a")); s.wipe(); assertEquals(emptyList<String>(), s.names())
    }
}
