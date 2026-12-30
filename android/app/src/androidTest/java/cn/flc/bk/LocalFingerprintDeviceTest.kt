package cn.flc.bk

import android.content.ContentResolver
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.player.Playback
import cn.flc.bk.player.SilentPair
import cn.flc.bk.player.Track
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalFingerprintDeviceTest {
    @Test fun deniedAccessNeverContactsAnyProvider() {
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_DENIED
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int) =
                PackageManager.PERMISSION_DENIED
            override fun getContentResolver(): ContentResolver = throw AssertionError("provider accessed")
        }
        runBlocking {
            for (raw in listOf("content://media/external/audio/media/9",
                "content://com.android.providers.media.documents/document/audio%3A9",
                "content://com.android.externalstorage.documents/document/primary%3Amock.wav")) {
                val track = Track("local:$raw", "样本", uri = raw)
                assertEquals(raw, track.fingerprintUri())
                assertNull(context.localFingerprint(track))
            }
        }
    }

    @Test fun sliceReadsPreserveCursorAndRejectInPlaceChanges() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("fingerprint-", ".bin", cache)
        fun open() = AssetFileDescriptor(
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 9L, 70000L
        )
        try {
            val bytes = ByteArray(70018) { (it * 31).toByte() }
            file.writeBytes(bytes)
            val visible = bytes.copyOfRange(9, 70009)
            fun hex(algorithm: String) =
                MessageDigest.getInstance(algorithm).digest(visible).joinToString("") { "%02x".format(it) }
            open().use { source ->
                Os.lseek(source.fileDescriptor, 17L, OsConstants.SEEK_SET)
                val (version, result) = checkNotNull(source.fingerprintAudio {})
                assertEquals(9L, version.offset)
                assertEquals(LocalFingerprint(hex("MD5"), hex("SHA-256"), 70000L), result)
                assertEquals(17L, Os.lseek(source.fileDescriptor, 0L, OsConstants.SEEK_CUR))
            }
            open().use { source ->
                var checks = 0
                val changed = source.fingerprintAudio {
                    // Grow the backing file without changing the declared slice.
                    if (++checks == 3) file.appendBytes(byteArrayOf(1))
                }
                assertTrue(file.length() > bytes.size)
                assertNull(changed)
            }
        } finally {
            file.delete()
        }
    }

    @Test fun skipStreamingProvidersWithoutReading() {
        val pipe = ParcelFileDescriptor.createPipe()
        pipe[1].use {
            AssetFileDescriptor(pipe[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH).use { source ->
                assertNull(source.fingerprintAudio { error("cannot hash a stream") })
            }
        }
    }

    /** Opt-in emulator fixture only. Check both pre-existing silent documents independently,
     * leaving grants, library rows and playback state untouched.
     */
    @Test fun verifiedPairUsesOneFingerprintForTwoGrants() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.IO) {
                val initial = withTimeout(8_000) { Playback.state.first { it.queue.size == 2 } }
                check(initial.queue.all { it.fingerprintUri() != null })
                SilentPair.verify(initial)
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val grants = context.audioGrants()
                val uris = initial.queue.map { checkNotNull(it.uri) }
                check(uris.all { it in grants } && uris.distinct().size == 2)
                val results = initial.queue.map { checkNotNull(context.localFingerprint(it)) }
                assertEquals(results.first(), results.last())
                assertEquals(2_880_044L, results.first().bytes)
                assertEquals("0bd4e4bab7c0927f8da6d9f75c3bb51515ac36d2c762aba72df8f7585cd4519a", results.first().digest)
                assertTrue(results.first().hash.matches(Regex("[a-f0-9]{32}")))
                assertTrue(grants == context.audioGrants())
                assertTrue(initial == Playback.state.value)
            }
        }
    }
}
