package cn.flc.bk

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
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
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.QueueLibraryAction
import cn.flc.bk.player.Track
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
import uniffi.bk_core.AccountPlaylist

/** Synthetic reads and commands only. Keep cover loading, Room mutations and playback out of the fixture. */
@RunWith(AndroidJUnit4::class)
class SongFavoriteDeviceTest {
    private class PreviewOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    }

    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
    private fun SemanticsNode.matches(label: String) =
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
            config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true

    @Test fun wideHeartTracksMembershipWithoutStealingSelectionPlaybackOrTitleSpace() {
        assumeTrue(runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }.login == null)
        val hash = "ba".repeat(16)
        val title = "长标题合成样本".repeat(8)
        val track = Track("kg:$hash:11:9", "$title (演示版)", "合成署名", "合成专辑",
            hash = hash, audioId = "11", albumId = "9", durationMs = 69_000)
        val first = track.copy(fileId = "41").asPlaylistRow()
        val second = track.copy(fileId = "42", title = "第二个条目").asPlaylistRow()
        val songs = listOf(first, second)
        val events = mutableListOf<Pair<Track, QueueLibraryAction>>()
        val writes = LocalFavoriteWrites()
        val target = AccountPlaylist("11", "22", "11", "fixture", "我喜欢", "", "favorite", true, true, false)
        val account = AccountMusic(lists = listOf(target), loaded = true, heartId = "22")
        var current = true
        fun source(added: Boolean = false, cloud: AccountMusic? = null): SongFavorites {
            val local = LibraryRead(if (added) listOf(track) else emptyList())
            return SongFavorites(QueueCollection(local, cloud, false), cloud != null, writes, { current }) { row, action ->
                events += row to action
            }
        }
        var favorites by mutableStateOf(source())
        var wide by mutableStateOf(true)
        var touchRow by mutableStateOf(false)
        var plays = 0
        val input = SongListInput(mutableStateOf(""), mutableStateOf(emptySet()))
        val playback = MutableStateFlow(PlaybackState())
        var view: View? = null
        var density = 1f
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                val browser = viewModel<BrowseModel>(key = "song-heart")
                val model = remember(browser) { browser.apply { viewModelScope.cancel() } }
                view = LocalView.current
                val owner = remember { PreviewOwner() }
                DisposableEffect(owner) { onDispose { owner.lifecycle.currentState = Lifecycle.State.DESTROYED } }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    density = minOf(constraints.maxWidth / 850f, constraints.maxHeight / 820f)
                    CompositionLocalProvider(LocalDensity provides Density(density, 1.5f),
                        LocalLayoutDirection provides LayoutDirection.Rtl, LocalLifecycleOwner provides owner) {
                        MaterialTheme {
                            Box(Modifier.size(if (wide) 820.dp else 320.dp, 800.dp)) {
                                if (!touchRow) {
                                    SongList(model, songs, emptyList(), {}, "guest:fixture-heart", rememberLazyListState(),
                                        { Text("行内喜欢") }, input, playback, favoriteSource = favorites)
                                } else {
                                    // A real touch must never bubble to row playback, even during a write.
                                    SongRow(first, model, false, {}, showDuration = true, inlineFavorite = {
                                        SongFavorite(first, favorites, false) { true }
                                    }) { plays++ }
                                }
                            }
                        }
                    }
                }
            }
        }
        fun nodes(unmerged: Boolean = false): List<SemanticsNode> {
            val owner = (view as? RootForTest)?.semanticsOwner ?: return emptyList()
            return (if (unmerged) owner.unmergedRootSemanticsNode else owner.rootSemanticsNode).tree()
        }
        fun node(text: String) = nodes().firstOrNull { it.matches(text) }
        fun bounds(text: String) = nodes(true).first { it.matches(text) }.boundsInRoot
        fun action(label: String) = checkNotNull(node(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action)
        fun tap(rect: Rect) {
            val point = rect.center
            val at = SystemClock.uptimeMillis()
            for (step in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(at, SystemClock.uptimeMillis(), step, point.x, point.y, 0)
                try { checkNotNull(view).dispatchTouchEvent(event) } finally { event.recycle() }
            }
        }
        val add = "加入本机喜欢，${first.title}"
        val remove = "取消本机喜欢，${first.title}"
        val cloudAdd = "加入我喜欢，${first.title}"
        val busy = "云端收藏更新中，${first.title}"
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.setInTouchMode(true)
        runner.waitForIdleSync()
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 6000L
                    do {
                        var done = false
                        scenario.onActivity { done = condition() }
                        if (done) return
                        SystemClock.sleep(25)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail("$label wide=$wide selected=${input.selected.value} events=${events.size}")
                }
                await("Long title, duration and two row actions") {
                    node(add) != null && node("(演示版)") != null && node("更多操作") != null && node("1:09") != null
                }
                lateinit var stale: () -> Boolean
                lateinit var duration: Rect
                scenario.onActivity {
                    val heart = checkNotNull(node(add))
                    assertEquals(ToggleableState.Off, heart.config[SemanticsProperties.ToggleableState])
                    val hit = heart.boundsInRoot
                    assertTrue("Heart $hit", hit.width >= density * 48 - 1 && hit.height >= density * 48 - 1)
                    duration = bounds("1:09")
                    for (other in listOf(bounds(title), bounds("(演示版)"), duration, node("更多操作")!!.boundsInRoot)) {
                        assertFalse("Heart $hit covers $other", hit.overlaps(other))
                    }
                    stale = action(add)
                    assertTrue(stale())
                    assertEquals(listOf(first to QueueLibraryAction.LikeLocal), events)
                    favorites = source(added = true)
                }
                await("Both occurrences should reflect the same local recording") {
                    node(remove)?.config?.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On &&
                        node("取消本机喜欢，${second.title}") != null
                }
                scenario.onActivity {
                    stale()
                    assertEquals(1, events.size)
                    assertTrue(action("取消本机喜欢，${second.title}")())
                    assertEquals(second to QueueLibraryAction.UnlikeLocal, events.last())
                    val beforeSelection = action(remove)
                    input.selected.value = setOf(second.id)
                    beforeSelection()
                    assertEquals(2, events.size)
                }
                await("No hearts during selection") { node("取消选择") != null && node(remove) == null }
                scenario.onActivity {
                    input.selected.value = emptySet()
                    favorites = source(cloud = account)
                }
                await("Account action instead of a local fallback") { node(cloudAdd) != null }
                scenario.onActivity {
                    stale = action(cloudAdd)
                    current = false
                    stale()
                    assertEquals(2, events.size)
                    current = true
                    favorites = source(cloud = account.copy(busy = true))
                }
                await("No cloud action during a pending write") { node(busy) != null && node(cloudAdd) == null }
                scenario.onActivity {
                    assertEquals(duration, bounds("1:09"))
                    stale()
                    assertEquals(2, events.size)
                    favorites = source()
                    wide = false
                }
                await("Narrow pane must keep its menu and drop both columns") {
                    node(add) == null && node("1:09") == null && node("更多操作") != null
                }
                scenario.onActivity { wide = true }
                await("Wide pane should restore the button") { node(add) != null }
                scenario.onActivity {
                    stale = action(add)
                    wide = false
                }
                await("Old wide action removed") { node(add) == null }
                scenario.onActivity {
                    stale()
                    assertEquals(2, events.size)
                    wide = true
                    touchRow = true
                }
                await("Touch-only fixture") { node(add) != null && node("行内喜欢") == null }
                lateinit var hit: Rect
                scenario.onActivity {
                    hit = checkNotNull(node(add)).boundsInRoot
                    tap(hit)
                }
                await("Touch should affect only the heart") { events.size == 3 && plays == 0 }
                scenario.onActivity { favorites = source(cloud = account.copy(busy = true)) }
                await("Pending touch target") { node(busy) != null }
                scenario.onActivity { tap(hit) }
                runner.waitForIdleSync()
                scenario.onActivity {
                    assertEquals(3, events.size)
                    assertEquals(0, plays)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
