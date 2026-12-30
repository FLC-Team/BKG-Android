package cn.flc.bk

import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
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
import kotlinx.coroutines.CompletableDeferred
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
import uniffi.bk_core.CollectionInfo

/** Real list, dialog and browser visit, with no network lookup or playback. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ArtistPickerDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    private fun node(label: String) = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.isShown && it.hasWindowFocus() }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
        .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }.firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true ||
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }

    private fun click(label: String) {
        val target = checkNotNull(node(label)) { "Missing $label" }
        assertTrue(label, target.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
    }

    @Test fun artistEntryPrioritizesCreditsAndRetiresLookupsOnClose() {
        assumeTrue(runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }.login == null)
        val singers = listOf(SongArtist("林澈", "11"), SongArtist("许知夏", "12"), SongArtist("白昼乐队"))
        val song = Track("kg::51:23", "风经过的夏天", singers.joinToString("、") { it.name },
            "沿海公路", durationMs = 237000, audioId = "51", albumId = "23", artists = singers)
        val tracks = listOf(song) + listOf("半岛来信", "晴窗", "漫游日记", "蓝色车站", "向海").mapIndexed { i, title ->
            val artist = singers[i % singers.size]
            song.copy(id = "kg::${60 + i}:23", audioId = (60 + i).toString(), title = title,
                artist = artist.name, artists = listOf(artist))
        }
        val playback = MutableStateFlow(PlaybackState(tracks, currentIndex = 0))
        val pending = CompletableDeferred<List<CollectionInfo>>()
        val opened = mutableListOf<String>()
        val queries = mutableListOf<String>()
        var dark by mutableStateOf(false)
        var browser: BrowseModel? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val model = viewModel<BrowseModel>(key = "artist-picker-test")
                LaunchedEffect(model) {
                    model.viewModelScope.cancel()
                    model.open(Sheet(Kind.PLAYLIST, CollectionInfo("fixture", "海风与夏日", "")))
                    model.detail = Results(tracks, page = 1, total = tracks.size)
                }
                val shelf = model.sheet?.key ?: return@setContent
                SideEffect { browser = model }
                AppPalette(palette(dark), 1f) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                            SongList(model, tracks, emptyList(), {}, shelf,
                                rememberLazyListState(), header = {
                                    Text("海风与夏日", Modifier.padding(vertical = 24.dp),
                                        style = MaterialTheme.typography.headlineSmall)
                                }, playback = playback)
                        }
                    }
                    model.information?.let { visit ->
                        key(visit) {
                            SongInformation(visit, model, dismiss = { model.songInfo = null }, find = {}, lookup = {
                                queries.add(it)
                                when (queries.size) {
                                    1 -> error("暂时无法加载歌手")
                                    2 -> listOf(CollectionInfo("31", it, ""), CollectionInfo("32", it, ""))
                                    else -> pending.await()
                                }
                            }) {
                                opened.add(it.item.id)
                                model.songInfo = null
                            }
                        }
                    }
                }
            }
        }
        val inspect = InstrumentationRegistry.getArguments().getString("inspectArtistSeconds")
            ?.toLongOrNull()?.coerceIn(0, 15) ?: 0
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, ready: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 6000
                    do {
                        var done = false
                        scenario.onActivity { done = ready() }
                        if (done) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("Missing $label, queries=$queries opened=$opened")
                }
                await("list") { browser != null && node(song.title) != null }
                val model = checkNotNull(browser)
                scenario.onActivity { model.openSongLink(song, Kind.ARTIST) }
                await("artist sheet") { node("选择歌手") != null && node("许知夏") != null }
                SystemClock.sleep(350 + inspect * 1000)
                scenario.onActivity {
                    assertNull(node("其他版本"))
                    assertTrue(queries.isEmpty())
                    click("歌曲资料")
                }
                await("expanded tools") { node("其他版本") != null }
                scenario.onActivity {
                    click("歌曲资料")
                    click("许知夏")
                }
                await("direct link") { model.songInfo == null && opened == listOf("12") }
                scenario.onActivity {
                    dark = true
                    assertFalse(model.openPlayerArtist(song, singers.last(), false, playback.value))
                }
                await("retry") { node("暂时无法加载歌手") != null }
                scenario.onActivity { click("白昼乐队") }
                await("same names") { node("选择同名歌手") != null && node("ID 32") != null }
                SystemClock.sleep(350 + inspect * 1000)
                scenario.onActivity {
                    assertEquals(listOf("白昼乐队", "白昼乐队"), queries)
                    assertNotSame(node("ID 31"), node("ID 32"))
                    click("ID 32")
                }
                await("second ID") { opened == listOf("12", "32") && model.songInfo == null }
                scenario.onActivity {
                    model.songInfo = song.copy(artists = emptyList())
                }
                await("ordinary details") { node("按完整署名查找") != null && node("其他版本") != null }
                scenario.onActivity { click("按完整署名查找") }
                await("full name") { queries.last() == song.artist && node("正在查找…") != null }
                scenario.onActivity {
                    click("关闭菜单")
                    pending.complete(listOf(CollectionInfo("81", song.artist, "")))
                }
                await("dismissed") { model.songInfo == null && node("关闭菜单") == null }
                val group = "沿海公路 & The Coastline Ensemble"
                scenario.onActivity {
                    assertEquals(listOf("12", "32"), opened)
                    model.openSongLink(song.copy(artist = group,
                        artists = listOf(SongArtist(group, "71"), SongArtist(group, "72"))), Kind.ARTIST)
                }
                await("structured names") { node("ID 71") != null && node("ID 72") != null }
                scenario.onActivity {
                    assertNull(node("按完整署名查找"))
                    assertEquals(3, queries.size)
                    click("ID 71")
                }
                await("known ID") { model.songInfo == null && opened.last() == "71" }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }
}
