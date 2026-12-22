package com.rokid.context.work.library

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.work.mydetails.InMemoryKeys
import com.rokid.context.work.mydetails.InMemorySecureStore
import com.rokid.context.work.mydetails.KeystoreSecureStore
import com.rokid.context.work.mydetails.ListResult
import com.rokid.context.work.mydetails.MyDetailsStore
import com.rokid.context.work.mydetails.SecureStore
import com.rokid.context.work.mydetails.StoreRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/** An in-memory store whose reads and deletes can be made to fail the way the Keystore and the disk do. */
class FaultyStore(val mem: InMemorySecureStore = InMemorySecureStore()) : SecureStore by mem {
    val unreadable = mutableSetOf<String>()
    val corrupt = mutableSetOf<String>()
    val failDelete = mutableSetOf<String>()
    var failNextDelete = false
    var transient = 0
    var listFails = false
    var cancelOnList = false
    override suspend fun getChecked(name: String): StoreRead = when (name) { in unreadable -> StoreRead.Unreadable; in corrupt -> StoreRead.Corrupt; else -> mem.getChecked(name) }
    override suspend fun listChecked(prefix: String): ListResult {
        if (cancelOnList) throw CancellationException("cancelled")
        if (listFails) throw IOException("cannot list")
        val l = mem.listChecked(prefix); return ListResult(l.names, l.transientFailures + transient, l.corruptCount)
    }
    override suspend fun delete(name: String) {
        if (name in failDelete || failNextDelete) { failNextDelete = false; if (name in mem.names()) throw IOException("not deleted") }
        mem.delete(name)
    }
}

