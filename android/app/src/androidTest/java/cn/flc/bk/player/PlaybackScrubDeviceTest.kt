package cn.flc.bk.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the actual Media3 service and touch slider together, with no catalogue or lyric UI.
 * Only the hash-checked, disposable pair is permitted. Never change persisted playback options.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackScrubDeviceTest {
    private class Strip {
        private lateinit var view: View
        private var bounds = Rect.Zero
        private var scale = 1f
        private var down = 0L
        private var preview by mutableStateOf<Long?>(null)
        private var turn = 0L

        @Composable fun Content() {
            val state by Playback.state.collectAsState()
            val controls = remember { ControlVisibility() }
            val seek = remember(state.playbackTurn, state.currentIndex) { state.timelineSeek() }
            DisposableEffect(Unit) {
                val reader = PlaybackDisplay.observe()
                onDispose { reader.close() }
            }
            view = LocalView.current
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                scale = minOf(LocalDensity.current.density, constraints.maxWidth / 310f, constraints.maxHeight / 140f)
                CompositionLocalProvider(LocalDensity provides Density(scale, 1f),
                    LocalLayoutDirection provides LayoutDirection.Ltr, LocalPlayerMotion provides false) {
                    MaterialTheme {
                        Box(Modifier.width(300.dp).onGloballyPositioned { bounds = it.boundsInRoot() }) {
                            ControlStrip(state, preview ?: state.positionMs, { preview = it }, {}, controls, false,
                                PlayerLayout(360f, 640f, 1f, false), animated = false, queueVisible = false, seek = seek)
                        }
                    }
                }
            }
            val focused = LocalWindowInfo.current.isWindowFocused
            SideEffect { turn = if (focused) state.playbackTurn else 0L }
        }

        private fun send(action: Int, dx: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                bounds.center.x + dx * scale, bounds.top + 24 * scale, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }

        suspend fun hold(current: PlaybackState): Long {
            withTimeout(3_000) { while (turn != current.playbackTurn || bounds.isEmpty) delay(16) }
            down = SystemClock.uptimeMillis()
            send(MotionEvent.ACTION_DOWN, 0)
            send(MotionEvent.ACTION_MOVE, -58)
            return checkNotNull(preview) { "Slider did not start a horizontal drag" }.also {
                assertTrue("Expected an early position, got $it", it in 2_000L..40_000L)
            }
        }

        fun finish(cancel: Boolean) {
            if (down == 0L) return
            send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, -58)
            down = 0L
            assertNull(preview)
        }
    }

    private suspend fun await(label: String, condition: (PlaybackState) -> Boolean): PlaybackState =
        withTimeoutOrNull(8_000) { Playback.state.first(condition) } ?: run {
            val s = Playback.state.value
            error("$label: index=${s.currentIndex} position=${s.positionMs} playing=${s.playing} " +
                "requested=${s.playWhenReady} pending=${s.pending != null} failed=${s.failed != null}")
        }

    private enum class Release { Commit, Cancel, Pause, NewSeek }

    @Test fun releaseAcrossTheTailSeeksTheOriginalOnce() = acrossTail(Release.Commit)

    @Test fun cancelAcrossTheLinkedTailAdvancesOnce() = acrossTail(Release.Cancel, gapless = true)

    @Test fun pauseBeforeReleaseAcrossAnUnpreparedTailKeepsTheOriginalSilent() =
        acrossTail(Release.Pause, preload = false)

    @Test fun explicitSeekBeforeFingerUpWinsOnTheSameTurn() = acrossTail(Release.NewSeek)

    /** Observe the actual decoder boundary, independently of emulator speed and wall-clock delays. */
    private fun acrossTail(release: Release, preload: Boolean = true, gapless: Boolean = false) {
        SilentPair.requireEmulator()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val strip = Strip()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent { strip.Content() }
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                runBlocking(Dispatchers.Main) {
                    val initial = await("fixture") { it.queue.size == 2 }
                    SilentPair.verify(initial)
                    try {
                        Playback.setOptions(preload, smooth = true, saveBattery = false, gapless = gapless)
                        Playback.playAt(initial.currentIndex)
                        await("verified start") { it.playing && it.current == initial.current }
                        Playback.seek(86_000)
                        val before = await("tail") {
                            it.playing && it.positionMs in 87_000L..89_000L && it.currentIndex == initial.currentIndex
                        }
                        val target = strip.hold(before)
                        val boundary = await("decoder end while dragging") {
                            it.playbackTurn != before.playbackTurn || it.pending != null || it.failed != null ||
                                !it.playing && it.positionMs >= 89_900
                        }
                        assertEquals("Natural handoff stole a held slider", before.playbackTurn, boundary.playbackTurn)
                        assertEquals(initial.currentIndex, boundary.currentIndex)
                        assertNull("A held slider must defer automatic navigation", boundary.pending)
                        assertNull(boundary.failed)
                        assertTrue(boundary.playWhenReady)
                        assertEquals(before.seekRevision, boundary.seekRevision)
                        val pause = release == Release.Pause
                        if (pause) Playback.toggle()
                        // No recomposition can help here. The service must invalidate the old gesture.
                        val expected = if (release == Release.NewSeek) 6_000L.also { Playback.seek(it) } else target
                        strip.finish(cancel = release == Release.Cancel)
                        if (release == Release.Cancel) {
                            val switched = await("one continuation after cancellation") {
                                it.currentIndex != initial.currentIndex && it.playing && it.pending == null
                            }
                            assertEquals(TrackChange.AUTO, switched.change)
                            assertEquals(before.seekRevision, switched.seekRevision)
                            assertNull(withTimeoutOrNull(700) {
                                Playback.state.first { it.playbackTurn != switched.playbackTurn || it.pending != null }
                            })
                        } else {
                            val returned = await("release commits once") {
                                it.seekRevision == before.seekRevision + 1 && it.playing == !pause &&
                                    it.positionMs in expected..expected + 1_500L
                            }
                            assertEquals(before.playbackTurn, returned.playbackTurn)
                            assertEquals(initial.currentIndex, returned.currentIndex)
                            assertEquals(!pause, returned.playWhenReady)
                            assertNull(withTimeoutOrNull(700) {
                                Playback.state.first {
                                    it.playbackTurn != before.playbackTurn || it.pending != null ||
                                        it.seekRevision != returned.seekRevision || it.playWhenReady == pause ||
                                        pause && (it.playing || it.positionMs != returned.positionMs)
                                }
                            })
                        }
                    } finally {
                        try {
                            strip.finish(cancel = true)
                            if (Playback.state.value.currentIndex != initial.currentIndex || Playback.state.value.pending != null) {
                                Playback.playAt(initial.currentIndex)
                            }
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            await("restore paused row") {
                                it.currentIndex == initial.currentIndex && it.pending == null && !it.playing
                            }
                            Playback.seek(initial.positionMs)
                        } finally {
                            Playback.exitPlayback()
                            Catalog.applyPlaybackOptions()
                            delay(400)
                        }
                    }
                    assertEquals(initial.queue, Playback.state.value.queue)
                    assertEquals(initial.currentIndex, Playback.state.value.currentIndex)
                    assertEquals(initial.positionMs, Playback.state.value.positionMs)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
