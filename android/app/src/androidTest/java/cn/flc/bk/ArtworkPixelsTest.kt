package cn.flc.bk

import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Track
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArtworkPixelsTest {
    @Test fun roomSuppressesSignedCoversAtBothBoundariesAndNeverRewritesLegacyRows() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, MusicDb::class.java).build()
        try {
            val library = db.library()
            val source = "https://fixture.kgimg.com/example.jpg"
            val signature = "$source?example=short"
            val row = Entry("a:sheet:USER:1", 10L, Track("kg:1", "示例", artwork = signature))
            val header = SavedSheet(row.shelf, "测试", signature, 10L)
            library.save(listOf(row))
            library.saveSheet(header)
            assertEquals("", library.storedTracks(row.shelf).first().single().artwork)
            assertEquals("", library.storedSheets("a").first().single().cover)
            assertEquals(signature, row.track.artwork)
            // Simulate data written by an older build without touching a real database.
            library.insertEntries(listOf(row))
            library.insertSheet(header)
            assertEquals(row.track.copy(artwork = ""), library.shelf(row.shelf).first().single())
            assertEquals(header.copy(cover = ""), library.savedSheets("a").first().single())
            assertEquals(signature, library.storedTracks(row.shelf).first().single().artwork)
            assertEquals(signature, library.storedSheets("a").first().single().cover)
            val local = Track("local:1", "本地", artwork = "content://media/external/audio/albumart/1",
                uri = "content://example/document/audio%3A1")
            library.save(listOf(Entry("local", 1L, local), row.copy(track = row.track.copy(artwork = source))))
            assertEquals(listOf(local), library.localTracks())
            assertEquals(source, library.shelf(row.shelf).first().single().artwork)
        } finally {
            db.close()
        }
    }

    @Test fun syntheticCoverBecomesABoundedStaticImageWithoutTheOriginalTrailer() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val original = Bitmap.createBitmap(1280, 640, Bitmap.Config.ARGB_8888)
        val source = try {
            original.eraseColor(Color.rgb(30, 100, 210))
            ByteArrayOutputStream().use {
                assertTrue(original.compress(Bitmap.CompressFormat.PNG, 90, it))
                it.toByteArray() + "synthetic-private-trailer".toByteArray()
            }
        } finally {
            original.recycle()
        }
        val result = checkNotNull(context.sanitizeArtwork(source, 320))
        assertTrue(result.size in 1..ARTWORK_LIMIT)
        assertFalse(result.toString(Charsets.ISO_8859_1).contains("synthetic-private-trailer"))
        val decoded = checkNotNull(result.decodeCover(1024))
        try {
            assertEquals(320, decoded.width)
            assertEquals(160, decoded.height)
            assertTrue(Color.blue(decoded.getPixel(10, 10)) > 180)
        } finally {
            decoded.recycle()
        }
    }

    @Test fun rejectsOversizedAndMalformedInputWithoutNetworking() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertNull(context.sanitizeArtwork(ByteArray(0), 100))
        assertNull(context.sanitizeArtwork(ByteArray(4 * 1024 * 1024 + 1), 100))
        assertNull(context.sanitizeArtwork("not a picture".toByteArray(), 100))
    }
}
