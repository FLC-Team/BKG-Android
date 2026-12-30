package cn.flc.bk

import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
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

/** Both windows use synthetic content. No account, history or preference is read or changed. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ModalSheetDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    private fun focusedWindow() = WindowInspector.getGlobalWindowViews().firstOrNull { it.isShown && it.hasWindowFocus() }

    private fun nodes() = focusedWindow()?.allViews?.filterIsInstance<RootForTest>()
        ?.flatMap { it.semanticsOwner.rootSemanticsNode.tree() } ?: emptySequence()

    private fun node(label: String) = nodes().firstOrNull {
        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
    }

    private fun click(label: String) {
        val target = checkNotNull(node(label)) { "Missing $label" }
        assertTrue(label, target.boundsInWindow.height > 0 && SemanticsProperties.Disabled !in target.config)
        assertTrue(label, target.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
    }

    @Composable
    private fun SearchSample() {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp)) {
            OutlinedTextField("", {}, Modifier.fillMaxWidth(), readOnly = true, singleLine = true,
                shape = RoundedCornerShape(26.dp), placeholder = { Text("搜索歌曲、歌手、专辑") },
                leadingIcon = { PageSearchIcon() })
            Spacer(Modifier.height(10.dp))
            Tabs(searchKinds.map { it.label }, 0) {}
            Section("HISTORY", "最近搜索", "清空历史")
            for (label in listOf("夏日歌单", "白昼乐队", "轻音乐", "沿海公路", "爵士电台", "雨夜钢琴")) {
                Row(Modifier.fillMaxWidth().height(50.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    PageIcon(ActionIcons.history, null, Modifier.padding(end = 14.dp))
                    Text(label, Modifier.weight(1f))
                    PageIcon(Icons.Default.Clear, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    @Test fun compactConfirmationCanRejectBackAndLongSettingsKeepWorkingAfterScroll() {
        val title = "清空搜索历史？"
        val hint = "仅删除这台设备上的访客搜索记录。"
        val options = listOf(SettingsArea.Preload, SettingsArea.Smooth, SettingsArea.VolumeCurve,
            SettingsArea.Gapless, SettingsArea.SkipTrailingSilence, SettingsArea.Previous, SettingsArea.Playlist)
        val checked = mutableStateListOf(SettingsArea.Preload, SettingsArea.Smooth, SettingsArea.SkipTrailingSilence)
        var dark by mutableStateOf(false)
        var busy by mutableStateOf(false)
        var visible by mutableStateOf(true)
        var backs = 0
        var saved = false
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                AppPalette(palette(dark), 1f) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.safeDrawingPadding()) {
                            if (!dark) SearchSample() else SettingsList(false, true, home = { _, _ -> },
                                railRequest = remember { RailProfileRequest(RailProfileTarget.Settings) }) {}
                        }
                    }
                    if (visible) key(dark) {
                        PaneAlertDialog(
                            warning = !dark, scrollBody = !dark,
                            onDismissRequest = { backs++; if (!busy) visible = false },
                            title = { Text(if (dark) "播放偏好" else title) },
                            text = {
                                if (!dark) Text(hint) else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 344.dp)) {
                                    items(options.size) { index ->
                                        val option = options[index]
                                        if (index > 0) SettingsDivider()
                                        SettingsToggle(option.title, option in checked) { value ->
                                            if (value) checked.add(option) else checked.remove(option)
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton({
                                    if (dark) { saved = true; visible = false } else dark = true
                                }, enabled = !busy) { Text(if (dark) "保存" else "清空") }
                            },
                            dismissButton = { TextButton({ visible = false }, enabled = !busy) { Text("取消") } }
                        )
                    }
                }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val inspect = InstrumentationRegistry.getArguments().getString("inspectModalSeconds")
            ?.toLongOrNull()?.coerceIn(0, 15) ?: 0
        fun inspectScene(name: String) {
            SystemClock.sleep(650)
            if (inspect > 0) {
                Log.i("BKModal", name)
                SystemClock.sleep(inspect * 1000)
            }
        }
        instrumentation.setInTouchMode(true)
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
                    fail("Missing $label, dark=$dark busy=$busy visible=$visible backs=$backs")
                }
                await("light confirmation") { node(title) != null && node(hint) != null && node("清空") != null }
                inspectScene("light")
                scenario.onActivity { activity ->
                    val window = checkNotNull(focusedWindow())
                    assertNotSame(activity.window.decorView, window)
                    val frame = Rect()
                    activity.window.decorView.getWindowVisibleDisplayFrame(frame)
                    val origin = IntArray(2)
                    window.getLocationOnScreen(origin)
                    val confirm = checkNotNull(node("清空")).boundsInWindow
                    val bottom = origin[1] + confirm.bottom
                    assertTrue("Expected bottom action at $bottom in $frame",
                        confirm.height > 0 && bottom >= frame.top + frame.height() * .75f && bottom <= frame.bottom + 1)
                    assertTrue(checkNotNull(node("取消")).boundsInWindow.height > 0)
                    busy = true
                }
                await("disabled buttons") {
                    listOf("清空", "取消").all { node(it)?.config?.contains(SemanticsProperties.Disabled) == true }
                }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                await("owner vetoed back") { backs == 1 && visible && node(title) != null }
                scenario.onActivity { busy = false }
                await("enabled action") { node("清空")?.config?.contains(SemanticsProperties.Disabled) == false }
                scenario.onActivity { click("清空") }
                await("dark list") { node("播放偏好") != null && node(options.first().title) != null && node("保存") != null }
                inspectScene("dark")
                val last = options.last().title
                scenario.onActivity {
                    val list = nodes().single { SemanticsActions.ScrollToIndex in it.config }
                    assertTrue(checkNotNull(list.config[SemanticsActions.ScrollToIndex].action).invoke(options.lastIndex))
                }
                await("last setting scrolled into view") {
                    val list = nodes().singleOrNull { SemanticsActions.ScrollToIndex in it.config }
                    val offset = list?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value?.invoke()
                    offset != null && offset > 0 && (node(last)?.boundsInWindow?.height ?: 0f) > 0f
                }
                scenario.onActivity { click(last) }
                await("changed preference") {
                    node(last)?.config?.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
                }
                scenario.onActivity { click("保存") }
                await("settings closed") { saved && !visible && node("保存") == null }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }
}
