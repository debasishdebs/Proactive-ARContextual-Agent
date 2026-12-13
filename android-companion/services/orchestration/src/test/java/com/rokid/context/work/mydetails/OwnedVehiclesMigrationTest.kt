package com.rokid.context.work.mydetails

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.work.frames.detect.OwnedVehicle
import com.rokid.context.work.frames.detect.OwnedVehiclesStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class OwnedVehiclesMigrationTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val mem = InMemorySecureStore()
    private val prefs get() = ctx.getSharedPreferences(OwnedVehiclesStore.PREFS, Context.MODE_PRIVATE)
    private fun vehicles() = OwnedVehiclesStore(ctx, MyDetailsStore(ctx, mem))
    private val legacy = """[{"label":"Tata Nexon","type":"car","registration":"23BH4235A"},{"label":"Bad","type":"plane","registration":"AB1234"}]"""

    @Before fun clean() { prefs.edit().clear().commit() }

    @Test fun theOldPrefsListMovesIntoTheStoreOnFirstUseAndIsCleared() {
        prefs.edit().putString("list", legacy).commit()
        assertEquals(listOf(OwnedVehicle("Tata Nexon", "car", "23BH4235A")), vehicles().all())
        assertFalse("the prefs value is gone", prefs.contains("list"))
        assertEquals(listOf(OwnedVehicle("Tata Nexon", "car", "23BH4235A")), vehicles().all())   // now read from the store
    }

    @Test fun anAlreadyFilledStoreWinsOverTheOldList() {
        vehicles().add(OwnedVehicle("Honda Activa", "motorcycle", "TS09AB1234"))
        prefs.edit().putString("list", legacy).commit()
        assertEquals(listOf("TS09AB1234"), vehicles().all().map { it.registration })
        assertFalse(prefs.contains("list"))
    }

    @Test fun aStoreThatCannotBeWrittenLosesNothing() {
        prefs.edit().putString("list", legacy).commit()
        mem.putsBeforeFailure = 0
        vehicles().all()
        assertTrue("still in the prefs for the next try", prefs.contains("list"))
        mem.putsBeforeFailure = null
        assertEquals(1, vehicles().all().size); assertFalse(prefs.contains("list"))
    }

    @Test fun addRemoveAndTheLimitsGoThroughTheStore() {
        val s = vehicles()
        assertTrue(s.add(OwnedVehicle("A", "car", "AB12CD34"))); assertFalse("duplicate plate", s.add(OwnedVehicle("B", "car", "ab 12-cd 34")))
        assertEquals(listOf("AB12CD34"), vehicles().all().map { it.registration })   // a fresh instance sees it
        s.remove(0); assertEquals(emptyList<OwnedVehicle>(), vehicles().all())
        repeat(OwnedVehiclesStore.MAX) { assertTrue(s.add(OwnedVehicle("V$it", "car", "AB12000$it"))) }
        assertFalse("the eleventh is refused", s.add(OwnedVehicle("X", "car", "ZZ999999")))
    }

    @Test fun anImportedPackAndTheVehiclesCardShareOneList() = kotlinx.coroutines.runBlocking {
        val details = MyDetailsStore(ctx, mem)
        details.import(ParsedPack(listOf(MyVehicle("Tata Nexon", "car", "23BH4235A")), emptyList(), emptyList(), emptyList(), emptyList()))
        assertEquals(listOf("23BH4235A"), OwnedVehiclesStore(ctx, details).all().map { it.registration })
    }

    @Test fun nothingIsWrittenToThePrefsAnyMore() {
        vehicles().add(OwnedVehicle("A", "car", "AB12CD34"))
        assertFalse(prefs.contains("list"))
    }
}
