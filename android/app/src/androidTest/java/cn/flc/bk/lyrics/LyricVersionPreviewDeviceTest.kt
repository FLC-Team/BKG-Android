package cn.flc.bk.lyrics

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.importLock
import java.util.UUID
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Render a short, large-type pane. Inputs and confirmation are entirely in memory. */
@RunWith(AndroidJUnit4::class)
class LyricVersionPreviewDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun previewKeepsActionsVisibleAndOnlyExplicitConfirmationChangesSelection() {
        val text = "[00:01]首项 · damn\n[00:01]双语标记\n[00:02]" + "长".repeat(24_000) + "\n[00:05]末项"
        var book = LyricBook("test", false).add("样本一", text).add("样本二", "[00:03]圆形")
        val active = book.selected
        val copy = book.versions.first()
        val scope = "preview-owner:sample-recording"
        val calibration = lyricOffsetKey(scope, copy.offsetVersion)
        val saved = LyricVersionPreview.saved(book, copy.id, LyricInput(copy.offsetVersion, copy.text()), scopedId = scope)
        val draft = LyricVersionPreview.edited("草稿", "", "[00:01]方形 · damn")
        var preview by mutableStateOf(saved)
        var busy by mutableStateOf(false)
        var reading by mutableStateOf(false)
        var problem by mutableStateOf<String?>(null)
        var returned = 0
        val position = LazyListState()
        val draftPosition = LazyListState()
        var root: RootForTest? = null
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val file = "preview-${UUID.randomUUID()}"
        val prefs = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val host = LocalView.current as RootForTest
                val sandbox = remember {
                    object : ContextWrapper(activity) {
                        override fun getApplicationContext(): Context = this
                        override fun getSharedPreferences(name: String, mode: Int) =
                            if (name == "lyrics") prefs else super.getSharedPreferences(name, mode)
                    }
                }
                SideEffect { root = host }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val scale = minOf(constraints.maxWidth / 320f, constraints.maxHeight / 380f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1.6f), LocalContext provides sandbox) {
                        MaterialTheme {
                            Box(Modifier.size(300.dp, 360.dp)) {
                                val page = preview
                                key(page) {
                                    VersionPreviewPane(page, "测试记录", busy, problem, back = { returned++ },
                                        use = { book = book.select(page.confirm(book, null)) },
                                        position = if (page === saved) position else draftPosition,
                                        reading = reading)
                                }
                            }
                        }
                    }
                }
            }
        }
        fun node(label: String) = root?.semanticsOwner?.rootSemanticsNode?.tree()?.firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == label } == true
        }
        fun click(label: String) {
            assertTrue(label, node(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        // ActivityScenario.onActivity waits for the main queue to become idle first.
        // A continuously animated progress indicator can otherwise prevent its own cancellation.
        fun <T> onMain(action: () -> T): T {
            var result: Result<T>? = null
            instrumentation.runOnMainSync { result = runCatching(action) }
            return checkNotNull(result).getOrThrow()
        }
        monitor.addLifecycleCallback(created)
        try {
            check(prefs.edit().putInt(calibration, 100)
                .putInt(lyricOffsetKey(scope, book.versions.last().offsetVersion), 450)
                .putInt(lyricOffsetKey("other-owner:sample-recording", copy.offsetVersion), -450).commit())
            ActivityScenario.launch(MainActivity::class.java).use {
                fun await(label: String, test: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 6_000
                    do {
                        if (onMain(test)) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < end)
                    val status = onMain {
                        listOf(busy, reading, node("取消核对") != null,
                            node("使用此版本")?.config?.contains(SemanticsProperties.Disabled))
                    }
                    fail("$label (busy, reading, cancel visible, use disabled) = $status")
                }
                await("Version actions") { node("版本预览") != null && node("使用此版本") != null }
                onMain {
                    assertEquals(active, book.selected)
                    position.requestScrollToItem(1)
                }
                await("Calibrated rows") { node("00:00.900") != null && node("翻译 · 双语标记") != null }
                await("Filtered preview") { node("首项 · ****") != null && node("首项 · damn") == null }
                check(prefs.edit().putBoolean("showProfanity", true).commit())
                LyricSettingsRevision.update { it + 1 }
                await("Refresh visible copy only") { node("首项 · damn") != null && node("00:00.900") != null }
                assertEquals(active, book.selected)
                assertEquals(text, copy.text())
                runBlocking {
                    importLock.withLock {
                        // Model a partially visible commit. Only the final pair may appear after unlock.
                        check(prefs.edit().putInt(calibration, 350).commit())
                        LyricSettingsRevision.update { it + 1 }
                        await("Wait for a consistent style and offset") {
                            node("正在生成歌词预览") != null && node("00:00.650") == null && node("首项 · damn") == null
                        }
                        check(prefs.edit().putInt(calibration, -150).putBoolean("showProfanity", false).commit())
                    }
                }
                await("Apply new offset and filtering together") {
                    node("00:01.150") != null && node("首项 · ****") != null && node("首项 · damn") == null
                }
                check(prefs.edit().remove(calibration).commit())
                LyricSettingsRevision.update { it + 1 }
                await("Clearing calibration restores source time") {
                    node("00:01.000") != null && node("首项 · ****") != null && node("首项 · damn") == null
                }
                onMain { position.requestScrollToItem(saved.size) }
                await("End of large file") { node("末项") != null && node("返回列表") != null }
                onMain {
                    click("返回列表")
                    assertEquals(active, book.selected)
                    preview = draft
                }
                await("Draft can only return") { node("返回编辑") != null && node("使用此版本") == null }
                onMain { draftPosition.requestScrollToItem(1) }
                check(prefs.edit().putInt(calibration, 250).putBoolean("showProfanity", true).commit())
                LyricSettingsRevision.update { it + 1 }
                await("Draft uses no saved version offset") {
                    node("00:01.000") != null && node("方形 · damn") != null && node("使用此版本") == null
                }
                onMain {
                    click("返回编辑")
                    assertEquals(2, returned)
                    assertEquals(active, book.selected)
                    preview = saved
                    busy = true
                    reading = true
                }
                try {
                    await("Verification can be cancelled before committing") {
                        node("取消核对") != null &&
                            node("使用此版本")?.config?.contains(SemanticsProperties.Disabled) == true
                    }
                    onMain {
                        click("取消核对")
                        assertEquals(3, returned)
                        assertEquals(active, book.selected)
                        reading = false
                    }
                    await("Disable during confirmation") {
                        node("返回列表")?.config?.contains(SemanticsProperties.Disabled) == true &&
                            node("使用此版本")?.config?.contains(SemanticsProperties.Disabled) == true
                    }
                } finally {
                    onMain { busy = false; reading = false; problem = "合成失败" }
                }
                await("Retry without losing the list position") {
                    node("合成失败") != null && position.firstVisibleItemIndex > 0 && node("使用此版本") != null
                }
                onMain {
                    assertEquals(active, book.selected)
                    click("使用此版本")
                    assertEquals(copy.id, book.selected)
                }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
            app.deleteSharedPreferences(file)
        }
    }
}
