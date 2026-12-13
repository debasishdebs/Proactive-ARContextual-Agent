package com.rokid.context.ai.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleDetectionTest {
    private fun blank() = FloatArray(VehicleDetection.ROWS * VehicleDetection.COLS)
    /** Puts one prediction at a stride-8 grid cell: raw cx/cy offsets 0.5, size raw ln(w/8). */
    private fun put(out: FloatArray, gx: Int, gy: Int, wPx: Float, cls: Int, obj: Float, clsScore: Float) {
        val o = (gy * 52 + gx) * VehicleDetection.COLS
        out[o] = 0.5f; out[o + 1] = 0.5f; out[o + 2] = kotlin.math.ln(wPx / 8f); out[o + 3] = kotlin.math.ln(wPx / 8f); out[o + 4] = obj; out[o + 5 + cls] = clsScore
    }

    @Test fun decodesOneVehicleIntoOriginalPixels() {
        val out = blank(); put(out, gx = 10, gy = 10, wPx = 80f, cls = 2, obj = 0.9f, clsScore = 0.9f)
        val b = VehicleDetection.decode(out, ratio = 0.5f, width = 832, height = 832).single()
        assertEquals("car", b.name); assertEquals(0.81f, b.score, 1e-4f)
        assertEquals(88f, b.x1, 1e-3f); assertEquals(248f, b.x2, 1e-3f) // (84 -/+ 40) / 0.5
    }

    @Test fun oneVehicleGivesOneBoxEvenWhenTwoClassesFire() { // the spike saw a "truck" box over the same car
        val out = blank(); put(out, 10, 10, 80f, 2, 0.9f, 0.9f); put(out, 11, 10, 80f, 7, 0.8f, 0.6f)
        assertEquals(listOf("car"), VehicleDetection.decode(out, 1f, 416, 416).map { it.name })
    }

    @Test fun twoSeparateVehiclesGiveTwoBoxes() {
        val out = blank(); put(out, 5, 20, 60f, 2, 0.9f, 0.9f); put(out, 40, 20, 60f, 2, 0.9f, 0.8f)
        assertEquals(2, VehicleDetection.decode(out, 1f, 416, 416).size)
    }

    @Test fun tinyBoxesAreClutterAndLowScoresAreDropped() {
        val out = blank(); put(out, 10, 10, 16f, 2, 0.9f, 0.9f); put(out, 30, 30, 80f, 2, 0.4f, 0.5f)
        assertTrue(VehicleDetection.decode(out, 1f, 416, 416).isEmpty())
    }

    @Test fun aNonVehicleClassThatWinsIsNotAVehicle() {
        val out = blank(); put(out, 10, 10, 80f, 2, 0.9f, 0.5f); out[(10 * 52 + 10) * VehicleDetection.COLS + 5 + 0] = 0.95f // class 0 = person beats the car score
        assertTrue(VehicleDetection.decode(out, 1f, 416, 416).isEmpty())
    }

    @Test fun letterboxKeepsTheAspectPadsWith114AndSwapsToBgr() {
        val w = 200; val h = 100; val rgb = ByteArray(w * h * 3) { i -> if (i % 3 == 0) 255.toByte() else 0 } // pure red
        val l = VehicleDetection.letterbox(rgb, w, h)
        assertEquals(2.08f, l.ratio, 1e-3f)
        val plane = 416 * 416
        assertEquals("red lands in the R plane (index 2)", 255f, l.tensor[2 * plane + 10 * 416 + 10], 1e-3f)
        assertEquals("blue plane is 0", 0f, l.tensor[10 * 416 + 10], 1e-3f)
        assertEquals("the bottom is padding", 114f, l.tensor[400 * 416 + 10], 1e-3f)
    }

    /** Parity with Pillow (fixtures generated with PIL Image.resize BILINEAR): a downscale averages the source, it does not sample four pixels. */
    @Test fun downscalingMatchesPillowOnAlternatingColumns() {
        val w = 24; val h = 24; val src = ByteArray(w * h * 3) { i -> if ((i / 3) % w % 2 == 1) 255.toByte() else 0 }
        val out = VehicleDetection.resizeBilinear(src, w, h, 8, 8)
        val expected = floatArrayOf(128f, 113f, 142f, 113f, 142f, 113f, 142f, 128f)
        for (x in 0 until 8) assertEquals("column $x", expected[x], out[x * 3], 1.5f)
    }

    @Test fun nonIntegerDownscaleMatchesPillowOnAGradient() {
        val w = 10; val h = 6; val src = ByteArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) { src[(y * w + x) * 3] = (x * 25).toByte(); src[(y * w + x) * 3 + 1] = (y * 40).toByte(); src[(y * w + x) * 3 + 2] = ((x * 7 + y * 13) % 256).toByte() }
        val out = VehicleDetection.resizeBilinear(src, w, h, 4, 3)
        val r = floatArrayOf(25f, 81f, 144f, 200f); for (x in 0 until 4) assertEquals(r[x], out[x * 3], 1.5f)
        val g = floatArrayOf(29f, 100f, 171f); for (y in 0 until 3) assertEquals(g[y], out[y * 4 * 3 + 1], 1.5f)
        assertEquals(56f, out[(1 * 4 + 1) * 3 + 2], 1.5f)
    }
}
