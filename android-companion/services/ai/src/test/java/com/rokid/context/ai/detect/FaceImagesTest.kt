package com.rokid.context.ai.detect

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FaceImagesTest {
    private fun jpeg(w: Int, h: Int): ByteArray = ByteArrayOutputStream().also { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 100, 50)) }.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()

    @Test fun aJpegDecodesToRgbBytes() {
        val i = FaceImages.decode(jpeg(200, 100))!!
        assertEquals(200, i.w); assertEquals(100, i.h); assertEquals(200 * 100 * 3, i.rgb.size)
        assertTrue((i.rgb[0].toInt() and 0xFF) > 150)      // the red channel of the fill
    }

    @Test fun aHugePhotoIsShrunk() {   // (Robolectric's shadow decoder never fails on garbage, so the null path is not testable here)
        val i = FaceImages.decode(jpeg(3000, 2000))!!
        assertTrue(maxOf(i.w, i.h) <= FaceImages.MAX_SIDE)
    }

    @Test fun theThumbnailIsASmallJpegOfTheFace() {
        val t = FaceImages.thumbnail(FaceImage(ByteArray(400 * 300 * 3) { 120 }, 400, 300), FaceBox(100f, 50f, 200f, 200f, 0.9f, FloatArray(10)))!!
        val b = BitmapFactory.decodeByteArray(t, 0, t.size); assertNotNull(b)
        assertTrue("${b.width}x${b.height}", maxOf(b.width, b.height) <= FaceImages.THUMB_SIDE)
        assertNotNull(FaceImages.thumbnail(FaceImage(ByteArray(40 * 40 * 3), 40, 40), null))   // a crop: the whole image, not enlarged
    }
}
