package cn.flc.bk

import android.os.SystemClock
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.PlayMode
import cn.flc.bk.player.PlayQueue
import cn.flc.bk.player.PlaybackLoadStage
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the production actions in a real focusable popup. Apply edits to an in-memory
 * PlayQueue only. No service, catalogue requests, credentials or media files are involved.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SongQueueMenuDeviceTest {
    private companion object {
        const val OPEN = "更多操作"
        const val NEXT = "下一首播放"
        const val CANCEL = "取消插播"
        const val REMOVE = "从播放队列移除"
        const val PREPARING = "播放准备中，稍后可调整队列"
        const val AMBIGUOUS = "有多条同曲，请在播放队列中选择"
    }

    private fun song(audio: Int, hash: String = "ab".repeat(16)) =
        Track("kg:$hash:$audio:81", "同名样本", hash = hash, audioId = audio.toString(), albumId = "81")

    private val original = song(10)
    private val search = song(10, "AB".repeat(16))
    private val first = original.copy(fileId = "101").asPlaylistRow()
    private val second = original.copy(fileId = "202").asPlaylistRow()
    private val current = song(11)
    private val other = song(12)
    private val baseline = PlayQueue(listOf(current, first, second, other), index = 0, priority = listOf(3, 2))
    private var order = baseline
    private fun PlayQueue.published() = PlaybackState(queue = tracks, currentIndex = index,
        upcoming = priority.map { tracks[it] }, positionMs = 500L, playbackTurn = 7L, sessionActive = true)
    private val playback = MutableStateFlow(order.published())
    private var target by mutableStateOf(second)
    private var ticket by mutableStateOf<Any?>(null)
    private var sessionCurrent = true
    private var waiting = false
    private var rejected = 0
    private val added = mutableListOf<Track>()
    private val withdrawn = mutableListOf<Track>()
    private val removed = mutableListOf<Int>()
    private lateinit var scenario: ActivityScenario<MainActivity>

    private fun publish(next: PlayQueue) {
        order = next
        playback.value = next.published()
    }

    @Composable
    private fun MenuHost() {
        val row = target
        val token = ticket
        Box {
            TextButton({ ticket = Any() }) { Text(OPEN) }
            if (token != null) key(token) {
                ActionSheet("歌曲操作", { ticket = null }) {
                    val queue = rememberSongQueueActions(row, dismiss = { if (ticket === token) ticket = null },
                        current = { ticket === token && target == row && sessionCurrent },
                        enqueue = { added += row; publish(order.enqueue(row)) },
                        playback = playback, waiting = { waiting },
                        cancel = { withdrawn += it; publish(order.cancelNext(it)) },
                        remove = { removed += it; publish(order.remove(it)) },
                        unavailable = { rejected++ })
                    MenuGrid(listOf(queue.next))
                    queue.hint?.let { MenuRow(it) }
                    queue.remove?.let { MenuCard { MenuRow(it) } }
                }
            }
        }
    }

    private fun withMenu(test: () -> Unit) {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent { MaterialTheme { MenuHost() } }
            }
        }
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                scenario = it
                test()
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }

    private fun SemanticsNode.tree(): Sequence<SemanticsNode> =
        sequenceOf(this) + children.asSequence().flatMap { it.tree() }

    private fun node(label: String) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
        .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }.firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }

    private fun action(label: String) = node(label)?.config?.takeUnless { SemanticsProperties.Disabled in it }
        ?.getOrNull(SemanticsActions.OnClick)?.action

    private fun await(description: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 6000
        do {
            var ready = false
            scenario.onActivity { ready = predicate() }
            if (ready) return
            SystemClock.sleep(24)
        } while (SystemClock.uptimeMillis() < deadline)
        fail(description)
    }

    private fun open(row: Track, vararg expected: String) {
        await("Song action anchor") { ticket == null && action(OPEN) != null }
        scenario.onActivity {
            target = row
            assertTrue(checkNotNull(action(OPEN)).invoke())
        }
        await("Popup for ${row.fileId}") { action(NEXT) != null || action(CANCEL) != null }
        scenario.onActivity {
            val visible = setOf(NEXT, CANCEL, REMOVE).filterTo(mutableSetOf()) { node(it) != null }
            assertEquals("Actions for ${row.fileId}", expected.toSet(), visible)
            assertTrue(expected.all { action(it) != null })
        }
    }

    private fun hint(text: String) {
        scenario.onActivity {
            assertTrue(text, SemanticsProperties.Disabled in checkNotNull(node(text)).config)
        }
    }

    /** Capture the displayed action and mutate the state on the same main-thread turn.
     * A callback reading only the last composition would send a stale row index here.
     */
    private fun choose(label: String, repeatTap: Boolean = false, before: () -> Unit = {}) {
        scenario.onActivity {
            val click = checkNotNull(action(label))
            before()
            assertTrue(click())
            if (repeatTap) click()
        }
        await("Dismiss $label") { ticket == null && action(OPEN) != null }
    }

    @Test fun dismissalImmediatelyRetiresTheSheetEvenBeforeItsExitAnimation() = withMenu {
        open(second, CANCEL, REMOVE)
        lateinit var oldRemove: () -> Boolean
        scenario.onActivity {
            oldRemove = checkNotNull(action(REMOVE))
            val sheet = WindowInspector.getGlobalWindowViews().asSequence().filter { it.hasWindowFocus() }
                .flatMap { it.allViews }.filterIsInstance<RootForTest>()
                .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
                .first { it.config.getOrNull(SemanticsProperties.PaneTitle) == "歌曲操作" }
            assertTrue(sheet.config[SemanticsActions.Dismiss].action!!.invoke())
            oldRemove()
            assertTrue(removed.isEmpty())
        }
        await("Dismissed menu") { ticket == null && action(OPEN) != null }
        open(second, CANCEL, REMOVE)
        scenario.onActivity { oldRemove() }
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_ESCAPE)
        await("Esc returns to the song") { ticket == null && action(OPEN) != null }
        assertTrue(removed.isEmpty() && withdrawn.isEmpty())
        assertEquals(0, rejected)
    }

    @Test fun cancellingAndRemovingRespectQueueOccurrencesAndKeepFifoOrder() = withMenu {
        open(search, CANCEL)
        hint(AMBIGUOUS)
        choose(CANCEL, repeatTap = true)
        assertSame(second, withdrawn.single())
        assertEquals(baseline.tracks, order.tracks)
        assertEquals(listOf(3), order.priority)

        open(first, NEXT, REMOVE)
        choose(NEXT)
        assertEquals(listOf(first), added)
        assertEquals(listOf(3, 1), order.priority)

        open(second, CANCEL, REMOVE)
        choose(REMOVE, repeatTap = true) {
            val live = playback.value
            playback.value = live.copy(queue = live.queue.toList(), positionMs = 2000L, playing = true,
                playWhenReady = true, upcoming = live.upcoming.toList())
        }
        assertEquals(listOf(2), removed)
        assertEquals(listOf(current, first, other), order.tracks)
        assertEquals(listOf(2, 1), order.priority)
        assertSame(current, order.current)

        open(search, CANCEL, REMOVE)
        choose(REMOVE)
        assertEquals(listOf(2, 1), removed)
        assertEquals(listOf(current, other), order.tracks)
        assertEquals(listOf(1), order.priority)
        open(search, NEXT)
        choose(NEXT)
        assertEquals(listOf(current, other, search), order.tracks)
        assertEquals(listOf(1, 2), order.priority)
    }

    @Test fun staleActionsNeverFallThroughToAnotherOccurrenceOrSession() = withMenu {
        fun reject(label: String, change: () -> Unit) {
            scenario.onActivity {
                waiting = false
                publish(baseline)
            }
            open(second, CANCEL, REMOVE)
            val count = rejected
            choose(label, before = change)
            assertEquals("Expected stale $label feedback", count + 1, rejected)
            assertTrue(added.isEmpty() && withdrawn.isEmpty() && removed.isEmpty())
        }
        reject(REMOVE) { publish(order.remove(1)) }
        reject(CANCEL) { publish(order.cancelNext(second).enqueue(first)) }
        reject(REMOVE) { playback.value = playback.value.copy(playbackTurn = 8L) }
        reject(CANCEL) { playback.value = playback.value.copy(mode = PlayMode.SHUFFLE) }
        reject(REMOVE) { playback.value = playback.value.copy(pending = other, loadStage = PlaybackLoadStage.RESOLVING) }
        open(second, NEXT)
        hint(PREPARING)
        scenario.onActivity { ticket = null }
        reject(CANCEL) { waiting = true }
        open(second, NEXT)
        hint(PREPARING)
        scenario.onActivity { ticket = null }

        scenario.onActivity {
            waiting = false
            publish(PlayQueue(listOf(current, second, second.copy()), index = 0))
        }
        open(second, NEXT)
        hint(AMBIGUOUS)
        scenario.onActivity { ticket = null }
        scenario.onActivity { publish(baseline) }
        // An intervening visible queue edit invalidates the menu even after the rows return.
        open(second, CANCEL, REMOVE)
        await("Popup subscribed to queue edits") { playback.subscriptionCount.value == 1 }
        scenario.onActivity { publish(order.remove(1)) }
        await("First queue change invalidated and released the snapshot") { playback.subscriptionCount.value == 0 }
        scenario.onActivity { publish(baseline) }
        val count = rejected
        choose(CANCEL)
        assertEquals(count + 1, rejected)
        open(second, CANCEL, REMOVE)
        choose(REMOVE) { sessionCurrent = false }
        assertTrue(added.isEmpty() && withdrawn.isEmpty() && removed.isEmpty())
    }
}
