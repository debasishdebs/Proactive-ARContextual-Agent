package com.rokid.context.ai.detect

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One recognised line of text in ORIGINAL pixels. */
data class OcrLine(val text: String, val confidence: Float, val x1: Int, val y1: Int, val x2: Int, val y2: Int)

/**
 * The pure parts of the simplified PP-OCR (v1.3.1; Python reference PCA-experiments/src/python/ocr_simple.py, fixtures from it in OcrPostprocessTest): detector input size, the probability-map-to-boxes step (axis-aligned boxes, so
 * horizontal text: plates, signs, flat and desk numbers; rotated text is a later patch), the recogniser input width and the greedy CTC decode. No Android and no ONNX Runtime here.
 */
object OcrPostprocess {
    const val LIMIT_SIDE_MIN = 736
    /** Phone-side guard (not in the Python reference, whose photos are 480x640): the longer side is capped so one wide crop cannot allocate hundreds of MB. */
    const val LIMIT_SIDE_MAX = 1280
    const val THRESH = 0.3f
    const val BOX_THRESH = 0.5f
    const val UNCLIP = 1.6
    const val MIN_SIDE = 3
    const val REC_HEIGHT = 48
    val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    /**
     * (height, width) of the detector input: the shorter side is at least 736 (the reference), both are rounded to a multiple of 32 with HALF-EVEN rounding like Python's `round` (at least 32), and the longer side is capped at
     * [LIMIT_SIDE_MAX] on this phone.
     */
    fun detSize(h: Int, w: Int): Pair<Int, Int> {
        var ratio = if (min(h, w) < LIMIT_SIDE_MIN) LIMIT_SIDE_MIN.toDouble() / min(h, w) else 1.0
        if (max(h, w) * ratio > LIMIT_SIDE_MAX) ratio = LIMIT_SIDE_MAX.toDouble() / max(h, w)
        fun side(x: Int) = max(Math.rint((x * ratio).toInt() / 32.0).toInt() * 32, 32)
        return side(h) to side(w)
    }

    /** OpenCV `INTER_LINEAR` (half-pixel centres, no antialiasing) on an R,G,B byte image; returns B,G,R floats 0-255, H x W x 3 row-major (the PaddleOCR convention keeps BGR). */
    fun resizeBgr(rgb: ByteArray, w: Int, h: Int, nw: Int, nh: Int): FloatArray {
        val out = FloatArray(nw * nh * 3)
        val fx = w.toFloat() / nw; val fy = h.toFloat() / nh
        for (y in 0 until nh) {
            val sy = ((y + 0.5f) * fy - 0.5f).coerceIn(0f, h - 1f); val y0 = sy.toInt(); val y1 = min(y0 + 1, h - 1); val wy = sy - y0
            for (x in 0 until nw) {
                val sx = ((x + 0.5f) * fx - 0.5f).coerceIn(0f, w - 1f); val x0 = sx.toInt(); val x1 = min(x0 + 1, w - 1); val wx = sx - x0
                for (c in 0 until 3) {
                    val ch = 2 - c
                    val a = rgb[(y0 * w + x0) * 3 + ch].toInt() and 0xFF; val b = rgb[(y0 * w + x1) * 3 + ch].toInt() and 0xFF
                    val d = rgb[(y1 * w + x0) * 3 + ch].toInt() and 0xFF; val e = rgb[(y1 * w + x1) * 3 + ch].toInt() and 0xFF
                    out[(y * nw + x) * 3 + c] = (a * (1 - wx) + b * wx) * (1 - wy) + (d * (1 - wx) + e * wx) * wy
                }
            }
        }
        return out
    }

