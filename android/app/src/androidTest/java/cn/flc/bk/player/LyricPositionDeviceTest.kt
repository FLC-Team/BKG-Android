package cn.flc.bk.player

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.AppPalette
import cn.flc.bk.MainActivity
import cn.flc.bk.lyrics.LyricSettingsRevision
import cn.flc.bk.palette
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.update
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise NowPlaying's real controls. The preview slot suppresses all lyric requests.
 * The synthetic track has no cover, catalogue ID, media or local URI.
 */
@RunWith(AndroidJUnit4::class)
class LyricPositionDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @Test fun physicalSidePersistsAcrossReentryRtlShortAndSinglePanesAndFailedWrites() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val name = "lyric-position-test-${UUID.randomUUID()}"
        val saved = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val reject = AtomicBoolean()
        val commits = AtomicInteger()
        val isolated = object : SharedPreferences by saved {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == "lyricPosition") check(Looper.myLooper() != Looper.getMainLooper())
                return saved.getString(key, defValue)
            }

            override fun edit(): SharedPreferences.Editor {
                val edit = saved.edit()
                return object : SharedPreferences.Editor by edit {
                    override fun commit(): Boolean {
                        check(Looper.myLooper() != Looper.getMainLooper())
                        val ok = edit.commit() && !reject.getAndSet(false)
                        commits.incrementAndGet()
                        return ok
                    }
                }
            }
        }
        val sample = Track("position-fixture", "位置样本")
        val paused = PlaybackState(listOf(sample), currentIndex = 0)
        var open by mutableStateOf(true)
        var single by mutableStateOf(false)
        var rtl by mutableStateOf(false)
        var host: View? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                val context = object : ContextWrapper(activity) {
                    override fun getApplicationContext(): Context = this
                    override fun getSharedPreferences(name: String, mode: Int) =
                        if (name == "lyrics") isolated else super.getSharedPreferences(name, mode)
                }
                activity.setContent {
                    host = LocalView.current
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val density = minOf(constraints.maxWidth / 920f, constraints.maxHeight / 500f)
                        CompositionLocalProvider(
                            LocalContext provides context, LocalDensity provides Density(density, 1f),
                            LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                            LocalPlayerMotion provides false, LocalPlayerPreview provides true
                        ) {
                            AppPalette(palette(false), 1f) {
                                if (open) Box(Modifier.size(if (single) 390.dp else 900.dp,
                                    if (rtl && !single) 270.dp else 460.dp)) {
                                    NowPlaying(paused, sample, false, {}, { open = false }, {}, {}, {})
                                }
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun find(label: String) = nodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun click(label: String) {
            assertTrue(label, find(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        fun positioned(left: Boolean): Boolean {
            val button = find("歌曲封面") ?: return false
            val close = find("收起播放器") ?: return false
            val title = find(sample.title) ?: return false
            val area = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.PaneTitle) == "全屏播放器" }
                ?.boundsInRoot ?: return false
            return button.config.getOrNull(SemanticsActions.OnClick)?.label == "互换封面与歌词位置" &&
                button.config.getOrNull(SemanticsProperties.StateDescription) ==
                (if (left) "歌词在左侧" else "歌词在右侧") &&
                !button.config.contains(SemanticsProperties.Disabled) &&
                (title.boundsInRoot.center.x > area.center.x) == left &&
                (close.boundsInRoot.center.x > area.center.x) == rtl
        }

        monitor.addLifecycleCallback(callback)
        try {
            check(saved.edit().putInt("size", 20).putInt("lyricPosition", 12).commit())
            assertEquals(LyricPosition.RIGHT, LyricPosition.read(saved))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(message: String, test: () -> Boolean) {
                    val until = SystemClock.elapsedRealtime() + 5000
                    do {
                        var done = false
                        scenario.onActivity { done = host?.hasWindowFocus() == true && test() }
                        if (done) return
                        SystemClock.sleep(20)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail("$message, commits=${commits.get()}")
                }
                await("Default lyric side") { positioned(false) }
                scenario.onActivity {
                    for (obsolete in listOf("NOW PLAYING", "换边", "歌词", "封面")) assertNull(find(obsolete))
                    click("歌曲封面")
                }
                await("Swap") { commits.get() == 1 && positioned(true) }
                assertEquals("left", saved.getString("lyricPosition", null))
                scenario.onActivity { click("收起播放器") }
                await("Player closed") { find("收起播放器") == null }
                scenario.onActivity { rtl = true; open = true }
                await("Short RTL player retained physical side") { positioned(true) }
                scenario.onActivity { single = true }
                await("Single-pane artwork") {
                    val cover = find("歌曲封面")?.config
                    cover != null && !cover.contains(SemanticsProperties.Disabled) &&
                        cover.getOrNull(SemanticsActions.OnClick)?.label == "查看歌词"
                }
                scenario.onActivity { click("歌曲封面") }
                await("Single-pane lyrics") {
                    find("歌词区域")?.config?.getOrNull(SemanticsActions.OnClick)?.label == "返回封面"
                }
                scenario.onActivity { click("歌词区域") }
                await("Single-pane cover") { find("歌曲封面") != null && find("歌词区域") == null }
                scenario.onActivity { single = false }
                await("Restored wide pane") { positioned(true) }
                assertEquals(1, commits.get())
                reject.set(true)
                scenario.onActivity { click("歌曲封面") }
                await("Rollback") { commits.get() == 3 && positioned(true) }
                assertEquals("left", saved.getString("lyricPosition", null))
                scenario.onActivity { click("歌曲封面"); click("歌曲封面") }
                await("Double swap") { commits.get() == 5 && positioned(true) }
                assertEquals("left", saved.getString("lyricPosition", null))
                check(saved.edit().putString("lyricPosition", "right").commit())
                LyricSettingsRevision.update { it + 1 }
                await("Imported side") { positioned(false) }
                assertEquals(20, saved.getInt("size", 0))
                assertEquals(5, commits.get())
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            app.deleteSharedPreferences(name)
        }
    }
}
