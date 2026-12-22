package com.rokid.context.work.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PhotoNormaliserTest {
    private fun jpeg(w: Int, h: Int, exif: (ExifInterface) -> Unit = {}): ByteArray {
        val f = File.createTempFile("pnx_", ".jpg")
        try {
            f.outputStream().use { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it) }
            ExifInterface(f.absolutePath).also { exif(it); it.saveAttributes() }
            return f.readBytes()
        } finally { f.delete() }
    }

    private fun size(b: ByteArray) = BitmapFactory.Options().also { it.inJustDecodeBounds = true; BitmapFactory.decodeByteArray(b, 0, b.size, it) }.let { it.outWidth to it.outHeight }

    @Test fun aLargePhotoIsDownscaledToTheLongSide() {
        assertEquals(720 to 360, size(PhotoNormaliser.normalise(jpeg(2000, 1000))!!))
        assertEquals(405 to 720, size(PhotoNormaliser.normalise(jpeg(900, 1600))!!))
        assertEquals(100 to 50, size(PhotoNormaliser.normalise(jpeg(100, 50))!!))   // never upscaled
    }

    // The re-encode is what drops GPS and every other tag.
    @Test fun exifAndGpsAreDropped() {
        val src = jpeg(300, 200) { it.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "17/1,24/1,0/1"); it.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N"); it.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "78/1,30/1,0/1"); it.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E"); it.setAttribute(ExifInterface.TAG_MAKE, "FakeCam") }
        assertTrue(ExifInterface(ByteArrayInputStream(src)).getLatLong(FloatArray(2)))
        val out = ExifInterface(ByteArrayInputStream(PhotoNormaliser.normalise(src)!!))
        assertFalse(out.getLatLong(FloatArray(2))); assertNull(out.getAttribute(ExifInterface.TAG_MAKE)); assertNull(out.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
    }

    @Test fun theOrientationIsAppliedBeforeTheTagIsDropped() {
        val turned = jpeg(300, 200) { it.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString()) }
        assertEquals(200 to 300, size(PhotoNormaliser.normalise(turned)!!))
    }

    @Test fun nonImagesAreRefused() {
        assertNull(PhotoNormaliser.normalise("hello, not a picture".toByteArray())); assertNull(PhotoNormaliser.normalise(ByteArray(0)))
        val out = ByteArrayOutputStream().also { Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        assertNull(PhotoNormaliser.normalise(out.copyOf(12)))   // truncated
    }
}
