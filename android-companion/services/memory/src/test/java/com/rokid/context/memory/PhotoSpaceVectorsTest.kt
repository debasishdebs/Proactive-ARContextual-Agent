package com.rokid.context.memory

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.FrameMetaEntity
import com.rokid.context.memory.db.FrameStateEntity
import com.rokid.context.memory.db.FrameVectorEntity
import com.rokid.context.memory.db.ImagePut
import com.rokid.context.memory.forget.ForgetService
import com.rokid.context.memory.forget.lifecycle.ForgetV2
import com.rokid.context.memory.retrieval.VectorCodec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * v1.9: the SigLIP 2 photo space keeps its vectors in `frame_vector` under its own space id (no `embedding_space` row). They are written only for a live photo, are never mixed with the Nomic rows of the same
 * photo, and go with the photo on every Forget path and on Delete all (both delete by frame id / everything).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PhotoSpaceVectorsTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    private val spaces = EmbeddingSpaces(db.embeddingDao())
    private val nomic = "space_nomic"
    private val photo = "siglip2-b16-224@fake|d=3"
    private fun vec(a: Float, b: Float, c: Float) = FloatArray(3).also { it[0] = a; it[1] = b; it[2] = c }
    @After fun close() { ForgetV2.testOverride = null; db.close() }

    private suspend fun frame(id: String, ts: Long = 1_000) {
        db.frameDao().insertIgnore(FrameEntity(id, ts, "/$id.jpg", "rokid_glasses"))
        db.frameMetaDao().upsert(FrameMetaEntity(id, null, null, "STILL", false, null, null, null, 640, 0.3f, null, null, null, "s1", 1))
        db.frameStateDao().insertIgnore(listOf(FrameStateEntity(id, "NEAR_DUP", 0, null, null, null, 1)))
    }
    private suspend fun both(id: String) {
        spaces.putPhotoSpaceImage(id, photo, vec(1f, 0f, 0f), 3)
        db.frameVectorDao().upsert(listOf(FrameVectorEntity(id, nomic, VectorCodec.encode(vec(0f, 1f, 0f)))))
    }

    @Test fun aLivePhotoGetsItsVectorInThePhotoSpaceWithoutASpaceRow() = runBlocking {
        frame("f1")
        assertEquals(ImagePut.STORED, spaces.putPhotoSpaceImage("f1", photo, vec(1f, 0f, 0f), 3))
        assertEquals(listOf("f1"), db.frameVectorDao().forSpace(photo, 10, 0).map { it.frameId })
        assertEquals(null, spaces.current())
        assertEquals(0, spaces.missingImageCount(photo))
    }

    @Test fun aWrongWidthAGonePhotoAndAForgottenPhotoStoreNothing() = runBlocking {
        frame("f1")
        assertEquals(ImagePut.WIDTH_MISMATCH, spaces.putPhotoSpaceImage("f1", photo, FloatArray(5), 3))
        assertEquals(ImagePut.DROPPED, spaces.putPhotoSpaceImage("nope", photo, vec(1f, 0f, 0f), 3))
        db.forgetDao().insertTombstone(com.rokid.context.memory.db.ForgetTombstoneEntity("f1", 1))
        assertEquals(ImagePut.DROPPED, spaces.putPhotoSpaceImage("f1", photo, vec(1f, 0f, 0f), 3))
        assertTrue(db.frameVectorDao().forSpace(photo, 10, 0).isEmpty())
    }

    @Test fun missingImagesListsPhotosWithNoVectorInThatSpaceNewestFirst() = runBlocking {
        frame("old", ts = 1); frame("new", ts = 9); frame("mid", ts = 5)
        db.frameVectorDao().upsert(listOf(FrameVectorEntity("mid", nomic, VectorCodec.encode(vec(0f, 1f, 0f))))) // a Nomic vector does not count for the photo space
        assertEquals(listOf("new", "mid", "old"), spaces.missingPhotoImages(photo, 10))
        spaces.putPhotoSpaceImage("mid", photo, vec(1f, 0f, 0f), 3)
        assertEquals(listOf("new", "old"), spaces.missingPhotoImages(photo, 10))
        assertEquals(Coverage(1, 3), spaces.photoCoverage(photo))
    }

    @Test fun aLegacyPhotoWithoutMetadataIsNotEligibleNotWrittenAndNotCounted() = runBlocking {
        db.frameDao().insertIgnore(FrameEntity("legacy", 5, "/legacy.jpg", "rokid_glasses")) // no frame_meta row: no recall scan can return it
        frame("normal")
        assertEquals(listOf("normal"), spaces.missingPhotoImages(photo, 10))
        assertEquals(ImagePut.DROPPED, spaces.putPhotoSpaceImage("legacy", photo, vec(1f, 0f, 0f), 3))
        spaces.putPhotoSpaceImage("normal", photo, vec(1f, 0f, 0f), 3)
        db.frameVectorDao().upsert(listOf(FrameVectorEntity("legacy", photo, VectorCodec.encode(vec(1f, 0f, 0f))))) // even a row that got in some other way is not counted
        assertEquals(Coverage(1, 1), spaces.photoCoverage(photo))
    }

    private suspend fun forgetRemovesBoth() {
        frame("f1"); frame("f2"); both("f1"); both("f2")
        val service = ForgetService(db, ProposalRepository(db.proposalDao(), db.actionDao(), db)) { 1_000 }
        service.forgetMoment("f1")
        assertEquals(listOf("f2"), db.frameVectorDao().forSpace(photo, 10, 0).map { it.frameId })
        assertEquals(listOf("f2"), db.frameVectorDao().forSpace(nomic, 10, 0).map { it.frameId })
        assertEquals(ImagePut.DROPPED, spaces.putPhotoSpaceImage("f1", photo, vec(1f, 0f, 0f), 3)) // and a late write for the forgotten photo is refused
    }

    @Test fun forgetMomentRemovesThePhotoSpaceVectorOnTheLegacyPath() = runBlocking { ForgetV2.testOverride = false; forgetRemovesBoth() }

    @Test fun forgetMomentRemovesThePhotoSpaceVectorOnTheV2Path() = runBlocking { ForgetV2.testOverride = true; forgetRemovesBoth() }

    @Test fun deleteAllRemovesThePhotoSpaceVectors() = runBlocking {
        frame("f1"); frame("f2"); both("f1"); both("f2")
        db.wipeDao().wipeMemory()
        assertTrue(db.frameVectorDao().forSpace(photo, 10, 0).isEmpty())
        assertTrue(db.frameVectorDao().forSpace(nomic, 10, 0).isEmpty())
    }
}
