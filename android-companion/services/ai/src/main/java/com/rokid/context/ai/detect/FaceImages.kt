package com.rokid.context.ai.detect

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/** A decoded photo: R,G,B bytes, upright. */
class FaceImage(val rgb: ByteArray, val w: Int, val h: Int)

/** Android image work for enrolment: JPEG to upright RGB (a gallery photo may carry an EXIF rotation) and a small JPEG thumbnail of a face. Kept apart so [FaceEnrolment] is tested without it. */
object FaceImages {
    const val MAX_SIDE = 1280
    const val THUMB_SIDE = 96

    fun decode(jpeg: ByteArray): FaceImage? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, it) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1; while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val degrees = when (runCatching { ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }.getOrDefault(1)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f; ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f
        }
        if (degrees != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(degrees) }, true)
        val w = bmp.width; val h = bmp.height; val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h); bmp.recycle()
        val out = ByteArray(w * h * 3)
        for (i in px.indices) { out[i * 3] = (px[i] shr 16).toByte(); out[i * 3 + 1] = (px[i] shr 8).toByte(); out[i * 3 + 2] = px[i].toByte() }
        FaceImage(out, w, h)
    }.getOrNull()

    /** The face [box] grown by 25 % each side (the whole image when [box] is null), at most [THUMB_SIDE] px on the longer side, as JPEG; null when it cannot be made. */
    fun thumbnail(img: FaceImage, box: FaceBox?): ByteArray? = runCatching {
        val mx = (box?.w ?: 0f) * 0.25f; val my = (box?.h ?: 0f) * 0.25f
        val x1 = if (box == null) 0 else (box.x - mx).toInt().coerceIn(0, img.w - 1); val y1 = if (box == null) 0 else (box.y - my).toInt().coerceIn(0, img.h - 1)
        val x2 = if (box == null) img.w else (box.x + box.w + mx).toInt().coerceIn(x1 + 1, img.w); val y2 = if (box == null) img.h else (box.y + box.h + my).toInt().coerceIn(y1 + 1, img.h)
        val cw = x2 - x1; val ch = y2 - y1; val px = IntArray(cw * ch)
        for (y in 0 until ch) for (x in 0 until cw) { val o = ((y1 + y) * img.w + x1 + x) * 3; px[y * cw + x] = (0xFF shl 24) or ((img.rgb[o].toInt() and 0xFF) shl 16) or ((img.rgb[o + 1].toInt() and 0xFF) shl 8) or (img.rgb[o + 2].toInt() and 0xFF) }
        val full = Bitmap.createBitmap(px, cw, ch, Bitmap.Config.ARGB_8888)
        val scale = min(1f, THUMB_SIDE.toFloat() / max(cw, ch))
        val small = if (scale < 1f) Bitmap.createScaledBitmap(full, max(1, (cw * scale).toInt()), max(1, (ch * scale).toInt()), true) else full
        ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }.getOrNull()
}
