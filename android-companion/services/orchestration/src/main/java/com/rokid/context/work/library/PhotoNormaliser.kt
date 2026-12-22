package com.rokid.context.work.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Turns a picked file into the photo the Library keeps: decoded, turned upright by its EXIF orientation, downscaled to at most [MAX_SIDE] px on the long side and
 * re-encoded as JPEG. Re-encoding from a bitmap is what drops every EXIF/GPS tag. Null when the bytes are not an image the platform can decode.
 */
object PhotoNormaliser {
    const val MAX_SIDE = 720
    const val QUALITY = 85
    /** Files larger than this are refused before any decoding. */
    const val MAX_BYTES = 12 * 1024 * 1024
    private const val MAX_PIXELS = 100_000_000L

    fun normalise(raw: ByteArray): ByteArray? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val w = bounds.outWidth; val h = bounds.outHeight
        if (w <= 0 || h <= 0 || w.toLong() * h > MAX_PIXELS) null else {
            var sample = 1
            while (maxOf(w, h) / (sample * 2) >= MAX_SIDE) sample *= 2
            val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
            if (decoded == null) null else {
                val turned = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix(orientation(raw), decoded.width, decoded.height), true)
                if (turned !== decoded) decoded.recycle()
                val out = ByteArrayOutputStream()
                val ok = turned.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
                turned.recycle()
                if (ok) out.toByteArray() else null
            }
        }
    } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }

    private fun orientation(raw: ByteArray): Int =
        try { ExifInterface(ByteArrayInputStream(raw)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }

    /** The upright turn for [orientation] plus the downscale (never an upscale). */
    private fun matrix(orientation: Int, w: Int, h: Int): Matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(-90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
        }
        val scale = MAX_SIDE.toFloat() / maxOf(w, h)
        if (scale < 1f) postScale(scale, scale)
    }
}
