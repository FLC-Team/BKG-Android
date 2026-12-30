package cn.flc.bk.player

import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import cn.flc.bk.lyrics.*
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Observe the real Compose transforms of differently sized layers. No audio, artwork,
 * lyric source or preferences are accessed by the fixture.
 */
@RunWith(AndroidJUnit4::class)
class TrackMotionDeviceTest {
    private enum class Layer(val width: Int) { COVER(260), TITLE(144), CAPSULE(42), WORDS(230) }
    private val rows = listOf(
        Track("kg::1:1", "合成甲"),
        Track("kg::2:2:entry:10", "合成乙"),
        Track("kg::2:2:entry:11", "合成乙重复行")
    )
    private var index by mutableIntStateOf(0)
    private var ready by mutableStateOf(true)
    private var animated by mutableStateOf(true)
    private val state get() = PlaybackState(rows, index, playbackTurn = index + 1L, change = TrackChange.NEXT)
    private lateinit var view: View
    private var details = 0
    private val parents = mutableMapOf<Layer, LayoutCoordinates>()
    private val children = mutableMapOf<Pair<Layer, String>, LayoutCoordinates>()
    private val travel = mutableMapOf<Pair<Layer, String>, MutableList<Float>>()

    private fun x(layer: Layer, row: Int): Float? {
        val parent = parents[layer]?.takeIf { it.isAttached } ?: return null
        val child = children[layer to rows[row].id]?.takeIf { it.isAttached } ?: return null
        return parent.localPositionOf(child, Offset.Zero).x
    }

