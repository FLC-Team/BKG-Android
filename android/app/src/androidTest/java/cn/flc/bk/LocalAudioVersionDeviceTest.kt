package cn.flc.bk

import android.content.res.AssetFileDescriptor
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the platform's descriptor metadata with temporary synthetic bytes, never user media. */
@RunWith(AndroidJUnit4::class)
class LocalAudioVersionDeviceTest {
    @Test fun differentSlicesFilesAndRewritesAreNotTheSameSelection() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val files = mutableListOf<File>()
        fun fixture(): File = File.createTempFile("local-version-", ".bin", cache).also {
            files.add(it)
            it.writeBytes(ByteArray(24) { n -> n.toByte() })
        }
        fun File.inspect(start: Long = 0, size: Long = AssetFileDescriptor.UNKNOWN_LENGTH): LocalAudioVersion? {
            val fd = ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY)
            return AssetFileDescriptor(fd, start, size).use { it.audioVersion() }
        }
        try {
            val first = fixture()
            val second = fixture()
            val original = checkNotNull(first.inspect())
            assertEquals(original, first.inspect(size = 24))
            assertNotEquals(original, second.inspect())
            assertNotEquals(first.inspect(0, 8), first.inspect(8, 8))
            assertNull(first.inspect(20, 12))
            first.appendBytes(byteArrayOf(10))
            assertNotEquals(original, first.inspect())
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test fun streamingDescriptorCannotClaimARegularFileIdentity() {
        val pipe = ParcelFileDescriptor.createPipe()
        pipe[1].use {
            AssetFileDescriptor(pipe[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH).use { source ->
                assertNull(source.audioVersion())
            }
        }
    }
}
