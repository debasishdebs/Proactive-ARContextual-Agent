package com.rokid.context.memory.place

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.retrieval.VectorCodec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** D7c C5 (Codex P1-3): the place photo vectors follow a text engine change by re-key, never by refetch; a late vectorless fetch cannot erase a compatible trimmed vector. Synthetic ids and bytes only. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PlaceImageRekeyTest {
    private lateinit var db: PlacesDatabase
    private val vision = "nomic-embed-vision-v1.5|cls|l2|d=768|l2"
    private val old = "nomic-embed-text-v1.5|mean|ln|d=256|l2+$vision"
    private val new = "nomic-embed-text-v1.5|onnx-q8@e9b6763|wp512|mean|ln|d=256|l2+$vision"

    @Before fun open() { db = PlacesDatabase.inMemory(ApplicationProvider.getApplicationContext()) }
    @After fun close() = db.close()
    private fun pack() = PlacePack(db, null, PlacePack.DEFAULT_BUDGET_BYTES, { 1_000L }, { })
    private fun place(id: String) = PlaceEntity(id, null, "N $id", "monument", 17.36, 78.47, 50, "s", "wikipedia:en", "p", 1L, true, false, 0, 10)
    private fun vec(vararg f: Float) = VectorCodec.encode(floatArrayOf(*f))
    private fun img(id: String, jpeg: Boolean, vector: ByteArray?, space: String?, status: String = ImageState.OK) = PlaceImageEntity(
        id, status, 0, if (jpeg) ByteArray(100) { 7 } else null, 330, 220, "sha", "File:X.jpg", "A", "CC BY-SA 4.0", "u", space, vector?.let { it.size / 4 }, vector, if (vector != null) 1 else null, if (vector != null) 10L else null, 10L, (if (jpeg) 100 else 0) + (vector?.size ?: 0))

    @Test fun theRekeyMovesOnlyCompatibleVectorsAndIsIdempotent() = runBlocking {
        val p = pack(); db.dao().putPlaces(listOf("wd:Q1", "wd:Q2", "wd:Q3", "wd:Q4").map(::place))
        db.dao().putImages(listOf(
            img("wd:Q1", jpeg = true, vector = vec(1f, 0f), space = old),                      // full row
            img("wd:Q2", jpeg = false, vector = vec(0f, 1f), space = old),                     // TRIMMED reference: vector only
            img("wd:Q3", jpeg = true, vector = vec(1f, 1f), space = "siglip2|other|d=768"),    // another model: untouched
            img("wd:Q4", jpeg = true, vector = null, space = null),                            // no vector yet
        ))
        val before = p.imagesOf(listOf("wd:Q1", "wd:Q2", "wd:Q3", "wd:Q4")).associateBy { it.placeId }
        assertEquals(2, p.rekeyImages(new, vision))
        assertEquals("idempotent", 0, p.rekeyImages(new, vision))
        val after = p.imagesOf(listOf("wd:Q1", "wd:Q2", "wd:Q3", "wd:Q4")).associateBy { it.placeId }
        assertEquals(new, after.getValue("wd:Q1").space); assertEquals(new, after.getValue("wd:Q2").space)
        assertEquals("siglip2|other|d=768", after.getValue("wd:Q3").space); assertNull(after.getValue("wd:Q4").space)
        for (id in listOf("wd:Q1", "wd:Q2", "wd:Q3")) assertArrayEquals("vector bytes of $id", before.getValue(id).vector, after.getValue(id).vector)
        assertNull("the trimmed thumbnail stays trimmed", after.getValue("wd:Q2").jpeg)
        assertEquals(setOf("wd:Q1", "wd:Q2"), p.imageVectorsFor(listOf("wd:Q1", "wd:Q2", "wd:Q3"), new).keys)
        assertEquals("the trimmed row is not a fetch candidate for the new space any more", emptyList<String>(), p.needsFetch(new, 3, 10).filter { it == "wd:Q2" })
        assertEquals("(it WAS one for the old key after the re-key moved the identity)", listOf("wd:Q2"), p.needsFetch(old, 3, 10).filter { it == "wd:Q2" })
    }

    @Test fun aLateVectorlessFetchNeverReplacesACompatibleTrimmedVector() = runBlocking {
        val p = pack(); db.dao().putPlaces(listOf(place("wd:Q1"), place("wd:Q2")))
        db.dao().putImages(listOf(img("wd:Q1", jpeg = false, vector = vec(1f, 0f), space = new), img("wd:Q2", jpeg = false, vector = vec(0f, 1f), space = old)))
        // two fetches selected before the re-key land now, vectorless, with the PHYSICAL space of the moment
        assertEquals("Q1 holds a usable vector of the physical space and Q2's old-key vector is compatible (re-keyed under the lock): both replacements are dropped", 0,
            p.putImages(listOf(img("wd:Q1", jpeg = true, vector = null, space = null), img("wd:Q2", jpeg = true, vector = null, space = null)), physicalSpace = new))
        assertNotNull(p.imagesOf(listOf("wd:Q1")).single().vector); assertNull(p.imagesOf(listOf("wd:Q1")).single().jpeg)
        assertNotNull(p.imagesOf(listOf("wd:Q2")).single().vector); assertNull(p.imagesOf(listOf("wd:Q2")).single().jpeg)
        // without a physical space the legacy behaviour is unchanged
        assertEquals(1, p.putImages(listOf(img("wd:Q1", jpeg = true, vector = null, space = null))))
    }

    /** Codex C3-C5 P1-4: the write lock decides from the space of THAT moment: the vectors are re-keyed first, a failed refetch of a row that has a vector is dropped, a fresh thumbnail keeps a compatible vector. */
    @Test fun lateFetchWritesReconcileUnderTheLockAndNeverEraseAVector() = runBlocking {
        val p = pack(); db.dao().putPlaces(listOf("wd:Q1", "wd:Q2", "wd:Q3").map(::place))
        db.dao().putImages(listOf(img("wd:Q1", jpeg = false, vector = vec(1f, 0f), space = old), img("wd:Q2", jpeg = false, vector = vec(0f, 1f), space = old), img("wd:Q3", jpeg = false, vector = vec(1f, 1f), space = "siglip2|x|d=768")))
        val failed = PlaceImageEntity("wd:Q1", ImageState.FAILED, 1, null, null, null, null, null, null, null, null, null, null, null, null, null, 20L, 0)
        val fresh = img("wd:Q2", jpeg = true, vector = null, space = null)
        val freshForeign = img("wd:Q3", jpeg = true, vector = null, space = null)
        // the fetches were selected with a stale space (physicalSpace = old); the lock resolves the space of the moment (new)
        assertEquals("Q1 (failed refetch) and Q2 (compatible vector) are dropped; only Q3 (foreign vector) is replaced", 1, p.putImages(listOf(failed, fresh, freshForeign), physicalSpace = old, currentSpace = { new }))
        val a = p.imagesOf(listOf("wd:Q1", "wd:Q2", "wd:Q3")).associateBy { it.placeId }
        assertEquals(ImageState.OK, a.getValue("wd:Q1").status); assertArrayEquals(vec(1f, 0f), a.getValue("wd:Q1").vector); assertEquals("re-keyed under the lock", new, a.getValue("wd:Q1").space)
        assertArrayEquals("the compatible vector stays", vec(0f, 1f), a.getValue("wd:Q2").vector); assertNull("a trimmed reference stays trimmed", a.getValue("wd:Q2").jpeg); assertEquals(new, a.getValue("wd:Q2").space)
        assertNull("a foreign vector is replaced by the vectorless new row", a.getValue("wd:Q3").vector)
    }

    @Test fun aLateEmbedWriteIsNormalisedToTheCurrentSpaceWhenCompatibleAndRefusedOtherwise() = runBlocking {
        val p = pack(); db.dao().putPlaces(listOf(place("wd:Q1")))
        db.dao().putImages(listOf(img("wd:Q1", jpeg = true, vector = null, space = null)))
        assertEquals(true, p.markEmbedded("wd:Q1", old, floatArrayOf(1f, 0f), 1, 5L, currentSpace = { new })) // the worker started before the re-key
        assertEquals(new, p.imagesOf(listOf("wd:Q1")).single().space)
        assertEquals("another vision model is refused", false, p.markEmbedded("wd:Q1", "siglip2|x|d=768", floatArrayOf(1f, 0f), 1, 6L, currentSpace = { new }))
        assertEquals(new, p.imagesOf(listOf("wd:Q1")).single().space)
    }
}
