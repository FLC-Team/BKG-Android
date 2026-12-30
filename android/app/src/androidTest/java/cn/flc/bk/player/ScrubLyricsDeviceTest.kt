package cn.flc.bk.player

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import cn.flc.bk.lyrics.LoadedLyrics
import cn.flc.bk.lyrics.LyricLine
import cn.flc.bk.lyrics.LyricSettings
import cn.flc.bk.lyrics.LyricSettingsRevision
import cn.flc.bk.lyrics.LyricTimeline
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Use only already-displayed synthetic lines. No lyric loader, file picker, playback or preference writes. */
@RunWith(AndroidJUnit4::class)
class ScrubLyricsDeviceTest {
    @Test fun returningFromTheBackgroundAndReplayingTheSameRowNeedAFreshDisplay() {
        val song = Track("synthetic", "合成记录")
        val timeline = LyricTimeline(listOf(LyricLine(1_000, "方块"), LyricLine(3_000, "圆形")))
        var time by mutableStateOf<Long?>(1_000)
        var turn by mutableLongStateOf(1L)
        var buffer: ScrubLyrics? = null
        var root: RootForTest? = null
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val created = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                val host = LocalView.current as RootForTest
                val source by Catalog.lyricRevision.collectAsState()
                val style by LyricSettingsRevision.collectAsState()
                val current = rememberScrubLyrics(song, turn, active = true, revision = source, style = style)
                SideEffect { root = host; buffer = current }
                MaterialTheme {
                    Box(Modifier.size(280.dp, 150.dp)) {
                        time?.let { position ->
                            current?.cue(position, source, style)
                                ?.let { ScrubCue(it) }
                        }
                    }
                }
            }
        }
        fun ScrubLyrics.supply() = show(Catalog.lyricRevision.value,
            LoadedLyrics(timeline, "fixture", LyricSettings(offset = 250), LyricSettingsRevision.value))
        fun find(node: SemanticsNode): String? =
            node.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
                ?: node.children.firstNotNullOfOrNull(::find)
        fun text() = root?.semanticsOwner?.rootSemanticsNode?.let(::find)
        monitor.addLifecycleCallback(created)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, ready: () -> Boolean) {
                    val end = SystemClock.elapsedRealtime() + 5_000
                    do {
                        var visible = false
                        scenario.onActivity { visible = ready() }
                        if (visible) return
                        SystemClock.sleep(30)
                    } while (SystemClock.elapsedRealtime() < end)
                    fail(label)
                }
                await("An empty cover must not trigger a read") { buffer != null && text() == null }
                lateinit var old: ScrubLyrics
                scenario.onActivity { old = checkNotNull(buffer); old.supply() }
                await("Initial cue") { text() == "当前句 · 方块" }
                scenario.onActivity { time = 2_750 }
                await("Adjusted cue") { text() == "当前句 · 圆形" }
                scenario.onActivity { time = null }
                await("Release hides cue") { text() == null }
                scenario.onActivity { time = 1_000; turn++ }
                await("Replay retires prior lines") { buffer != null && buffer !== old && text() == null }
                scenario.onActivity {
                    old.supply()
                    assertNull(old.cue(1_000, Catalog.lyricRevision.value, LyricSettingsRevision.value))
                    old = checkNotNull(buffer)
                    old.supply()
                }
                await("Cue supplied again") { text() == "当前句 · 方块" }
                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                await("Foreground requires a fresh display") { buffer != null && text() == null }
            }
        } finally {
            monitor.removeLifecycleCallback(created)
        }
    }
}
