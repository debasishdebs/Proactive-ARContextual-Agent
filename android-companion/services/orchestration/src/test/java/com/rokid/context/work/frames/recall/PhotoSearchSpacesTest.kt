package com.rokid.context.work.frames.recall

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.embed.siglip.BudgetedSigLip
import com.rokid.context.ai.embed.siglip.SigLipTowers
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.FrameMetaEntity
import com.rokid.context.memory.db.FrameVectorEntity
import com.rokid.context.memory.retrieval.VectorCodec
import com.rokid.context.work.frames.scene.ImageSpaceTarget
import com.rokid.context.work.frames.scene.ImageSpaces
import com.rokid.context.work.frames.scene.PhotoSearchSpaces
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * v1.9: photo recall encodes the question with the ACTIVE photo space's text tower and scans only that space; switching the model never mixes spaces. The towers are fakes (no ONNX): the "photo" and the "question" are
 * 2-wide vectors, so the scores are exact.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PhotoSearchSpacesTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    @After fun close() = db.close()

    private val nomicSpace = "space_nomic"; private val sigSpace = "siglip-fake|d=2"
    private var sigQuery = floatArrayOf(1f, 0f); private var nomicQuery = floatArrayOf(0f, 1f)
    private val asked = ArrayList<String>()

    private val towers = object : SigLipTowers {
        override val spaceId = sigSpace; override val dim = 2
        override suspend fun embedImage(bytes: ByteArray) = sigQuery
        override suspend fun embedImages(images: List<ByteArray>) = images.map { sigQuery }
        override suspend fun embedText(text: String): FloatArray { asked += "siglip"; return sigQuery }
        override suspend fun embedTexts(texts: List<String>) = texts.map { embedText(it) }
        override fun releaseVision() {}
        override fun releaseText() {}
    }
    private val siglip = BudgetedSigLip(towers, ModelBudget({ 0L }, 60_000, 1_500_000_000L))
    private val nomic = ImageSpaces { listOf(ImageSpaceTarget(nomicSpace, "fp", 2, { emptyList() }, { asked += "nomic"; nomicQuery }, true)) }
    private var active: BudgetedSigLip? = siglip
    private fun recall() = PhotoRecall(db, PhotoSearchSpaces(nomic) { active }, { _, _, _ -> emptyList() }, { 10_000L })

    private suspend fun photo(id: String, space: String, v: FloatArray) {
        db.frameDao().insertIgnore(FrameEntity(id, 1_000, "/$id.jpg", "rokid_glasses"))
        if (db.frameMetaDao().byIds(listOf(id)).isEmpty()) db.frameMetaDao().upsert(FrameMetaEntity(id, null, null, "STILL", false, null, null, null, 640, 0.9f, null, null, null, nomicSpace, 1))
        db.frameVectorDao().upsert(listOf(FrameVectorEntity(id, space, VectorCodec.encode(v))))
    }

    @Test fun theQuestionIsEncodedBySigLipAndOnlyTheSigLipSpaceIsScanned() = runBlocking {
        photo("door", sigSpace, floatArrayOf(1f, 0f)); photo("door", nomicSpace, floatArrayOf(0f, 1f)) // the same photo in both spaces
        photo("sky", sigSpace, floatArrayOf(0f, 1f)); photo("sky", nomicSpace, floatArrayOf(1f, 0f))
        val r = recall().search("a red door", captionK = 0)
        assertEquals(listOf("siglip"), asked)
        assertEquals(listOf("door", "sky"), r.image.map { it.frameId })
        assertEquals(1.0, r.image[0].score, 1e-6); assertEquals(0.0, r.image[1].score, 1e-6) // the Nomic rows would have ranked the other way
        assertEquals(2, r.scanned)
    }

    @Test fun withoutSigLipTheNomicSpaceAndItsOwnTextTowerAreUsedAsBefore() = runBlocking {
        active = null
        photo("door", sigSpace, floatArrayOf(1f, 0f)); photo("door", nomicSpace, floatArrayOf(0f, 1f)); photo("sky", nomicSpace, floatArrayOf(1f, 0f))
        val r = recall().search("a red door", captionK = 0)
        assertEquals(listOf("nomic"), asked)
        assertEquals(listOf("door", "sky"), r.image.map { it.frameId })
        assertEquals(2, r.scanned)
    }

    @Test fun aReadyVectorIsSearchedOnlyInItsOwnSpace() = runBlocking {
        photo("door", sigSpace, floatArrayOf(1f, 0f)); photo("door", nomicSpace, floatArrayOf(0f, 1f))
        val wrong = recall().search("", captionK = 0, queryVector = floatArrayOf(0f, 1f), queryVectorSpace = nomicSpace) // a Nomic vector while SigLIP is active
        assertEquals(ImageSearchState.NO_IMAGE_SPACE, wrong.imageState); assertTrue(wrong.image.isEmpty())
        val right = recall().search("", captionK = 0, queryVector = floatArrayOf(1f, 0f), queryVectorSpace = sigSpace)
        assertEquals(listOf("door"), right.image.map { it.frameId })
        assertTrue("a ready vector needs no text tower", asked.isEmpty())
    }

    @Test fun writesStayWithTheTextSpace() = runBlocking {
        assertEquals(listOf(nomicSpace), PhotoSearchSpaces(nomic) { siglip }.targetsForWrite().map { it.spaceId })
        assertEquals(listOf(sigSpace), PhotoSearchSpaces(nomic) { siglip }.targets().map { it.spaceId })
    }
}
