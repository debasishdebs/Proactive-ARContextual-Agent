package com.rokid.context.work.mydetails

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MyDetailsStoreTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val mem = InMemorySecureStore()
    private val store = MyDetailsStore(ctx, mem)

    private fun pack(tag: String = "") = ParsedPack(
        vehicles = listOf(MyVehicle("Tata Nexon$tag", "car", "23BH4235A")),
        people = listOf(ParsedPerson("Asha$tag", listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5))), ParsedPerson("Ravi", listOf(byteArrayOf(9)))),
        bluetooth = listOf(BtDevice("Car audio", "AA:BB:CC:DD:EE:FF")),
        places = listOf(SavedPlace("Home", 17.4, 78.5)),
        numbers = listOf(LabelledNumber("Flat", "B204"), LabelledNumber("Desk", "WS412")),
    )

    @Test fun anEmptyStoreReadsAsEmpty() = runBlocking {
        assertEquals(DetailCounts(), store.counts())
        assertEquals(emptyList<MyVehicle>(), store.vehicles()); assertNull(store.photo("p1", 0))
    }

    @Test fun anImportIsReadBackThroughEveryAccessor() = runBlocking {
        assertTrue(store.import(pack()))
        assertEquals(listOf(MyVehicle("Tata Nexon", "car", "23BH4235A")), store.vehicles())
        assertEquals(listOf(MyPerson("p1", "Asha", 2), MyPerson("p2", "Ravi", 1)), store.people())
        assertArrayEquals(byteArrayOf(4, 5), store.photo("p1", 1)); assertArrayEquals(byteArrayOf(9), store.photo("p2", 0)); assertNull(store.photo("p2", 1))
        assertEquals(listOf(BtDevice("Car audio", "AA:BB:CC:DD:EE:FF")), store.bluetooth())
        assertEquals(listOf(SavedPlace("Home", 17.4, 78.5)), store.places())
        assertEquals(listOf(LabelledNumber("Flat", "B204"), LabelledNumber("Desk", "WS412")), store.numbers())
        assertEquals(DetailCounts(vehicles = 1, people = 2, photos = 3, bluetooth = 1, places = 1, numbers = 2), store.counts())
    }

    @Test fun anImportReplacesTheWholeStoreAndLeavesNoOldGeneration() = runBlocking {
        store.import(pack()); store.import(ParsedPack(emptyList(), listOf(ParsedPerson("Ravi", listOf(byteArrayOf(7)))), emptyList(), emptyList(), emptyList()))
        assertEquals(DetailCounts(people = 1, photos = 1), store.counts())
        assertEquals("only the live generation and the pointer remain", true, mem.names().all { it == "current" || it.startsWith("g2/") })
        assertEquals(listOf("Ravi"), store.people().map { it.name }); assertArrayEquals(byteArrayOf(7), store.photo("p1", 0))
    }

    @Test fun aFailedImportKeepsTheOldDetailsAndLeavesNothingBehind() = runBlocking {
        store.import(pack())
        var failures = 0
        for (n in 0..12) {   // fail at every point of the write, including the very first put and the swap itself
            val before = mem.names().sorted()
            mem.putsBeforeFailure = n
            val ok = store.import(pack(tag = "-new"))
            mem.putsBeforeFailure = null
            if (ok) { assertEquals("-new", store.vehicles().single().label.removePrefix("Tata Nexon")); store.import(pack()); continue }   // it fit in n writes: restore the old details and go on
            failures++
            assertEquals("old details intact after a failure at write $n", "Tata Nexon", store.vehicles().single().label)
            assertEquals(listOf("Asha", "Ravi"), store.people().map { it.name }); assertArrayEquals(byteArrayOf(4, 5), store.photo("p1", 1))
            assertEquals("no half-written generation is left (n=$n)", before, mem.names().sorted())
        }
        assertTrue("the write has ten puts, so ten failure points were exercised: $failures", failures == 10)
    }

    @Test fun theVehicleListIsEditedInPlaceWithoutTouchingTheRest() = runBlocking {
        store.import(pack())
        assertTrue(store.setVehicles(listOf(MyVehicle("Bike", "motorcycle", "TS09AB1234"))))
        assertEquals("Bike", store.vehicles().single().label); assertEquals(2, store.people().size)
        mem.putsBeforeFailure = 0; assertFalse(store.setVehicles(emptyList())); mem.putsBeforeFailure = null
        assertEquals("a failed write keeps the old list", "Bike", store.vehicles().single().label)
    }

    @Test fun removingOnePersonOrOneListItem() = runBlocking {
        store.import(pack())
        assertTrue(store.remove(DetailKind.PEOPLE, "p1")); assertEquals(listOf("Ravi"), store.people().map { it.name }); assertNull(store.photo("p1", 0))
        assertFalse(store.remove(DetailKind.PEOPLE, "p1"))
        assertTrue(store.remove(DetailKind.NUMBERS, "0")); assertEquals(listOf(LabelledNumber("Desk", "WS412")), store.numbers())
        assertFalse(store.remove(DetailKind.NUMBERS, "5")); assertFalse(store.remove(DetailKind.NUMBERS, "x"))
        assertTrue(store.remove(DetailKind.VEHICLES, "0")); assertEquals(emptyList<MyVehicle>(), store.vehicles())
    }

    @Test fun removingAKindClearsOnlyThatKind() = runBlocking {
        store.import(pack())
        store.clear(DetailKind.PEOPLE); assertEquals(DetailCounts(vehicles = 1, bluetooth = 1, places = 1, numbers = 2), store.counts())
        store.clear(DetailKind.BLUETOOTH); store.clear(DetailKind.PLACES); assertEquals(DetailCounts(vehicles = 1, numbers = 2), store.counts())
    }

    @Test fun wipeRemovesEverythingIncludingThePointer() = runBlocking {
        store.import(pack()); store.wipe()
        assertEquals(DetailCounts(), store.counts()); assertEquals(emptyList<String>(), mem.names())
        assertTrue("a new import works after a wipe", store.import(pack())); assertEquals(1, store.vehicles().size)
    }

    @Test fun twoStoreInstancesOnOneSecureStoreSeeTheSameDetails() = runBlocking {
        store.import(pack())
        assertEquals(1, MyDetailsStore(ctx, mem).vehicles().size)
    }

    @Test fun corruptEntriesReadAsEmptyNotAnError() = runBlocking {
        store.import(pack())
        mem.put("g1/vehicles", "not json".toByteArray()); mem.put("g1/people/p1/meta", "{".toByteArray())
        assertEquals(emptyList<MyVehicle>(), store.vehicles()); assertEquals(listOf("Ravi"), store.people().map { it.name })
        mem.put("current", "zz".toByteArray()); assertEquals(DetailCounts(), store.counts())   // an unreadable pointer reads as the empty generation
    }

    /** The real encrypted files (with an in-memory AES key) behave the same as the fake. */
    @Test fun itWorksOnTheEncryptedFilesToo() = runBlocking {
        val real = MyDetailsStore(ctx, KeystoreSecureStore(ctx, InMemoryKeys()))
        try {
            assertTrue(real.import(pack())); assertEquals(DetailCounts(vehicles = 1, people = 2, photos = 3, bluetooth = 1, places = 1, numbers = 2), real.counts())
            assertArrayEquals(byteArrayOf(1, 2, 3), real.photo("p1", 0))
        } finally { real.wipe() }
    }
}
