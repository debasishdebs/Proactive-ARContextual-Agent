package com.rokid.context.ai.detect

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One face in ORIGINAL pixels: [score] is the detector's (sqrt of class x objectness), [landmarks] are right eye, left eye, nose, right and left mouth corner as x,y pairs (10 floats). */
class FaceBox(val x: Float, val y: Float, val w: Float, val h: Float, val score: Float, val landmarks: FloatArray)

/**
 * The pure parts of YuNet (detector) and SFace (recogniser) for v1.4 (Python reference PCA-experiments/src/python/face_ort.py, validated against OpenCV on the owner's photos: 297 of 300 face counts agree and embedding
 * cosine is 1.0 at the median). YuNet input is a fixed 1x3x640x640 tensor: the image scaled to fit, top-left, zero padded. No Android and no ONNX Runtime here.
 */
object FaceDetection {
    const val SIZE = 640
    val STRIDES = intArrayOf(8, 16, 32)
    const val SCORE_THRESHOLD = 0.7f
    const val NMS_IOU = 0.3f
    /** The standard 112x112 alignment template (ArcFace): right eye, left eye, nose, right mouth corner, left mouth corner. */
    val TEMPLATE = floatArrayOf(38.2946f, 51.6963f, 73.5318f, 51.5014f, 56.0252f, 71.7366f, 41.5493f, 92.3655f, 70.7299f, 92.2041f)

    class Input(val tensor: FloatArray, val ratio: Float)

    /** CHW float tensor, B,G,R planes 0-255 (OpenCV order), image scaled by min(640/w, 640/h) (OpenCV bilinear), top-left, zero padded. */
    fun input(rgb: ByteArray, w: Int, h: Int): Input {
        val r = min(SIZE.toFloat() / w, SIZE.toFloat() / h)
        val nw = max(1, (w * r).roundToInt()); val nh = max(1, (h * r).roundToInt())
        val bgr = OcrPostprocess.resizeBgr(rgb, w, h, nw, nh)
        val plane = SIZE * SIZE; val t = FloatArray(3 * plane)
        for (y in 0 until nh) for (x in 0 until nw) for (c in 0 until 3) t[c * plane + y * SIZE + x] = bgr[(y * nw + x) * 3 + c]
        return Input(t, r)
    }

    /** [out] maps the model's output names (`cls_8`, `obj_8`, `bbox_8`, `kps_8`, and the 16 and 32 ones) to their flattened arrays. Faces above [SCORE_THRESHOLD], NMS at [NMS_IOU], in original pixels. */
    fun decode(out: Map<String, FloatArray>, ratio: Float): List<FaceBox> {
        val found = ArrayList<FaceBox>()
        for (s in STRIDES) {
            val cols = SIZE / s; val cls = out.getValue("cls_$s"); val obj = out.getValue("obj_$s"); val bb = out.getValue("bbox_$s"); val kp = out.getValue("kps_$s")
            for (i in cls.indices) {
                val score = sqrt(cls[i].coerceIn(0f, 1f) * obj[i].coerceIn(0f, 1f))
                if (score < SCORE_THRESHOLD) continue
                val row = i / cols; val col = i % cols
                val cx = (col + bb[i * 4]) * s; val cy = (row + bb[i * 4 + 1]) * s
                val bw = exp(bb[i * 4 + 2]) * s; val bh = exp(bb[i * 4 + 3]) * s
                val lm = FloatArray(10) { k -> if (k % 2 == 0) ((kp[i * 10 + k] + col) * s) / ratio else ((kp[i * 10 + k] + row) * s) / ratio }
                found += FaceBox((cx - bw / 2) / ratio, (cy - bh / 2) / ratio, bw / ratio, bh / ratio, score, lm)
            }
        }
        val keep = ArrayList<FaceBox>()
        for (f in found.sortedByDescending { it.score }) if (keep.all { iou(f, it) < NMS_IOU }) keep += f
        return keep
    }

