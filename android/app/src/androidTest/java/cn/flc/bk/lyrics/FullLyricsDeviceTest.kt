package cn.flc.bk.lyrics

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.player.LocalPlayerActive
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the same lifecycle and composition as the player with an in-memory observer only. */
@RunWith(AndroidJUnit4::class)
class FullLyricsDeviceTest {
    @Test fun instrumentalNoticeHasNoRetryAndARegularMissStillDoes() {
        val page = FullLyrics()
        val reader = page.open()
        var root: RootForTest? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                root = LocalView.current as RootForTest
                CompositionLocalProvider(LocalPlayerActive provides true) {
                    LyricPane(page, 0, onSeek = { fail("An empty state must not seek") })
                }
            }
        }
        fun contains(node: SemanticsNode, label: String): Boolean =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                node.children.any { contains(it, label) }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun checkNotice(notice: LyricUnavailable) {
                    scenario.onActivity { reader.publish(null, notice) }
                    val until = SystemClock.elapsedRealtime() + 5_000
                    do {
                        var found = false
                        scenario.onActivity {
                            val node = root?.semanticsOwner?.rootSemanticsNode ?: return@onActivity
                            found = contains(node, notice.message)
                            if (found) assertEquals(!notice.instrumental, contains(node, "重试"))
                        }
                        if (found) return
                        SystemClock.sleep(20)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail("Missing notice: ${notice.message}")
                }
                checkNotice(LyricUnavailable("暂无匹配歌词"))
                checkNotice(LyricUnavailable("纯音乐，请欣赏", instrumental = true))
                checkNotice(LyricUnavailable("连接超时，请稍后重试"))
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }

    @Test fun repeatedPageChangesKeepOneReaderAndNeverStartItForAnObscuredSelection() {
        val lines = LyricTimeline(listOf(LyricLine(0, "合成片段")))
        val privateSource = LyricDocument("sample", lines, privateCopy = true)
        val file = LyricDocument("file", lines)
        var active by mutableStateOf(true)
        var covered by mutableStateOf(false)
        var showing by mutableStateOf(false)
        var selection by mutableIntStateOf(0)
        var style by mutableIntStateOf(0)
        var page: FullLyrics? = null
        var starts = 0
        var stops = 0
        var rechecked = 0
        var update by mutableIntStateOf(0)
        var composed = -1
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val id = update
                val window = remember(selection) { FullLyrics() }
                val source = if (selection == 1) file else privateSource
                ObserveFullLyrics(window, active, showing, covered, style) {
                    starts++
                    if (hint === file) rechecked++
                    confirm(source) { true }
                    publish(LoadedLyrics(lines, source.offsetKey, LyricSettings(), style, LyricDisplay(lines)), null)
                    try {
                        awaitCancellation()
                    } finally {
                        stops++
                    }
                }
                SideEffect { page = window; composed = id }
            }
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun verify(reads: Int, open: Boolean, change: () -> Unit) {
                    scenario.onActivity { change(); update++ }
                    val until = SystemClock.elapsedRealtime() + 5_000
                    do {
                        var ready = false
                        scenario.onActivity {
                            ready = composed == update && starts == reads &&
                                stops == reads - (if (open) 1 else 0) && page?.current(style) == open
                        }
                        if (ready) return
                        SystemClock.sleep(20)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail("Expected readers=$reads active=$open, got starts=$starts stops=$stops")
                }
                verify(0, false) {}
                verify(0, false) { showing = true; covered = true }
                verify(1, true) { covered = false }
                repeat(5) {
                    verify(1, true) { showing = false }
                    verify(1, true) { showing = true }
                }
                verify(1, true) { showing = false }
                verify(1, false) { style++ }
                verify(2, true) { showing = true }
                verify(2, true) { showing = false }
                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                verify(2, false) {}
                verify(3, true) { showing = true }
                verify(3, false) { covered = true; selection = 1 }
                verify(4, true) { covered = false }
                verify(4, false) { showing = false }
                verify(5, true) { showing = true }
                assertEquals(1, rechecked)
                verify(5, false) { active = false }
                verify(6, true) { active = true }
                assertEquals(1, rechecked)
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