    @Composable
    private fun Scene() {
        view = LocalView.current
        val density = LocalDensity.current.density
        val current = state
        val song = checkNotNull(current.current)
        val entrance = rememberLyricEntrance(song, current.change, animated)
        val focused = LocalWindowInfo.current.isWindowFocused
        DisposableEffect(view, density) {
            // Record the laid out frame instead of scheduling a click N milliseconds after a change.
            val listener = ViewTreeObserver.OnPreDrawListener {
                for (layer in Layer.entries) for (row in rows.indices) {
                    val offset = x(layer, row) ?: continue
                    travel.getOrPut(layer to rows[row].id) { mutableListOf() }.add(offset / density)
                }
                true
            }
            view.viewTreeObserver.addOnPreDrawListener(listener)
            onDispose { view.viewTreeObserver.removeOnPreDrawListener(listener) }
        }
        MaterialTheme {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                for (layer in Layer.entries) key(layer) {
                    Box(Modifier.size(layer.width.dp, 64.dp).onGloballyPositioned { parents[layer] = it }) {
                        if (layer == Layer.WORDS) {
                        val style by LyricSettingsRevision.collectAsState()
                        val source by Catalog.lyricRevision.collectAsState()
                        val page = remember(song.id, style) {
                            val timeline = LyricTimeline(listOf(LyricLine(0, song.title)))
                            FullLyrics().apply {
                                val reader = open()
                                reader.confirm(LyricDocument(song.id, timeline, privateCopy = true)) { true }
                                reader.publish(LoadedLyrics(timeline, song.id, LyricSettings(),
                                    style, LyricDisplay(timeline)), null)
                            }
                        }
                        DisposableEffect(page) { onDispose { page.clear() } }
                        LyricTrackLayer(song, page, source, current.change, animated, Modifier.fillMaxSize()) { shown, leaving ->
                            // Keep the last verified frame even after the old observer closes.
                            val id = remember(shown) { checkNotNull(shown.loaded).offsetKey }
                            check(LocalPlayerActive.current != leaving)
                            if (leaving || ready) {
                                val area = Modifier.fillMaxSize().inactivePlayer(leaving)
                                Box((if (leaving) area else entrance(area))
                                    .onGloballyPositioned { children[layer to id] = it })
                            }
                        }
                        } else TrackLayer(song, current.change, animated, Modifier.fillMaxSize(),
                            capsule = layer == Layer.CAPSULE, label = layer.name) { shown ->
                            key(shown.id) {
                                Box(Modifier.fillMaxSize().onGloballyPositioned { children[layer to shown.id] = it }) {
                                    if (layer == Layer.TITLE && focused) PlayerSongLabel(current, shown,
                                        PlayerLayout(320f, 600f, 1f, false), onArtist = null,
                                        information = { details++ }, live = { state })
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun label(row: Int, node: SemanticsNode = (view as RootForTest).semanticsOwner.rootSemanticsNode): SemanticsNode? {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == rows[row].title } == true) return node
        return node.children.firstNotNullOfOrNull { label(row, it) }
    }

    private fun ActivityScenario<MainActivity>.await(message: String, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 4_000
        do {
            var done = false
            onActivity { done = check() }
            if (done) return
            SystemClock.sleep(10)
        } while (SystemClock.elapsedRealtime() < end)
        fail(message)
    }

    private fun moved(layer: Layer, row: Int) = travel[layer to rows[row].id].orEmpty()

    @Test fun fixedDistancesDelayedLyricsAndRepeatedRecordingKeepTheRightControls() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent { Scene() }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.await("Initial controls") {
                    Layer.entries.all { moved(it, 0).isNotEmpty() } && label(0) != null
                }
                lateinit var stale: () -> Boolean
                scenario.onActivity {
                    stale = checkNotNull(label(0)?.config?.getOrNull(SemanticsActions.OnClick)?.action)
                    assertTrue(stale())
                    assertEquals(1, details)
                    travel.clear()
                    ready = false
                    index = 1
                }
                scenario.await("A visual handoff must expose only the new title") {
                    label(1) != null && label(0) == null && x(Layer.COVER, 0) == null &&
                        x(Layer.COVER, 1)?.let { abs(it) < .01f } == true
                }
                scenario.onActivity {
                    stale()
                    assertEquals(1, details)
                    assertNull(x(Layer.WORDS, 1))
                    assertNull(x(Layer.WORDS, 0))
                assertTrue("No inert lyric exit " + moved(Layer.WORDS, 0),
                    moved(Layer.WORDS, 0).any { it < -1f })
                for (layer in listOf(Layer.COVER, Layer.TITLE, Layer.CAPSULE)) {
                        val limit = if (layer == Layer.CAPSULE) 12f else 20f
                        val incoming = moved(layer, 1)
                        val outgoing = moved(layer, 0)
                        assertTrue("incoming $layer $incoming", incoming.any { it > 1f } &&
                            incoming.all { it >= -.75f && it <= limit + .75f })
                        assertTrue("outgoing $layer $outgoing", outgoing.any { it < -1f } &&
                            outgoing.all { it >= -limit - .75f && it <= .75f })
                    }
                    ready = true
                }
                scenario.await("Verified lyrics must move after the other layers have settled") {
                    moved(Layer.WORDS, 1).any { it > 1f } && x(Layer.WORDS, 1)?.let { abs(it) < .01f } == true
                }
                scenario.onActivity { ready = false }
                scenario.await("Old display withdrawn for verification") { x(Layer.WORDS, 1) == null }
                scenario.onActivity { travel.clear(); ready = true }
                scenario.await("Same lyrics verified again") { moved(Layer.WORDS, 1).isNotEmpty() }
                scenario.onActivity {
                    assertTrue(moved(Layer.WORDS, 1).all { abs(it) < .01f })
                    index = 2
                }
                scenario.await("Duplicate row updates the title without replaying the entrance") {
                    label(2) != null && Layer.entries.all { moved(it, 2).isNotEmpty() }
                }
                scenario.onActivity {
                    Layer.entries.forEach { assertTrue(moved(it, 2).all { x -> abs(x) < .01f }) }
                    animated = false
                    index = 0
                    travel.clear()
                }
                scenario.await("Motion disabled") { Layer.entries.all { moved(it, 0).isNotEmpty() } }
                scenario.onActivity {
                    Layer.entries.forEach { assertTrue(moved(it, 0).all { x -> abs(x) < .01f }) }
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }
}
