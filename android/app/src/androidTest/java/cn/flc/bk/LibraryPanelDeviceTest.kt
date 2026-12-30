package cn.flc.bk

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Attach one real SongList at a time to the same nine page states used by MainActivity. */
@RunWith(AndroidJUnit4::class)
class LibraryPanelDeviceTest {
    private class PreviewOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    }

    private data class Anchor(
        val page: Int, val query: String, val matched: Boolean, val count: Int,
        val index: Int, val pixels: Int, val number: Int
    )

    @Test fun libraryPagesRestoreFilteredPositionsAndClearSelections() {
        val current = runBlocking { withTimeout(5_000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(current.login == null)
        val matchedHash = "a".repeat(32)
        val otherHash = "b".repeat(32)
        val candidates = LocalCandidates(listOf(
            LocalIndexEntry("guest", "local:content://media/external/audio/media/2", matchedHash, "1".repeat(64), 100)
        ))
        val local = (1..1200).map { n ->
            Track("fixture:$n", "本地样本 $n", if (n % 2 == 0) "北区" else "其他")
        }
        val recent = (1..1200).map { n ->
            val hash = if (n % 2 == 0) matchedHash else otherHash
            Track("kg:$hash:$n:8", "最近样本 $n", if (n % 3 == 0) "南区" else "其他",
                hash = hash, audioId = n.toString(), albumId = "8")
        }
        // Two header slots precede the filtered rows. Original numbers must survive both filters.
        val north = Anchor(0, "北区", false, 600, 452, 17, 902)
        val south = Anchor(2, "南区", true, 200, 152, 11, 906)
        fun tracks(page: Int) = if (page == 0) local else recent
        lateinit var model: BrowseModel
        lateinit var panel: LibraryPanel
        lateinit var scope: CoroutineScope
        lateinit var root: RootForTest
        var displayed = -1
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val browser: BrowseModel = viewModel()
                val page = browser.libraryPage
                val active = rememberLibraryPanels(browser.librarySelection)[page]
                val host = LocalView.current as RootForTest
                val jobs = rememberCoroutineScope()
                SideEffect {
                    root = host
                    scope = jobs
                    model = browser
                    panel = active
                    displayed = page
                }
                // Keep cover lookup and media observers stopped. The candidate list is memory-only.
                val preview = remember { PreviewOwner() }
                DisposableEffect(preview) {
                    onDispose { preview.lifecycle.currentState = Lifecycle.State.DESTROYED }
                }
                CompositionLocalProvider(LocalLifecycleOwner provides preview, LocalAudioCandidates provides candidates) {
                    MaterialTheme {
                        SongList(browser, tracks(page), emptyList(), {}, "guest:fixture-panel-$page", active.position,
                            header = { Text("合成列表 $page") }, source = active.input)
                    }
                }
            }
        }
        fun find(node: SemanticsNode, match: (SemanticsNode) -> Boolean): SemanticsNode? =
            if (match(node)) node else node.children.firstNotNullOfOrNull { find(it, match) }
        fun node(label: String) = find(root.semanticsOwner.rootSemanticsNode) {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }
        fun query(text: String) {
            val field = find(root.semanticsOwner.rootSemanticsNode) {
                it.config.getOrNull(SemanticsActions.SetText) != null
            }
            assertTrue(field?.config?.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(text)) == true)
        }
        fun positioned(anchor: Anchor): Boolean {
            if (displayed != anchor.page) return false
            val list = panel.position
            val expected = tracks(anchor.page)[anchor.number - 1]
            return panel.input.filter.value == anchor.query && panel.input.matchedOnly.value == anchor.matched &&
                list.layoutInfo.totalItemsCount == anchor.count + 3 && !list.isScrollInProgress &&
                list.firstVisibleItemIndex == anchor.index && list.firstVisibleItemScrollOffset == anchor.pixels &&
                list.layoutInfo.visibleItemsInfo.any { it.index == anchor.index && it.key == expected.id } &&
                node("第 ${anchor.number} 首") != null && node(expected.title) != null
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(message: String, condition: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 6_000L
                    do {
                        var passed = false
                        scenario.onActivity { passed = displayed >= 0 && condition() }
                        if (passed) return
                        SystemClock.sleep(35)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail(message)
                }
                fun scroll(anchor: Anchor) {
                    scenario.onActivity { scope.launch { panel.position.scrollToItem(anchor.index, anchor.pixels) } }
                    await("Filtered source row $anchor") { positioned(anchor) }
                }
                fun selectAndSwitch(from: Anchor, to: Anchor) {
                    val expected = setOf(tracks(from.page)[from.number - 1].id)
                    scenario.onActivity {
                        val row = node("第 ${from.number} 首")
                        assertTrue(row?.config?.getOrNull(SemanticsActions.OnLongClick)?.action?.invoke() == true)
                    }
                    await("Selection at $from") {
                        positioned(from) && model.librarySelection.value == expected && node("取消选择") != null
                    }
                    scenario.onActivity {
                        model.showLibraryPage(to.page)
                        // The page command must clear it synchronously, before the next adapter can prune it.
                        assertTrue(model.librarySelection.value.isEmpty())
                    }
                }
                fun restored(anchor: Anchor) {
                    await("Restore $anchor without the selection toolbar") {
                        positioned(anchor) && panel.input.selected.value.isEmpty() && node("取消选择") == null
                    }
                }
                fun openSearch() {
                    scenario.onActivity {
                        assertNull(node("共 1200 首歌曲"))
                        assertNull(node("关闭列表搜索"))
                        assertTrue(node("搜索当前列表")?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                    }
                    await("Search opens for the current page") {
                        node("关闭列表搜索") != null && node("共 1200 首歌曲") != null &&
                            find(root.semanticsOwner.rootSemanticsNode) { it.config.contains(SemanticsActions.SetText) } != null
                    }
                }
                await("Initial library") {
                    displayed == 0 && panel.position.layoutInfo.totalItemsCount == 1203 && node("合成列表 0") != null
                }
                openSearch()
                scenario.onActivity { query(north.query) }
                await("Local query") { panel.position.layoutInfo.totalItemsCount == 603 }
                scroll(north)
                selectAndSwitch(north, south)
                await("Recent page is independent") {
                    displayed == 2 && panel.input.filter.value.isEmpty() && !panel.input.matchedOnly.value &&
                        panel.position.firstVisibleItemIndex == 0 && panel.position.layoutInfo.totalItemsCount == 1203 &&
                        node("本机匹配 600") != null && node("取消选择") == null
                }
                openSearch()
                scenario.onActivity { query(south.query) }
                await("Recent query") { panel.position.layoutInfo.totalItemsCount == 403 }
                scenario.onActivity {
                    assertTrue(node("本机匹配 600")?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                }
                await("Intersect text and local matches") {
                    panel.position.layoutInfo.totalItemsCount == 203 && node("本机匹配 600 · 显示全部") != null
                }
                scroll(south)
                repeat(2) {
                    selectAndSwitch(south, north)
                    restored(north)
                    selectAndSwitch(north, south)
                    restored(south)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
