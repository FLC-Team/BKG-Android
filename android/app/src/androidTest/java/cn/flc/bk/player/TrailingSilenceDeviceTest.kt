package cn.flc.bk.player

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Offline Android 15 emulator only. No volume, radio or persistent preference changes.
 * Keep both generated files private to the app while the real Media3 service reads them.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class TrailingSilenceDeviceTest {
    private val rate = 16_000
    private val duration = 36_000L
    private val markerEnd = 33_000L
    private val skipAt = markerEnd + 250L
    private val seekTo = 31_000L

    /** PCM16 mono. One smooth 5 Hz bipolar pulse in the final 200 ms before 33 s.
     * All four 50 ms blocks peak near 96/32768 (-51 dBFS), above the -55 dBFS gate.
     */
    private fun wav(marker: Boolean): ByteArray {
        val bytes = (duration * rate / 1000).toInt() * 2
        val data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
        data.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        data.put("data".toByteArray()).putInt(bytes)
        if (marker) {
            val count = rate / 5
            data.position(44 + 2 * ((markerEnd * rate / 1000).toInt() - count))
            repeat(count) { i ->
                val x = sin(2.0 * PI * i / count)
                data.putShort((96 * x * x * x).roundToInt().toShort())
            }
        }
        return data.array()
    }

    /** Only delete the exact URI returned by this insert, even on a failed write or assertion. */
    private suspend fun fixture(context: Context, marker: Boolean, block: suspend (Uri) -> Unit) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, "bk-tail-${UUID.randomUUID()}.wav")
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = checkNotNull(resolver.insert(collection, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(wav(marker)) }
            block(uri)
        } finally {
            assertEquals("temporary fixture cleanup", 1, resolver.delete(uri, null, null))
        }
    }

    private suspend fun await(label: String, predicate: (PlaybackState) -> Boolean): PlaybackState =
        withTimeoutOrNull(9_000) { Playback.state.first(predicate) } ?: run {
            val state = Playback.state.value
            error("$label index=${state.currentIndex} at=${state.positionMs} playing=${state.playing} " +
                "pending=${state.pending != null} failed=${state.failed != null} interrupted=${state.interrupted}")
        }

    @Test fun backgroundTailSkipsOnlyAfterTheMarkerAndHonorsTheSwitch() {
        SilentPair.requireEmulator()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        assumeTrue("requires an offline silent-pair emulator", network.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await("fixture queue") { it.queue.size == 2 }
                SilentPair.verify(initial)
                fixture(context, marker = true) { marked ->
                    fixture(context, marker = false) { silent ->
                        withContext(Dispatchers.IO) {
                            val cut = checkNotNull(decodeLocalTail(context, marked, duration)) { "missing marker cut" }
                            assertTrue("marker cut at $cut ms", cut in (skipAt - 1)..(skipAt + 1))
                            assertNull("all-zero PCM has no sound boundary", decodeLocalTail(context, silent, duration))
                        }
                        check(Catalog.owner == "guest" && Playback.state.value == initial && network.activeNetwork == null)
                        val queue = listOf(
                            Track("local:$marked", "合成脉冲", durationMs = duration, uri = marked.toString()),
                            Track("local:$silent", "合成静音", durationMs = duration, uri = silent.toString())
                        )
                        try {
                            for (enabled in listOf(true, false)) {
                                withContext(Dispatchers.Main) {
                                    Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = enabled)
                                    Playback.playAll(queue)
                                }
                                val a = await("first deck") {
                                    it.queue == queue && it.currentIndex == 0 && it.playing && it.pending == null &&
                                        it.durationMs == duration && it.positionMs >= 250
                                }
                                scenario.moveToState(Lifecycle.State.CREATED)
                                withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                                withContext(Dispatchers.Main.immediate) {
                                    if (enabled) holdAndRewind(a)
                                    verifyHandoff(a, enabled)
                                }
                                assertFalse(PlaybackDisplay.visible.value)
                                scenario.moveToState(Lifecycle.State.RESUMED)
                            }
                        } finally {
                            try {
                                scenario.moveToState(Lifecycle.State.RESUMED)
                            } finally {
                                restore(initial)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun repeatAndGaplessEachCommitExactlyOneNewTurn() {
        SilentPair.requireEmulator()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        assumeTrue("requires an offline silent-pair emulator", network.activeNetwork == null)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            runBlocking {
                val initial = await("fixture queue") { it.queue.size == 2 }
                SilentPair.verify(initial)
                fixture(context, marker = true) { marked ->
                    val source = Track("local:$marked", "尾部边界", durationMs = duration, uri = marked.toString())
                    val next = checkNotNull(initial.current)
                    try {
                        for (single in listOf(true, false)) {
                            val mode = if (single) PlayMode.SINGLE else PlayMode.LOOP
                            val first = withContext(Dispatchers.Main) {
                                Playback.setOptions(preload = true, smooth = true, gapless = true,
                                    skipTrailingSilence = true)
                                Playback.selectMode(mode)
                                Playback.playAll(listOf(source, next))
                                await("start turn") {
                                    it.playing && it.current == source && it.mode == mode &&
                                        it.pending == null && it.positionMs in 300L..5_000L
                                }
                            }
                            scenario.moveToState(Lifecycle.State.CREATED)
                            withTimeout(3_000) { PlaybackDisplay.visible.first { !it } }
                            val start = SystemClock.elapsedRealtime()
                            withContext(Dispatchers.Main) { Playback.seek(seekTo) }
                            val after = await("new turn in $mode") {
                                it.failed != null || it.playing && it.playbackTurn != first.playbackTurn
                            }
                            val elapsed = SystemClock.elapsedRealtime() - start
                            assertTrue("unexpected handoff time in $mode: $elapsed", elapsed in 2_000L..4_500L)
                            assertEquals(if (single) source else next, after.current)
                            assertTrue(after.pending == null && after.failed == null && after.playWhenReady)
                            assertEquals(first.queue, after.queue)
                            val advanced = await("advance in $mode") {
                                it.playbackTurn != after.playbackTurn || it.positionMs in 1_100L..5_000L
                            }
                            assertEquals(after.playbackTurn, advanced.playbackTurn)
                            assertEquals(after.current, advanced.current)
                            assertTrue(advanced.playing)
                            scenario.moveToState(Lifecycle.State.RESUMED)
                        }
                    } finally {
                        try {
                            scenario.moveToState(Lifecycle.State.RESUMED)
                        } finally {
                            restore(initial)
                        }
                    }
                }
            }
        }
    }

    /** Hold across the cut, then release before the marker and pause in the same main-loop turn. */
    private suspend fun holdAndRewind(a: PlaybackState) {
        Playback.seek(seekTo)
        val drag = checkNotNull(Playback.beginScrub(SeekTarget(a.playbackTurn, 0), Playback.state.value.seekRevision))
        try {
            val held = await("held beyond marker") {
                it.playbackTurn != a.playbackTurn || it.pending != null || it.positionMs >= skipAt + 200
            }
            assertTrue(held.playing && held.pending == null && held.playbackTurn == a.playbackTurn)
        } finally {
            Playback.endScrub(drag, seekTo)
        }
        Playback.toggle()
        await("paused after scrub") { !it.playWhenReady && !it.playing && it.positionMs == seekTo }
        assertNull("late handoff after pause", withTimeoutOrNull(400) {
            Playback.state.first { it.playbackTurn != a.playbackTurn || it.playWhenReady || it.pending != null }
        })
    }

    /** Subscribe on the service looper so opening the second local file cannot hide
     * the actual position at which the automatic transition was requested.
     */
    private suspend fun verifyHandoff(a: PlaybackState, enabled: Boolean) {
        val start = SystemClock.elapsedRealtime()
        if (enabled) Playback.toggle() else Playback.seek(seekTo)
        val boundary = await("auto handoff enabled=$enabled") {
            it.pending != null || it.playbackTurn != a.playbackTurn || it.failed != null
        }
        val elapsed = SystemClock.elapsedRealtime() - start
        assertEquals(a.playbackTurn, boundary.playbackTurn)
        assertTrue(boundary.pending == a.queue[1] && boundary.playWhenReady && !boundary.interrupted)
        assertEquals(TrackChange.AUTO, boundary.previewChange)
        assertTrue("skipped test signal at $elapsed ms", elapsed >= markerEnd - seekTo - 150)
        val range = if (enabled) skipAt..(duration - 1_000L) else (duration - 100L)..duration
        assertTrue("handoff enabled=$enabled at ${boundary.positionMs} ms", boundary.positionMs in range)
        val b = await("confirmed successor") { it.playbackTurn != a.playbackTurn || it.failed != null }
        assertTrue(b.currentIndex == 1 && b.queue == a.queue && b.pending == null && b.failed == null)
        assertEquals(TrackChange.AUTO, b.change)
        val advancing = await("one advancing successor") {
            it.playbackTurn != b.playbackTurn || it.pending != null || it.positionMs >= 1_100
        }
        assertEquals(b.playbackTurn, advancing.playbackTurn)
        assertTrue(advancing.playing && advancing.playWhenReady && advancing.pending == null)
    }

    private suspend fun restore(initial: PlaybackState) = withContext(NonCancellable + Dispatchers.Main) {
        try {
            Playback.selectMode(initial.mode)
            Playback.setOptions(preload = false, smooth = false, skipTrailingSilence = false)
            Playback.playAll(initial.queue, initial.currentIndex)
            if (Playback.state.value.playWhenReady) Playback.toggle()
            await("restore queue") { it.queue == initial.queue && it.current == initial.current && it.pending == null }
            if (Playback.state.value.playWhenReady) Playback.toggle()
            Playback.seek(initial.positionMs)
            await("restore pause and position") {
                it.positionMs == initial.positionMs && !it.playing && !it.playWhenReady && it.upcoming.isEmpty()
            }
        } finally {
            Playback.exitPlayback()
            Catalog.applyPlaybackOptions()
        }
    }
}