    fun iou(a: FaceBox, b: FaceBox): Float {
        val ix = max(0f, min(a.x + a.w, b.x + b.w) - max(a.x, b.x)); val iy = max(0f, min(a.y + a.h, b.y + b.h) - max(a.y, b.y)); val i = ix * iy
        return i / (a.w * a.h + b.w * b.h - i + 1e-9f)
    }

    /** The 2x3 matrix [a, -b, tx; b, a, ty] of the least-squares similarity transform (uniform scale, rotation, translation) mapping the five [src] landmarks (x,y pairs) onto [dst]. Closed form, no reflection. */
    fun similarity(src: FloatArray, dst: FloatArray = TEMPLATE): FloatArray {
        val n = src.size / 2
        var msx = 0.0; var msy = 0.0; var mdx = 0.0; var mdy = 0.0
        for (i in 0 until n) { msx += src[2 * i]; msy += src[2 * i + 1]; mdx += dst[2 * i]; mdy += dst[2 * i + 1] }
        msx /= n; msy /= n; mdx /= n; mdy /= n
        var num1 = 0.0; var num2 = 0.0; var den = 0.0
        for (i in 0 until n) {
            val x = src[2 * i] - msx; val y = src[2 * i + 1] - msy; val u = dst[2 * i] - mdx; val v = dst[2 * i + 1] - mdy
            num1 += u * x + v * y; num2 += v * x - u * y; den += x * x + y * y
        }
        val a = num1 / den; val b = num2 / den
        return floatArrayOf(a.toFloat(), (-b).toFloat(), (mdx - (a * msx - b * msy)).toFloat(), b.toFloat(), a.toFloat(), (mdy - (b * msx + a * msy)).toFloat())
    }

    /** The aligned 112x112 face as a CHW float tensor, R,G,B planes 0-255 (SFace's input): the source image is sampled bilinearly through the inverse of [similarity]; outside the image is 0 (OpenCV's `warpAffine` border). */
    fun alignCrop(rgb: ByteArray, w: Int, h: Int, landmarks: FloatArray): FloatArray {
        val m = similarity(landmarks); val a = m[0]; val b = -m[1]; val det = a * a + b * b
        val ia = a / det; val ib = b / det                                      // inverse of [a -b; b a] is [ia ib; -ib ia]
        val out = FloatArray(3 * 112 * 112)
        for (y in 0 until 112) for (x in 0 until 112) {
            val px = x - m[2]; val py = y - m[5]
            val sx = ia * px + ib * py; val sy = -ib * px + ia * py
            val x0 = Math.floor(sx.toDouble()).toInt(); val y0 = Math.floor(sy.toDouble()).toInt(); val fx = sx - x0; val fy = sy - y0
            for (c in 0 until 3) {
                fun px(xx: Int, yy: Int) = if (xx < 0 || yy < 0 || xx >= w || yy >= h) 0f else (rgb[(yy * w + xx) * 3 + c].toInt() and 0xFF).toFloat()
                out[c * 112 * 112 + y * 112 + x] = (px(x0, y0) * (1 - fx) + px(x0 + 1, y0) * fx) * (1 - fy) + (px(x0, y0 + 1) * (1 - fx) + px(x0 + 1, y0 + 1) * fx) * fy
            }
        }
        return out
    }

    /** Landmarks that make [alignCrop] sample a whole image (already a tight face crop) as the face: the template points scaled to the image. */
    fun wholeImageLandmarks(w: Int, h: Int): FloatArray = FloatArray(10) { k -> TEMPLATE[k] * (if (k % 2 == 0) w else h) / 112f }

    fun normalize(v: FloatArray): FloatArray { var s = 0.0; for (x in v) s += x * x; val n = (sqrt(s) + 1e-9).toFloat(); return FloatArray(v.size) { v[it] / n } }

    fun cosine(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s }
}
