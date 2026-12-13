package com.rokid.context.ai.detect

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One detected vehicle in ORIGINAL image pixels. [cls] is the COCO id (2 car, 3 motorcycle, 5 bus, 7 truck). */
data class VehicleBox(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val score: Float, val cls: Int) {
    val area: Float get() = max(0f, x2 - x1) * max(0f, y2 - y1)
    val name: String get() = VehicleDetection.NAMES[cls] ?: cls.toString()
}

/**
 * YOLOX-tiny pre- and post-processing (v1.3.0; contract in PCA-experiments/data/detector-contract.md, Python spike in PCA-experiments/src/python/detect_objects.py): letterbox to 416x416 BGR raw 0-255 with pad 114, decode the
 * 3,549 x 85 output with the grids of strides 8/16/32, score = objectness x class score, keep vehicle classes, class-agnostic NMS (IoU 0.45) so one vehicle gives one box. Pure JVM: no Android, no ONNX Runtime here.
 */
object VehicleDetection {
    const val INPUT = 416
    const val ROWS = 3549
    const val COLS = 85
    val STRIDES = intArrayOf(8, 16, 32)
    val NAMES = mapOf(2 to "car", 3 to "motorcycle", 5 to "bus", 7 to "truck")
    const val SCORE_THRESHOLD = 0.35f
    const val NMS_IOU = 0.45f
    /** A box smaller than this share of the frame is clutter (a grille, a headlight). */
    const val MIN_AREA_FRACTION = 0.02f

    class Letterboxed(val tensor: FloatArray, val ratio: Float)

    /** [rgb] is width*height*3 (R,G,B per pixel, row-major). Returns CHW float32 BGR 0-255, the image at the top-left, Pillow-compatible bilinear resize (antialiased when shrinking), pad value 114. */
    fun letterbox(rgb: ByteArray, width: Int, height: Int): Letterboxed {
        require(rgb.size == width * height * 3) { "rgb size" }
        val r = min(INPUT.toFloat() / width, INPUT.toFloat() / height)
        val nw = max(1, (width * r).roundToInt()); val nh = max(1, (height * r).roundToInt())
        val resized = resizeBilinear(rgb, width, height, nw, nh)
        val plane = INPUT * INPUT
        val t = FloatArray(3 * plane) { 114f }
        for (y in 0 until nh) for (x in 0 until nw) for (c in 0 until 3) t[c * plane + y * INPUT + x] = resized[(y * nw + x) * 3 + (2 - c)] // tensor channel 0 = B: the source holds R,G,B
        return Letterboxed(t, r)
    }

    /** Pillow's `Image.resize(..., BILINEAR)`: a triangle filter whose support grows with the shrink factor (so a downscale averages the source pixels instead of sampling four), horizontal pass then vertical. */
    fun resizeBilinear(src: ByteArray, w: Int, h: Int, nw: Int, nh: Int): FloatArray {
        val mid = FloatArray(nw * h * 3)
        val hx = weights(w, nw)
        for (y in 0 until h) for (x in 0 until nw) {
            val (start, ws) = hx[x]
            for (c in 0 until 3) { var acc = 0f; for (k in ws.indices) acc += ws[k] * (src[(y * w + start + k) * 3 + c].toInt() and 0xFF); mid[(y * nw + x) * 3 + c] = acc }
        }
        val out = FloatArray(nw * nh * 3)
        val vy = weights(h, nh)
        for (y in 0 until nh) {
            val (start, ws) = vy[y]
            for (x in 0 until nw) for (c in 0 until 3) { var acc = 0f; for (k in ws.indices) acc += ws[k] * mid[((start + k) * nw + x) * 3 + c]; out[(y * nw + x) * 3 + c] = acc }
        }
        return out
    }

    private fun weights(inSize: Int, outSize: Int): List<Pair<Int, FloatArray>> {
        val scale = inSize.toFloat() / outSize; val filterScale = max(scale, 1f); val support = filterScale // triangle support is 1 * filterScale
        return List(outSize) { xx ->
            val center = (xx + 0.5f) * scale
            val xmin = max(0, (center - support + 0.5f).toInt()); val xmax = min(inSize, (center + support + 0.5f).toInt())
            val ws = FloatArray(max(1, xmax - xmin)) { k -> val d = (k + xmin - center + 0.5f) / filterScale; max(0f, 1f - kotlin.math.abs(d)) }
            val sum = ws.sum(); if (sum > 0f) for (i in ws.indices) ws[i] /= sum else ws[0] = 1f
            xmin to ws
        }
    }

    /** [out] is the model output flattened row-major (3549 x 85). [width] and [height] are the original image's; boxes under [MIN_AREA_FRACTION] of the frame are dropped. */
    fun decode(out: FloatArray, ratio: Float, width: Int, height: Int, threshold: Float = SCORE_THRESHOLD): List<VehicleBox> {
        require(out.size == ROWS * COLS) { "output size ${out.size}" }
        val found = ArrayList<VehicleBox>()
        var row = 0
        for (stride in STRIDES) {
            val n = INPUT / stride
            for (gy in 0 until n) for (gx in 0 until n) {
                val o = row * COLS; row++
                val obj = out[o + 4]
                if (obj < threshold) continue // the class score is at most 1, so the product cannot reach the threshold
                var best = -1; var bestScore = 0f
                for (cls in NAMES.keys) { val s = obj * out[o + 5 + cls]; if (s > bestScore) { bestScore = s; best = cls } }
                if (best < 0 || bestScore < threshold) continue
                // a non-vehicle class that beats every vehicle class makes this cell not a vehicle
                var other = 0f
                for (c in 0 until 80) if (c !in NAMES) other = max(other, obj * out[o + 5 + c])
                if (other > bestScore) continue
                val cx = (out[o] + gx) * stride; val cy = (out[o + 1] + gy) * stride
                val w = exp(out[o + 2]) * stride; val h = exp(out[o + 3]) * stride
                found += VehicleBox((cx - w / 2) / ratio, (cy - h / 2) / ratio, (cx + w / 2) / ratio, (cy + h / 2) / ratio, bestScore, best)
            }
        }
        return nms(found).filter { it.area / (width.toFloat() * height) >= MIN_AREA_FRACTION }
    }

    /** Class-agnostic NMS across the vehicle classes: one box per vehicle. */
    fun nms(boxes: List<VehicleBox>, iou: Float = NMS_IOU): List<VehicleBox> {
        val keep = ArrayList<VehicleBox>()
        for (b in boxes.sortedByDescending { it.score }) if (keep.all { iou(b, it) < iou }) keep += b
        return keep
    }

    fun iou(a: VehicleBox, b: VehicleBox): Float {
        val ix = max(0f, min(a.x2, b.x2) - max(a.x1, b.x1)); val iy = max(0f, min(a.y2, b.y2) - max(a.y1, b.y1))
        val inter = ix * iy
        return inter / (a.area + b.area - inter + 1e-9f)
    }
}
