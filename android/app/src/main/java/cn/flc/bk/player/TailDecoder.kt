package cn.flc.bk.player

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import cn.flc.bk.audioVersion
import cn.flc.bk.fingerprintUri
import cn.flc.bk.withLocalAudioFile
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val MAX_TAIL_FILE = 64L * 1024 * 1024
private const val MAX_TAIL_PCM = 128L * 1024 * 1024
private const val MAX_PACKET = 1024 * 1024
private const val DURATION_TOLERANCE_US = 100_000L
private val decoderLock = Mutex()

/** Inspect the exact URI used for playback. The local fingerprint allowlist excludes
 * remote document providers and picker proxies. Only the platform can grant the open.
 * Never pass the URI to a decoder or overlap native work with a cancelled predecessor.
 */
internal suspend fun decodeLocalTail(context: Context, uri: Uri, durationMs: Long): Long? {
    if (durationMs !in 1L..600_000L) return null
    return withTimeoutOrNull(10_000L) {
        decoderLock.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val raw = uri.toString()
                    if (Track("local:$raw", "", uri = raw).fingerprintUri() != raw) return@withContext null
                    val resolver = context.contentResolver
                    val (version, at) = resolver.withLocalAudioFile(uri) { file ->
                        val before = file.audioVersion() ?: return@withLocalAudioFile null
                        if (before.offset != 0L || before.length != before.bytes ||
                            before.length !in 1L..MAX_TAIL_FILE) return@withLocalAudioFile null
                        val extractor = MediaExtractor()
                        val result = try {
                            extractor.setDataSource(file.fileDescriptor, 0L, before.length)
                            extractor.readTail(before.length, durationMs) { ensureActive() }
                        } finally {
                            extractor.release()
                        } ?: return@withLocalAudioFile null
                        if (file.audioVersion() == before) before to result else null
                    } ?: return@withContext null
                    ensureActive()
                    // The directory entry or grant may have changed while the old file was open.
                    at.takeIf { resolver.withLocalAudioFile(uri) { it.audioVersion() } == version }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Revocation, invalid metadata or an unavailable decoder leave natural EOF in charge.
                    ensureActive()
                    null
                }
            }
        }
    }
}

/** Decode from before the PC analysis window and its guard block. An unseekable
 * long file, ambiguous track selection or protected sample cannot authorize a cut.
 */
private fun MediaExtractor.readTail(bytes: Long, durationMs: Long, checkActive: () -> Unit): Long? {
    checkActive()
    if (trackCount != 1 || drmInitData != null) return null
    val format = getTrackFormat(0)
    val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
    if (mime != MediaFormat.MIMETYPE_AUDIO_RAW && mime != MediaFormat.MIMETYPE_AUDIO_MPEG &&
        mime != MediaFormat.MIMETYPE_AUDIO_AAC && mime != MediaFormat.MIMETYPE_AUDIO_FLAC) return null
    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) &&
        format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) !in 1..MAX_PACKET) return null
    val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    val durationUs = format.getLong(MediaFormat.KEY_DURATION)
    if (rate !in 8_000..96_000 || channels !in 1..8 || durationUs !in 1L..600_000_000L ||
        abs(durationUs - durationMs * 1000) > DURATION_TOLERANCE_US) return null
    val frames = (maxOf(durationUs, durationMs * 1000) * rate + 999_999) / 1_000_000
    if (frames * channels * 4 > MAX_TAIL_PCM) return null
    selectTrack(0)
    if (sampleTime !in 0L..1_000L) return null
    val window = maxOf(durationUs - 15_000_000L, durationUs * 9 / 10)
    val seek = (window - 1_000_000L).coerceAtLeast(0L)
    if (seek > 0L) seekTo(seek, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    if (sampleTime !in (seek - 2_000_000L).coerceAtLeast(0L)..(window - 50_000L)) return null
    checkActive()
    val input = TailInput(this, bytes, durationUs)
    val output = TailOutput(rate, channels, durationMs, sampleTime)
    val raw = mime == MediaFormat.MIMETYPE_AUDIO_RAW
    if (raw) {
        output.configure(format)
        val buffer = ByteBuffer.allocateDirect(MAX_PACKET)
        while (!input.ended) {
            checkActive()
            val count = input.read(buffer)
            buffer.position(0)
            buffer.limit(count)
            output.append(buffer, input.timestamp)
        }
    } else {
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            codec.decodeTail(input, output, checkActive)
        } finally {
            codec.release()
        }
    }
    checkActive()
    return output.finish(durationUs, raw)
}

/** A failed read is never an end marker. Keep packet boundaries intact and reject
 * partial or encrypted samples before handing anything to a codec.
 */
