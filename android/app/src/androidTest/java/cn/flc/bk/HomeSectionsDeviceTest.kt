package cn.flc.bk

import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.Track
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolate the personalized section. None of these entries point to media or require an account. */
@RunWith(AndroidJUnit4::class)
class HomeSectionsDeviceTest {
    @Test fun previewReadsOnlyShelfHeadsWithStableOrderAndNoAccountOverlap() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext,
            MusicDb::class.java).build()
        try {
            val library = db.library()
            val songs = (1..1001).map { Track("fixture:$it", "预览 $it") }
            val privateSong = Track("fixture:private", "私有条目")
            library.save(songs.mapIndexed { index, track -> Entry("local", -index.toLong(), track) })
            library.save(listOf(Entry("alpha:recent", 0, songs[0]), Entry("alpha:recent", 1, privateSong)))
            assertEquals(1001, library.shelf("local").first().size)
            assertEquals(songs.take(6), library.shelf("local", 6).first())
            assertEquals(HomeRotation(listOf(privateSong) + songs.take(5), true), library.homeRotation("alpha").first())
            assertEquals(HomeRotation(songs.take(6), false), library.homeRotation("beta").first())
        } finally {
            db.close()
        }
    }

    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun picksShowOneRetryKeepOldCardsAndSeparatePlayFromCredits() {
        var host: View? = null
        var expanded by mutableStateOf(false)
        var result by mutableStateOf(Results(loading = true))
        var width by mutableIntStateOf(600)
        var laidOut = 0
        var pixelDensity = 0f
        // No audio IDs, hashes or artwork. These synthetic titles cannot trigger cover requests.
        val songs = (1..9).map { Track("kg:fixture:$it", "样本 $it", artist = "测试歌手 $it") }
        val page = Results(songs, total = songs.size, page = 1)
        val selected = mutableListOf<Pair<Track, HomePickAction>>()
        var reads = 0
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                host = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / width.toFloat(), constraints.maxHeight / 1300f)
                    val columns = homeColumns(width.toFloat(), 1f)
                    SideEffect { laidOut = columns; pixelDensity = density }
                    CompositionLocalProvider(LocalDensity provides Density(density)) {
                        AppPalette(palette(false), 1f) {
                            LazyColumn(Modifier.size(width.dp, 1300.dp)) {
                                homePicks(result, true, true, false, columns, 12.dp, false, expanded,
                                    { expanded = !expanded }, { reads++ }, { fail("unexpected fallback") },
                                    { song, action -> selected.add(song to action) })
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun find(text: String) = nodes().singleOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true
        }
        fun click(text: String) {
            val item = checkNotNull(find(text)) { text }
            assertTrue(text, item.config[SemanticsActions.OnClick].action?.invoke() == true)
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 5000L
                    do {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        SystemClock.sleep(35)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    fail(label)
                }
                await("skeleton") {
                    nodes().any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("正在加载精选歌曲") == true }
                }
                scenario.onActivity { result = Results(error = "请重试") }
                await("first failure") { find("重新加载") != null && find("换一批") == null }
                scenario.onActivity { click("重新加载"); result = page }
                await("six songs") { find("查看全部 9 首") != null && find("样本 6") != null && find("样本 7") == null }
                scenario.onActivity { click("查看全部 9 首") }
                await("expanded") { find("样本 9") != null }
                scenario.onActivity {
                    click("测试歌手 9")
                    click("样本 9")
                    click("播放 样本 9")
                    assertEquals(listOf(songs.last() to HomePickAction.ARTIST,
                        songs.last() to HomePickAction.SEARCH, songs.last() to HomePickAction.PLAY), selected)
                    click("换一批")
                    assertEquals(2, reads)
                    result = page.copy(loading = true)
                }
                await("refresh") { find("样本 9") != null && find("换一批") == null }
                scenario.onActivity { result = page.copy(error = "稍后再试") }
                await("refresh failure") { find("稍后再试") != null && find("样本 9") != null && find("换一批") != null }
                scenario.onActivity { click("收起精选") }
                await("collapsed") { find("样本 9") == null && find("样本 1") != null }
                for ((target, columns) in listOf(320 to 2, 960 to 6)) {
                    scenario.onActivity { width = target }
                    await("$columns columns with independent controls") {
                        if (laidOut != columns) return@await false
                        val cover = find("播放 样本 1") ?: return@await false
                        val title = find("样本 1") ?: return@await false
                        val credit = find("测试歌手 1") ?: return@await false
                        listOf(cover, title, credit).all {
                            it.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                                it.boundsInRoot.height >= 48f * pixelDensity - 1
                        } && cover.boundsInRoot.bottom <= title.boundsInRoot.top &&
                            title.boundsInRoot.bottom <= credit.boundsInRoot.top &&
                            title.config.getOrNull(SemanticsActions.OnClick)?.label == "搜索同名歌曲"
                    }
                    scenario.onActivity {
                        selected.clear()
                        click("样本 1")
                        assertEquals(listOf(songs.first() to HomePickAction.SEARCH), selected)
                    }
                }
                scenario.onActivity {
                    result = Results(listOf(Track("cloud:fixture", "云端条目")), total = 1, page = 1)
                }
                await("no title search for private entries") {
                    find("云端条目")?.let { SemanticsActions.OnClick !in it.config } == true
                }
                scenario.onActivity { result = Results(page = 1) }
                await("empty") { find("暂时没有精选歌曲") != null && find("样本 1") == null && find("重新加载") != null }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
