package cn.flc.bk

import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo

/** Exercise the production list, tabs and song menus with no live catalogue or playback calls. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ArtistSinglesDeviceTest {
    private class PreviewOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    }

    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun SemanticsNode.matches(label: String) =
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true

    /** Drive a real lazy viewport, focus, lifecycle and retry semantics. Plain sample rows
     * deliberately have no cover or playback observers when the test lifecycle resumes.
     */
    @Test fun onlyTheVisibleResumedTailAppendsAndAnErrorWaitsForRetry() {
        val singles = ArtistSingles()
        val calls = mutableListOf<Int>()
        val automatic = mutableListOf<Int>()
        var exposed by mutableStateOf(true)
        var root: RootForTest? = null
        lateinit var list: LazyListState
        lateinit var owner: PreviewOwner
        lateinit var scope: CoroutineScope
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val state = rememberLazyListState()
                val lifecycle = remember { PreviewOwner() }
                val host = LocalView.current as RootForTest
                val focused = LocalWindowInfo.current.isWindowFocused
                val session = rememberCoroutineScope()
                SideEffect {
                    root = host.takeIf { focused }
                    list = state
                    owner = lifecycle
                    scope = session
                }
                DisposableEffect(lifecycle) {
                    onDispose { lifecycle.lifecycle.currentState = Lifecycle.State.DESTROYED }
                }
                fun load() = singles.load(session, singles.nextAppend, { true }) { page ->
                    calls += page
                    if (calls.size == 2) error("合成续页失败")
                    val rows = List(12) { i ->
                        val id = ((page - 1) * 12 + i + 1).toString()
                        Track("kg::$id:7", "样本$id", albumId = "7", audioId = id)
                    }
                    Results(rows, page = page, total = 36)
                }
                LaunchedEffect(Unit) { load() }
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                    ArtistSinglesPaging(singles, singles.revision, state, { exposed }) {
                        automatic += singles.data.page
                        load()
                    }
                    val data = singles.data
                    MaterialTheme {
                        LazyColumn(Modifier.size(300.dp, 200.dp), state) {
                            items(2) { Text("标题$it", Modifier.height(48.dp)) }
                            items(data.count) { Text(data.tracks[it].title, Modifier.height(48.dp)) }
                            item { Feedback(data, "无样本", ::load) }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                runBlocking(Dispatchers.Main) {
                    suspend fun until(check: () -> Boolean) = withTimeout(6000) { while (!check()) delay(20) }
                    suspend fun settle() = withTimeout(6000) {
                        scope.launch { repeat(3) { withFrameNanos {} } }.join()
                    }
                    until { root != null && list.layoutInfo.totalItemsCount == 15 }
                    list.scrollToItem(14)
                    settle()
                    assertTrue("Background", automatic.isEmpty())
                    exposed = false
                    owner.lifecycle.currentState = Lifecycle.State.RESUMED
                    settle()
                    assertTrue("Covered", automatic.isEmpty())
                    exposed = true
                    until { singles.data.error != null }
                    exposed = false
                    list.scrollToItem(0)
                    settle()
                    exposed = true
                    list.scrollToItem(14)
                    fun retry() = root?.semanticsOwner?.rootSemanticsNode?.tree()?.firstOrNull { it.matches("重试") }
                        ?.config?.getOrNull(SemanticsActions.OnClick)?.action
                    until { retry() != null }
                    settle()
                    assertEquals(listOf(1, 2), calls)
                    assertTrue(retry()?.invoke() == true)
                    until { list.layoutInfo.totalItemsCount == 27 }
                    settle()
                    assertEquals(listOf(1, 2, 2), calls)
                    list.scrollToItem(26)
                    until { list.layoutInfo.totalItemsCount == 39 }
                    list.scrollToItem(38)
                    settle()
                    assertEquals(listOf(1, 2), automatic)
                    assertEquals(listOf(1, 2, 2, 3), calls)
                    assertFalse(singles.data.more)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }

    @Test fun singlesKeepTheirOwnPagesAndCatalogRowsLinkWithoutPlaying() {
        val guest = runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(guest.login == null)
        val tracks = (1..2).map { n ->
            Track("kg::$n:7", "同名单曲", "样本歌手", "样本集", durationMs = 67_000,
                albumId = "7", audioId = n.toString(), artists = listOf(SongArtist("样本歌手", "53")))
        }
        val playback = MutableStateFlow(PlaybackState(queue = tracks, currentIndex = 1))
        val page = CatalogPage(Sheet(Kind.ARTIST, CollectionInfo("53", "样本歌手", "")))
        val popular = Results(listOf(tracks.first()), page = 1, total = 1, fromSnapshot = true)
        page.savedTracks = popular
        val calls = mutableListOf<Int>()
        val actions = mutableListOf<Kind>()
        var search by mutableStateOf(false)
        var narrow by mutableStateOf(false)
        var root: RootForTest? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val model = viewModel<BrowseModel>()
                val host = LocalView.current as RootForTest
                SideEffect { root = host }
                val scope = rememberCoroutineScope()
                val current = currentCatalogRow(tracks, playback)
                val preview = remember { PreviewOwner() }
                DisposableEffect(preview) {
                    onDispose { preview.lifecycle.currentState = Lifecycle.State.DESTROYED }
                }
                fun load() = page.singles.load(scope, page.singles.nextAppend, { page.showSingles }) { n ->
                    calls += n
                    if (calls.size == 2) error("合成失败")
                    Results(listOf(tracks[n - 1]), page = n, total = tracks.size)
                }
                val tabs: @Composable () -> Unit = {
                    ArtistTabs(page.artistSection) {
                        page.selectArtistSection(it)
                        if (page.showSingles && page.singles.initial) load()
                    }
                }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 720f, constraints.maxHeight / 620f)
                    // Hold all real artwork and playback observers below STARTED.
                    CompositionLocalProvider(LocalLifecycleOwner provides preview, LocalWindowMotion provides false,
                        LocalDensity provides Density(density, if (narrow) 1.5f else 1f)) {
                        MaterialTheme {
                            Box(Modifier.size(if (narrow) 300.dp else 680.dp, 600.dp)) {
                                when {
                                    search -> Column {
                                        tracks.forEachIndexed { index, song ->
                                            CatalogSongRow(song, model, false, {}, index, tracks.size, current) {
                                                actions += it
                                            }
                                        }
                                    }
                                    page.showSingles -> ArtistSinglesList(page.singles, model, emptyList(), {}, tabs) { load() }
                                    else -> Column {
                                        tabs()
                                        Text(if (page.showAlbums) "专辑样本" else "热门样本")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = checkNotNull(root).semanticsOwner.rootSemanticsNode.tree()
        fun node(label: String) = nodes().firstOrNull { it.matches(label) }
        fun menu(label: String) = WindowInspector.getGlobalWindowViews().asSequence()
            .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }
            .filterIsInstance<RootForTest>().flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
            .firstOrNull { it.matches(label) && it.config.getOrNull(SemanticsActions.OnClick) != null }
        fun click(target: SemanticsNode?) {
            assertTrue(target?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, predicate: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 6_000L
                    do {
                        var ok = false
                        scenario.onActivity { ok = root != null && predicate() }
                        if (ok) return
                        SystemClock.sleep(35)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail(label)
                }
                await("Popular is the default") { node("热门样本") != null && calls.isEmpty() }
                scenario.onActivity { click(node("最新单曲")) }
                await("New page") { node("加载更多") != null && node("已显示 1 / 2 首") != null }
                scenario.onActivity { click(node("加载更多")) }
                await("Failed append preserves the first song") {
                    node("合成失败") != null && node("同名单曲") != null && node("重试") != null
                }
                scenario.onActivity { click(node("重试")) }
                await("Second page") { node("已显示 2 / 2 首") != null && node("加载更多") == null }
                scenario.onActivity { click(node("专辑")) }
                await("Independent album page") { node("专辑样本") != null }
                scenario.onActivity { click(node("最新单曲")) }
                await("Retained release order") { node("已显示 2 / 2 首") != null }
                scenario.onActivity {
                    assertEquals(listOf(1, 2, 2), calls)
                    assertEquals(tracks, page.singles.data.tracks)
                    assertSame(popular, page.savedTracks)
                    search = true
                }
                await("Current recording and duration in wide search rows") {
                    node("当前曲目，第 2 首") != null && node("第 1 首") != null && node("1:07") != null
                }
                scenario.onActivity {
                    val artist = checkNotNull(node("样本歌手"))
                    val album = checkNotNull(node("样本集"))
                    assertFalse(artist.boundsInRoot.overlaps(album.boundsInRoot))
                    click(artist)
                    click(album)
                    assertEquals(listOf(Kind.ARTIST, Kind.ALBUM), actions)
                    playback.value = playback.value.copy(currentIndex = 0)
                    narrow = true
                }
                await("Compact rows track the new occurrence") {
                    node("当前曲目，第 1 首") != null && node("第 2 首") != null &&
                        node("当前曲目，第 2 首") == null && node("1:07") == null
                }
                scenario.onActivity { click(node("更多操作")) }
                await("Compact menu") { menu("查看歌手") != null && menu("查看专辑") != null }
                scenario.onActivity {
                    click(menu("查看专辑"))
                    assertEquals(listOf(Kind.ARTIST, Kind.ALBUM, Kind.ALBUM), actions)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
