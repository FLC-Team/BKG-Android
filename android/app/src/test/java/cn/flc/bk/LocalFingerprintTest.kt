package cn.flc.bk

import cn.flc.bk.player.Track
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class LocalFingerprintTest {
    private val media = "content://media/external/audio/media/9"
    private val external = "content://com.android.externalstorage.documents/document/"
    private fun local(raw: String) = Track("local:$raw", "样本", uri = raw)
    private fun slice(size: Long, start: Long = 0L, length: Long = size) =
        LocalAudioVersion(1, 1, size, start, length, 1, 1, 0, 0)

    @Test fun onlyDirectAudioRowsAndSystemStorageDocumentsAreEligible() {
        val moved = external + "primary%3AMusic%2FNew%20file.wav"
        for (raw in listOf(media, "content://media/external_primary/file/78",
            "content://com.android.providers.media.documents/document/audio%3A9", moved,
            external + "ABCD-1234%3AMusic%2Fexample.ogg",
            external + "00000000-fefe-1234-9876-0123456789ab%3Aexample.wav")) {
            assertEquals(raw, local(raw).fingerprintUri())
        }
        assertEquals(moved, local(media).copy(uri = moved).fingerprintUri())
    }

    @Test fun rejectCloudProvidersPickerProxiesMalformedPathsAndNonLocalTracks() {
        for (raw in listOf("file:///sdcard/a.wav", "https://example.invalid/a.wav",
            "content://cloud.example/document/audio%3A9", "content://media.evil/external/audio/media/9",
            "content://com.android.providers.downloads.documents/document/9",
            "content://com.android.providers.media.documents/document/image%3A9",
            "content://media/picker/0/cloud.example/media/9", "content://media/external/images/media/9",
            "content://media/internal/audio/media/9", "content://0@media/external/audio/media/9",
            "$media?query=1", "$media#fragment", "$media/next",
            external + "home%3Aremote.wav", external + "primary%3A", external + "primary%3A%2Fa.wav",
            external + "primary%3Adir/a.wav", external + "primary%3Adir%2F%2E%2E%2Fa.wav",
            external + "primary%3Aa%5Cb.wav", external + "primary%3A%00a.wav",
            "content://com.android.externalstorage.documents/tree/primary/document/primary%3Aa.wav")) {
            assertNull(raw, local(raw).fingerprintUri())
        }
        val row = local(media)
        assertNull(row.copy(hash = "a".repeat(32)).fingerprintUri())
        assertNull(row.copy(audioId = "9").fingerprintUri())
        assertNull(row.copy(cloudAudioId = "9").fingerprintUri())
        assertNull(row.copy(id = "kg:9").fingerprintUri())
        assertNull(row.copy(uri = null).fingerprintUri())
    }

    @Test fun partialReadsUseOneBoundedBufferAndHashOnlyTheExposedRange() {
        val file = ByteArray(2 * 65536 + 71) { (it * 17).toByte() }
        val end = file.size - 17
        val visible = file.copyOfRange(13, end)
        var position = 13
        var buffer: ByteArray? = null
        val result = fingerprintRange(slice(file.size.toLong(), 13, visible.size.toLong()), {}) { block, limit, start ->
            if (buffer == null) buffer = block
            assertSame(buffer, block)
            assertEquals(position.toLong(), start)
            assertTrue(limit in 1..65536 && position + limit <= end)
            val count = minOf(limit, 8191)
            file.copyInto(block, 0, position, position + count)
            position += count
            count
        }
        fun hex(algorithm: String) =
            MessageDigest.getInstance(algorithm).digest(visible).joinToString("") { "%02x".format(it) }
        assertEquals(end, position)
        assertEquals(LocalFingerprint(hex("MD5"), hex("SHA-256"), visible.size.toLong()), result)
    }

    @Test fun invalidLengthsOffsetsAndOversizeAreRejectedBeforeAnyRead() {
        for (invalid in listOf(slice(0), slice(-1), slice(7, -1, 2), slice(8, 7, 2),
            slice(9, 1, 0), slice(9, 0, -1), slice(Long.MAX_VALUE, Long.MAX_VALUE - 1, 2),
            slice(512L * 1024 * 1024 + 1))) {
            assertNull(fingerprintRange(invalid, {}) { _, _, _ -> error("read outside valid range") })
        }
    }

    @Test fun noPartialFingerprintFromTruncatedStalledOrInvalidReads() {
        for (count in listOf(-1, 0, 3)) {
            assertNull(fingerprintRange(slice(8), {}) { _, _, offset -> if (offset == 0L) 6 else count })
        }
    }

    @Test fun cancellationPropagatesBeforeNextBlockAndBeforeReturningFinalResult() {
        for (length in listOf(1L, 65537L)) {
            var reads = 0
            assertThrows(CancellationException::class.java) {
                fingerprintRange(slice(length), { if (reads > 0) throw CancellationException("stop") }) { _, size, _ ->
                    reads++
                    size
                }
            }
            assertEquals(1, reads)
        }
    }
}
