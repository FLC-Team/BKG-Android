package cn.flc.bk

import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.bk_core.CollectionInfo

/** Use the real navigation stack but disable all loading jobs on a test-only ViewModel.
 * Artwork collectors never reach STARTED. No network, player or playlist writes are needed.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SheetSongLinksDeviceTest {
    private class PreviewOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    }

    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun SemanticsNode.matches(label: String) =
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true

    @Test fun creditsRespectSelectionAndReturnToTheExactFilteredOccurrence() {
        val guest = runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(guest.login == null)
        val duet = "甲歌手、乙歌手"
        val tracks = (1..64).map { n ->
            val album = (100 + n).toString()
            val credits = if (n == 1) listOf(SongArtist("甲歌手", "201"), SongArtist("乙歌手", "301"))
                else listOf(SongArtist("署名$n", (200 + n).toString()))
            Track("kg::$n:$album", if (n % 2 == 0) "甲组样本$n" else "乙组样本$n",
                if (n == 1) duet else "署名$n", "专辑$n", durationMs = 67_000L,
                audioId = n.toString(), albumId = album, artists = credits)
        }
        val playback = MutableStateFlow(PlaybackState())
        lateinit var model: BrowseModel
        lateinit var parent: CatalogPage
        lateinit var list: LazyListState
        lateinit var displayed: Results
        lateinit var scope: CoroutineScope
        var root: RootForTest? = null
        var narrow by mutableStateOf(false)
        var initialOffset = 0
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val browser = viewModel<BrowseModel>(key = "offline-song-links")
                val source = remember(browser) {
                    browser.viewModelScope.cancel()
                    check(!browser.viewModelScope.isActive)
                    browser.open(Sheet(Kind.PLAYLIST, CollectionInfo("fixture", "合成歌单", "")))
                    browser.detail = Results(tracks, page = 1, total = tracks.size)
                    checkNotNull(browser.catalogPage)
                }
                val host = LocalView.current as RootForTest
                val jobs = rememberCoroutineScope()
                val detail = browser.detail
                SideEffect {
                    model = browser
                    parent = source
                    displayed = detail
                    scope = jobs
                    root = host
                }
                val preview = remember { PreviewOwner() }
                DisposableEffect(preview) {
                    onDispose { preview.lifecycle.currentState = Lifecycle.State.DESTROYED }
                }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 720f, constraints.maxHeight / 660f)
                    CompositionLocalProvider(LocalLifecycleOwner provides preview, LocalWindowMotion provides false,
                        LocalDensity provides Density(density, if (narrow) 1.4f else 1f)) {
                        MaterialTheme {
                            Box(Modifier.size(if (narrow) 300.dp else 700.dp, 640.dp)) {
                                val page = browser.catalogPage
                                if (page != null && page.sheet.navigationKey == source.sheet.navigationKey) key(page, page.filterRevision) {
                                    val position = rememberLazyListState(initialFirstVisibleItemScrollOffset = initialOffset)
                                    SideEffect { list = position }
                                    SongList(browser, detail.tracks, emptyList(), {}, source.sheet.key,
                                        position, header = { Text("合成歌单", Modifier.height(120.dp)) }, playback = playback)
                                } else Text("子页样本")
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = root?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun node(label: String) = nodes().firstOrNull { it.matches(label) }
        fun menu(label: String) = WindowInspector.getGlobalWindowViews().asSequence()
            .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }
            .filterIsInstance<RootForTest>().flatMap { it.semanticsOwner.rootSemanticsNode.tree() }
            .firstOrNull { it.matches(label) && it.config.getOrNull(SemanticsActions.OnClick) != null }
        fun click(target: SemanticsNode?) {
            assertTrue(target?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        fun anchored() = model.catalogPage === parent && list.layoutInfo.totalItemsCount == 35 &&
            list.firstVisibleItemIndex == 12 && list.firstVisibleItemScrollOffset == 7 && !list.isScrollInProgress &&
            list.layoutInfo.visibleItemsInfo.any { it.index == 12 && it.key == tracks[21].id } &&
            node("第 24 首") != null && node("署名24") != null && node("专辑24") != null
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 6000
                    do {
                        var passed = false
                        scenario.onActivity { passed = root != null && condition() }
                        if (passed) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail(label)
                }
                await("Wide credits missing") { node(duet) != null && node("专辑1") != null && node("1:07") != null }
                scenario.onActivity {
                    val artist = checkNotNull(node(duet))
                    val album = checkNotNull(node("专辑1"))
                    assertFalse(artist.boundsInRoot.overlaps(album.boundsInRoot))
                    click(artist)
                    assertSame(tracks.first(), model.songInfo)
                    model.songInfo = null
                    val song = checkNotNull(node(tracks.first().title))
                    assertTrue(song.config[SemanticsActions.OnLongClick].action?.invoke() == true)
                    // A link held over from the previous frame must stop responding immediately.
                    click(album)
                    assertSame(parent, model.catalogPage)
                    assertNull(model.songInfo)
                }
                await("Selection still exposes separate credit links") {
                    node("播放已选 1 首") != null && node(duet) == null && node("专辑1") == null
                }
                scenario.onActivity { click(node("更多操作")) }
                await("Selection menu missing") { menu("取消选中") != null }
                scenario.onActivity {
                    assertNull(menu("查看歌手"))
                    assertNull(menu("查看专辑"))
                    click(menu("取消选中"))
                    narrow = true
                }
                await("Narrow rows did not replace the wide byline") {
                    menu("取消选中") == null && node("取消选择") == null && node("1:07") == null &&
                        node(tracks.first().title) != null && node(duet) == null
                }
                scenario.onActivity { click(node("更多操作")) }
                await("Narrow menu was missing credit links") { menu("查看歌手") != null && menu("查看专辑") != null }
                scenario.onActivity {
                    click(menu("查看歌手"))
                    assertSame(tracks.first(), model.songInfo)
                    assertSame(parent, model.catalogPage)
                    model.songInfo = null
                    narrow = false
                }
                await("Wide credits did not return") { menu("多选") == null && node(duet) != null }
                // Successful revalidation can replace every object while the displayed text stays identical.
                val fresh = tracks.map { it.copy() }
                scenario.onActivity { model.detail = model.detail.copy(loading = true) }
                await("Refresh did not begin") { displayed.loading }
                scenario.onActivity {
                    val stale = node(duet)
                    model.detail = Results(fresh, page = 1, total = fresh.size)
                    click(stale)
                    assertNull(model.songInfo)
                }
                await("Refreshed credits missing") { displayed.tracks === fresh && node(duet) != null }
                scenario.onActivity {
                    click(node(duet))
                    assertSame("Credits must resolve to the refreshed occurrence", fresh.first(), model.songInfo)
                    model.songInfo = null
                }
                scenario.onActivity {
                    assertNull(node("共 64 首歌曲"))
                    assertTrue(nodes().none { it.config.contains(SemanticsActions.SetText) })
                    click(node("搜索当前列表"))
                }
                await("Open the refreshed sheet's search") {
                    node("关闭列表搜索") != null && node("共 64 首歌曲") != null &&
                        nodes().any { it.config.contains(SemanticsActions.SetText) }
                }
                scenario.onActivity {
                    val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                    assertTrue(field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("甲组")) == true)
                }
                await("Filter did not narrow the list") { list.layoutInfo.totalItemsCount == 35 }
                // Go through a player artist link with a partly scrolled first header. A
                // non-zero list position supplied on remount takes precedence over the page.
                for (restoredOffset in listOf(0, 13)) {
                    scenario.onActivity { scope.launch { list.scrollToItem(0, 35) } }
                    await("Header did not reach a partial offset") {
                        list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 35 &&
                            !list.isScrollInProgress && node("合成歌单") != null
                    }
                    lateinit var oldPosition: LazyListState
                    scenario.onActivity {
                        oldPosition = list
                        val song = fresh[1]
                        val current = PlaybackState(listOf(song), currentIndex = 0, playbackTurn = 1L)
                        assertTrue(model.openPlayerArtist(song, song.artists.single(), inQueue = false, live = current))
                    }
                    await("Player artist did not retain the parent header") {
                        node("子页样本") != null && parent.songIndex == 0 && parent.songOffset == 35
                    }
                    scenario.onActivity {
                        assertEquals(Kind.ARTIST, model.sheet?.kind)
                        assertEquals("202", model.sheet?.item?.id)
                        assertNull(parent.songAnchor)
                        assertEquals("甲组", parent.filter)
                        initialOffset = restoredOffset
                        model.backSheet()
                    }
                    val expected = if (restoredOffset == 0) 35 else restoredOffset
                    await("Expected header offset $expected after returning from the artist") {
                        model.catalogPage === parent && list !== oldPosition && list.layoutInfo.totalItemsCount == 35 &&
                            list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == expected &&
                            !list.isScrollInProgress && node("合成歌单") != null
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals(expected, list.firstVisibleItemScrollOffset)
                        initialOffset = 0
                    }
                }
                scenario.onActivity { scope.launch { list.scrollToItem(12, 7) } }
                await("Filtered anchor not reached") { anchored() }
                for ((label, kind, id) in listOf(Triple("署名24", Kind.ARTIST, "224"), Triple("专辑24", Kind.ALBUM, "124"))) {
                    lateinit var oldPosition: LazyListState
                    scenario.onActivity {
                        oldPosition = list
                        click(node(label))
                    }
                    await("Child page not reached for $label") { node("子页样本") != null && parent.filter == "甲组" }
                    scenario.onActivity {
                        assertEquals(kind, model.sheet?.kind)
                        assertEquals(id, model.sheet?.item?.id)
                        assertEquals(12, parent.songIndex)
                        assertEquals(7, parent.songOffset)
                        assertEquals(tracks[21].id, parent.songAnchor)
                        assertFalse(model.viewModelScope.isActive)
                        model.backSheet()
                    }
                    await("Returning from $label lost the original filter or scroll") {
                        list !== oldPosition && anchored()
                    }
                }
                // A title search must park the same filtered page and resume its exact occurrence.
                lateinit var beforeSearch: LazyListState
                scenario.onActivity {
                    beforeSearch = list
                    assertTrue(model.findTitle(tracks[23].title, fromSearch = false, positions = emptyList()))
                    assertNull(model.sheet)
                    assertEquals(Kind.SONG, model.searchUi.kind)
                    assertEquals(tracks[23].title, model.submitted)
                }
                await("Title lookup did not leave the detail") { node("子页样本") != null }
                scenario.onActivity {
                    assertFalse(model.returnFromSearch())
                    assertSame(parent, model.catalogPage)
                    assertEquals("甲组", parent.filter)
                    assertEquals(12, parent.songIndex)
                    assertEquals(7, parent.songOffset)
                    assertFalse(model.viewModelScope.isActive)
                }
                await("Title lookup lost the filter or scroll position") { list !== beforeSearch && anchored() }
                // A true close forgets the trail and song objects. The next visit may
                // start with a short page and an inserted row ahead of our occurrence.
                lateinit var closed: LazyListState
                scenario.onActivity {
                    closed = list
                    model.closeSheet()
                    assertNull(parent.captureSongs)
                    model.open(parent.sheet)
                    assertNotSame(parent, model.catalogPage)
                    assertEquals("甲组", model.catalogPage?.filter)
                    assertEquals(tracks[21].id, model.catalogPage?.songAnchor)
                    model.detail = Results(tracks.take(8), page = 1, total = tracks.size, loading = true)
                }
                await("A partial page must not consume a deep bookmark") {
                    list !== closed && list.firstVisibleItemIndex == 0 && list.layoutInfo.totalItemsCount == 7
                }
                scenario.onActivity {
                    model.closeSheet()
                    model.open(parent.sheet)
                    assertEquals(tracks[21].id, model.catalogPage?.songAnchor)
                    val freshRows = listOf(tracks[21].copy(id = "fixture:added")) + fresh
                    model.detail = Results(freshRows, page = 1, total = freshRows.size)
                }
                await("Direct reopen must follow the occurrence past a newly inserted copy") {
                    list.firstVisibleItemIndex == 13 && list.firstVisibleItemScrollOffset == 7 &&
                        list.layoutInfo.visibleItemsInfo.any { it.index == 13 && it.key == tracks[21].id } &&
                        list.layoutInfo.totalItemsCount == 36 && !list.isScrollInProgress && node("取消选择") == null
                }
                scenario.onActivity {
                    model.closeSheet()
                    model.open(parent.sheet, filter = "乙组")
                    model.detail = Results(fresh, page = 1, total = fresh.size)
                }
                await("Explicit directory filters must replace remembered text and offsets") {
                    model.catalogPage?.filter == "乙组" && model.catalogPage?.songAnchor == null &&
                        list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0 &&
                        list.layoutInfo.totalItemsCount == 35 && node(duet) != null && node("关闭列表搜索") != null &&
                        nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "乙组" }
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
