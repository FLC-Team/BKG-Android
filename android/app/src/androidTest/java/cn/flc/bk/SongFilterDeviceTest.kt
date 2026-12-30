package cn.flc.bk

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.PlaybackState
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
import uniffi.bk_core.CollectionInfo

/** Keep the Activity's real Escape fallback, but never start catalogue or playback work. */
@RunWith(AndroidJUnit4::class)
class SongFilterDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun shortSheetReportsLoadedScopeAndEscapeExitsSelectionThenFilterThenDrawer() {
        assumeTrue(runBlocking { withTimeout(5000) { Catalog.active.filterNotNull().first() } }.login == null)
        val tracks = listOf(
            Track("sample:1", "样本甲", "北城"),
            Track("sample:2", "样本乙", "西城"),
            Track("sample:3", "样本丙", "东城", "北风"),
            Track("restricted:sample:4", "受限项")
        )
        val input = SongListInput(mutableStateOf(""), mutableStateOf(emptySet()))
        val emptyIndex = LocalCandidates(emptyList())
        val playback = MutableStateFlow(PlaybackState(tracks, currentIndex = 2))
        var open by mutableStateOf(true)
        var host: View? = null
        lateinit var mode: InputModeManager
        lateinit var model: BrowseModel
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                val browser = viewModel<BrowseModel>(key = "song-filter")
                val parent = remember(browser) {
                    browser.viewModelScope.cancel()
                    browser.open(Sheet(Kind.PLAYLIST, CollectionInfo("filter-fixture", "合成短歌单", "")))
                    browser.detail = Results(tracks, total = tracks.size + 2, page = 1)
                    checkNotNull(browser.catalogPage).also {
                        browser.ordering(it.sheet.key).choose(SongOrder.Descending)
                    }
                }
                model = browser
                host = LocalView.current
                mode = LocalInputModeManager.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = minOf(constraints.maxWidth / 940f, constraints.maxHeight / 740f)
                    CompositionLocalProvider(LocalDensity provides Density(density, 1.4f),
                        LocalAudioCandidates provides emptyIndex,
                        LocalLayoutDirection provides LayoutDirection.Rtl, LocalPlayerMotion provides false) {
                        MaterialTheme {
                            DetailPane(Modifier.size(900.dp, 720.dp),
                                if (open) DetailPlacement.Drawer else DetailPlacement.Source,
                                parent.takeIf { open }, true, { open = false }, {
                                    SongList(browser, browser.detail.tracks, emptyList(), {}, parent.sheet.key,
                                        rememberLazyListState(), { Text("合成短歌单") }, input, playback)
                                }, null) { Text("来源") }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun find(text: String) = nodes().firstOrNull { item ->
            item.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
                item.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true
        }
        fun field() = nodes().firstOrNull { it.config.contains(SemanticsActions.SetText) }
        fun enter(text: String) {
            assertTrue(field()?.config?.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(text)) == true)
        }
        fun click(text: String) {
            assertTrue(text, find(text)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        fun reports(text: String) =
            find(text)?.config?.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.setInTouchMode(false)
        runner.waitForIdleSync()
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(reason: String, check: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 6000
                    do {
                        var done = false
                        scenario.onActivity { done = check() }
                        if (done) return
                        SystemClock.sleep(25)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail("$reason, open=$open query=${input.filter.value} selection=${input.selected.value}")
                }
                fun escape() {
                    scenario.onActivity { activity ->
                        assertNotNull(activity.detailEscape)
                        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                            assertTrue(activity.window.callback.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ESCAPE)))
                        }
                    }
                }
                await("An unfiltered sheet starts without an editor or count") {
                    host?.hasWindowFocus() == true && find("播放已加载 3 首") != null &&
                        find("搜索当前列表") != null && field() == null && find("已加载 4 首歌曲") == null
                }
                scenario.onActivity { mode.requestInputMode(InputMode.Keyboard) }
                await("Keyboard mode not available") { mode.inputMode == InputMode.Keyboard }
                scenario.onActivity { click("搜索当前列表") }
                await("Short partial sheet") {
                    field()?.config?.getOrNull(SemanticsProperties.Focused) == true &&
                        find("关闭列表搜索") != null && reports("已加载 4 首歌曲") && find("播放已加载 3 首") != null
                }
                scenario.onActivity { enter("北") }
                await("Filtered playback must remain separate from full playback") {
                    find("播放这 2 首") != null && find("播放已加载 3 首") != null
                }
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await("System back closes the manually opened editor before the sheet") {
                    open && input.filter.value.isEmpty() && field() == null && find("搜索当前列表") != null
                }
                scenario.onActivity { click("搜索当前列表") }
                await("Editor reopens with no stale result action") {
                    field()?.config?.getOrNull(SemanticsProperties.Focused) == true && find("播放这 2 首") == null
                }
                scenario.onActivity { enter("无匹配") }
                await("No results") { reports("找到 0 首 / 已加载 4 首") && find("没有匹配的歌曲") != null }
                scenario.onActivity {
                    input.matchedOnly.value = true
                }
                await("Combined empty state should expose a full reset") {
                    find("本机匹配 0 · 显示全部") != null && find("清空全部筛选") != null
                }
                scenario.onActivity { click("关闭列表搜索") }
                await("Closing search clears the text but keeps local matches") {
                    field() == null && input.filter.value.isEmpty() && input.matchedOnly.value &&
                        find("本机匹配 0 · 显示全部") != null && find("搜索当前列表") != null
                }
                scenario.onActivity { click("搜索当前列表") }
                await("Opening again must not restore the closed text") {
                    field()?.config?.getOrNull(SemanticsProperties.Focused) == true &&
                        input.filter.value.isEmpty() && reports("找到 0 首 / 已加载 4 首")
                }
                scenario.onActivity { enter("无匹配") }
                await("Text is editable after reopening") { find("清除筛选") != null && input.filter.value == "无匹配" }
                scenario.onActivity {
                    click("清除筛选")
                }
                await("Clear text must keep the independent local filter") {
                    input.filter.value.isEmpty() && input.matchedOnly.value && find("清除筛选") == null &&
                        find("清空全部筛选") != null && reports("找到 0 首 / 已加载 4 首")
                }
                scenario.onActivity {
                    assertTrue(find("清空全部筛选")?.config?.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true)
                    click("清空全部筛选")
                    model.detail = model.detail.copy(total = tracks.size)
                }
                await("Complete source and keyboard focus after dismissing the reset button") {
                    reports("共 4 首歌曲") && find("播放 3 首") != null && find("清空全部筛选") == null &&
                        !input.matchedOnly.value && field()?.config?.getOrNull(SemanticsProperties.Focused) == true
                }
                scenario.onActivity { click("正序") }
                await("Direction control must set ascending order") {
                    find("曲序正排") != null && find("倒序") != null
                }
                scenario.onActivity { click("倒序") }
                await("Direction control must set descending order") {
                    find("曲序倒排") != null && find("正序") != null
                }
                scenario.onActivity { enter("北") }
                await("Artist and album keep their original numbers in descending order") {
                    val first = find("第 1 首")
                    val third = find("当前曲目，第 3 首")
                    reports("找到 2 首 / 共 4 首") && first != null && third != null &&
                        third.boundsInRoot.top < first.boundsInRoot.top && find("播放 3 首") != null
                }
                scenario.onActivity {
                    assertTrue(field()?.config?.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true)
                    click("全选结果")
                }
                await("Select matching occurrences only") {
                    input.selected.value == setOf("sample:1", "sample:3") && find("取消选择") != null &&
                        field()?.config?.getOrNull(SemanticsProperties.Focused) == true
                }
                escape()
                await("Selection clears before the filter") {
                    open && input.selected.value.isEmpty() && input.filter.value == "北" && find("全选结果") != null
                }
                scenario.onActivity { click("全选结果") }
                await("Selection toolbar missing") { find("取消选择") != null }
                scenario.onActivity {
                    assertTrue(find("取消选择")?.config?.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true)
                }
                await("Cancel action not focused") {
                    find("取消选择")?.config?.getOrNull(SemanticsProperties.Focused) == true
                }
                escape()
                await("Escape from the toolbar should return to a visible selected row") {
                    open && input.selected.value.isEmpty() && input.filter.value == "北" && nodes().any {
                        it.config.getOrNull(SemanticsProperties.Selected) == false &&
                            it.config.getOrNull(SemanticsProperties.Focused) == true
                    }
                }
                scenario.onActivity {
                    assertTrue(field()?.config?.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true)
                }
                escape()
                await("Clearing the filter must not close the drawer") {
                    open && input.filter.value.isEmpty() && reports("共 4 首歌曲") && find("曲序倒排") != null &&
                        field()?.config?.getOrNull(SemanticsProperties.Focused) == true
                }
                escape()
                await("Empty filter yields Escape to the drawer") { !open && field() == null }
                assertEquals(tracks, playback.value.queue)
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
            runner.setInTouchMode(true)
        }
    }
}
