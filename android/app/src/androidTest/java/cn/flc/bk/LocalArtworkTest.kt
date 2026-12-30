package cn.flc.bk

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the platform decoder without granting media permission or writing to the user's library. */
@RunWith(AndroidJUnit4::class)
class LocalArtworkTest {
    private fun picture(width: Int): ByteArray {
        val source = Bitmap.createBitmap(width, width / 2, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try {
            source.eraseColor(Color.BLUE)
            assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, output))
        } finally {
            source.recycle()
        }
        return output.toByteArray()
    }

    @Test fun largeEmbeddedPngYieldsBoundedAlbumNotificationAndWidgetImages() {
        val normalized = checkNotNull(picture(2048).normalizeCover())
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(normalized, 0, normalized.size, bounds)
        assertEquals(1024, bounds.outWidth)
        assertEquals(512, bounds.outHeight)
        val widget = checkNotNull(normalized.decodeCover(160))
        try {
            assertEquals(160, widget.width)
            assertEquals(80, widget.height)
            assertTrue(Color.blue(widget.getPixel(20, 20)) > 220)
        } finally {
            widget.recycle()
        }
        val notification = checkNotNull(normalized.notificationPicture())
        assertTrue(notification.size in 1..112 * 1024)
        BitmapFactory.decodeByteArray(notification, 0, notification.size, bounds)
        assertEquals("image/jpeg", bounds.outMimeType)
        assertEquals(320, bounds.outWidth)
        assertEquals(160, bounds.outHeight)
    }

    @Test fun notificationAlwaysReencodesAndCorruptArtworkIsIgnored() {
        val source = picture(120) + "PRIVATE_EXAMPLE".toByteArray()
        val notification = checkNotNull(source.notificationPicture())
        assertFalse(notification.toString(Charsets.ISO_8859_1).contains("PRIVATE_EXAMPLE"))
        assertNull(byteArrayOf(12, 13, 14).normalizeCover())
        assertNull(byteArrayOf().normalizeCover())
    }
}
