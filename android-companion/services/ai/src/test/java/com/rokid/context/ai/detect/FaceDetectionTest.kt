package com.rokid.context.ai.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixtures from PCA-experiments/src/python/face_ort.py (similarity) and hand-built model outputs (decode). */
class FaceDetectionTest {
    @Test fun similarityMatchesTheReference() {
        val src = floatArrayOf(60f, 80f, 120f, 78f, 90f, 110f, 68f, 140f, 112f, 138f)
        val m = FaceDetection.similarity(src)
        val ref = floatArrayOf(0.6497f, -0.0065f, -1.7372f, 0.0065f, 0.6497f, 0.3678f)
        for (i in 0 until 6) assertEquals("m[$i]", ref[i], m[i], 2e-3f)
    }

    @Test fun similarityRecoversAKnownTransform() {
        val th = 0.3; val s = 1.7; val t = FaceDetection.TEMPLATE
        val dst = FloatArray(10) { i -> val x = t[i / 2 * 2]; val y = t[i / 2 * 2 + 1]; if (i % 2 == 0) (s * (Math.cos(th) * x - Math.sin(th) * y) + 12).toFloat() else (s * (Math.sin(th) * x + Math.cos(th) * y) - 5).toFloat() }
        val m = FaceDetection.similarity(t, dst)
        for (i in 0 until 5) { val x = t[2 * i]; val y = t[2 * i + 1]; assertEquals(dst[2 * i], m[0] * x + m[1] * y + m[2], 1e-2f); assertEquals(dst[2 * i + 1], m[3] * x + m[4] * y + m[5], 1e-2f) }
    }

    private fun outputs(): Map<String, FloatArray> = mapOf(
        "cls_8" to FloatArray(6400), "obj_8" to FloatArray(6400), "bbox_8" to FloatArray(6400 * 4), "kps_8" to FloatArray(6400 * 10),
        "cls_16" to FloatArray(1600), "obj_16" to FloatArray(1600), "bbox_16" to FloatArray(1600 * 4), "kps_16" to FloatArray(1600 * 10),
        "cls_32" to FloatArray(400), "obj_32" to FloatArray(400), "bbox_32" to FloatArray(400 * 4), "kps_32" to FloatArray(400 * 10),
    )

    @Test fun decodesOneFaceIntoOriginalPixels() {
        val o = outputs(); val i = 10 * 80 + 20            // stride 8: row 10, col 20
        o.getValue("cls_8")[i] = 0.9f; o.getValue("obj_8")[i] = 0.9f
        val bb = o.getValue("bbox_8"); bb[i * 4] = 0.5f; bb[i * 4 + 1] = 0.5f; bb[i * 4 + 2] = Math.log(4.0).toFloat(); bb[i * 4 + 3] = Math.log(5.0).toFloat()
        val f = FaceDetection.decode(o, ratio = 0.5f).single()
        assertEquals((164f - 16f) / 0.5f, f.x, 1e-2f); assertEquals((84f - 20f) / 0.5f, f.y, 1e-2f); assertEquals(64f, f.w, 1e-2f); assertEquals(80f, f.h, 1e-2f); assertEquals(0.9f, f.score, 1e-4f)
        assertEquals("landmark 0 is the cell origin scaled back", (20 * 8) / 0.5f, f.landmarks[0], 1e-2f)
    }

    @Test fun weakAndOverlappingFacesAreDropped() {
        val o = outputs()
        fun put(stride: Int, cols: Int, row: Int, col: Int, score: Float) { val i = row * cols + col; o.getValue("cls_$stride")[i] = score; o.getValue("obj_$stride")[i] = score
            val bb = o.getValue("bbox_$stride"); bb[i * 4 + 2] = Math.log(4.0).toFloat(); bb[i * 4 + 3] = Math.log(4.0).toFloat() }
        put(8, 80, 10, 20, 0.95f); put(8, 80, 10, 21, 0.8f)    // the second overlaps the first strongly
        put(8, 80, 40, 60, 0.6f)                                // below the 0.7 threshold
        assertEquals(1, FaceDetection.decode(o, 1f).size)
    }

