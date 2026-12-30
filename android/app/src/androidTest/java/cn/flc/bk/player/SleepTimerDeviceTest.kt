package cn.flc.bk.player

import androidx.test.core.app.ActivityScenario
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** Exercise the actual service on the verified two-silent-file emulator only. */
class SleepTimerDeviceTest {
    private suspend fun waitState(test: (PlaybackState) -> Boolean) =
        withTimeout(8000L) { Playback.state.first(test) }

    @Test fun swipeUndoLyricStartAndEndStopKeepTheConfirmedTurn() {
        SilentPair.requireEmulator()
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking(Dispatchers.Main) {
                val initial = waitState { it.queue.size == 2 }
                SilentPair.verify(initial)
                val original = checkNotNull(initial.current)
                val other = initial.queue.single { it != original }
                try {
                    Playback.setOptions(preload = true, smooth = false, gapless = true, skipTrailingSilence = false)
                    Playback.playAt(initial.currentIndex)
                    val live = waitState { it.playing && it.current == original && it.durationMs > 0 }
                    val target = SeekTarget(live.playbackTurn, live.currentIndex)
                    Playback.toggle()
                    waitState { !it.playWhenReady && !it.playing }
                    Playback.swipeNext(other)
                    waitState { it.upcoming == listOf(other) }
                    Playback.undoQueue(checkNotNull(Playback.queueMessages.value))
                    val undone = waitState { it.upcoming.isEmpty() }
                    assertEquals(initial.queue, undone.queue)
                    assertFalse(undone.playWhenReady)
                    Playback.setTimer(target, 30)
                    assertNotNull(SleepTimer.plan?.deadline)
                    Playback.setTimer(target, 0)
                    assertNull(SleepTimer.plan)
                    Playback.playFrom(target, 86500L)
                    waitState { it.playing && it.positionMs >= 86500L }
                    Playback.setTimer(target, -1)
                    assertTrue(SleepTimer.stopAtEnd)
                    val end = waitState { !it.playWhenReady && !it.playing && it.pending == null }
                    assertEquals(original, end.current)
                    assertEquals(live.playbackTurn, end.playbackTurn)
                    assertNull(SleepTimer.plan)
                    assertTrue(end.positionMs >= 89500)
                } finally {
                    Playback.setOptions(preload = false, smooth = false)
                    if (Playback.state.value.current != original) {
                        Playback.playAt(initial.currentIndex)
                        waitState { it.current == original && it.pending == null }
                    }
                    if (Playback.state.value.playWhenReady) Playback.toggle()
                    Playback.state.value.upcoming.forEach { Playback.cancelNext(it) }
                    Playback.seek(initial.positionMs)
                    Playback.exitPlayback()
                    Catalog.applyPlaybackOptions()
                    delay(400)
                }
            }
        }
    }
}