/** The Library's store rules. The lesson each test covers is named in its comment. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ObjectLibraryTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val store = FaultyStore()
    private var ids = 0
    private val lib = ObjectLibrary(store, normalise = { if (it.isNotEmpty() && it[0] == 'X'.code.toByte()) null else it }, newId = { "id-${ids++}" })
    private fun photo(tag: Int = 1): () -> InputStream? = { ByteArrayInputStream(byteArrayOf(1, tag.toByte(), 3)) }
    private suspend fun add(name: String, category: String = "Tool", notes: String = "") = (lib.add(name, category, notes) as ObjectOutcome.Done).value
    private fun refused(o: ObjectOutcome<*>) = (o as ObjectOutcome.Refused).why

    @Test fun addRenameAndDeleteRoundTrip() = runBlocking {
        val id = add("  Cordless drill ", "Tool", "kept in the shed")
        assertEquals(listOf(LibraryObject(id, "Cordless drill", "Tool", "kept in the shed")), lib.list()!!.objects)
        assertTrue(lib.update(id, "Drill", "Custom thing", "") is ObjectOutcome.Done)
        assertEquals(LibraryObject(id, "Drill", "Custom thing", ""), lib.list()!!.objects.single())
        assertTrue(lib.addPhoto(id, true, photo()) is ObjectOutcome.Done); assertTrue(lib.addPhoto(id, false, photo(2)) is ObjectOutcome.Done)
        assertEquals(1 to 1, lib.list()!!.objects.single().let { it.positive to it.negative })
        assertEquals(listOf<Byte>(1, 1, 3), lib.photo(id, true, 0)!!.toList())
        assertTrue(lib.removePhoto(id, true, 0) is ObjectOutcome.Done); assertNull(lib.photo(id, true, 0))
        assertTrue(lib.delete(id) is ObjectOutcome.Done)
        assertTrue(lib.list()!!.objects.isEmpty()); assertTrue(store.mem.names("").isEmpty())
    }

    // Lesson: cap checks inside the lock.
    @Test fun theCapsRefuseWithAReason() = runBlocking {
        val id = add("Lamp")
        repeat(8) { assertTrue(lib.addPhoto(id, true, photo(it)) is ObjectOutcome.Done) }
        assertEquals(ObjectRefusal.TOO_MANY_PHOTOS, refused(lib.addPhoto(id, true, photo())))
        repeat(8) { assertTrue(lib.addPhoto(id, false, photo(it)) is ObjectOutcome.Done) }
        assertEquals(ObjectRefusal.TOO_MANY_PHOTOS, refused(lib.addPhoto(id, false, photo())))
        assertEquals(16, store.mem.names("objects/$id/pos-").size + store.mem.names("objects/$id/neg-").size)
        lib.removePhoto(id, true, 3); assertTrue(lib.addPhoto(id, true, photo()) is ObjectOutcome.Done)   // room again after a removal; the lowest free number is used
        assertEquals(8, lib.list()!!.objects.first { it.id == id }.positive); assertTrue(3 in lib.list()!!.objects.first { it.id == id }.positiveNumbers)
        for (i in 1 until ObjectLibrary.MAX_OBJECTS) add("Thing $i")
        assertEquals(ObjectLibrary.MAX_OBJECTS, lib.list()!!.objects.size)
        assertEquals(ObjectRefusal.TOO_MANY_OBJECTS, refused(lib.add("One more", "Tool", "")))
    }

    @Test fun duplicateNamesInTheSameCategoryAreRefusedIgnoringCase() = runBlocking {
        val a = add("Kettle", "Appliance")
        assertEquals(ObjectRefusal.DUPLICATE, refused(lib.add("  KETTLE ", "appliance", "")))
        val b = add("Kettle", "Other")
        assertEquals(ObjectRefusal.DUPLICATE, refused(lib.update(b, "kettle", "Appliance", "")))
        assertTrue(lib.update(a, "Kettle", "Appliance", "new note") is ObjectOutcome.Done)   // itself is not a duplicate
        assertEquals(2, lib.list()!!.objects.size)
    }

    @Test fun invalidNamesCategoriesAndNotesAreRefused() = runBlocking {
        assertEquals(ObjectRefusal.NAME, refused(lib.add("   ", "Tool", "")))
        assertEquals(ObjectRefusal.NAME, refused(lib.add("x".repeat(41), "Tool", "")))
        assertEquals(ObjectRefusal.NAME, refused(lib.add("bad\u0007name", "Tool", "")))
        assertEquals(ObjectRefusal.CATEGORY, refused(lib.add("Ok", " ", "")))
        assertEquals(ObjectRefusal.CATEGORY, refused(lib.add("Ok", "c".repeat(31), "")))
        assertEquals(ObjectRefusal.NOTES, refused(lib.add("Ok", "Tool", "n".repeat(201))))
        assertTrue(lib.add("x".repeat(40), "c".repeat(30), "n".repeat(200)) is ObjectOutcome.Done)
        assertEquals(1, lib.list()!!.objects.size)
    }

    @Test fun aNonImageOrAnOversizeFileIsRefusedAndNothingIsStored() = runBlocking {
        val id = add("Mug")
        assertEquals(ObjectRefusal.NOT_AN_IMAGE, refused(lib.addPhoto(id, true) { ByteArrayInputStream("Xnot an image".toByteArray()) }))
        assertEquals(ObjectRefusal.NOT_AN_IMAGE, refused(lib.addPhoto(id, true) { null }))
        assertEquals(ObjectRefusal.NOT_AN_IMAGE, refused(lib.addPhoto(id, true) { throw IOException("gone") }))
        var normalised = 0
        val strict = ObjectLibrary(store, normalise = { normalised++; it })
        assertEquals(ObjectRefusal.TOO_BIG, refused(strict.addPhoto(id, true) { ByteArrayInputStream(ByteArray(PhotoNormaliser.MAX_BYTES + 1)) }))
        assertEquals(0, normalised)   // refused before any decoding
        assertEquals(0, lib.list()!!.objects.single().positive)
    }

    @Test fun aPhotoForAMissingObjectIsRefused() = runBlocking { assertEquals(ObjectRefusal.MISSING, refused(lib.addPhoto("nope", true, photo()))) }

    // Lesson: an UNREADABLE read is never "absent" and never leads to a delete or overwrite.
    @Test fun anUnreadableRecordKeepsEverythingAndRefusesWhatItCannotCheck() = runBlocking {
        val id = add("Heater", "Appliance"); lib.addPhoto(id, true, photo())
        val before = store.mem.names("")
        store.unreadable += ObjectLibrary.metaName(id)
        val l = lib.list()!!
        assertTrue(l.objects.isEmpty()); assertEquals(listOf(id), l.unreadable)
        assertEquals(ObjectRefusal.UNREADABLE_STORE, refused(lib.add("Heater", "Appliance", "")))   // the duplicate check cannot be completed
        assertEquals(ObjectRefusal.UNREADABLE_STORE, refused(lib.update(id, "Renamed", "Appliance", "")))
        assertEquals(ObjectRefusal.UNREADABLE_STORE, refused(lib.addPhoto(id, true, photo())))
        assertEquals(before, store.mem.names(""))
        store.unreadable.clear(); assertEquals(id, lib.list()!!.objects.single().id)   // it read again later: nothing was lost
    }

    @Test fun aCorruptRecordIsListedAsUnreadableAndCanBeRemoved() = runBlocking {
        val id = add("Fern", "Plant"); lib.addPhoto(id, true, photo()); val ok = add("Cactus", "Plant")
        store.corrupt += ObjectLibrary.metaName(id)
        val l = lib.list()!!
        assertEquals(listOf(id), l.unreadable); assertEquals(listOf(ok), l.objects.map { it.id })
        assertEquals(ObjectRefusal.MISSING, refused(lib.update(id, "Fern 2", "Plant", "")))   // a corrupt record is not silently overwritten
        assertTrue(lib.add("Fern", "Plant", "") is ObjectOutcome.Done)   // and does not block a same-name object
        store.corrupt.clear()
        assertTrue(lib.delete(id) is ObjectOutcome.Done)
        assertTrue(store.mem.names("objects/$id/").isEmpty())
        assertTrue(lib.list()!!.unreadable.isEmpty())
    }

    @Test fun photosWithoutARecordAreListedAsUnreadableAndRemovable() = runBlocking {
        store.mem.put("objects/orphan-1/pos-0", byteArrayOf(1))
        assertEquals(listOf("orphan-1"), lib.list()!!.unreadable)
        assertTrue(lib.delete("orphan-1") is ObjectOutcome.Done); assertTrue(store.mem.names("objects/").isEmpty())
    }

    @Test fun anInconclusiveListingRefusesAddsAndAnUnlistableFolderChangesNothing() = runBlocking {
        add("Chair", "Furniture")
        store.transient = 1
        assertEquals(1, lib.list()!!.hidden)
        assertEquals(ObjectRefusal.UNREADABLE_STORE, refused(lib.add("Table", "Furniture", "")))
        store.transient = 0; store.listFails = true
        assertNull(lib.list())
        assertEquals(ObjectRefusal.UNREADABLE_STORE, refused(lib.add("Table", "Furniture", "")))
        assertEquals(ObjectRefusal.UNREADABLE_STORE, refused(lib.delete("id-0")))
        assertEquals(1, store.mem.names("").size)
    }

    // Lesson: every delete result checked; try all entries; a failure keeps the retry possible.
    @Test fun aFailingDeleteIsReportedTriesEveryPhotoAndCanBeRetried() = runBlocking {
        val id = add("Radio", "Electronics"); repeat(3) { lib.addPhoto(id, true, photo(it)) }
        store.failDelete += ObjectLibrary.photoName(id, true, 1)
        assertEquals(ObjectRefusal.NOT_REMOVED, refused(lib.delete(id)))
        assertEquals(listOf(ObjectLibrary.metaName(id), ObjectLibrary.photoName(id, true, 1)).sorted(), store.mem.names("objects/$id/"))   // the other photos went; the record stays so the object is still listed
        assertEquals(id, lib.list()!!.objects.single().id)
        store.failDelete.clear()
        assertTrue(lib.delete(id) is ObjectOutcome.Done); assertTrue(store.mem.names("").isEmpty())
        val again = add("Radio", "Electronics"); lib.addPhoto(again, true, photo()); store.failNextDelete = true
        assertEquals(ObjectRefusal.NOT_REMOVED, refused(lib.removePhoto(again, true, 0)))
        assertNotNull(lib.photo(again, true, 0))   // still there: the failure was reported, not hidden
    }

    // Review round 2 (3): a photo whose header is unreadable is not in the listing: delete goes by every possible file name, so it is removed with the object.
    @Test fun deletingRemovesPhotosWhoseHeaderIsUnreadable() = runBlocking {
        val id = add("Pan", "Appliance"); lib.addPhoto(id, true, photo())
        store.transient = 1
        assertTrue(lib.delete(id) is ObjectOutcome.Done); assertTrue(store.mem.names("").isEmpty())
    }

    @Test fun deletingARealCorruptPhotoFileRemovesItWithTheObject() = runBlocking {
        val keystore = KeystoreSecureStore(ctx, InMemoryKeys()); val real = ObjectLibrary(keystore, normalise = { it })
        val id = (real.add("Pan", "Appliance", "") as ObjectOutcome.Done).value; real.addPhoto(id, true, photo())
        val dir = File(ctx.filesDir, KeystoreSecureStore.DIR)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(ObjectLibrary.photoName(id, true, 0).toByteArray()).joinToString("") { "%02x".format(it) }
        File(dir, sha).writeBytes(ByteArray(80) { 7 })   // header and body destroyed: the name is unknown to the listing
        assertEquals(1, real.list()!!.hidden)
        assertTrue(real.delete(id) is ObjectOutcome.Done)
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun aFailedWriteStoresNothing() = runBlocking {
        store.mem.putsBeforeFailure = 0
        assertEquals(ObjectRefusal.NOT_STORED, refused(lib.add("Drum", "Toy", "")))
        store.mem.putsBeforeFailure = null
        assertTrue(lib.list()!!.objects.isEmpty()); assertTrue(store.mem.names("").isEmpty())
        val id = add("Drum", "Toy"); store.mem.putsBeforeFailure = 0
        assertEquals(ObjectRefusal.NOT_STORED, refused(lib.update(id, "Drum 2", "Toy", "")))
        assertEquals(ObjectRefusal.NOT_STORED, refused(lib.addPhoto(id, true, photo())))
        store.mem.putsBeforeFailure = null
        assertEquals("Drum", lib.list()!!.objects.single().name)
    }

    // Lesson: add/remove serialised on one mutex, caps inside it.
    @Test fun concurrentAddsOfTheSameNameAdmitExactlyOne() = runBlocking {
        val results = withContext(Dispatchers.Default) { (1..24).map { async { lib.add("Torch", "Tool", "") } }.awaitAll() }
        assertEquals(1, results.count { it is ObjectOutcome.Done }); assertEquals(23, results.count { it is ObjectOutcome.Refused && it.why == ObjectRefusal.DUPLICATE })
    }

    @Test fun concurrentAddsNeverPassTheCaps() = runBlocking {
        val results = withContext(Dispatchers.Default) { (1..130).map { n -> async { lib.add("Thing $n", "Tool", "") } }.awaitAll() }
        assertEquals(ObjectLibrary.MAX_OBJECTS, results.count { it is ObjectOutcome.Done })
        val id = (results.first { it is ObjectOutcome.Done } as ObjectOutcome.Done).value
        val photos = withContext(Dispatchers.Default) { (1..30).map { async { lib.addPhoto(id, it % 2 == 0, photo(it)) } }.awaitAll() }
        assertEquals(ObjectLibrary.MAX_PHOTOS, photos.count { it is ObjectOutcome.Done })
        assertEquals(8 to 8, lib.list()!!.objects.first { it.id == id }.let { it.positive to it.negative })
        assertEquals(ObjectLibrary.MAX_PHOTOS, photos.map { (it as? ObjectOutcome.Done)?.value }.filterNotNull().size)
    }

    @Test fun aFreshLibraryOverTheSameStoreSeesTheData() = runBlocking {
        val id = add("Teddy", "Toy", "blue"); lib.addPhoto(id, false, photo())
        val after = ObjectLibrary(store)
        assertEquals(LibraryObject(id, "Teddy", "Toy", "blue", emptyList(), listOf(0)), after.list()!!.objects.single())
        assertNotNull(after.photo(id, false, 0))
    }

    // Lesson: CancellationException is never swallowed.
    @Test fun cancellationIsNotSwallowed() = runBlocking {
        add("Pan", "Appliance"); store.cancelOnList = true
        for (call in listOf<suspend () -> Any?>({ lib.list() }, { lib.add("Pot", "Appliance", "") }, { lib.delete("id-0") })) {
            try { call(); fail("swallowed") } catch (_: CancellationException) { }
        }
        store.cancelOnList = false; assertEquals(1, lib.list()!!.objects.size)   // and the lock was released
    }

    // Delete all / Wipe my details.
    @Test fun wipeMyDetailsRemovesObjectsButKeepsFaces() = runBlocking {
        val id = add("Bag", "Clothing"); lib.addPhoto(id, true, photo())
        store.mem.put("faces/p1/vault", byteArrayOf(9)); store.mem.put("faceindex/x", byteArrayOf(8)); store.mem.put("g1/vehicles", "[]".toByteArray())
        MyDetailsStore(ctx, store).wipeDetails()
        assertTrue(lib.list()!!.objects.isEmpty()); assertTrue(store.mem.names("objects/").isEmpty())
        assertEquals(listOf("faceindex/x", "faces/p1/vault"), store.mem.names(""))
    }

    @Test fun wipeMyDetailsWithAFailingDeleteReportsAndARetryFinishes() = runBlocking {
        val id = add("Bag", "Clothing"); lib.addPhoto(id, true, photo()); lib.addPhoto(id, false, photo())
        store.failNextDelete = true
        try { MyDetailsStore(ctx, store).wipeDetails(); fail("failure hidden") } catch (_: IOException) { }
        assertEquals(1, store.mem.names("objects/").size)   // the others went; one remains for the retry
        MyDetailsStore(ctx, store).wipeDetails(); assertTrue(store.mem.names("").isEmpty())
    }

    @Test fun deleteAllRemovesEveryObjectAndTheFilesHoldNoPlaintext() = runBlocking {
        val keystore = KeystoreSecureStore(ctx, InMemoryKeys()); val real = ObjectLibrary(keystore, normalise = { it })
        val id = (real.add("Grandma's samovar", "Kitchenware", "from the Asha side") as ObjectOutcome.Done).value
        real.addPhoto(id, true, photo())
        val dir = File(ctx.filesDir, KeystoreSecureStore.DIR)
        val files = dir.listFiles()!!; assertEquals(2, files.size)
        for (f in files) { val text = String(f.readBytes(), Charsets.ISO_8859_1); assertFalse("samovar" in text || "Kitchenware" in text || "objects/" in text || "Asha" in text) }
        MyDetailsStore(ctx, keystore).wipe()
        assertFalse(dir.exists()); assertTrue(real.list()!!.objects.isEmpty())
    }
}