    /** CHW float tensor for the detector: BGR planes, (v/255 - mean)/std with the RGB mean and std (PaddleOCR's own convention). [bgr] is H x W x 3 as [resizeBgr] returns. */
    fun detTensor(bgr: FloatArray, h: Int, w: Int): FloatArray {
        val t = FloatArray(3 * h * w)
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until 3) t[c * h * w + y * w + x] = (bgr[(y * w + x) * 3 + c] / 255f - MEAN[c]) / STD[c]
        return t
    }

    /**
     * Probability map [prob] (h x w, row-major) to axis-aligned boxes (x1, y1, x2, y2) in original pixels, reading order. Threshold 0.3, a 2x2 dilation (the window covers the pixel and its upper-left neighbours, OpenCV's
     * anchor for an even kernel), 8-connected components, boxes smaller than 3 px or with a mean probability under 0.5 over the (dilated) component dropped, each box grown by area*1.6/perimeter, scaled by [sy]/[sx] and clipped.
     * The score is the mean over the component's own pixels, which equals OpenCV's filled-contour mean for a solid blob (it ignores holes).
     */
    fun boxes(prob: FloatArray, h: Int, w: Int, origW: Int, origH: Int, sy: Float, sx: Float): List<IntArray> {
        val on = BooleanArray(h * w) { prob[it] > THRESH }
        val dil = BooleanArray(h * w)
        for (y in 0 until h) for (x in 0 until w) dil[y * w + x] = on[y * w + x] || (x > 0 && on[y * w + x - 1]) || (y > 0 && on[(y - 1) * w + x]) || (x > 0 && y > 0 && on[(y - 1) * w + x - 1])
        val seen = BooleanArray(h * w); val out = ArrayList<IntArray>(); val stack = IntArray(h * w)
        for (start in 0 until h * w) {
            if (!dil[start] || seen[start]) continue
            var sp = 0; stack[sp++] = start; seen[start] = true
            var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
            while (sp > 0) {
                val p = stack[--sp]; val py = p / w; val px = p % w
                x0 = min(x0, px); x1 = max(x1, px); y0 = min(y0, py); y1 = max(y1, py);
                for (dy in -1..1) for (dx in -1..1) {
                    val ny = py + dy; val nx = px + dx
                    if (ny < 0 || nx < 0 || ny >= h || nx >= w) continue
                    val q = ny * w + nx
                    if (dil[q] && !seen[q]) { seen[q] = true; stack[sp++] = q }
                }
            }
            val bw = x1 - x0 + 1; val bh = y1 - y0 + 1
            if (min(bw, bh) < MIN_SIDE || filledMean(prob, dil, w, x0, y0, bw, bh) < BOX_THRESH) continue
            val d = bw * bh * UNCLIP / (2.0 * (bw + bh))
            val ax1 = ((x0 - d) * sx).toInt().coerceAtLeast(0); val ay1 = ((y0 - d) * sy).toInt().coerceAtLeast(0)
            val ax2 = ((x0 + bw + d) * sx).toInt().coerceAtMost(origW); val ay2 = ((y0 + bh + d) * sy).toInt().coerceAtMost(origH)
            if (ax2 - ax1 > MIN_SIDE && ay2 - ay1 > MIN_SIDE) out += intArrayOf(ax1, ay1, ax2, ay2)
        }
        return out.sortedWith(compareBy({ it[1] / 10 }, { it[0] }))
    }

    /**
     * The mean probability over the component's FILLED shape inside its bounding box: background pixels that cannot be reached from the box edge are holes of the shape and count, like OpenCV's `fillPoly` of the outer contour
     * (a ring of high probability around a low centre scores low, as in the reference). [dil] is the dilated bitmap, [w] its row length.
     */
    private fun filledMean(prob: FloatArray, dil: BooleanArray, w: Int, x0: Int, y0: Int, bw: Int, bh: Int): Double {
        val inBox = BooleanArray(bw * bh) { dil[(y0 + it / bw) * w + x0 + it % bw] }          // this component's pixels (the box can also hold other components: they count as background here)
        val outside = BooleanArray(bw * bh); val q = IntArray(bw * bh); var qs = 0; var qe = 0
        fun seed(i: Int) { if (!inBox[i] && !outside[i]) { outside[i] = true; q[qe++] = i } }
        for (x in 0 until bw) { seed(x); seed((bh - 1) * bw + x) }
        for (y in 0 until bh) { seed(y * bw); seed(y * bw + bw - 1) }
        while (qs < qe) {
            val i = q[qs++]; val y = i / bw; val x = i % bw
            if (x > 0) seed(i - 1); if (x < bw - 1) seed(i + 1); if (y > 0) seed(i - bw); if (y < bh - 1) seed(i + bw)
        }
        var sum = 0.0; var n = 0
        for (i in 0 until bw * bh) if (!outside[i]) { sum += prob[(y0 + i / bw) * w + x0 + i % bw]; n++ }
        return if (n == 0) 0.0 else sum / n
    }

    /** Width of the recogniser input for a crop of [h] x [w]: 48 high, the aspect kept. */
    fun recInputWidth(h: Int, w: Int): Int = max(1, ceil(REC_HEIGHT.toDouble() * w / h).toInt())

    /** CHW tensor for the recogniser: (v/255 - 0.5)/0.5 over B,G,R planes. [bgr] is H x W x 3 as [resizeBgr] returns. */
    fun recTensor(bgr: FloatArray, h: Int, w: Int): FloatArray {
        val t = FloatArray(3 * h * w)
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until 3) t[c * h * w + y * w + x] = (bgr[(y * w + x) * 3 + c] / 255f - 0.5f) / 0.5f
        return t
    }

    /** Greedy CTC over [steps] x [classes] probabilities (row-major): argmax per step, drop blanks (index 0) and repeats; the confidence is the mean of the kept steps' best probability. [chars] has the blank at index 0. */
    fun ctcDecode(probs: FloatArray, steps: Int, classes: Int, chars: List<String>): Pair<String, Float> {
        val sb = StringBuilder(); var conf = 0f; var kept = 0; var prev = -1
        for (t in 0 until steps) {
            var best = 0; var bp = probs[t * classes]
            for (c in 1 until classes) { val v = probs[t * classes + c]; if (v > bp) { bp = v; best = c } }
            if (best != 0 && best != prev) { sb.append(chars[best]); conf += bp; kept++ }
            prev = best
        }
        return sb.toString() to (if (kept == 0) 0f else conf / kept)
    }
}
