package cn.flc.bk

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class BackgroundTest {
    private val document = "content://example.documents/document/private-image%2Ffixture.png"

    @Test fun storesOnlyASeparateLocalImageChoiceAndRetainsZeroOpacity() {
        val original = BackgroundChoice(document)
        assertEquals(42, original.imageOpacity)
        assertEquals(100, original.componentOpacity)
        assertEquals(0, original.blur)
        for (choice in listOf(original, original.copy(imageOpacity = 0, componentOpacity = 60, blur = 40, ownsGrant = true))) {
            assertEquals(choice, BackgroundChoice.decode(choice.encode()))
        }
        for (source in listOf(exportTheme(palette(false)), DevicePreferences().encode())) {
            assertFalse(source.contains("private-image"))
            assertFalse(source.contains("document"))
            assertFalse(source.contains("ownsGrant"))
        }
    }

    @Test fun rejectsRemotePathsAndOutOfRangeSavedEffects() {
        for (path in listOf("", "https://example.invalid/art.jpg", "file:///image.png",
            "content:///image", "content://provider", "content:/broken", "content://provider/%ZZ")) {
            assertThrows(IllegalArgumentException::class.java) { BackgroundChoice(path) }
        }
        val saved = BackgroundChoice(document)
        assertThrows(IllegalArgumentException::class.java) { saved.copy(imageOpacity = -1) }
        assertThrows(IllegalArgumentException::class.java) { saved.copy(imageOpacity = 101) }
        assertThrows(IllegalArgumentException::class.java) { saved.copy(componentOpacity = 59) }
        assertThrows(IllegalArgumentException::class.java) { saved.copy(componentOpacity = 101) }
        assertThrows(IllegalArgumentException::class.java) { saved.copy(blur = -1) }
        assertThrows(IllegalArgumentException::class.java) { saved.copy(blur = 41) }
    }

    @Test fun checksByteCountAcrossShortReadsAndPixelCountBeforeDecode() {
        val bytes = ByteArray(32770) { it.toByte() }
        val shortReads = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, len: Int): Int =
                super.read(buffer, offset, minOf(137, len))
        }
        assertArrayEquals(bytes, shortReads.readImageBytes(bytes.size))
        assertThrows(IllegalArgumentException::class.java) { bytes.inputStream().readImageBytes(bytes.size - 1) }
        assertThrows(IllegalArgumentException::class.java) { byteArrayOf().inputStream().readImageBytes() }
        checkImageBounds(8000, 6000)
        for ((width, height) in listOf(0 to 300, -1 to -1, 8001 to 6000, 16385 to 1, Int.MAX_VALUE to Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { checkImageBounds(width, height) }
        }
    }
}
