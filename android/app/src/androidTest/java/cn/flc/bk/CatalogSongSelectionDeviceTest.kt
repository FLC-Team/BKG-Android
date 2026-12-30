package cn.flc.bk

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic, offline catalogue. Exercise only selection controls, never playback or a write. */
@RunWith(AndroidJUnit4::class)
class CatalogSongSelectionDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun shortGridKeepsSelectionOnAppendAndFailedRefreshButNotReplacementOrTabChange() {
        val active = runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(active.login == null)
        val first = Track("fixture", "合成首行")
        val same = first.copy(title = "合成次行")
        val initial = Results(listOf(first, same), total = 3, page = 1)
        var result by mutableStateOf(initial)
        var section by mutableIntStateOf(0)
        var root: RootForTest? = null
        var displayed: Results? = null
        var buttons: CatalogSongActions? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val model = viewModel<BrowseModel>()
                val host = LocalView.current as RootForTest
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 360f, constraints.maxHeight / 300f)
                    CompositionLocalProvider(LocalDensity provides Density(density), LocalWindowMotion provides false) {
                        MaterialTheme {
                            Box(Modifier.size(340.dp, 280.dp)) {
                                val tab = section
                                val data = result
                                key(tab) {
                                    CatalogSongFrame(model, data, true, {
                                        tab == section && result.tracks === data.tracks
                                    }) { actions ->
                                        SideEffect {
                                            root = host
                                            buttons = actions
                                            displayed = data
                                        }
                                        LazyVerticalGrid(GridCells.Fixed(1)) {
                                            if (actions != null) item { CatalogSongToolbar(actions) }
                                            itemsIndexed(data.tracks) { index, song ->
                                                CatalogSongRow(song, model, false, {}, index, data.count, -1,
                                                    actions = actions)
                                            }
                                        }
                                    }
                                }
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
        fun click(text: String) {
            assertTrue(text, node(text)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 5_000L
                    do {
                        var ready = false
                        scenario.onActivity { ready = displayed === result && condition() }
                        if (ready) return
                        SystemClock.sleep(35)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail(label)
                }
                await("Short grid toolbar") {
                    node("播放已加载 2 首") != null && node("全选已加载") != null && node("合成次行") != null
                }
                scenario.onActivity {
                    val row = checkNotNull(node("合成次行"))
                    assertTrue(row.config.getOrNull(SemanticsActions.OnLongClick)?.action?.invoke() == true)
                }
                await("Only the chosen occurrence is selected") {
                    val bar = checkNotNull(buttons)
                    node("播放已选 1 首") != null && !bar.selected(0) && bar.selected(1)
                }
                scenario.onActivity { click("全选") }
                await("Both rows") { node("播放已选 2 首") != null }
                scenario.onActivity {
                    result = Results(initial.tracks + first, total = 3, page = 2)
                }
                await("Appending does not select a new occurrence") {
                    node("播放已选 2 首") != null && !checkNotNull(buttons).selected(2)
                }
                scenario.onActivity { result = result.copy(error = "合成刷新失败") }
                await("Failed refresh keeps old selection") { node("播放已选 2 首") != null }
                scenario.onActivity { result = initial }
                await("Successful replacement retires selection") { node("全选已加载") != null }
                scenario.onActivity { click("全选已加载") }
                await("Selection before leaving") { node("播放已选 2 首") != null }
                scenario.onActivity { section++ }
                await("New tab cannot inherit selection") {
                    node("播放已加载 2 首") != null && node("取消选择") == null
                }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
