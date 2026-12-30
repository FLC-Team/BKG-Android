package cn.flc.bk

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real lazy list and selection toolbar. No audio, URLs, permission changes or preference writes. */
@RunWith(AndroidJUnit4::class)
class SongTableDeviceTest {
    @Test fun thousandRowsCanScrollReturnFilterAndSelectWithoutLosingOccurrenceNumbers() {
        val current = runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(current.login == null)
        val fixtures = (1..1001).map { n ->
            if (n == 901) Track("restricted:test:901", "受限项")
            else Track("fixture:$n", if (n == 1) "标题".repeat(40) + " (现场版)" else "样本 $n",
                "主署名", "示例", durationMs = 90_000L,
                artists = listOf(SongArtist("主署名"), SongArtist(if (n % 100 == 0) "合作者" else "其他")))
        }
        val input = SongListInput(mutableStateOf(""), mutableStateOf(emptySet()))
        val playback = MutableStateFlow(PlaybackState(queue = fixtures, currentIndex = 680))
        lateinit var list: LazyListState
        lateinit var scope: CoroutineScope
        lateinit var view: View
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                scope = rememberCoroutineScope()
                list = rememberLazyListState()
                val model: BrowseModel = viewModel()
                MaterialTheme {
                    Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                        SongList(model, fixtures, emptyList(), {}, "guest:fixture-list", list,
                            header = { Text("列表测试") }, source = input, playback = playback)
                    }
                }
            }
        }
        fun button(text: String, node: SemanticsNode = (view as RootForTest).semanticsOwner.rootSemanticsNode): SemanticsNode? {
            val config = node.config
            if (config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true ||
                config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) return node
            return node.children.firstNotNullOfOrNull { button(text, it) }
        }
        fun activate(label: String) {
            val action = checkNotNull(button(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action)
            assertTrue(action())
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(name: String, condition: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 6000L
                    do {
                        var passed = false
                        scenario.onActivity { passed = condition() }
                        if (passed) return
                        SystemClock.sleep(35)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    fail(name)
                }
                await("First batch") {
                    list.layoutInfo.totalItemsCount == 1004 && button("第 1 首") != null && button("(现场版)") != null
                }
                val inspect = InstrumentationRegistry.getArguments().getString("inspectSongSeconds")
                    ?.toIntOrNull()?.coerceIn(0, 10) ?: 0
                fun tapTitle() = scenario.onActivity {
                    val point = checkNotNull(button("我的音乐")).boundsInRoot.center
                    val time = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(time, time, action, point.x, point.y, 0)
                        event.source = InputDevice.SOURCE_TOUCHSCREEN
                        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                }
                scenario.onActivity { scope.launch { list.scrollToItem(1002) } }
                await("Final row") {
                    list.layoutInfo.visibleItemsInfo.any { it.key == "fixture:1001" } &&
                        button("第 1001 首") != null && button("定位当前歌曲") != null &&
                        (button("我的音乐")?.boundsInRoot?.height ?: 0f) >= 47 * view.resources.displayMetrics.density
                }
                if (inspect > 0) SystemClock.sleep(inspect * 1000L)
                scenario.onActivity {
                    assertNull(button("回到顶部"))
                    assertNull(button("返回列表标题"))
                    assertEquals("回到顶部", button("我的音乐")?.config?.getOrNull(SemanticsActions.OnClick)?.label)
                }
                tapTitle()
                SystemClock.sleep(75)
                tapTitle()
                await("Header after the compact title unmounts") { !list.canScrollBackward && !list.isScrollInProgress }
                scenario.onActivity { input.changeFilter("合作者") }
                await("Filter") {
                    list.layoutInfo.totalItemsCount == 13 && button("第 100 首") != null &&
                        button("定位当前歌曲") == null
                }
                scenario.onActivity { activate("全选结果") }
                await("Selection") {
                    input.selected.value == (100..1000 step 100).map { "fixture:$it" }.toSet() &&
                        button("取消选择") != null
                }
                scenario.onActivity { input.changeFilter("") }
                await("Restore") { list.layoutInfo.totalItemsCount == 1004 && input.selected.value.isEmpty() }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
