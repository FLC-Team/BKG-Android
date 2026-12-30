package cn.flc.bk.player

import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.AutoLyricsStatus
import cn.flc.bk.MainActivity
import cn.flc.bk.autoLyricsPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in real-time check. Enable the setting in the guest UI on the isolated phone first.
 * Neither the playback clock nor the idle timer is substituted by this test.
 */
@RunWith(AndroidJUnit4::class)
class IdleLyricsPlaybackDeviceTest {
    private fun SemanticsNode.tree(): Sequence<SemanticsNode> =
        sequenceOf(this) + children.asSequence().flatMap { it.tree() }

    private suspend fun await(condition: (PlaybackState) -> Boolean) =
        withTimeout(8_000) { Playback.state.first(condition) }

    @Test fun silentPlaybackEntersLyricsAfterOneMinuteAndRestoresPausedQueue() {
        SilentPair.requireEmulator()
        assumeTrue(InstrumentationRegistry.getArguments().getString("idleClock") == "true")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                assertTrue(it.resources.configuration.screenWidthDp < 600)
            }
            fun player(): Boolean {
                var present = false
                scenario.onActivity { activity ->
                    val nodes = activity.window.decorView.allViews.filterIsInstance<RootForTest>()
                        .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }.toList()
                    assertTrue(activity.hasWindowFocus() && nodes.isNotEmpty())
                    present = nodes.any { it.config.getOrNull(SemanticsProperties.PaneTitle) == "全屏播放器" }
                    if (present) assertTrue("Automatic entry must select lyrics", nodes.any {
                        it.config.getOrNull(SemanticsActions.OnClick)?.label == "返回封面"
                    })
                }
                return present
            }
            runBlocking {
                val initial = await { it.queue.size == 2 }
                SilentPair.verify(initial)
                withTimeout(5000) { autoLyricsPreference.state.first { it == AutoLyricsStatus.ON } }
                delay(700)
                assertFalse(player())
                val start = SystemClock.uptimeMillis()
                try {
                    withContext(Dispatchers.Main) {
                        Playback.playAt(initial.currentIndex)
                        await { it.playing && it.current == initial.current && it.pending == null }
                        Playback.seek(0)
                        await { it.playing && it.positionMs < 2_000 }
                    }
                    val target = checkNotNull(Playback.state.value.idleLyricsTarget())
                    withTimeout(72_000) {
                        while (!player()) {
                            assertEquals(target, Playback.state.value.idleLyricsTarget())
                            delay(300)
                        }
                    }
                    val elapsed = SystemClock.uptimeMillis() - start
                    Log.i("BKIdleLyrics", "elapsedMs=$elapsed")
                    assertTrue(elapsed >= IDLE_LYRICS_MS)
                } finally {
                    withContext(Dispatchers.Main) {
                        try {
                            if (Playback.state.value.playWhenReady) Playback.toggle()
                            await { !it.playing && !it.playWhenReady && it.pending == null }
                            Playback.seek(initial.positionMs)
                            await { it.positionMs == initial.positionMs }
                            assertEquals(initial.current, Playback.state.value.current)
                            assertEquals(initial.queue, Playback.state.value.queue)
                        } finally {
                            Playback.exitPlayback()
                            delay(400)
                        }
                    }
                }
            }
        }
    }
}
