package cn.flc.bk

import android.graphics.Rect
import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real dialog and scroll layout. Synthetic settings bodies cannot issue account or file actions. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SettingsSearchDeviceTest {
    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }
    private fun nodes() = WindowInspector.getGlobalWindowViews().firstOrNull { it.isShown && it.hasWindowFocus() }
        ?.allViews?.filterIsInstance<RootForTest>()?.flatMap { it.semanticsOwner.rootSemanticsNode.all() }
        ?.toList().orEmpty()
    private fun SemanticsNode.matches(text: String) =
        config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(text) } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true
    private fun press(text: String, exact: Boolean = false) {
        val node = nodes().single {
            val labelMatches = if (exact) it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == text
                else it.matches(text)
            labelMatches && it.config.getOrNull(SemanticsActions.OnClick) != null
        }
        assertTrue(node.config[SemanticsActions.OnClick].action?.invoke() == true)
    }
    private fun query(text: String) {
        val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        assertTrue(field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(text)) == true)
    }

    @Test fun railRequestsResetSubpagesWhileTouchBackAndRecreationKeepTheCorrectTarget() {
        val request = mutableStateOf<RailProfileRequest?>(RailProfileRequest(RailProfileTarget.Settings))
        var applied: RailProfileRequest? = null
        var selected: RailProfileTarget? = null
        var settingsVisible = false
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                MaterialTheme {
                    val current = request.value
                    SideEffect { applied = current }
                    SettingsList(false, true, railRequest = current, onRailTarget = { selected = it },
                        onSettingsVisible = { settingsVisible = it }, home = { account, settings ->
                            Column {
                                TextButton(account) { Text("直达资料") }
                                TextButton(settings) { Text("打开设置") }
                            }
                        }) { area -> Text("测试分组 · ${area.title}") }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(target: RailProfileTarget, label: String) {
                    val deadline = SystemClock.uptimeMillis() + 5000
                    do {
                        var ready = false
                        scenario.onActivity {
                            ready = applied === request.value && selected == target &&
                                settingsVisible == (target != RailProfileTarget.Mine) &&
                                nodes().any { it.matches(label) && it.boundsInRoot.height > 0f }
                        }
                        if (ready) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail("Expected $target / $label, got $selected, settingsVisible=$settingsVisible")
                }
                fun tap(target: RailProfileTarget) = scenario.onActivity { request.value = RailProfileRequest(target) }
                await(RailProfileTarget.Settings, "访客")
                scenario.onActivity { press("访客") }
                await(RailProfileTarget.Settings, "返回设置")
                scenario.onActivity { selected = null }
                scenario.recreate()
                await(RailProfileTarget.Settings, "返回设置")
                scenario.onActivity { request.value = null }
                await(RailProfileTarget.Settings, "返回设置")
                tap(RailProfileTarget.Settings)
                await(RailProfileTarget.Settings, "访客")
                tap(RailProfileTarget.Account)
                await(RailProfileTarget.Account, "测试分组 · 账号")
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await(RailProfileTarget.Mine, "直达资料")
                scenario.onActivity { press("直达资料") }
                await(RailProfileTarget.Account, "返回我的")
                tap(RailProfileTarget.Mine)
                await(RailProfileTarget.Mine, "打开设置")
                scenario.onActivity { press("打开设置") }
                await(RailProfileTarget.Settings, "访客")
                tap(RailProfileTarget.Mine)
                await(RailProfileTarget.Mine, "直达资料")
            }
        } finally { monitor.removeLifecycleCallback(callback) }
    }

    @Test fun searchByLabelDoesNotMatchValuesAndReturningRestoresOriginalScrollPosition() {
        lateinit var pos: LazyListState
        val opened = mutableListOf<Int?>()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                pos = rememberLazyListState(0, 17)
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.4f)) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                            Box(Modifier.size(300.dp, 340.dp)) {
                                val position = rememberLazyListState()
                                SettingsList(signedIn = false, backEnabled = true, menuPosition = pos,
                                    home = { profile, settings ->
                                        MySpace(position, ProfileSummary(false), {}, profile, settings, {},
                                            { opened.add(it) }, { fail("Guest ranking") }, { fail("Guest cloud") }) {}
                                    }) { area ->
                                    Text("合成私有值 · ${area.title}", Modifier.fillMaxWidth().height(190.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun waitFor(text: String, ready: () -> Boolean = { true }) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var found = false
                        scenario.onActivity { found = nodes().any { it.matches(text) } && ready() }
                        if (found) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < end)
                    var diagnostic = ""
                    scenario.onActivity {
                        val visible = nodes()
                        val rows = SettingsArea.entries.filter { area ->
                            visible.any { it.matches("合成私有值 · ${area.title}") && it.boundsInRoot.height > 0 }
                        }
                        val editor = visible.any { it.config.getOrNull(SemanticsActions.SetText) != null }
                        val jump = visible.any { it.matches("返回原位") }
                        diagnostic = "editor=$editor jump=$jump rows=$rows menu=${pos.firstVisibleItemIndex}/${pos.firstVisibleItemScrollOffset}"
                    }
                    fail("Settings screen did not reach $text ($diagnostic)")
                }
                fun original() = pos.firstVisibleItemIndex == 0 && pos.firstVisibleItemScrollOffset == 17
                // “播放偏好” is also a search-result subtitle. Wait for the actual menu
                // after the dialog exits, even if it still holds focus for one frame.
                fun menu() = original() && nodes().none { it.config.getOrNull(SemanticsActions.SetText) != null } &&
                    nodes().any { it.matches(SettingsGroup.Playback.summary) && it.matches(SettingsGroup.Playback.title) &&
                        it.boundsInRoot.height > 0f && it.config.getOrNull(SemanticsActions.OnClick) != null }
                fun row(area: SettingsArea) = nodes().singleOrNull {
                    it.matches("合成私有值 · ${area.title}") && it.boundsInRoot.height > 0f
                }
                fun scrollTo(area: SettingsArea) {
                    val list = nodes().single { it.config.getOrNull(SemanticsActions.ScrollToIndex) != null }
                    assertTrue(list.config[SemanticsActions.ScrollToIndex].action?.invoke(area.group.controls.indexOf(area)) == true)
                }
                fun located(area: SettingsArea) = nodes().any {
                    it.config.getOrNull(SemanticsProperties.StateDescription) == "已定位到${area.title}" &&
                        it.boundsInRoot.height > 0f
                }
                waitFor("我的音乐") {
                    val visible = nodes()
                    listOf("我喜欢", "听歌排行", "历史记录").all { label ->
                        visible.any { it.matches(label) && it.boundsInRoot.height > 0f &&
                            it.config.getOrNull(SemanticsActions.OnClick) != null }
                    }
                }
                scenario.onActivity {
                    assertFalse(nodes().any { it.matches(SettingsGroup.Playback.summary) })
                    press("我的音乐")
                    press("我喜欢")
                    press("历史记录")
                    assertEquals(listOf(null, 1, 2), opened)
                    press("听歌排行")
                }
                waitFor("合成私有值 · 账号")
                scenario.onActivity { press("返回我的") }
                waitFor("我的音乐")
                scenario.onActivity { press("设置") }
                waitFor("搜索设置", ::menu)
                scenario.onActivity { press("搜索设置") }
                var stableSince = SystemClock.uptimeMillis()
                var height = 0f
                waitFor("按分区查找") {
                    val scroll = nodes().firstOrNull {
                        (it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke() ?: 0f) > 0f
                    }
                    if (scroll != null && height != scroll.boundsInRoot.height) {
                        height = scroll.boundsInRoot.height
                        stableSince = SystemClock.uptimeMillis()
                    }
                    height > 0f && SystemClock.uptimeMillis() - stableSince >= 350
                }
                // On a cold IME start the keyboard may resize the dialog after the first
                // scroll request. Only request more distance if the measured range grows.
                var requested = 0f
                waitFor("关于 BetterKuGou") {
                    val scroll = nodes().singleOrNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                        ?: return@waitFor false
                    val range = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
                    val max = range.maxValue()
                    if (max > requested) {
                        assertTrue(scroll.config[SemanticsActions.ScrollBy].action?.invoke(0f, max - range.value()) == true)
                        requested = max
                    }
                    max > 0 && range.value() >= max - 1
                }
                scenario.onActivity { activity ->
                    val window = WindowInspector.getGlobalWindowViews().first { it.isShown && it.hasWindowFocus() }
                    val origin = IntArray(2)
                    window.allViews.first { it is RootForTest }.getLocationOnScreen(origin)
                    val host = activity.window.decorView
                    val hostOrigin = IntArray(2)
                    host.getLocationOnScreen(hostOrigin)
                    val visible = Rect()
                    host.getWindowVisibleDisplayFrame(visible)
                    val ime = ViewCompat.getRootWindowInsets(host)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                    val limit = minOf(visible.bottom, hostOrigin[1] + host.height - ime)
                    val last = nodes().single { it.matches("关于 BetterKuGou") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                    val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                    assertTrue("Pinned input: ${field.boundsInRoot}", field.boundsInRoot.height > 0)
                    assertTrue("Last row: ${last.boundsInRoot}, origin=${origin[1]}, frame=$visible, ime=$ime, limit=$limit",
                        last.boundsInRoot.height > 0 && last.boundsInRoot.top >= field.boundsInRoot.bottom &&
                            last.boundsInRoot.bottom + origin[1] <= limit + 1)
                }
                scenario.onActivity { query("合成私有值") }
                waitFor("没有匹配的设置", ::original)
                scenario.onActivity { press("清空设置搜索") }
                waitFor("按分区查找")
                scenario.onActivity { query("歌词 字号") }
                waitFor("找到 2 个分区")
                scenario.onActivity { press("通用歌词样式") }
                waitFor("返回原位") {
                    located(SettingsArea.Lyrics) && original() &&
                        nodes().none { it.matches("合成私有值 · 账号") }
                }
                scenario.onActivity {
                    assertTrue(nodes().any {
                        it.config.getOrNull(SemanticsProperties.StateDescription) == "已定位到通用歌词样式"
                    })
                    press("搜索设置")
                }
                waitFor("按分区查找")
                scenario.onActivity { query("默认页面 本机喜欢") }
                waitFor("找到 1 个分区")
                scenario.onActivity { press("启动页面") }
                waitFor("返回原位") { located(SettingsArea.Startup) && original() }
                scenario.onActivity { press("搜索设置") }
                waitFor("按分区查找")
                scenario.onActivity { query("尾静音") }
                waitFor("找到 1 个分区")
                scenario.onActivity { press("智能跳过歌曲结尾无声") }
                waitFor("返回原位") {
                    located(SettingsArea.SkipTrailingSilence) && row(SettingsArea.SkipTrailingSilence) != null && original()
                }
                scenario.onActivity { press("搜索设置") }
                waitFor("按分区查找")
                scenario.onActivity { query("低音量调节") }
                waitFor("找到 1 个分区")
                scenario.onActivity { press("音量曲线") }
                waitFor("返回原位") {
                    located(SettingsArea.VolumeCurve) && row(SettingsArea.VolumeCurve) != null && original()
                }
                scenario.onActivity { press("搜索设置") }
                waitFor("按分区查找")
                scenario.onActivity { query("蓝牙耳机 突然暂停") }
                waitFor("找到 1 个分区")
                scenario.onActivity { press("后台播放") }
                waitFor("返回原位") {
                    located(SettingsArea.BackgroundPlayback) && row(SettingsArea.BackgroundPlayback) != null && original()
                }
                scenario.onActivity { press("搜索设置") }
                waitFor("按分区查找")
                scenario.onActivity { query("缓存") }
                waitFor("找到 1 个分区")
                scenario.onActivity { press("离线封面") }
                waitFor("返回原位") { located(SettingsArea.Artwork) && original() }
                scenario.onActivity { press("返回原位") }
                waitFor("搜索设置", ::menu)
                scenario.onActivity { press("搜索设置") }
                waitFor("按分区查找")
                scenario.onActivity { press("取消", exact = true) }
                waitFor("播放偏好", ::menu)
                scenario.onActivity {
                    assertFalse(nodes().any { it.matches("返回原位") || it.matches("合成私有值") })
                    press(SettingsGroup.Playback.summary)
                }
                waitFor("合成私有值 · 在线播放首选音质") {
                    original() && row(SettingsArea.Quality) != null && nodes().none { it.matches("合成私有值 · 离线封面") }
                }
                scenario.onActivity { scrollTo(SettingsArea.Gapless) }
                waitFor("返回设置") { row(SettingsArea.Gapless) != null && row(SettingsArea.Quality) == null }
                var top = 0f
                scenario.onActivity { top = checkNotNull(row(SettingsArea.Gapless)).boundsInRoot.top }
                repeat(2) { attempt ->
                    if (attempt > 0) {
                        scenario.onActivity { scrollTo(SettingsArea.Playlist) }
                        waitFor("返回原位") { row(SettingsArea.Playlist) != null && row(SettingsArea.Quality) == null }
                    }
                    scenario.onActivity { press("搜索设置") }
                    waitFor("按分区查找")
                    scenario.onActivity { query("音质") }
                    waitFor("找到 1 个分区")
                    scenario.onActivity { press(SettingsArea.Quality.title) }
                    waitFor("返回原位") { located(SettingsArea.Quality) && row(SettingsArea.Quality) != null && original() }
                }
                scenario.onActivity { press("返回原位") }
                waitFor("返回设置") {
                    original() && row(SettingsArea.Gapless)?.boundsInRoot?.top == top && row(SettingsArea.Quality) == null
                }
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                waitFor("播放偏好", ::menu)
                scenario.onActivity {
                    assertFalse(nodes().any { it.matches("合成私有值") })
                    press("返回我的")
                }
                waitFor("我的音乐") { nodes().none { it.matches(SettingsGroup.Playback.summary) } }
            }
        } finally { monitor.removeLifecycleCallback(callback) }
    }
}
