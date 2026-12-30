package cn.flc.bk

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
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

/** Use the real list with an in-memory candidate snapshot. No indexing, playback or media access. */
@RunWith(AndroidJUnit4::class)
class LocalMatchListDeviceTest {
    private class PreviewOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    }

    @Test fun matchedOccurrencesKeepSourceNumbersAndIntersectWithTextSelection() {
        val current = runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }
        assumeTrue(current.login == null)
        val first = "a".repeat(32)
        val second = "b".repeat(32)
        val index = LocalCandidates(listOf(
            LocalIndexEntry("guest", "local:content://media/external/audio/media/2", first, "1".repeat(64), 100),
            LocalIndexEntry("guest", "local:content://media/external/audio/media/5", second, "2".repeat(64), 200)
        ))
        // Two playlist occurrences of one recording, plus a third match. Row 1 matches only the query.
        val tracks = (1..8).map { n ->
            val hash = when (n) {
                2, 7 -> first
                5 -> second
                else -> "c".repeat(32)
            }
            val audio = if (n == 7) "2" else n.toString()
            Track("kg:$hash:$audio:8:entry:$n", "样本 $n", if (n == 1 || n == 5) "北城" else "其他",
                hash = hash, audioId = audio, albumId = "8", fileId = n.toString())
        }
        val matches = listOf(2, 5, 7)
        val matchedIds = matches.map { tracks[it - 1].id }
        val candidates = mutableStateOf<LocalCandidates?>(null)
        val shelf = mutableStateOf("guest:fixture-local-match")
        val input = SongListInput(mutableStateOf(""), mutableStateOf(emptySet()))
        lateinit var list: LazyListState
        lateinit var scope: CoroutineScope
        var root: RootForTest? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                scope = rememberCoroutineScope()
                list = rememberLazyListState()
                root = LocalView.current as RootForTest
                val model: BrowseModel = viewModel()
                // Catalogue rows can look up a missing cover even when artwork is blank.
                // Keep lifecycle-bound media observers stopped without pausing the Compose host.
                val preview = remember { PreviewOwner() }
                DisposableEffect(preview) {
                    onDispose { preview.lifecycle.currentState = Lifecycle.State.DESTROYED }
                }
                CompositionLocalProvider(LocalLifecycleOwner provides preview, LocalAudioCandidates provides candidates.value) {
                    MaterialTheme {
                        SongList(model, tracks, emptyList(), {}, shelf.value, list,
                            header = { Text("匹配测试") }, source = input)
                    }
                }
            }
        }
        fun SemanticsNode.has(label: String) =
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true ||
                config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
        fun find(node: SemanticsNode, test: (SemanticsNode) -> Boolean): SemanticsNode? =
            if (test(node)) node else node.children.firstNotNullOfOrNull { find(it, test) }
        fun node(label: String) = find(checkNotNull(root).semanticsOwner.rootSemanticsNode) { it.has(label) }
        fun click(label: String) {
            val action = node(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action
            assertTrue(label, action?.invoke() == true)
        }
        fun query(value: String) {
            val field = find(checkNotNull(root).semanticsOwner.rootSemanticsNode) {
                it.config.getOrNull(SemanticsActions.SetText) != null
            }
            assertTrue(field?.config?.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(value)) == true)
        }
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(name: String, condition: () -> Boolean) {
                    val deadline = SystemClock.elapsedRealtime() + 6000L
                    do {
                        var passed = false
                        scenario.onActivity { passed = root != null && condition() }
                        if (passed) return
                        SystemClock.sleep(35)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    fail(name)
                }
                fun scroll(index: Int) = scenario.onActivity { scope.launch { list.scrollToItem(index) } }
                val chip = "本机匹配 3"
                val restore = "$chip · 显示全部"
                val badge = "本机匹配，播放前核对文件"
                await("Before the index loads") {
                    list.layoutInfo.totalItemsCount == 11 && node("第 1 首") != null &&
                        node(chip) == null && node(badge) == null
                }
                scenario.onActivity { candidates.value = index }
                await("Count occurrences, not recordings") {
                    node(chip) != null && node("第 1 首")?.has(badge) == false
                }
                scenario.onActivity { click(chip) }
                await("Matched list keeps full-list playback") {
                    // A compact play button exposes its action on the icon and its count as text.
                    val play = node("播放全部 8") ?: node("播放全部")?.takeIf { it.has("8") }
                    list.layoutInfo.totalItemsCount == 6 && node(restore) != null &&
                        play?.config?.contains(SemanticsActions.OnClick) == true
                }
                matches.forEachIndexed { row, sourceNumber ->
                    scroll(row + 2)
                    await("Source number and badge for row $sourceNumber") {
                        val song = node("第 $sourceNumber 首")
                        list.layoutInfo.visibleItemsInfo.any { it.index == row + 2 && it.key == matchedIds[row] } &&
                            song != null && song.has("样本 $sourceNumber") && song.has("本机") && song.has(badge)
                    }
                }
                scroll(0)
                await("Matched actions") { list.firstVisibleItemIndex == 0 && node("全选结果") != null }
                scenario.onActivity { click("搜索当前列表") }
                await("Matched rows can also be searched by text") {
                    node("关闭列表搜索") != null && find(checkNotNull(root).semanticsOwner.rootSemanticsNode) {
                        it.config.contains(SemanticsActions.SetText)
                    } != null
                }
                scenario.onActivity { click("全选结果") }
                await("Both repeated entries selected") {
                    input.selected.value == matchedIds.toSet() && node("取消选择") != null
                }
                scenario.onActivity { query("北城") }
                await("Intersect query with matches and clear selection") {
                    input.selected.value.isEmpty() && list.layoutInfo.totalItemsCount == 4 &&
                        node("第 5 首")?.has(badge) == true && node("全选结果") != null && node("清除筛选") != null
                }
                scenario.onActivity { click("全选结果") }
                await("Query excludes the unmatched singer row") {
                    input.selected.value == setOf(tracks[4].id) && node("取消选择") != null
                }
                scenario.onActivity { click("清除筛选") }
                await("Clear text only") {
                    input.filter.value.isEmpty() && input.selected.value.isEmpty() && node(restore) != null &&
                        list.layoutInfo.totalItemsCount == 6 && node("全选结果") != null
                }
                scenario.onActivity { click("全选结果") }
                await("Select all matches again") { input.selected.value == matchedIds.toSet() && node("取消选择") != null }
                scenario.onActivity { click(restore) }
                await("Show all restores original rows and clears selection") {
                    input.selected.value.isEmpty() && list.layoutInfo.totalItemsCount == 11 &&
                        node("第 1 首") != null && node("全选") != null && node(chip) != null
                }
                scenario.onActivity { click(chip) }
                await("Filter again") { node(restore) != null && node("全选结果") != null }
                scenario.onActivity { click("全选结果") }
                await("Selection before index removal") { input.selected.value == matchedIds.toSet() }
                scenario.onActivity { candidates.value = LocalCandidates(emptyList()) }
                await("Removing the index clears badges, selection and filter") {
                    input.selected.value.isEmpty() && list.layoutInfo.totalItemsCount == 11 &&
                        node("全选") != null && node(chip) == null && node(restore) == null && node(badge) == null
                }
                scenario.onActivity { candidates.value = index }
                await("Restoring the index does not restore old selection or filter") {
                    node(chip) != null && list.layoutInfo.totalItemsCount == 11 && input.selected.value.isEmpty()
                }
                // Opening from a saved directory entry has a stricter contract. A later
                // snapshot or an absent index must not broaden the selection to all tracks.
                scenario.onActivity {
                    shelf.value = "guest:sheet:PLAYLIST:fixture"
                    input.matchedOnly.value = true
                }
                await("Directory match") { node(restore) != null && list.layoutInfo.totalItemsCount == 6 }
                scenario.onActivity { click("全选结果") }
                await("Select before refresh") { input.selected.value == matchedIds.toSet() }
                scenario.onActivity { candidates.value = null }
                await("Pending index cannot expose unrelated tracks") {
                    input.selected.value.isEmpty() && node("尚未取得本机匹配信息") != null &&
                        node("第 1 首") == null && list.layoutInfo.totalItemsCount == 3
                }
                scenario.onActivity { candidates.value = LocalCandidates(emptyList()) }
                await("Saved list stays filtered when no matches remain") {
                    node("本机匹配 0 · 显示全部") != null && node("没有匹配的歌曲") != null &&
                        node("全选") == null && list.layoutInfo.totalItemsCount == 3
                }
                scenario.onActivity { candidates.value = index }
                await("Index restored, selection remains empty") {
                    node(restore) != null && list.layoutInfo.totalItemsCount == 6 && input.selected.value.isEmpty()
                }
                scenario.onActivity { click(restore) }
                await("Explicit reset restores all") { node("全选") != null && list.layoutInfo.totalItemsCount == 11 }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
