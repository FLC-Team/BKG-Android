package cn.flc.bk

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo
import uniffi.bk_core.Comment
import uniffi.bk_core.CommentPage

/** Use the production panel with synthetic feedback and no media, artwork or account calls. */
@RunWith(AndroidJUnit4::class)
class SongPanelDeviceTest {
    /** Measure the real floating window against a changing host. It may see the full
     * display even when the activity has already excluded the navigation and cutout areas.
     */
    @Test fun discussionListNeverOutgrowsTheAvailableActivityArea() {
        var small by mutableStateOf(false)
        var host = IntSize.Zero
        var body = IntSize.Zero
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                MaterialTheme {
                    Box(Modifier.sizeIn(maxWidth = 330.dp, maxHeight = if (small) 205.dp else 358.dp)
                        .fillMaxSize(.82f).onSizeChanged { host = it }) {
                        DiscussionSheet({ error("Unexpected dismissal") }) {
                            Box(Modifier.fillMaxSize().onSizeChanged { body = it })
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun settle(previous: IntSize? = null): IntSize {
                    val end = SystemClock.elapsedRealtime() + 5000
                    do {
                        var measured: IntSize? = null
                        scenario.onActivity { activity ->
                            val scale = activity.resources.displayMetrics.density
                            if (body != previous && body.height > 0 && body.width > 0 &&
                                kotlin.math.abs(host.height - body.height - 32 * scale) <= 2 &&
                                kotlin.math.abs(host.width - body.width - 24 * scale) <= 2) measured = body
                        }
                        measured?.let { return it }
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < end)
                    error("Window measured outside host, host=$host body=$body")
                }
                val first = settle()
                scenario.onActivity { small = true }
                val reduced = settle(first)
                assertTrue(reduced.height < first.height)
                scenario.onActivity { small = false }
                assertEquals(first, settle(reduced))
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private class Preview : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    }

    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun switchingTabsRestoresBothScrollPositionsAndReplyBackOnlyPopsTheThread() {
        val gate = CompletableDeferred<Unit>()
        val source = Track("kg::19:7", "合成曲目", "样本歌手", audioId = "19", albumId = "7")
        val requests = mutableListOf<CommentQuery>()
        var versions = 0
        var narrow by mutableStateOf(false)
        var compactMeasured = false
        var root: RootForTest? = null
        lateinit var visit: SongPanel.Session
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                val scope = rememberCoroutineScope()
                val view = LocalView.current as RootForTest
                SideEffect { root = view }
                val panel = remember {
                    SongPanel(scope, { true }, { error("known ID") }, { request ->
                        requests += request
                        gate.await()
                        val rows = List(24) { i ->
                            Comment("id-$i", "floor", "用户$i", if (request.reply != null) "回复$i" else "评论$i", "", 1)
                        }
                        CommentPage(rows, rows.size, categories = listOf(CollectionInfo("9", "分类", "")))
                    }) { _, page ->
                        versions++
                        if (versions == 2) error("刷新未连接")
                        Results(List(30) { Track("kg::${it + 100}:7", "样本版本$it", audioId = (it + 100).toString()) },
                            total = 30, page = page)
                    }
                }
                LaunchedEffect(panel) {
                    panel.open(source, SongTab.COMMENTS)
                    visit = checkNotNull(panel.session)
                }
                val lifecycle = remember { Preview() }
                DisposableEffect(lifecycle) {
                    onDispose { lifecycle.lifecycle.currentState = Lifecycle.State.DESTROYED }
                }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val scale = minOf(constraints.maxWidth / 490f, constraints.maxHeight / 610f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, if (narrow) 1.4f else 1f),
                        LocalWindowMotion provides false, LocalLifecycleOwner provides lifecycle) {
                        MaterialTheme {
                            val density = LocalDensity.current
                            Box(Modifier.size(if (narrow) 286.dp else 480.dp, if (narrow) 288.dp else 600.dp)
                                .onSizeChanged { size ->
                                    compactMeasured = with(density) {
                                        size.width == 286.dp.roundToPx() && size.height == 288.dp.roundToPx() &&
                                            fontScale == 1.4f
                                    }
                                }) {
                                panel.session?.let { session ->
                                    SongDetailsContent(session, { error("no search") }) { song ->
                                        Text(song.title, Modifier.fillMaxWidth().height(54.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = checkNotNull(root).semanticsOwner.rootSemanticsNode.tree()
        fun node(label: String) = nodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true ||
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun click(label: String) {
            assertTrue(label, node(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        fun scrollTo(index: Int) {
            val list = nodes().first { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
            assertTrue(list.config[SemanticsActions.ScrollToIndex].action?.invoke(index) == true)
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 6000
                    do {
                        var ok = false
                        scenario.onActivity { ok = root != null && condition() }
                        if (ok) return
                        SystemClock.sleep(35)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail(label)
                }
                await("One loading node") { node("正在加载评论") != null && versions == 0 }
                gate.complete(Unit)
                await("Available filters") { node("分类") != null }
                scenario.onActivity { click("分类") }
                await("Selected feed") { node("筛选结果 · 24 条") != null }
                scenario.onActivity { scrollTo(12) }
                await("Scrolled feed") { node("评论10") != null && node("评论0") == null }
                scenario.onActivity { click("其他版本") }
                await("Only the new tab receives input") { node("样本版本0") != null && node("评论10") == null }
                scenario.onActivity { scrollTo(15) }
                await("Scrolled versions") { node("样本版本15") != null && node("样本版本0") == null }
                scenario.onActivity { click("刷新版本") }
                await("Refresh failure above scrolled rows") {
                    node("刷新未连接") != null && node("样本版本15") != null && node("样本版本0") == null
                }
                scenario.onActivity { click("重试") }
                await("Refresh retains position") {
                    versions == 3 && node("刷新未连接") == null && node("样本版本15") != null
                }
                scenario.onActivity { click("评论") }
                await("Previous filter restored") { node("评论10") != null && node("评论0") == null }
                scenario.onActivity { click("查看 1 条回复") }
                await("Child feed") { node("回复0") != null && node("返回评论") != null }
                scenario.onActivity { click("其他版本") }
                await("Versions retained") { node("样本版本15") != null && node("样本版本0") == null }
                scenario.onActivity { click("评论") }
                await("Replies retained") { node("回复0") != null }
                scenario.onActivity { click("返回评论") }
                await("Back restores parent") { node("评论10") != null && node("返回评论") == null }
                scenario.onActivity { narrow = true }
                await("Short pane") { compactMeasured && node("其他版本") != null &&
                    node("关闭歌曲详情") != null && node("合成曲目") != null && node("评论10") != null }
                scenario.onActivity {
                    assertEquals(3, requests.size)
                    assertEquals(3, versions)
                    assertEquals("9", visit.discussion.filter.category)
                    click("关闭歌曲详情")
                    assertFalse(visit.visible)
                }
            }
        } finally {
            gate.complete(Unit)
            monitor.removeLifecycleCallback(created)
        }
    }

    /** Exercise the same content as the public song panel. Only layout constraints change
     * during the round trip so a duplicate request or a lost viewport is visible here.
     */
    @Test fun wideThreadPreservesBothScrollPositionsAcrossResizeAndSwitchesFloorsInPlace() {
        var small by mutableStateOf(false)
        val requests = mutableListOf<CommentQuery>()
        var root: RootForTest? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                val scope = rememberCoroutineScope()
                val view = LocalView.current as RootForTest
                SideEffect { root = view }
                val panel = remember {
                    SongPanel(scope, { true }, { error("Unexpected lookup") }, { query ->
                        requests += query
                        val floor = query.reply?.tid
                        val rows = List(32) { i ->
                            Comment("id-$i", "room", "听众$i",
                                if (floor == null) "楼层$i" else "$floor 回复$i", "", i + 1)
                        }
                        CommentPage(rows, rows.size, categories = listOf(CollectionInfo("9", "分类", "")))
                    }) { _, _ -> error("Unexpected versions") }
                }
                LaunchedEffect(panel) {
                    panel.open(Track("kg::19:8", "宽屏讨论", audioId = "19"), SongTab.COMMENTS)
                }
                val lifecycle = remember { Preview() }
                DisposableEffect(lifecycle) {
                    onDispose { lifecycle.lifecycle.currentState = Lifecycle.State.DESTROYED }
                }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val scale = minOf(constraints.maxWidth / 946f, constraints.maxHeight / 724f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1f),
                        LocalWindowMotion provides false, LocalLifecycleOwner provides lifecycle) {
                        MaterialTheme {
                            Box(Modifier.size(if (small) 424.dp else 936.dp, 718.dp)) {
                                panel.session?.let { session ->
                                    SongDetailsContent(session, { error("Unexpected search") }) { error("Wrong tab") }
                                }
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = root?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun node(label: String) = nodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true ||
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun click(label: String) {
            assertTrue(label, node(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        fun scroll(pane: String, index: Int) {
            val target = nodes().first { it.config.getOrNull(SemanticsProperties.PaneTitle) == pane }
            val list = target.tree().first { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
            assertTrue(list.config[SemanticsActions.ScrollToIndex].action?.invoke(index) == true)
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 5000
                    do {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        SystemClock.sleep(35)
                    } while (SystemClock.elapsedRealtime() < end)
                    var report = ""
                    scenario.onActivity {
                        report = nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text }
                            .filter { it.startsWith("楼层") || it.contains(" 回复") }.joinToString()
                    }
                    fail("$label, visible rows: $report")
                }
                await("Ready") { node("楼层0") != null }
                scenario.onActivity { scroll("评论列表", 10) }
                await("Parent scrolled") { node("查看 9 条回复") != null && node("楼层0") == null }
                scenario.onActivity { click("查看 9 条回复") }
                await("Adjacent panes") {
                    val parent = node("楼层9")
                    val child = node("id-8 回复0")
                    parent != null && child != null && parent.boundsInRoot.right < child.boundsInRoot.left &&
                        node("收起回复") != null
                }
                scenario.onActivity { scroll("评论回复", 14) }
                await("Independent reply position") { node("id-8 回复12") != null && node("楼层9") != null }
                scenario.onActivity { small = true }
                await("Narrow reply") { node("id-8 回复12") != null && node("楼层9") == null }
                scenario.onActivity { small = false }
                await("Both positions") { node("id-8 回复12") != null && node("楼层9") != null }
                scenario.onActivity { click("查看 10 条回复") }
                await("Second thread") { node("id-9 回复0") != null && node("id-8 回复12") == null }
                scenario.onActivity { click("查看 9 条回复") }
                await("Reused thread") { node("id-8 回复12") != null }
                scenario.onActivity { click("收起回复") }
                await("Only parent") { node("楼层9") != null && node("返回评论") == null }
                scenario.onActivity {
                    assertEquals(listOf(null, "id-8", "id-9"), requests.map { it.reply?.tid })
                    click("关闭歌曲详情")
                }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
