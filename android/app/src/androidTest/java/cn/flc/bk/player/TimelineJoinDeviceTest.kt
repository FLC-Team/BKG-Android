package cn.flc.bk.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Feed only in-memory diagnostics through the real Android renderer. No microphone, system
 * volume, file permissions, accounts, app queue or external media are involved.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class TimelineJoinDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** Two distinct near-zero PCM levels label the source of every decoded stereo frame. */
    private fun signal(frames: Int, level: Short): ByteArray =
        ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(capacity() - 8)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(2)
            putInt(48_000)
            putInt(192_000)
            putShort(4)
            putShort(16)
            put("data".toByteArray())
            putInt(frames * 4)
            repeat(frames * 2) { putShort(level) }
        }.array()

    private fun item(id: String) = MediaItem.Builder().setUri("memory://test/$id.wav").setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(id).build()).build()

    /** Model an audio renderer with a read-ahead queue. Fail the stream replacement
     * while A is still well short of ENDED. Media3 itself tags the failing period.
     */
    @Test fun anEarlyRendererFailureRetainsThePredecessorAndHonorsInterruption() = runBlocking(Dispatchers.Main) {
        for (interrupted in listOf(false, true)) {
            val silence = signal(144_000, 0)
            val primed = AtomicBoolean()
            val attempts = AtomicInteger()
            val replaced = AtomicReference<Any>()
            val factory = DataSource.Factory {
                ByteArrayDataSource { uri ->
                    if (uri.lastPathSegment == "b.wav") primed.set(true)
                    silence
                }
            }
            val renderers = RenderersFactory { handler, video, audio, text, metadata ->
                DefaultRenderersFactory(context).createRenderers(handler, video, audio, text, metadata).also { all ->
                    val index = all.indexOfFirst { it.trackType == C.TRACK_TYPE_AUDIO }
                    all[index] = object : ForwardingRenderer(all[index]) {
                        override fun hasReadStreamToEnd() = primed.get() || super.hasReadStreamToEnd()
                        override fun replaceStream(
                            formats: Array<out Format>, stream: SampleStream, startPositionUs: Long,
                            offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId
                        ) {
                            if (primed.getAndSet(false)) {
                                attempts.incrementAndGet()
                                replaced.set(mediaPeriodId.periodUid)
                                throw ExoPlaybackException.createForRenderer(
                                    IllegalStateException("Synthetic B renderer failure"), name, index,
                                    formats.first(), C.FORMAT_HANDLED, false, PlaybackException.ERROR_CODE_DECODING_FAILED
                                )
                            }
                            super.replaceStream(formats, stream, startPositionUs, offsetUs, mediaPeriodId)
                        }
                    }
                }
            }
            val player = ExoPlayer.Builder(context, renderers)
                .setMediaSourceFactory(DefaultMediaSourceFactory(factory)).build()
            val failure = CompletableDeferred<PlaybackException>()
            val end = CompletableDeferred<Unit>()
            val intent = PlaybackIntent().apply { request(true) }
            var activeLink: TimelineJoin? = null
            var forcedAdvance = false
            fun diagnostic(error: PlaybackException): String {
                val exo = error as? ExoPlaybackException
                val uid = exo?.mediaPeriodId?.periodUid
                val timeline = player.currentTimeline
                fun window(period: Any?): Int {
                    val index = period?.let { timeline.getIndexOfPeriod(it) } ?: return -2
                    return if (index < 0) -1 else timeline.getPeriod(index, Timeline.Period()).windowIndex
                }
                return "interrupted=$interrupted state=${player.playbackState} sameError=${player.playerError === error} " +
                    "at=${player.currentPosition}/${player.duration} current=${player.currentMediaItemIndex} " +
                    "items=${(0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }} " +
                    "type=${exo?.type} failedWindow=${window(uid)} replacedWindow=${window(replaced.get())} " +
                    "samePeriod=${uid == replaced.get()} attempts=${attempts.get()}"
            }
            var onError = ""
            try {
                player.volume = 0f
                player.addListener(object : Player.Listener {
                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
                    ) {
                        val active = activeLink ?: return
                        if (active.crossed(oldPosition, newPosition, reason)) {
                            forcedAdvance = active.forcedByRenderer(player, newPosition)
                        }
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        onError = diagnostic(error)
                        activeLink?.returnFromForcedAdvance(player, error)
                        if (!failure.complete(error)) end.completeExceptionally(error)
                    }
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_ENDED) end.complete(Unit)
                    }
                })
                player.setMediaItem(item("a"))
                player.prepare()
                player.play()
                withTimeout(6000) { while (!player.isPlaying || player.currentPosition < 300) delay(20) }
                val link = checkNotNull(TimelineJoin.append(player, item("b")))
                activeLink = link
                val error = withTimeout(6000) { failure.await() }
                assertEquals(PlaybackException.ERROR_CODE_DECODING_FAILED, error.errorCode)
                assertTrue("Unexpected normal transition [$onError]", forcedAdvance)
                assertTrue("callback=[$onError] now=[${diagnostic(error)}] total=${link.durationMs} " +
                    "failedNext=${link.failedNext(player, error)}", link.unfinishedPredecessor(player, error))
                val at = player.currentPosition
                assertTrue(at in 300L until link.durationMs)
                if (interrupted) intent.interrupt()
                link.trim(player)
                assertFalse(link.unfinishedPredecessor(player, error))
                link.preparePredecessor(player, intent)
                assertEquals(1, player.mediaItemCount)
                assertEquals("a", player.currentMediaItem?.mediaId)
                assertEquals(!interrupted, player.playWhenReady)
                assertEquals(at, player.currentPosition)
                withTimeout(6000) { while (player.playbackState != Player.STATE_READY) delay(20) }
                if (interrupted) {
                    assertFalse(player.isPlaying)
                    assertTrue(intent.regain())
                    player.play()
                }
                withTimeout(6000) { end.await() }
                assertEquals("a", player.currentMediaItem?.mediaId)
                assertEquals(1, attempts.get())
                assertNull(player.playerError)
            } finally { player.release() }
        }
    }

    @Test fun oneAudioTrackReceivesEverySampleAcrossTheNaturalBoundary() = runBlocking(Dispatchers.Main) {
        val first = signal(72_000, 1)
        val second = signal(36_000, -1)
        val stream = ByteArrayOutputStream()
        val badFormat = AtomicInteger()
        val sink = object : TeeAudioProcessor.AudioBufferSink {
            override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
                if (sampleRateHz != 48_000 || channelCount != 2 || encoding != C.ENCODING_PCM_16BIT) {
                    badFormat.incrementAndGet()
                }
            }

            override fun handleBuffer(buffer: ByteBuffer) {
                val bytes = ByteArray(buffer.remaining())
                buffer.duplicate().get(bytes)
                stream.write(bytes)
            }
        }
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(TeeAudioProcessor(sink))).build()
        }
        val factory = DataSource.Factory {
            ByteArrayDataSource { uri -> if (uri.lastPathSegment == "a.wav") first else second }
        }
        val player = ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(factory)).build()
        val started = CompletableDeferred<Unit>()
        val end = CompletableDeferred<Unit>()
        var link: TimelineJoin? = null
        var changes = 0
        var sinks = 0
        var underruns = 0
        try {
            player.volume = 0f
            player.addAnalyticsListener(object : AnalyticsListener {
                override fun onAudioTrackInitialized(
                    eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig
                ) { sinks++ }
                override fun onAudioUnderrun(
                    eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long,
                    elapsedSinceLastFeedMs: Long
                ) { underruns++ }
            })
            player.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) started.complete(Unit)
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
                ) {
                    val reserved = link ?: return
                    if (reserved.crossed(oldPosition, newPosition, reason)) {
                        assertFalse(reserved.forcedByRenderer(player, newPosition))
                        changes++
                        reserved.trim(player)
                    }
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED) end.complete(Unit)
                }
                override fun onPlayerError(error: PlaybackException) {
                    started.completeExceptionally(error)
                    end.completeExceptionally(error)
                }
            })
            player.setMediaItem(item("a"))
            player.prepare()
            player.play()
            withTimeout(6_000) { started.await() }
            val cancelled = checkNotNull(TimelineJoin.append(player, item("cancelled")))
            assertEquals("a", player.currentMediaItem?.mediaId)
            assertNull(TimelineJoin.append(player, item("third")))
            cancelled.trim(player)
            assertEquals(1, player.mediaItemCount)
            link = checkNotNull(TimelineJoin.append(player, item("b")))
            cancelled.trim(player)
            assertEquals(2, player.mediaItemCount)
            assertEquals("a", player.getMediaItemAt(1).mediaMetadata.title)
            withTimeout(8_000) { end.await() }
            assertEquals("b", player.currentMediaItem?.mediaId)
            assertEquals("b", player.currentMediaItem?.mediaMetadata?.title)
            assertEquals(1, player.mediaItemCount)
            assertEquals(1, changes)
            assertEquals(1, sinks)
            assertEquals(0, underruns)
            assertEquals(0, badFormat.get())
            assertArrayEquals(first.copyOfRange(44, first.size) + second.copyOfRange(44, second.size), stream.toByteArray())
        } finally { player.release() }
    }
}
