package cn.flc.bk

import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real offline header and modal window. No catalogue, player or account is used. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class OfflineSongsDialogDeviceTest {
    private val artists = listOf("云桥", "青苔", "屿间", "深巷", "林海")
    private val titles = listOf("远山来信", "纸上花园", "银河漫步", "在灯塔醒来", "微雨后", "春天的列车", "月亮邮局")
    private val rows = (1..51).map {
        val song = Track("kg:${"a".repeat(32)}:$it:8", titles[(it - 1) % titles.size],
            artists[(it - 1) % artists.size], "岛屿手记")
        OfflineSong(song, if (it % 3 == 1) listOf("我喜欢", "午后耳机") else listOf("夜航"))
    }
    private val selected = mutableListOf<Track>()
    private var live = PlaybackState()
    private var current = true
    private var verify: suspend (OfflineSong) -> Boolean = { true }
    private var failRead = false
    private var verifying = 0
    private val edits = BrowserEdits()
    private val source = OfflineSongSource(
        read = { page ->
            if (failRead) throw java.io.IOException("synthetic read")
            OfflineSongs(rows.drop((page - 1) * 50).take(50), rows.size, page)
        },
        verify = { verifying++; verify(it) },
        current = { current },
        play = { selected.add(it) },
        playback = { live }
    )

    private fun SemanticsNode.nodes(): List<SemanticsNode> = listOf(this) + children.flatMap { it.nodes() }
    private fun nodes() = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
        .flatMap { it.semanticsOwner.rootSemanticsNode.nodes() }

    private fun SemanticsNode.has(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
            config.getOrNull(SemanticsActions.OnClick)?.label == label

    private fun button(label: String) = nodes().firstNotNullOfOrNull { node ->
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.takeIf {
            node.has(label) && !node.config.contains(SemanticsProperties.Disabled)
        }
    }

    private lateinit var scenario: ActivityScenario<MainActivity>
    private fun await(label: String, match: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 6500L
        do {
            var ready = false
            scenario.onActivity { ready = match() }
            if (ready) return
            SystemClock.sleep(35)
        } while (SystemClock.elapsedRealtime() < end)
        fail(label)
    }

    private fun click(label: String) {
        await("Missing $label") { button(label) != null }
        scenario.onActivity { assertTrue(checkNotNull(button(label)).invoke()) }
    }

    private fun panel(test: () -> Unit) {
        val index = LocalCandidates(listOf(LocalIndexEntry("guest", "local:sample", "a".repeat(32), "1".repeat(64), 5L)))
        val input = SongListInput(mutableStateOf("岛屿"), mutableStateOf(emptySet()))
        val results = OfflineResult(favorite = OfflineFavorite(51, 51, "岛屿", 51))
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                CompositionLocalProvider(LocalAudioCandidates provides index, LocalBrowserEdits provides edits) {
                    MaterialTheme {
                        var open by remember { mutableStateOf(false) }
                        Surface {
                            Column(Modifier.padding(16.dp)) {
                                OfflineSearch(input, results, true) { open = true }
                            }
                            if (open) OfflineSongsDialog(source, input.filter.value) { open = false }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                scenario = it
                click("查看匹配歌曲")
                test()
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private val first = "本机播放第 1 首 远山来信"
    private val second = "本机播放第 2 首 纸上花园"

    @Test fun mergedSourcesFilterAndPageSurviveChangingViewAndRejectHiddenRows() = panel {
        await("Missing credits or filter") {
            edits.blockers == 1 && nodes().any { it.has("筛选 · 岛屿") } &&
                nodes().any { it.has("来自 我喜欢、午后耳机") } && button(first) != null
        }
        lateinit var hidden: () -> Boolean
        scenario.onActivity { hidden = checkNotNull(button(first)) }
        click("匹配歌曲下一页")
        await("Expected last page") { nodes().any { it.has("2 / 2") } && button(first) == null }
        scenario.onActivity { hidden(); assertTrue(selected.isEmpty()) }
        click("匹配歌曲上一页")
        await("Missing first page after returning") { button(first) != null && nodes().any { it.has("1 / 2") } }
        click("匹配歌曲下一页")
        click("本机播放第 51 首 " + rows.last().track.title)
        await("Did not play the only row") { selected == listOf(rows.last().track) }
        await("Did not release the modal") { edits.blockers == 0 && button("查看匹配歌曲") != null }
    }

    @Test fun failedReadAndChangedIndexCannotPlayOldResults() = panel {
        verify = { false }
        click(first)
        await("Expected stale warning") { button("重新读取") != null && button(first) == null }
        failRead = true
        click("重新读取")
        await("Missing retry after read error") {
            nodes().any { it.has("无法读取匹配歌曲，请检查存储空间后重试") }
        }
        failRead = false
        click("重新读取")
        await("Missing retried result") { button(first) != null }
        scenario.onActivity { current = false }
        click(first)
        await("Changed session accepted an old row") { button("重新读取") != null }
        click("关闭匹配歌曲")
        await("Unexpected playback or retained blocker") {
            verifying == 1 && selected.isEmpty() && edits.blockers == 0
        }
    }

    @Test fun leavingTheForegroundRetainsThePageButDoesNotResumeVerification() = panel {
        click("匹配歌曲下一页")
        val title = "本机播放第 51 首 " + rows.last().track.title
        val pending = CompletableDeferred<Unit>()
        scenario.onActivity { verify = { withContext(NonCancellable) { pending.await() }; true } }
        try {
            click(title)
            await("Check did not start") { verifying == 1 }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            await("Did not return to page two") { button(title) != null }
        } finally {
            pending.complete(Unit)
        }
        scenario.onActivity {
            assertTrue(selected.isEmpty())
            verify = { true }
        }
        click(title)
        await("Only a new click may play") { verifying == 2 && selected == listOf(rows.last().track) }
    }

    @Test fun slowerVerificationCannotOverridePauseNewSelectionOrDismissal() = panel {
        val wait = CompletableDeferred<Unit>()
        verify = { wait.await(); true }
        click(first)
        await("Missing verification") { verifying == 1 }
        scenario.onActivity { live = live.copy(seekRevision = 1); wait.complete(Unit) }
        await("Stale tap dispatched") { nodes().any { it.has("播放状态已变化，请重新点歌") } }
        val late = CompletableDeferred<Unit>()
        scenario.onActivity {
            verify = { if (it === rows.first()) withContext(NonCancellable) { late.await() }; true }
        }
        try {
            click(first)
            await("Missing delayed choice") { verifying == 2 }
            click(second)
            await("Latest selection did not win") { selected == listOf(rows[1].track) && edits.blockers == 0 }
        } finally {
            late.complete(Unit)
        }
        val exit = CompletableDeferred<Unit>()
        scenario.onActivity { verify = { withContext(NonCancellable) { exit.await() }; true } }
        try {
            click("查看匹配歌曲")
            click(first)
            await("Missing last verification") { verifying == 4 }
            click("关闭匹配歌曲")
            await("Modal stayed open") { edits.blockers == 0 }
        } finally {
            exit.complete(Unit)
        }
        scenario.onActivity { assertEquals(listOf(rows[1].track), selected) }
    }
}