    @Test fun inputIsBgrPaddedAtTheTopLeft() {
        val rgb = ByteArray(2 * 2 * 3) { i -> if (i % 3 == 0) 255.toByte() else 0 }     // red 2x2 image
        val inp = FaceDetection.input(rgb, 2, 2); assertEquals(320f, inp.ratio, 1e-3f)
        assertEquals("blue plane is 0", 0f, inp.tensor[0], 1e-3f); assertEquals("red plane is 255 inside", 255f, inp.tensor[2 * 640 * 640 + 5], 1e-3f)
    }

    @Test fun alignedCropOfAnIdentityPlacementCopiesThePixels() {
        // landmarks equal to the template: the transform is the identity, so a 112x112 image comes through unchanged
        val w = 112; val h = 112; val rgb = ByteArray(w * h * 3) { (it % 251).toByte() }
        val out = FaceDetection.alignCrop(rgb, w, h, FaceDetection.TEMPLATE)
        for (k in listOf(0, 500, 5000, 12000)) assertEquals((rgb[k * 3].toInt() and 0xFF).toFloat(), out[k], 1.5f)
    }

    @Test fun cosineOfNormalisedVectors() {
        val a = FaceDetection.normalize(floatArrayOf(3f, 4f)); assertEquals(1f, FaceDetection.cosine(a, a), 1e-5f); assertTrue(FaceDetection.cosine(a, floatArrayOf(-a[1], a[0])) < 1e-5f)
    }

    /** Review: a NON-square image leaves the right part of the 640x640 tensor zero (padding), all three planes. */
    @Test fun aWideImageIsScaledToFitAndZeroPaddedBelow() {
        val rgb = ByteArray(4 * 2 * 3) { 200.toByte() }                                  // 4 x 2: ratio 160, scaled to 640 x 320
        val inp = FaceDetection.input(rgb, 4, 2); assertEquals(160f, inp.ratio, 1e-3f)
        val plane = 640 * 640
        for (c in 0 until 3) { assertEquals(200f, inp.tensor[c * plane + 100 * 640 + 300], 1e-2f); assertEquals("below the image is padding", 0f, inp.tensor[c * plane + 400 * 640 + 300], 1e-3f) }
    }

    /** Review: landmarks = template + (10, 5) means the aligned face is the source shifted by (+10, +5): aligned(x, y) = src(x + 10, y + 5), on every channel. */
    @Test fun alignmentAppliesTheRightDirectionAndShiftOnAllChannels() {
        val w = 160; val h = 160; val rgb = ByteArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) { rgb[(y * w + x) * 3] = x.toByte(); rgb[(y * w + x) * 3 + 1] = y.toByte(); rgb[(y * w + x) * 3 + 2] = (x + y).toByte() }
        val lm = FloatArray(10) { FaceDetection.TEMPLATE[it] + if (it % 2 == 0) 10f else 5f }
        val out = FaceDetection.alignCrop(rgb, w, h, lm)
        for ((x, y) in listOf(0 to 0, 50 to 40, 100 to 90)) {
            assertEquals("R", (x + 10).toFloat(), out[0 * 112 * 112 + y * 112 + x], 0.6f); assertEquals("G", (y + 5).toFloat(), out[1 * 112 * 112 + y * 112 + x], 0.6f); assertEquals("B", (x + y + 15).toFloat(), out[2 * 112 * 112 + y * 112 + x], 0.6f)
        }
    }

    @Test fun outsideTheSourceImageIsBlackLikeOpenCvsBorder() {
        val w = 30; val h = 30; val rgb = ByteArray(w * h * 3) { 255.toByte() }
        val out = FaceDetection.alignCrop(rgb, w, h, FaceDetection.TEMPLATE)    // identity placement of a 30x30 image: the rest of the 112x112 is outside
        assertEquals(0f, out[100 * 112 + 100], 1e-3f)
    }

    @Test fun aWholeImageCropAlignsToTheIdentityForASquareAndScalesForAnyOtherSize() {
        val sq = FaceDetection.similarity(FaceDetection.wholeImageLandmarks(112, 112))
        assertEquals(1f, sq[0], 1e-4f); assertEquals(0f, sq[1], 1e-4f); assertEquals(0f, sq[2], 1e-3f); assertEquals(0f, sq[5], 1e-3f)
        val big = FaceDetection.similarity(FaceDetection.wholeImageLandmarks(224, 224))
        assertEquals(0.5f, big[0], 1e-4f)
    }
}
