package cn.flc.bk

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.QueueLibraryAction
import cn.flc.bk.player.Track
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The real search selection frame and version list share synthetic membership and navigation
 * sinks. Never submit a search, read artwork, play a recording or mutate the guest library.
 */
@RunWith(AndroidJUnit4::class)
class CatalogColumnsDeviceTest {
    private class PreviewOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    }

    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun SemanticsNode.matches(label: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true

    @Test fun searchAndVersionsKeepCreditColumnsAlignedAndRetireHeartActions() {
        assumeTrue(runBlocking { withTimeout(5_000) { Catalog.active.filterNotNull().first() } }.login == null)
        val title = "合成长标题".repeat(15)
        val first = Track("kg::11:7", "$title (测试版)", "署名甲", "专辑甲", durationMs = 69_000,
            audioId = "11", albumId = "7", artists = listOf(SongArtist("署名甲", "91")))
        val second = Track("kg::12:8", "第二条", "署名乙", "专辑乙", durationMs = 6_500_000,
            audioId = "12", albumId = "8", artists = listOf(SongArtist("署名乙", "92")))
        val rows = listOf(first, second)
        val result = Results(rows, total = 2, page = 1)
        val edits = mutableListOf<Pair<Track, QueueLibraryAction>>()
        val opened = mutableListOf<Kind>()
        fun hearts(read: LibraryRead<List<Track>>) = SongFavorites(
            QueueCollection(read, null, false), false, LocalFavoriteWrites(), { true }
        ) { song, action -> edits += song to action }
        val ready = hearts(LibraryRead(emptyList()))
        var favorites by mutableStateOf(ready)
        var small by mutableStateOf(false)
        var versions by mutableStateOf(false)
        var current = true
        var density = 1f
        var root: RootForTest? = null
        lateinit var panel: SongPanel
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                val browser = viewModel<BrowseModel>(key = "catalog-columns")
                val model = remember(browser) { browser.apply { viewModelScope.cancel() } }
                val scope = rememberCoroutineScope()
                panel = remember {
                    SongPanel(scope, { true }, { error("known ID") }, { error("no comments") }) { _, _ -> result }
                }
                val owner = remember { PreviewOwner() }
                DisposableEffect(owner) { onDispose { owner.lifecycle.currentState = Lifecycle.State.DESTROYED } }
                root = LocalView.current as RootForTest
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    density = minOf(constraints.maxWidth / 950f, constraints.maxHeight / 820f)
                    CompositionLocalProvider(LocalDensity provides Density(density, if (small) 1.8f else 1.3f),
                        LocalLayoutDirection provides LayoutDirection.Rtl, LocalWindowMotion provides false,
                        LocalLifecycleOwner provides owner) {
                        MaterialTheme {
                            Box(Modifier.size(if (small) 330.dp else 920.dp, 800.dp)) {
                                if (!versions) {
                                    CatalogSongFrame(model, result, true, { current }, favorites) { actions ->
                                        LazyColumn {
                                            item {
                                                Column {
                                                    SearchHeading(result)
                                                    if (actions != null) CatalogSongToolbar(actions)
                                                    CatalogColumnHeader(rows.size)
                                                }
                                            }
                                            itemsIndexed(rows) { index, song ->
                                                Column {
                                                    CatalogSongRow(song, model, false, {}, index, rows.size, 1, actions) {
                                                        opened += it
                                                    }
                                                    if (index == 0) SearchMatch("合成匹配提示", "匹配")
                                                }
                                            }
                                        }
                                    }
                                } else panel.session?.let { visit ->
                                    CompositionLocalProvider(LocalCatalogFavorites provides favorites) {
                                        SongDetailsContent(visit, {}) { song ->
                                            CatalogSongRow(song, model, false, {}, rows.indexOf(song), rows.size, 1,
                                                version = visit) { opened += it }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        fun node(label: String) = root?.semanticsOwner?.rootSemanticsNode?.tree()?.firstOrNull { it.matches(label) }
        fun rect(label: String) = checkNotNull(root).semanticsOwner.unmergedRootSemanticsNode.tree()
            .first { it.matches(label) }.boundsInRoot
        fun action(label: String) = checkNotNull(node(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action) { label }
        val add = "加入本机喜欢，${first.title}"
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, readyNow: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 5_000
                    do {
                        var ok = false
                        scenario.onActivity { ok = readyNow() }
                        if (ok) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail("$label small=$small versions=$versions opened=$opened edits=${edits.size}")
                }
                await("Wide search") {
                    node(add) != null && node("当前曲目，第 2 首") != null && node("合成匹配提示") != null
                }
                lateinit var stale: () -> Boolean
                scenario.onActivity {
                    assertEquals(rect("署名甲").right, rect("署名乙").right, 1f)
                    assertEquals(rect("专辑甲").right, rect("专辑乙").right, 1f)
                    assertEquals(rect("1:09").center.x, rect("108:20").center.x, 1f)
                    val area = checkNotNull(node(add)).boundsInRoot
                    assertTrue(area.width >= 48 * density - 1 && area.height >= 48 * density - 1)
                    for (label in listOf(title, "(测试版)", "署名甲", "专辑甲", "1:09")) {
                        assertFalse(label, rect(label).overlaps(area))
                    }
                    action("署名甲")()
                    action("专辑乙")()
                    assertEquals(listOf(Kind.ARTIST, Kind.ALBUM), opened)
                    stale = action(add)
                    stale()
                    current = false
                    stale()
                    current = true
                    assertEquals(listOf(first to QueueLibraryAction.LikeLocal), edits)
                    assertTrue(node("第二条")!!.config[SemanticsActions.OnLongClick].action!!.invoke())
                    stale()
                    assertEquals(1, edits.size)
                }
                await("Selection hides both heart actions") { node("取消选择") != null && node(add) == null }
                scenario.onActivity {
                    assertEquals(rect("署名甲").right, rect("署名乙").right, 1f)
                    action("取消选择")()
                    favorites = hearts(LibraryRead())
                }
                await("No guessed local membership") { node("全选已加载") != null && node(add) == null }
                scenario.onActivity { favorites = ready }
                await("Restored") { node(add) != null }
                scenario.onActivity { stale = action(add); small = true }
                await("Large text in a narrow pane") {
                    node(add) == null && node("更多操作") != null && node("1:09") == null && node("(测试版)") != null
                }
                scenario.onActivity {
                    stale()
                    assertEquals(1, edits.size)
                    panel.open(Track("kg::99:9", "合成来源", audioId = "99", albumId = "9"), SongTab.VERSIONS)
                    versions = true
                }
                await("Compact versions") { node("刷新版本") != null && node("第二条") != null && node(add) == null }
                scenario.onActivity { small = false }
                await("Wide versions") { node(add) != null && node("署名甲") != null }
                scenario.onActivity {
                    stale = action(add)
                    stale()
                    assertEquals(2, edits.size)
                    action("专辑甲")()
                    assertNull(panel.session)
                    stale()
                    assertEquals(2, edits.size)
                    assertEquals(listOf(Kind.ARTIST, Kind.ALBUM, Kind.ALBUM), opened)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
        }
    }
}
