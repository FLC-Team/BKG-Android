package cn.flc.bk.player

import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.ConnectivityManager
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import java.io.FileDescriptor
import java.nio.ByteOrder
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the Android AAC encoder, MP4 container, extractor and PCM decoder
 * without opening any existing files, acquiring audio focus or starting playback.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class TailDecoderDeviceTest {
    private val rate = 48_000
    private val durationMs = 30_000L
    private val markerEndMs = 27_500L

    @Test fun compressedTailKeepsTheMarkerAndRejectsADifferentPlaybackDuration() {
        SilentPair.requireEmulator()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        assumeTrue("requires an offline emulator", network.activeNetwork == null)
        runBlocking(Dispatchers.IO) {
            val guest = withTimeout(9_000) { checkNotNull(Catalog.active.first { it != null }) }
            check(guest.owner == "guest" && guest.login == null && guest.isCurrentSession())
            check(!Playback.state.value.playWhenReady && !Playback.state.value.sessionActive)
            val resolver = context.contentResolver
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, "bk-aac-tail-${UUID.randomUUID()}.m4a")
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(collection, values))
            try {
                checkNotNull(resolver.openFileDescriptor(uri, "rw")).use {
                    withTimeout(45_000) { encode(it.fileDescriptor) }
                }
                checkNotNull(resolver.openFileDescriptor(uri, "r")).use {
                    verifyContainer(it.fileDescriptor)
                }
                check(guest.isCurrentSession() && network.activeNetwork == null)
                val cut = checkNotNull(decodeLocalTail(context, uri, durationMs)) { "missing AAC boundary" }
                // Allow one 50 ms analysis block and AAC priming/padding, never cut the marker.
                assertTrue("unexpected AAC cut at $cut ms", cut in (markerEndMs + 200)..(markerEndMs + 350))
                assertNull("conflicting decoder duration", decodeLocalTail(context, uri, durationMs + 500))
                check(guest.isCurrentSession() && !Playback.state.value.sessionActive)
            } finally {
                assertEquals("temporary AAC fixture cleanup", 1, resolver.delete(uri, null, null))
            }
        }
    }

    private fun verifyContainer(fd: FileDescriptor) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(fd)
            assertEquals(1, extractor.trackCount)
            val format = extractor.getTrackFormat(0)
            assertEquals(MediaFormat.MIMETYPE_AUDIO_AAC, format.getString(MediaFormat.KEY_MIME))
            assertEquals(rate, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            assertEquals(1, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            val length = format.getLong(MediaFormat.KEY_DURATION)
            assertTrue("unexpected AAC duration $length us",
                length in (durationMs - 100) * 1000..(durationMs + 100) * 1000)
        } finally {
            extractor.release()
        }
    }

    /** Stream mono PCM16 into the system codec. A quarter second of deterministic
     * low-level noise (peak below -38 dBFS) is the only non-zero input.
     */
    private suspend fun encode(fd: FileDescriptor) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                writeSamples(codec, muxer)
                muxer.stop()
            } finally {
                muxer.release()
            }
        } finally {
            codec.release()
        }
    }

    private suspend fun writeSamples(codec: MediaCodec, muxer: MediaMuxer) {
        val frames = (durationMs * rate / 1000).toInt()
        val end = (markerEndMs * rate / 1000).toInt()
        val marker = (end - rate / 4) until end
        val random = Random(117)
        val info = MediaCodec.BufferInfo()
        var frame = 0
        var track = -1
        var sentEnd = false
        var originUs: Long? = null
        var previousUs = -1L
        while (true) {
            coroutineContext.ensureActive()
            var fed = false
            if (!sentEnd) {
                val input = codec.dequeueInputBuffer(0)
                if (input >= 0) {
                    val stamp = frame * 1_000_000L / rate
                    if (frame == frames) {
                        codec.queueInputBuffer(input, 0, 0, stamp, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sentEnd = true
                    } else {
                        val buffer = checkNotNull(codec.getInputBuffer(input)).order(ByteOrder.LITTLE_ENDIAN)
                        buffer.clear()
                        val count = minOf(1024, frames - frame, buffer.remaining() / 2)
                        check(count > 0)
                        repeat(count) {
                            val value = if (frame in marker) random.nextInt(-384, 385) else 0
                            buffer.putShort(value.toShort())
                            frame++
                        }
                        codec.queueInputBuffer(input, 0, count * 2, stamp, 0)
                    }
                    fed = true
                }
            }
            val output = codec.dequeueOutputBuffer(info, if (fed) 0L else 5_000L)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                check(track < 0)
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            }
            if (output < 0) continue
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    check(track >= 0)
                    // AAC priming can yield a negative first timestamp. Keep the encoder's spacing.
                    val origin = originUs ?: info.presentationTimeUs.also { originUs = it }
                    info.presentationTimeUs -= origin
                    check(info.presentationTimeUs > previousUs)
                    previousUs = info.presentationTimeUs
                    muxer.writeSampleData(track, checkNotNull(codec.getOutputBuffer(output)), info)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    check(sentEnd && previousUs > 0)
                    return
                }
            } finally {
                codec.releaseOutputBuffer(output, false)
            }
        }
    }
}
