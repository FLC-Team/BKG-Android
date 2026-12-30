package cn.flc.bk

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Supply an in-memory cursor and playback state. No account endpoint, media lookup or playback action. */
@RunWith(AndroidJUnit4::class)
class RemoteHistoryDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun eachListenHasItsOwnNumberAndSelectionAcrossAppendRetryAndIdenticalRefresh() {
        val guest = runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(guest.login == null)
        val first = Track("sample", "第一条合成记录")
        val second = first.copy(title = "第二条合成记录")
        val third = first.copy(title = "第三条合成记录")
        val initial = listOf(first, second)
        val playback = MutableStateFlow(PlaybackState(queue = initial + third, currentIndex = 1))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val calls = mutableListOf<String>()
        val history = PersonalPages(scope) { cursor ->
            calls.add(cursor)
            when {
                cursor == "more" -> listOf(third) to ""
                calls.size == 3 -> error("合成刷新失败")
                else -> initial to "more"
            }
        }
        var root: RootForTest? = null
        lateinit var model: BrowseModel
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val browser = viewModel<BrowseModel>()
                val host = LocalView.current as RootForTest
                SideEffect { root = host; model = browser }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 360f, constraints.maxHeight / 620f)
                    CompositionLocalProvider(LocalDensity provides Density(density), LocalWindowMotion provides false) {
                        MaterialTheme {
                            Box(Modifier.size(360.dp, 620.dp)) {
                                RemoteHistoryList(browser, history, rememberLazyListState(), emptyList(), {}, playback) {}
                            }
                        }
                    }
                }
            }
        }
        fun node(text: String) = root?.semanticsOwner?.rootSemanticsNode?.tree()?.firstOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true ||
                it.config.getOrNull(SemanticsProperties.Text)?.any { label -> label.text == text } == true
        }
        fun click(label: String) {
            assertTrue(label, node(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        fun longPress(song: Track) {
            assertTrue(song.title, node(song.title)?.config?.getOrNull(SemanticsActions.OnLongClick)?.action?.invoke() == true)
        }
        fun selected(song: Track) = node(song.title)?.config?.getOrNull(SemanticsProperties.Selected)
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, ready: () -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 5000
                    do {
                        var done = false
                        scenario.onActivity { done = ready() }
                        if (done) return
                        SystemClock.sleep(25)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail(label)
                }
                await("History header") { node("刷新") != null }
                scenario.onActivity {
                    model.showLibraryPage(7)
                    click("刷新")
                }
                await("Confirmed second occurrence") {
                    node("当前曲目，第 2 首") != null && node("第 1 首") != null && node("加载更多") != null
                }
                scenario.onActivity { longPress(second) }
                await("Selecting one occurrence") {
                    selected(first) == false && selected(second) == true && node("播放已选 1 首") != null
                }
                scenario.onActivity {
                    click("加载更多")
                    playback.value = playback.value.copy(currentIndex = 2)
                }
                await("Append must not select the third duplicate") {
                    node("当前曲目，第 3 首") != null && node("第 2 首") != null &&
                        selected(second) == true && selected(third) == false && node("加载更多") == null
                }
                scenario.onActivity { click("全选") }
                await("Three selected") { node("播放已选 3 首") != null }
                scenario.onActivity { click("刷新") }
                await("Refresh failed without losing the selection") {
                    node("合成刷新失败") != null && node("播放已选 3 首") != null && node("重试") != null
                }
                scenario.onActivity { click("重试") }
                await("Replacement resets selection") {
                    node("播放已加载 2 首") != null && node(third.title) == null && node("取消选择") == null
                }
                scenario.onActivity { click("全选已加载") }
                await("Select before an identical refresh") { node("播放已选 2 首") != null }
                scenario.onActivity { click("刷新") }
                await("Reusing exactly the same list still retires the old selection") {
                    node("全选已加载") != null && selected(first) == false && selected(second) == false
                }
                scenario.onActivity { assertEquals(listOf("", "more", "", "", ""), calls) }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
            scope.cancel()
        }
    }
}
