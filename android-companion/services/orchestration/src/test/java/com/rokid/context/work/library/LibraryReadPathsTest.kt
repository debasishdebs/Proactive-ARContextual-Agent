package com.rokid.context.work.library

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.work.frames.detect.OwnedVehicle
import com.rokid.context.work.frames.detect.OwnedVehiclesStore
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.work.mydetails.InMemoryKeys
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.KeyProvider
import com.rokid.context.work.mydetails.KeystoreSecureStore
import com.rokid.context.work.mydetails.ReadOnlyKeys
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import com.rokid.context.work.mydetails.MyDetailsStore
import com.rokid.context.work.mydetails.RosterRead
import com.rokid.context.work.mydetails.SecureFaceVault
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The Library only LOOKS at the people and vehicles: its reads never sweep, migrate or write (review of db5bff4e1). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class LibraryReadPathsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val mem = InMemorySecureStore()

    @Test fun theReadOnlyRosterNeverSweepsWhileTheCheckedOneDoes() = runBlocking {
        mem.put("faces/p-9/templates", byteArrayOf(1)); mem.put("faces/p-3/meta", "not json".toByteArray())
        val before = mem.names("")
        val r = SecureFaceVault(mem).peopleReadOnly()
        assertTrue(r is RosterRead.Empty || r is RosterRead.Unreadable)
        assertEquals("nothing was deleted", before, mem.names(""))
        SecureFaceVault(mem).peopleChecked()
        assertTrue("the normal read still sweeps what is not a person", mem.names("") != before)
    }

    @Test fun listingVehiclesNeverMigratesOrWrites() = runBlocking {
        val prefs = ctx.getSharedPreferences(OwnedVehiclesStore.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString("list", """[{"label":"Old car","type":"car","registration":"23BH4235A"}]""").commit()
        val v = OwnedVehiclesStore(ctx, MyDetailsStore(ctx, mem))
        assertEquals(emptyList<String>(), v.kinds())
        assertTrue("the old list is still there for the screen that migrates", prefs.contains("list")); assertTrue(mem.names("").isEmpty())
    }

    @Test fun theVehicleListGivesKindsOnlySoNoLabelOrNumberCanReachTheScreen() = runBlocking {
        val v = OwnedVehiclesStore(ctx, MyDetailsStore(ctx, mem))
        assertTrue(v.add(OwnedVehicle("23BH4235", "car", "23BH4235A"))); assertTrue(v.add(OwnedVehicle("23B\u00e9H4235A", "motorcycle", "23BH4235B"))); assertTrue(v.add(OwnedVehicle("Family car", "car", "TS09AB1234")))
        assertEquals(listOf("car", "motorcycle", "car"), v.kinds())
    }

    // Review round 2 (2): a look never creates a key; a missing key is Unreadable, never "nobody".
    private class NoKey : KeyProvider {
        var created = 0
        override fun key(): SecretKey { created++; return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
        override fun existingKey(): SecretKey? = null
    }

    @Test fun aMissingKeyReadsAsUnreadableAndCreatesNone() = runBlocking {
        val withKey = KeystoreSecureStore(ctx, InMemoryKeys())
        SecureFaceVault(withKey).save(EnrolledPerson("p-1", "Asha", listOf(floatArrayOf(1f, 2f)), null))
        val keys = NoKey()
        val r = SecureFaceVault(KeystoreSecureStore(ctx, ReadOnlyKeys(keys))).peopleReadOnly()
        assertTrue("was $r", r is RosterRead.Unreadable); assertEquals(0, keys.created)
        assertTrue(SecureFaceVault(withKey).people().isNotEmpty())   // nothing was lost or swept
    }

    @Test fun aLookWithTheRealKeyStillListsThePeople() = runBlocking {
        val keys = InMemoryKeys()
        SecureFaceVault(KeystoreSecureStore(ctx, keys)).save(EnrolledPerson("p-1", "Asha", listOf(floatArrayOf(1f, 2f)), null))
        val r = SecureFaceVault(KeystoreSecureStore(ctx, ReadOnlyKeys(keys))).peopleReadOnly()
        assertEquals(listOf("Asha"), (r as RosterRead.Roster).people.map { it.name })
    }

    // Review round 2 (4): the wipe removes object files by name, also a photo whose header cannot be read.
    @Test fun wipeMyDetailsRemovesObjectFilesWithAnUnreadableHeader() = runBlocking {
        val keystore = KeystoreSecureStore(ctx, InMemoryKeys()); val lib = ObjectLibrary(keystore, normalise = { it })
        val id = (lib.add("Lamp", "Furniture", "") as ObjectOutcome.Done).value; lib.addPhoto(id, true) { java.io.ByteArrayInputStream(byteArrayOf(1, 2)) }
        val dir = java.io.File(ctx.filesDir, KeystoreSecureStore.DIR)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(ObjectLibrary.photoName(id, false, 3).toByteArray()).joinToString("") { "%02x".format(it) }
        java.io.File(dir, sha).writeBytes(ByteArray(80) { 7 })
        MyDetailsStore(ctx, keystore).wipeDetails()
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun objectsCountTowardsWipeMyDetails() = runBlocking {
        val lib = ObjectLibrary(mem, normalise = { it }); lib.add("Lamp", "Furniture", "")
        val c = MyDetailsStore(ctx, mem).counts()
        assertEquals(1, c.objects); assertEquals(1, c.total)
    }
}