private class TailInput(
    private val extractor: MediaExtractor,
    private var remaining: Long,
    private val durationUs: Long
) {
    var timestamp = -1L
        private set
    var ended = false
        private set

    fun read(buffer: ByteBuffer): Int {
        val time = extractor.sampleTime
        check(!ended && extractor.sampleTrackIndex == 0 && time > timestamp &&
            time <= durationUs + DURATION_TOLERANCE_US)
        check(extractor.sampleFlags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or
            MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) == 0)
        val limit = minOf(remaining, buffer.capacity().toLong(), MAX_PACKET.toLong())
        val size = if (Build.VERSION.SDK_INT >= 28) extractor.sampleSize else null
        check(size == null || size in 1L..limit)
        buffer.clear()
        val count = extractor.readSampleData(buffer, 0)
        check(count.toLong() in 1L..limit && (size == null || size == count.toLong()))
        timestamp = time
        remaining -= count
        ended = !extractor.advance()
        if (ended) check(extractor.sampleTrackIndex == -1 && extractor.sampleTime == -1L)
        return count
    }
}

/** Work in absolute source time. Comparing every presentation timestamp to the
 * cumulative frame count rejects missing/duplicated PCM without accumulating rounding.
 */
private class TailOutput(
    private val rate: Int,
    private val channels: Int,
    durationMs: Long,
    private val firstPacketUs: Long
) {
    private val pcm = TailPcm(rate, channels, durationMs)
    private var floating: Boolean? = null
    private var startUs = 0L
    private var frames = 0L
    private var lastUs = -1L
    private val endUs get() = startUs + (frames * 1_000_000 + rate / 2) / rate

    fun configure(format: MediaFormat) {
        check(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW &&
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == rate &&
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels)
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
            format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
        check(encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_PCM_FLOAT)
        val useFloat = encoding == AudioFormat.ENCODING_PCM_FLOAT
        check(floating == null || floating == useFloat)
        floating = useFloat
    }

    fun append(buffer: ByteBuffer, timeUs: Long) {
        val useFloat = checkNotNull(floating)
        val stride = channels * if (useFloat) 4 else 2
        val count = buffer.remaining()
        check(count in 1..MAX_PACKET && count % stride == 0 && timeUs > lastUs)
        if (frames == 0L) {
            check(timeUs in (firstPacketUs - DURATION_TOLERANCE_US)..(firstPacketUs + DURATION_TOLERANCE_US))
            startUs = timeUs
        }
        check(abs(timeUs - endUs) <= 1_000L)
        lastUs = timeUs
        frames += count / stride
        check(frames * channels * 4 <= MAX_TAIL_PCM && pcm.append(buffer, useFloat))
    }

    fun finish(durationUs: Long, raw: Boolean): Long? {
        val tolerance = if (raw) 1_000L else DURATION_TOLERANCE_US
        if (frames == 0L || abs(endUs - durationUs) > tolerance) return null
        return pcm.finish(endUs)
    }
}

/** Drain through the decoder's own EOS, including PCM accompanying that final
 * flag. Poll in short intervals so cancellation releases in-use buffers promptly.
 */
private fun MediaCodec.decodeTail(input: TailInput, output: TailOutput, checkActive: () -> Unit) {
    val info = MediaCodec.BufferInfo()
    var sentEnd = false
    var configured = false
    while (true) {
        checkActive()
        var fed = false
        if (!sentEnd) {
            val slot = dequeueInputBuffer(0)
            if (slot >= 0) {
                if (input.ended) {
                    queueInputBuffer(slot, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    sentEnd = true
                } else {
                    val count = input.read(checkNotNull(getInputBuffer(slot)))
                    queueInputBuffer(slot, 0, count, input.timestamp, 0)
                }
                fed = true
            }
        }
        val slot = dequeueOutputBuffer(info, if (fed) 0L else 5_000L)
        if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            output.configure(outputFormat)
            configured = true
        }
        if (slot < 0) continue
        try {
            if (info.size > 0) {
                check(info.flags and (MediaCodec.BUFFER_FLAG_CODEC_CONFIG or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) == 0)
                if (!configured) {
                    output.configure(getOutputFormat(slot))
                    configured = true
                }
                val data = checkNotNull(getOutputBuffer(slot))
                check(info.offset >= 0 && info.size <= data.limit() - info.offset)
                data.position(info.offset)
                data.limit(info.offset + info.size)
                output.append(data, info.presentationTimeUs)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                check(sentEnd)
                return
            }
        } finally {
            releaseOutputBuffer(slot, false)
        }
    }
}
