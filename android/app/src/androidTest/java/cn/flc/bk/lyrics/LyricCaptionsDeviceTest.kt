package cn.flc.bk.lyrics

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.importLock
import cn.flc.bk.player.LocalPlayerActive
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** A synthetic document and a disposable preference file, with no media or service. */
@RunWith(AndroidJUnit4::class)
class LyricCaptionsDeviceTest {
    @Test fun toggleRetryAndCancelOnlyAffectTheCurrentVerifiedCaptions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val file = "lyric-captions-" + UUID.randomUUID()
        val saved = app.getSharedPreferences(file, Context.MODE_PRIVATE)
        val reject = AtomicBoolean(false)
        val commits = AtomicInteger()
        val preferences = object : SharedPreferences by saved {
            override fun edit(): SharedPreferences.Editor {
                val change = saved.edit()
                return object : SharedPreferences.Editor by change {
                    // Android may expose the in-memory edit even when commit reports failure.
                    override fun commit(): Boolean {
                        commits.incrementAndGet()
                        return change.commit() && !reject.getAndSet(false)
                    }
                }
            }
        }
        val first = lyricOffsetKey("fixture", "A")
        val second = lyricOffsetKey("fixture", "B")
        var version by mutableStateOf(first)
        var checking by mutableStateOf(false)
        var active by mutableStateOf(true)
        var position by mutableStateOf(1000L)
        var browsing = false
        lateinit var list: LazyListState
        var visible = false
        var loads = 0
        var root: RootForTest? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                val sandbox = object : ContextWrapper(activity) {
                    override fun getApplicationContext(): Context = this
                    override fun getSharedPreferences(name: String, mode: Int) =
                        if (name == "lyrics") preferences else super.getSharedPreferences(name, mode)
                }
                activity.setContent {
                    root = LocalView.current as RootForTest
                    val source = version
                    // A foreground recheck can replace the offset key in an existing TimedLyrics.
                    // Do not unmount it or change the validator's identity between documents.
                    var loaded by remember { mutableStateOf<LoadedLyrics?>(null) }
                    LaunchedEffect(source) {
                        loads++
                        val line = if (source == first) LyricLine(0, "绿", reading = "lǜ", translation = "green")
                            else LyricLine(0, "紫", translation = "purple")
                        val rows = listOf(line) + (1..7).map { LyricLine(it * 2000L, "色卡 $it") }
                        val doc = LyricDocument(source, LyricTimeline(rows), online = true)
                        LyricSettingsRevision.collectLatest { loaded = doc.view(sandbox, it) }
                    }
                    val data = loaded ?: return@setContent
                    val view = if (checking) data.copy(timeline = LyricTimeline(emptyList())) else data
                    val verified = remember { { !checking } }
                    list = rememberLazyListState()
                    val foreground = active
                    SideEffect { visible = foreground }
                    CompositionLocalProvider(LocalContext provides sandbox, LocalPlayerActive provides foreground) {
                        MaterialTheme {
                            TimedLyrics(view, position, { fail("Unexpected seek") },
                                Modifier.size(284.dp, 300.dp), reduceMotion = true, previewing = false,
                                onInteraction = { browsing = it }, state = list, verified = verified)
                        }
                    }
                }
            }
        }
        fun find(label: String, node: SemanticsNode? = root?.semanticsOwner?.rootSemanticsNode): SemanticsNode? {
            val config = node?.config ?: return null
            if (config.getOrNull(SemanticsProperties.ContentDescription) == listOf(label) ||
                config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true) return node
            return node.children.firstNotNullOfOrNull { find(label, it) }
        }
        fun enabled(name: String) = find(name)?.config?.contains(SemanticsProperties.Disabled) == false
        fun centered(): Int? {
            val info = list.layoutInfo
            val middle = (info.viewportStartOffset + info.viewportEndOffset) / 2f
            return info.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - middle) }?.index
        }
        fun action(name: String) = checkNotNull(find(name)?.config?.getOrNull(SemanticsActions.OnClick)?.action) { name }
        fun press(name: String) {
            assertTrue(name, enabled(name))
            assertTrue(action(name)())
        }
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            check(saved.edit().putInt(first, -250).putInt(second, 200).putInt("size", 20)
                .putString("wheelOpening", "other").putInt("floatingSize", 24).commit())
            val before = saved.all
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(message: String, condition: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var ok = false
                        scenario.onActivity { ok = condition() }
                        if (ok) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(message)
                }
                await("Initial labels") { enabled("显示翻译") && enabled("显示音译") && find("green") != null }
                scenario.onActivity {
                    assertEquals(ToggleableState.On, find("显示翻译")!!.config[SemanticsProperties.ToggleableState])
                    assertEquals(ToggleableState.Off, find("显示音译")!!.config[SemanticsProperties.ToggleableState])
                    assertNull(find("lǜ"))
                    reject.set(true)
                    press("显示音译")
                }
                await("Failed reading preview") { find("音译未保存") != null && find("lǜ") != null }
                assertEquals(before, saved.all)
                // Keyboard browsing holds follow without a timer. Advancing the synthetic clock
                // must leave the first row in place until the return action is invoked.
                scenario.onActivity {
                    val focus = find("绿")!!.config[SemanticsActions.RequestFocus]
                    assertTrue(checkNotNull(focus.action).invoke())
                }
                await("Failed save must still allow manual browsing") { browsing && enabled("回到当前句") }
                scenario.onActivity { position = 8500L }
                await("Manual browsing moved unexpectedly") {
                    browsing && centered() == 0 && enabled("重试") && enabled("取消") &&
                        find("绿")?.config?.getOrNull(SemanticsProperties.StateDescription) == null
                }
                scenario.onActivity { press("回到当前句") }
                await("Follow without dismissing or retrying the failed preview") {
                    !browsing && centered() == 4 && find("音译未保存") != null && enabled("重试")
                }
                scenario.onActivity { position = 1000L }
                await("Failed draft must remain after following") { centered() == 0 && find("lǜ") != null }
                assertEquals(before, saved.all)
                scenario.onActivity { checking = true }
                await("Pending source must not expose an old draft") {
                    find("正在核对歌词") != null && find("重试") == null && find("显示音译") == null
                }
                scenario.onActivity { checking = false }
                await("Same verified version should recover the draft") { enabled("取消") && find("lǜ") != null }
                scenario.onActivity { press("取消") }
                await("Cancel should restore the last confirmed value") { enabled("显示音译") && find("lǜ") == null }
                assertEquals(before, saved.all)
                scenario.onActivity { reject.set(true); press("显示翻译") }
                await("Failed translation preview") { find("翻译未保存") != null && find("green") == null }
                assertEquals(before, saved.all)
                scenario.onActivity { press("重试") }
                await("Retry must publish the requested value") {
                    enabled("显示翻译") && find("green") == null && saved.contains("translation")
                }
                val hidden = before + ("translation" to false)
                assertEquals(hidden, saved.all)

                // Hold the same lock as an import. Invalidating the pane must retire its queued tap.
                runBlocking { importLock.lock() }
                try {
                    scenario.onActivity { press("显示音译") }
                    await("Preview before disk") { find("lǜ") != null && !enabled("显示音译") }
                    scenario.onActivity { active = false }
                    await("Pane stopped") { !visible && !enabled("显示翻译") }
                } finally {
                    importLock.unlock()
                }
                await("Inactive tap must be dropped") { find("lǜ") == null && !enabled("显示音译") }
                assertEquals(hidden, saved.all)
                scenario.onActivity { active = true }
                await("Returning foreground") { enabled("显示音译") }
                scenario.onActivity { press("显示音译") }
                await("Independent reading selection") { enabled("显示音译") && find("lǜ") != null }
                val confirmed = hidden + ("reading" to true)
                assertEquals(confirmed, saved.all)
                lateinit var stale: () -> Boolean
                scenario.onActivity {
                    assertEquals(1, loads)
                    reject.set(true)
                    press("显示翻译")
                }
                await("Draft before replacement") { enabled("重试") && find("green") != null }
                lateinit var originalList: LazyListState
                val beforeReplacement = commits.get()
                scenario.onActivity {
                    originalList = list
                    stale = action("重试")
                    version = second
                }
                await("Only available fields may remain") {
                    enabled("显示翻译") && find("紫") != null && find("显示音译") == null && find("重试") == null
                }
                scenario.onActivity {
                    assertSame("The lyric list must stay mounted across versions", originalList, list)
                    stale()
                }
                instrumentation.waitForIdleSync()
                runBlocking { importLock.withLock { assertEquals(beforeReplacement, commits.get()) } }
                assertEquals(confirmed, saved.all)
                scenario.onActivity { assertEquals(2, loads); assertNull(find("purple")) }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            app.deleteSharedPreferences(file)
        }
    }
}
