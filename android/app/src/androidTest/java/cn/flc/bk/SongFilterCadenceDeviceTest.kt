package cn.flc.bk

import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

/** Measure the real list from a main-thread text action through Compose drawing the new layout.
 * Excludes IME delivery, display presentation and test assertions. No performance pass/fail limit.
 */
@RunWith(AndroidJUnit4::class)
class SongFilterCadenceDeviceTest {
    @Test fun filterThousandSongs() = measure(1_001)
    @Test fun filterTenThousandSongs() = measure(10_001)

    private class Frame(val query: String, val count: Int) {
        val drawn = CountDownLatch(1)
        var start = 0L
        var end = 0L

        fun awaitDraw() {
            // A missing draw must not block the remaining device suite indefinitely.
            assertTrue("Missing layout for $count rows", drawn.await(30, TimeUnit.SECONDS))
        }
    }

    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    /** Only the secondary credit matches. Each successive prefix changes both size and first row. */
    private fun measure(size: Int) {
        assumeTrue(Build.HARDWARE == "ranchu" && Build.SUPPORTED_ABIS.contains("x86_64"))
        val guest = runBlocking { withTimeout(5_000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(guest.login == null && Playback.state.value.let {
            !it.playing && !it.playWhenReady && !it.sessionActive && it.pending == null
        })
        val tracks = (1..size).map { index ->
            val credit = when {
                index % 100 == 0 -> "合作者"
                index % 10 == 0 -> "合作演出"
                index % 2 == 0 -> "合唱"
                else -> "其他"
            }
            Track("fixture:$index", "样本 $index", "主署名", "示例", durationMs = 90_000,
                artists = listOf(SongArtist("主署名"), SongArtist(credit)))
        }
        val input = SongListInput(mutableStateOf(""), mutableStateOf(emptySet()))
        val playback = MutableStateFlow(PlaybackState())
        lateinit var root: RootForTest
        lateinit var list: LazyListState
        val initial = Frame("", size)
        var pending: Frame? = initial
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                val model = viewModel<BrowseModel>(key = "filter-cadence")
                val browser = remember(model) { model.also { it.viewModelScope.cancel() } }
                root = LocalView.current as RootForTest
                list = rememberLazyListState()
                val query = input.filter.value
                MaterialTheme {
                    Box(Modifier.fillMaxSize().drawWithContent {
                        drawContent()
                        val frame = pending
                        // SongList has two header slots and one footer. Capture once on the
                        // drawing thread so instrumentation scheduling cannot inflate elapsed time.
                        if (frame != null && frame.query == query &&
                            list.layoutInfo.totalItemsCount == frame.count + 3) {
                            frame.end = SystemClock.elapsedRealtimeNanos()
                            pending = null
                            frame.drawn.countDown()
                        }
                    }) {
                        SongList(browser, tracks, emptyList(), {}, "guest:filter-cadence", list,
                            header = { Text("合成曲目") }, source = input, playback = playback)
                    }
                }
            }
        }
        fun nodes() = root.semanticsOwner.rootSemanticsNode.tree()
        fun button(label: String) = nodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun verify(frame: Frame, stride: Int) {
            assertSame(guest, Catalog.active.value)
            assertEquals(frame.query, input.filter.value)
            assertTrue(input.selected.value.isEmpty())
            val count = if (frame.query.isEmpty()) "共 $size 首歌曲" else "找到 ${frame.count} 首 / 共 $size 首"
            val labels = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            assertTrue(count, labels.any { it.text == count })
            assertEquals(frame.count == 0, labels.any { it.text == "没有匹配的歌曲" })
            val layout = list.layoutInfo
            assertEquals(frame.count + 3, layout.totalItemsCount)
            val rows = layout.visibleItemsInfo.filter { it.index in 2 until frame.count + 2 }
            if (frame.count > 0) assertEquals(2, rows.firstOrNull()?.index)
            for (row in rows) assertEquals("fixture:${(row.index - 1) * stride}", row.key)
        }
        val steps = listOf("合" to 2, "合作" to 10, "合作者" to 100, "无匹配" to 0, "" to 1)
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                initial.awaitDraw()
                // Keep the one-time opening of the editor out of the timed filter samples.
                scenario.onActivity {
                    assertTrue(nodes().none { it.config.contains(SemanticsActions.SetText) })
                    assertTrue(nodes().none { node ->
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "共 $size 首歌曲" } == true
                    })
                    assertTrue(button("搜索当前列表")?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                }
                val deadline = SystemClock.elapsedRealtime() + 6_000L
                var open = false
                do {
                    scenario.onActivity {
                        open = button("关闭列表搜索") != null && nodes().any { it.config.contains(SemanticsActions.SetText) }
                    }
                    if (!open) SystemClock.sleep(25)
                } while (!open && SystemClock.elapsedRealtime() < deadline)
                assertTrue("Editor unavailable before the warmup", open)
                scenario.onActivity {
                    verify(initial, 1)
                    val view = it.window.decorView
                    Log.i("BKFilter", "rows=$size widthPx=${view.width} heightPx=${view.height} warmup=1 rounds=3")
                }
                for (round in 0..3) {
                    for ((step, entry) in steps.withIndex()) {
                        val (query, stride) = entry
                        val frame = Frame(query, if (stride == 0) 0 else size / stride)
                        scenario.onActivity {
                            val enter = checkNotNull(nodes().firstNotNullOfOrNull {
                                it.config.getOrNull(SemanticsActions.SetText)?.action
                            })
                            val value = AnnotatedString(query)
                            pending = frame
                            frame.start = SystemClock.elapsedRealtimeNanos()
                            assertTrue(enter(value))
                        }
                        frame.awaitDraw()
                        scenario.onActivity { verify(frame, stride) }
                        if (round > 0) {
                            val elapsedUs = (frame.end - frame.start) / 1_000
                            Log.i("BKFilter", "rows=$size round=$round step=${step + 1} " +
                                "matches=${frame.count} inputToDrawUs=$elapsedUs")
                        }
                    }
                }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }
}
