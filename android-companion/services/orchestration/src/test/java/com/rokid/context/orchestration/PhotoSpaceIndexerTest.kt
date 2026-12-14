package com.rokid.context.orchestration

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.ImageDecodeException
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.FrameVectorEntity
import com.rokid.context.memory.retrieval.VectorCodec
import com.rokid.context.orchestration.PhotoSpaceIndexer.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** v1.9: the background SigLIP 2 photo index, with a fake vision tower: new photos first, the old library behind them, a resumable DB cursor, the power rules, Nomic rows untouched. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PhotoSpaceIndexerTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    private val spaces = EmbeddingSpaces(db.embeddingDao())
    private val space = "siglip-fake|d=3"
    private val embedded = ArrayList<List<Int>>() // the first byte of every photo of every batch, in call order
    private val bytesOf = HashMap<String, ByteArray>()
    private val unreadable = HashSet<String>()
    private var bulk = true
    private var stop = false
    private var undecodable = HashSet<Int>()
    private val attempts = InMemoryReadAttempts()
    @After fun close() = db.close()

    private suspend fun photo(id: String, ts: Long) {
        db.frameDao().insertIgnore(FrameEntity(id, ts, "/$id.jpg", "rokid_glasses"))
        db.frameMetaDao().upsert(com.rokid.context.memory.db.FrameMetaEntity(id, null, null, "STILL", false, null, null, null, 640, 0.9f, null, null, null, "s", 1))
        bytesOf[id] = byteArrayOf(id.last().code.toByte())
    }
    private fun indexer(batch: Int = 2, maxPerRun: Int = 160) = PhotoSpaceIndexer(
        spaces, space, 3,
        embed = { imgs ->
            embedded += imgs.map { it[0].toInt() }
            if (imgs.any { it[0].toInt() in undecodable }) throw ImageDecodeException("bad")
            imgs.map { floatArrayOf(it[0].toFloat(), 0f, 1f) }
        },
        photos = { ids -> ids.associateWith { id -> if (id in unreadable) PhotoRead.Unreadable else bytesOf[id]?.let { PhotoRead.Bytes(it) } ?: PhotoRead.Missing } },
        bulkAllowed = { bulk }, stopped = { stop }, readAttempts = attempts, now = { 0L }, batch = batch, maxPerRun = maxPerRun,
    )
    private suspend fun have() = db.frameVectorDao().forSpace(space, 100, 0).map { it.frameId }.sorted()

    @Test fun newPhotosAndTheOldLibraryAreEmbeddedNewestFirstInTheirOwnSpace() = runBlocking {
        photo("p1", 10); photo("p2", 20); photo("p3", 30)
        db.frameVectorDao().upsert(listOf(FrameVectorEntity("p1", "space_nomic", VectorCodec.encode(floatArrayOf(9f, 9f)))))
        assertEquals(Outcome.DONE, indexer().run())
        assertEquals(listOf("p1", "p2", "p3"), have())
        assertEquals(listOf(listOf('3'.code, '2'.code), listOf('1'.code)), embedded) // newest first, batches of 2
        assertEquals("the Nomic row is untouched", 2, VectorCodec.decode(db.frameVectorDao().get("p1", "space_nomic")!!.blob).size)
        assertEquals(3, VectorCodec.decode(db.frameVectorDao().get("p1", space)!!.blob).size)
    }

    @Test fun aNewPhotoAfterTheLibraryWasIndexedIsPickedUpByTheNextRun() = runBlocking {
        photo("p1", 10); photo("p2", 20)
        assertEquals(Outcome.DONE, indexer().run()); embedded.clear()
        photo("p3", 30)
        assertEquals(Outcome.DONE, indexer().run())
        assertEquals(listOf(listOf('3'.code)), embedded)
        assertEquals(listOf("p1", "p2", "p3"), have())
    }

    @Test fun theCursorResumesAfterAQuotaWithoutEmbeddingAnythingTwice() = runBlocking {
        for (i in 1..5) photo("p$i", i * 10L)
        assertEquals(Outcome.MORE, indexer(maxPerRun = 2).run())
        assertEquals(listOf("p4", "p5"), have())
        assertEquals(Outcome.MORE, indexer(maxPerRun = 2).run())
        assertEquals(Outcome.DONE, indexer(maxPerRun = 2).run())
        assertEquals(listOf("p1", "p2", "p3", "p4", "p5"), have())
        assertEquals(listOf(5, 4, 3, 2, 1).map { '0'.code + it }, embedded.flatten()) // each photo once
        assertEquals(Coverage5, spaces.photoCoverage(space).let { it.have to it.eligible })
    }
    private val Coverage5 = 5 to 5

    @Test fun aClosedPowerGateStopsBeforeAnyWorkAndTheNextRunContinues() = runBlocking {
        for (i in 1..4) photo("p$i", i * 10L)
        bulk = false
        assertEquals(Outcome.PAUSED, indexer().run()); assertTrue(embedded.isEmpty()); assertTrue(have().isEmpty())
        var calls = 0
        val oneBatchThenClosed = PhotoSpaceIndexer(spaces, space, 3, { imgs -> imgs.map { floatArrayOf(1f, 0f, 1f) } }, { ids -> ids.associateWith { PhotoRead.Bytes(byteArrayOf(1)) } }, bulkAllowed = { calls++ < 1 }, batch = 2)
        assertEquals(Outcome.PAUSED, oneBatchThenClosed.run())
        assertEquals(listOf("p3", "p4"), have())
        bulk = true
        assertEquals(Outcome.DONE, indexer().run())
        assertEquals(4, have().size)
    }

    @Test fun aDeleteAllOrPauseStopsTheRun() = runBlocking {
        photo("p1", 10); stop = true
        assertEquals(Outcome.PAUSED, indexer().run()); assertTrue(have().isEmpty())
    }

    @Test fun aPhotoThatWillNotDecodeIsMarkedAndTheRestAreStored() = runBlocking {
        photo("p1", 10); photo("p2", 20); photo("p3", 30)
        undecodable = hashSetOf('2'.code)
        assertEquals(Outcome.DONE, indexer().run())
        assertEquals(listOf("p1", "p3"), have())
        assertEquals(1, spaces.unembeddableImages())
        assertEquals("the marked photo is not listed again", emptyList<String>(), spaces.missingPhotoImages(space, 10))
    }

    @Test fun anUnreadablePhotoIsOnlyMarkedAfterRepeatedFailuresSpacedApart() = runBlocking {
        photo("p1", 10); unreadable += "p1"
        val clock = longArrayOf(0L)
        val ix = { PhotoSpaceIndexer(spaces, space, 3, { it.map { floatArrayOf(1f, 0f, 1f) } }, { ids -> ids.associateWith { PhotoRead.Unreadable } }, readAttempts = attempts, now = { clock[0] }) }
        repeat(2) { clock[0] += IndexMaintenance.READ_RETRY_GAP_MS; ix().run(); assertEquals(0, spaces.unembeddableImages()) }
        clock[0] += IndexMaintenance.READ_RETRY_GAP_MS; ix().run()
        assertEquals(1, spaces.unembeddableImages()); assertTrue(have().isEmpty())
    }

    @Test fun unreadableReadsNeverOverwriteThePointerToAValidNomicVector() = runBlocking {
        photo("p1", 10)
        db.frameMetaDao().get("p1")!!.let { db.frameMetaDao().upsert(it.copy(imageVectorSpace = "space_nomic")) }
        db.frameVectorDao().upsert(listOf(FrameVectorEntity("p1", "space_nomic", VectorCodec.encode(floatArrayOf(9f, 9f)))))
        val clock = longArrayOf(0L)
        val ix = { PhotoSpaceIndexer(spaces, space, 3, { it.map { floatArrayOf(1f, 0f, 1f) } }, { ids -> ids.associateWith { PhotoRead.Unreadable } }, readAttempts = attempts, now = { clock[0] }) }
        repeat(4) { clock[0] += IndexMaintenance.READ_RETRY_GAP_MS; ix().run() }
        assertEquals("space_nomic", db.frameMetaDao().get("p1")!!.imageVectorSpace)
        assertEquals(0, spaces.unembeddableImages())
    }

    @Test fun persistentlyUnreadablePhotosDoNotTakeEveryRunsQuota() = runBlocking {
        photo("p1", 10); photo("p7", 70); photo("p8", 80); photo("p9", 90)
        for (id in listOf("p7", "p8", "p9")) { unreadable += id; db.frameVectorDao().upsert(listOf(FrameVectorEntity(id, "space_nomic", VectorCodec.encode(floatArrayOf(9f, 9f))))) }
        indexer(batch = 3, maxPerRun = 3).run()
        assertTrue("the first run spent its quota on the unreadable newest photos", have().isEmpty())
        indexer(batch = 3, maxPerRun = 3).run()
        assertEquals("the second run backs them off and reaches the older readable photo", listOf("p1"), have())
    }

    @Test fun aPhotoForgottenMeanwhileIsNeverWritten() = runBlocking {
        photo("p1", 10); photo("p2", 20)
        val ix = PhotoSpaceIndexer(spaces, space, 3, { imgs -> db.frameDao().deleteByIds(listOf("p2")); imgs.map { floatArrayOf(1f, 0f, 1f) } }, { ids -> ids.associateWith { PhotoRead.Bytes(byteArrayOf(1)) } }, batch = 2)
        ix.run()
        assertEquals(listOf("p1"), have())
    }

    @Test fun aWrongWidthVectorIsNeverStored() = runBlocking {
        photo("p1", 10)
        val ix = PhotoSpaceIndexer(spaces, space, 3, { imgs -> imgs.map { floatArrayOf(1f, 0f) } }, { ids -> ids.associateWith { PhotoRead.Bytes(byteArrayOf(1)) } })
        ix.run()
        assertTrue(have().isEmpty())
    }
}
