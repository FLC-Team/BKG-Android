package cn.flc.bk.lyrics

import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.player.LocalPlayerActive
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** A frozen synthetic timeline, with no provider, playback service or real audio. */
@RunWith(AndroidJUnit4::class)
class LyricIntervalDeviceTest {
    @Test fun intervalOccupiesOneRowAndKeyboardActivationReturnsToFollow() = timeline(withDecoder = false)

    @Test fun decoderEntersAndRewindsIntervalAndFollowingLineBeforeCoarseTicks() = timeline(withDecoder = true)

    /** Share the visible row keys, synthetic blank markers and real semantics tree. For the
     * decoder case, inject a frame clock directly as in LyricWordClockDeviceTest so the
     * device's animation scale does not decide whether the test gets any clock samples.
     */
    private fun timeline(withDecoder: Boolean) {
        val coarse = mutableLongStateOf(1_950L)
        var decoder = 1_975L
        var lastRead = -1L
        val clock: () -> Long? = { lastRead = decoder; decoder }
        val words = if (withDecoder) listOf(LyricWord(0, 4, 29_000, 30_000)) else emptyList()
        val data = LyricTimeline(listOf(
            LyricLine(1000, "图形 A", 2000),
            LyricLine(3000, ""), LyricLine(4100, ""), LyricLine(6100, ""),
            LyricLine(29000, "图形 B", words = words, krc = withDecoder), LyricLine(31000, "图形 C"),
            LyricLine(33000, "图形 D"), LyricLine(35000, "图形 E")
        ))
        val loaded = LoadedLyrics(data, "fixture", LyricSettings(wheel = true, size = 18))
        var position by mutableStateOf(25000L)
        var seekRevision by mutableStateOf(0L)
        var preview by mutableStateOf<Long?>(null)
        var active by mutableStateOf(true)
        var reduced by mutableStateOf(false)
        var hiddenSample = -1L
        var browsing = false
        val jumps = mutableListOf<Long>()
        lateinit var list: LazyListState
        lateinit var root: RootForTest
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    root = LocalView.current as RootForTest
                    list = rememberLazyListState()
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (withDecoder) {
                            LyricList(loaded, coarse, { fail("Decoder updates must not seek") },
                                Modifier.size(308.dp, 344.dp), visible = true, animated = true, previewing = false,
                                onInteraction = { browsing = it }, state = list, seekRevision = 0L, mirrorWheel = false, wordClock = clock)
                        } else CompositionLocalProvider(LocalPlayerActive provides active) {
                            val shown = LocalPlayerActive.current
                            val sample = preview ?: position
                            TimedLyrics(loaded, sample, onSeek = { jumps.add(it); position = it },
                                modifier = Modifier.size(308.dp, 344.dp),
                                reduceMotion = reduced, previewing = preview != null, onInteraction = { browsing = it },
                                state = list, seekRevision = seekRevision)
                            SideEffect { if (!shown) hiddenSample = sample }
                        }
                    }
                }
            }
        }
        fun centerKey(): Any? {
            val layout = list.layoutInfo
            val middle = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
            return layout.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2f - middle) }?.key
        }
        fun find(label: String, node: SemanticsNode = root.semanticsOwner.rootSemanticsNode): SemanticsNode? {
            val config = node.config
            if (config.getOrNull(SemanticsProperties.ContentDescription) == listOf(label) ||
                config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true) return node
            return node.children.firstNotNullOfOrNull { find(label, it) }
        }
        fun description(label: String) = find(label)?.config?.getOrNull(SemanticsProperties.StateDescription)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, timeout: Long = 5000, condition: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + timeout
                    do {
                        var ok = false
                        scenario.onActivity { ok = condition() }
                        if (ok) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(label)
                }
                if (withDecoder) {
                    // Publish only once per boundary. Subsequent changes touch no Compose state.
                    fun sample(ms: Long, key: Int, seconds: Int? = null) {
                        scenario.onActivity { decoder = ms }
                        // A manual anchor can be a real line even while the active item is a break.
                        val activeKey = if (seconds == null) key else -1
                        await("Decoder $ms expected centre $key, remaining=$seconds") {
                            lastRead == ms && centerKey() == key &&
                                description("图形 A") == (if (activeKey == 0) "当前句" else null) &&
                                description("图形 B") == (if (activeKey == 4) "当前句" else null) &&
                                (if (seconds == null) find("间奏") == null
                                else description("间奏") == "距离下一句还有 $seconds 秒")
                        }
                    }
                    sample(1_975, 0)
                    sample(2_020, -1, 27)
                    sample(1_990, 0)
                    sample(2_000, -1, 27)
                    assertEquals(1_950L, coarse.longValue)

                    scenario.onActivity { coarse.longValue = 27_950L }
                    sample(27_975, -1, 2)
                    sample(28_000, -1, 1)
                    assertEquals(27_950L, coarse.longValue)

                    scenario.onActivity { coarse.longValue = 28_950L }
                    sample(28_975, -1, 1)
                    sample(29_000, 4)
                    sample(28_990, -1, 1)
                    sample(29_020, 4)
                    assertEquals(28_950L, coarse.longValue)

                    // Browsing holds a real row instead of the meter's temporary key.
                    // The visible overlay must still cross seconds on decoded positions.
                    scenario.onActivity {
                        coarse.longValue = 29_020L
                        val focus = find("图形 B")!!.config[SemanticsActions.RequestFocus]
                        assertTrue(checkNotNull(focus.action).invoke())
                    }
                    await("reader did not hold the row") { browsing && centerKey() == 4 }
                    scenario.onActivity { coarse.longValue = 25_950L }
                    sample(25_975, 4, 4)
                    sample(26_000, 4, 3)
                    assertEquals(25_950L, coarse.longValue)
                    return@use
                }
                await("interval not centred") {
                    centerKey() == -1 && description("间奏") == "距离下一句还有 4 秒"
                }
                scenario.onActivity {
                    assertNull(description("图形 A"))
                    assertNull(find("间奏")!!.config.getOrNull(SemanticsActions.OnClick))
                    assertEquals(.85f, find("间奏")!!.config[SemanticsProperties.ProgressBarRangeInfo].current, .001f)
                    preview = 28200
                }
                await("preview did not advance") { description("间奏") == "距离下一句还有 1 秒" }
                scenario.onActivity { preview = 29000 }
                await("interval remained after next line") {
                    centerKey() == 4 && description("图形 B") == "当前句" && find("间奏") == null
                }
                scenario.onActivity { preview = null }
                await("preview did not rewind") { centerKey() == -1 && description("间奏") == "距离下一句还有 4 秒" }
                scenario.onActivity { position = 29000 }
                await("next row not available") { centerKey() == 4 && find("图形 C") != null }
                // A new break can begin or end while the finger/keyboard owns the list.
                // Keep the same real row at the anchor, but refresh the separate meter.
                scenario.onActivity {
                    assertTrue(checkNotNull(find("图形 B")!!.config[SemanticsActions.RequestFocus].action).invoke())
                }
                await("focus did not hold the lyric row") { browsing && centerKey() == 4 }
                scenario.onActivity { position = 25_000 }
                await("a live interval must not insert a slot under the reader") {
                    browsing && centerKey() == 4 && description("间奏") == "距离下一句还有 4 秒" &&
                        list.layoutInfo.visibleItemsInfo.none { it.key == -1 }
                }
                scenario.onActivity { position = 29_000 }
                await("ended interval kept stale semantics while reading") {
                    browsing && centerKey() == 4 && find("间奏") == null && description("图形 B") == "当前句"
                }
                scenario.onActivity {
                    val action = find("图形 C")!!.config[SemanticsActions.RequestFocus]
                    assertTrue(checkNotNull(action.action).invoke())
                }
                await("focus did not suspend following") { browsing }
                scenario.onActivity { seekRevision++ }
                await("seek did not release stale lyric focus") { !browsing && centerKey() == 4 }
                scenario.onActivity {
                    val action = find("图形 C")!!.config[SemanticsActions.RequestFocus]
                    assertTrue(checkNotNull(action.action).invoke())
                }
                await("keyboard focus could not resume after a seek") { browsing }
                val idleStart = SystemClock.uptimeMillis()
                await("An idle keyboard browse did not return to the current line", 8_000) {
                    !browsing && centerKey() == 4
                }
                assertTrue(SystemClock.uptimeMillis() - idleStart >= 4_500)
                scenario.onActivity {
                    assertTrue(jumps.isEmpty())
                    val row = checkNotNull(find("图形 C"))
                    assertTrue(row.config[SemanticsActions.OnClick].label.orEmpty().contains("00:31.000"))
                    assertTrue(checkNotNull(row.config[SemanticsActions.RequestFocus].action).invoke())
                }
                await("keyboard focus could not resume after timeout") { browsing }
                scenario.onActivity {
                    fun send(event: KeyEvent) {
                        root.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(event))
                    }
                    val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
                    val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)
                    send(up)
                    send(down)
                    send(KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED))
                    assertTrue(jumps.isEmpty())
                    send(down)
                    send(up)
                }
                await("activation did not release focus") { !browsing && centerKey() == 5 }
                scenario.onActivity {
                    assertEquals(listOf(31000L), jumps)
                    position = 33000
                }
                await("automatic follow did not resume") { !browsing && centerKey() == 6 }
                scenario.onActivity { active = false }
                await("panel did not start closing") { hiddenSample == 33000L }
                scenario.onActivity { position = 25000 }
                await("new playback sample not delivered") { hiddenSample == 25000L }
                scenario.onActivity {
                    assertEquals("hidden list must remain still", 6, centerKey())
                    assertEquals("当前句", description("图形 D"))
                    reduced = true
                    active = true
                }
                await("static mode did not restore live time") {
                    centerKey() == -1 && description("间奏") == "距离下一句还有 4 秒"
                }
                scenario.onActivity { position = 29000 }
                await("static mode missed an exact line boundary") {
                    centerKey() == 4 && description("图形 B") == "当前句"
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
