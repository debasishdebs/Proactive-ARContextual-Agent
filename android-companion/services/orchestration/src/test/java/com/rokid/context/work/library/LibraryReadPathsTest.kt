package com.rokid.context.work.library

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.work.frames.detect.OwnedVehicle
import com.rokid.context.work.frames.detect.OwnedVehiclesStore
import com.rokid.context.work.mydetails.InMemorySecureStore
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
        assertEquals(emptyList<Pair<String, String>>(), v.labelsAndKinds())
        assertTrue("the old list is still there for the screen that migrates", prefs.contains("list")); assertTrue(mem.names("").isEmpty())
    }

    @Test fun aLabelThatHoldsTheNumberIsBlankedAndOthersStay() = runBlocking {
        val v = OwnedVehiclesStore(ctx, MyDetailsStore(ctx, mem))
        assertTrue(v.add(OwnedVehicle("23 bh-4235a", "car", "23BH4235A")))
        assertTrue(v.add(OwnedVehicle("Mine 23BH4235B x", "car", "23BH4235B")))
        assertTrue(v.add(OwnedVehicle("Family car", "motorcycle", "TS09AB1234")))
        assertEquals(listOf("" to "car", "" to "car", "Family car" to "motorcycle"), v.labelsAndKinds())
    }

    @Test fun objectsCountTowardsWipeMyDetails() = runBlocking {
        val lib = ObjectLibrary(mem, normalise = { it }); lib.add("Lamp", "Furniture", "")
        val c = MyDetailsStore(ctx, mem).counts()
        assertEquals(1, c.objects); assertEquals(1, c.total)
    }
}
