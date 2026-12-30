package cn.flc.bk.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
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
import cn.flc.bk.GesturePreferences
import cn.flc.bk.LocalGesturePreferences
import cn.flc.bk.MainActivity
import cn.flc.bk.SwipeDistance
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolate the real gesture and shared-cover surfaces from all playback, storage and catalogue commands. */
@RunWith(AndroidJUnit4::class)
class PlayerMotionDeviceTest {
    /** Read actual layer coordinates, including translation outside the clipped viewport. */
    @Test fun songInfoTracksPixelsAcrossWidthsAndThresholdsAndSettlesFromRelease() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val tracks = listOf(Track("a", "甲"), Track("b", "乙"), Track("c", "丙"))
        var state by mutableStateOf(PlaybackState(tracks, currentIndex = 1))
        var wide by mutableStateOf(false)
        var frame = Rect.Zero
        lateinit var view: View
        lateinit var label: LayoutCoordinates
        lateinit var swipe: NeighbourSwipe
        var commands = 0
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                val distance = if (wide) SwipeDistance.Short else SwipeDistance.Long
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f),
                    LocalGesturePreferences provides GesturePreferences(distance = distance)) {
                    val shown = state
                    val song = checkNotNull(shown.pending ?: shown.current)
                    val gesture = rememberNeighbourSwipe(shown)
                    SideEffect { swipe = gesture }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Box(Modifier.width(if (wide) 312.dp else 172.dp)
                            .onGloballyPositioned { frame = it.boundsInRoot() }
                            .playerSwipe(shown.current?.id, shown.currentIndex, shown.pending?.id,
                                previous = { commands++ }, next = {
                                    commands++
                                    state = shown.copy(pending = tracks[2])
                                }, neighbour = gesture)) {
                            SwipeSongInfo(gesture, true, gesture.arriving(song)) {
                                Box(Modifier.fillMaxWidth().height(56.dp).onGloballyPositioned { label = it })
                            }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun waitFor(message: String, condition: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 4000
                    do {
                        var ok = false
                        scenario.onActivity { ok = !frame.isEmpty && view.hasWindowFocus() && condition() }
                        if (ok) return
                        SystemClock.sleep(16)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(message)
                }
                fun x() = label.localToRoot(Offset.Zero).x - frame.left
                lateinit var held: Drag
                for (width in listOf(172, 312)) {
                    scenario.onActivity { wide = width == 312 }
                    waitFor("Info area not measured") { frame.width == width.toFloat() }
                    for (delta in listOf(74f, -74f)) {
                        scenario.onActivity { held = Drag(view, delta, 0f, frame.center.x, frame.center.y) }
                        waitFor("Expected $delta px displacement at width $width") {
                            kotlin.math.abs(x() - delta) < 1f && swipe.ready
                        }
                        scenario.onActivity { held.finish(MotionEvent.ACTION_CANCEL) }
                        waitFor("Cancelled swipe did not settle") { swipe.track == null && x() == 0f }
                    }
                }
                scenario.onActivity {
                    assertEquals(0, commands)
                    held = Drag(view, -74f, 0f, frame.center.x, frame.center.y)
                }
                waitFor("Drag did not reach release point") { x() == -74f }
                scenario.onActivity {
                    val released = swipe
                    held.finish()
                    assertEquals(1, commands)
                    assertEquals(-74f, released.offset(324f, incoming = false), .1f)
                    assertEquals(250f, released.offset(324f, incoming = true), .1f)
                }
                waitFor("Incoming label did not settle") { state.pending == tracks[2] && x() == 0f }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }

    @Test fun aFailedFirstSongNeedsAnExplicitRetryOrDismissEvenWithLargeText() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ready = CountDownLatch(1)
        val actions = mutableListOf<String>()
        lateinit var view: View
        lateinit var bounds: Rect
        var scale = 1f
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    view = LocalView.current
                    scale = LocalDensity.current.density
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1.6f),
                        LocalLayoutDirection provides LayoutDirection.Ltr) {
                        MaterialTheme {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Box(Modifier.width(300.dp).onGloballyPositioned {
                                    bounds = it.boundsInRoot()
                                    ready.countDown()
                                }) {
                                    FailedCapsule(Track("fixture", "合成标题".repeat(16)),
                                        { actions.add("retry") }, { actions.add("dismiss") })
                                }
                            }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue("Failure controls were not placed", ready.await(5, TimeUnit.SECONDS))
                fun tap(x: Float) {
                    scenario.onActivity { Drag(view, 0f, 0f, x, bounds.center.y).finish() }
                    instrumentation.waitForIdleSync()
                }
                tap(bounds.left + 52f * scale)
                assertTrue(actions.isEmpty())
                tap(bounds.right - 100f * scale)
                assertEquals(listOf("retry"), actions)
                tap(bounds.right - 44f * scale)
                assertEquals(listOf("retry", "dismiss"), actions)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    @Test fun firstProposalCannotPreviewOrDeferExpansionUntilConfirmation() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val first = Track("fixture-first", "第一项")
        val next = Track("fixture-next", "第二项")
        val pending = PlaybackState(pending = first, playWhenReady = true, loadStage = PlaybackLoadStage.RESOLVING)
        val confirmed = PlaybackState(listOf(first), 0, playbackTurn = 42)
        // Let ActivityScenario finish launching before starting the continuously
        // animated loading ring. Synchronize on the rendered controls below.
        var state by mutableStateOf<PlaybackState?>(null)
        var live: PlaybackState? = pending
        var rendered: PlaybackState? = null
        val actions = mutableListOf<String>()
        var preview = false
        var host: View? = null
        var bounds = Rect.Zero
        var scale = 1f
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                val shown = state ?: return@setContent
                val menu = remember(shown) {
                    PlayerMenu(PlayerMenuTarget(shown), true, null, { live }, {}, {}, null)
                }
                DisposableEffect(menu) { onDispose { menu.retire() } }
                MaterialTheme {
                    PlayerStage(Modifier.fillMaxSize(), false) {
                        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            scale = minOf(constraints.maxWidth / 392f, constraints.maxHeight / 320f)
                            CompositionLocalProvider(LocalPlayerMotion provides true,
                                LocalLayoutDirection provides LayoutDirection.Ltr,
                                LocalDensity provides Density(scale, 1f)) {
                                Box(Modifier.width(392.dp).onGloballyPositioned { bounds = it.boundsInRoot() }) {
                                    PlaybackCapsule(shown, { actions += "open" }, { actions += "queue" }, null, menu)
                                }
                            }
                        }
                        PlayerOverlay { SideEffect { preview = true } }
                    }
                }
                SideEffect { rendered = shown }
            }
        }
        fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun expand() = nodes().mapNotNull { it.config.getOrNull(SemanticsActions.OnClick) }
            .firstOrNull { it.label == "展开播放器" }?.action
        fun button(label: String) = nodes().firstOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }?.config?.getOrNull(SemanticsActions.OnClick)?.action
        fun cover(up: Boolean) = Drag(checkNotNull(host), 0f, if (up) -72f * scale else 0f,
            bounds.left + 44f * scale, bounds.center.y)
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                fun show(value: PlaybackState) {
                    instrumentation.runOnMainSync { live = value; state = value }
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var ready = false
                        instrumentation.runOnMainSync {
                            ready = rendered == value && host?.hasWindowFocus() == true &&
                                !bounds.isEmpty && button("播放队列") != null
                        }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail("Capsule missing for ${value.loadStage} turn=${value.playbackTurn}")
                }
                show(pending)
                lateinit var drag: Drag
                instrumentation.runOnMainSync {
                    assertNull(expand())
                    assertNotNull(button("暂停"))
                    assertTrue(checkNotNull(button("播放队列"))())
                    cover(false).finish()
                    drag = cover(true)
                }
                show(pending.copy(loadStage = PlaybackLoadStage.BUFFERING))
                instrumentation.runOnMainSync {
                    assertNull(expand())
                    assertFalse("The first source must not expose the full player", preview)
                    drag.finish()
                    assertEquals(listOf("queue"), actions)
                    drag = cover(false)
                }
                show(confirmed)
                instrumentation.runOnMainSync {
                    drag.finish()
                    assertEquals("No queued expansion on confirmation", listOf("queue"), actions)
                    val open = checkNotNull(expand())
                    live = pending
                    open()
                    live = confirmed.copy(playbackTurn = 43)
                    open()
                    assertEquals(listOf("queue"), actions)
                    live = confirmed
                    cover(false).finish()
                    assertEquals(listOf("queue", "open"), actions)
                }
                show(confirmed.copy(pending = next, loadStage = PlaybackLoadStage.RESOLVING))
                instrumentation.runOnMainSync {
                    assertNotNull(expand())
                    cover(true).finish()
                    assertEquals(listOf("queue", "open", "open"), actions)
                    state = null
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    @Test fun aHeldPreviewCanCancelAndReducedMotionStillDispatchesOnce() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ready = CountDownLatch(1)
        val preview = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val quietReady = CountDownLatch(1)
        val changed = CountDownLatch(1)
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val actions = mutableListOf<String>()
        var expanded by mutableStateOf(false)
        var quiet by mutableStateOf(false)
        var song by mutableStateOf(Track("fixture-a", "甲"))
        lateinit var view: View
        var step = 0f
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    view = LocalView.current
                    step = with(LocalDensity.current) { 80.dp.toPx() }
                    PlayerStage(Modifier.fillMaxSize(), expanded, lowPower = quiet) {
                        val reduced = !LocalPlayerMotion.current
                        val current = song
                        SideEffect {
                            if (quiet && reduced) quietReady.countDown()
                            if (current.id == "fixture-b") changed.countDown()
                        }
                        // Exercise direct manipulation even on test devices with system animator scale zero.
                        CompositionLocalProvider(LocalPlayerMotion provides (!quiet || !reduced)) {
                            Box(Modifier.fillMaxSize().playerSwipe(current.id, 0,
                                up = { actions.add("open"); expanded = true },
                                previous = { actions.add("previous") }, next = { actions.add("next") })
                                .clickable { actions.add("tap") }
                                .onGloballyPositioned { ready.countDown() }) {
                                Box(Modifier.align(Alignment.BottomStart).size(42.dp)
                                    .capsuleAnchor(current, true).background(Color.Blue))
                            }
                        }
                        PlayerOverlay {
                            val peeking = LocalPlayerPreview.current
                            val active = LocalPlayerActive.current
                            DisposableEffect(Unit) {
                                onDispose {
                                    if (quiet) closed.countDown() else cancelled.countDown()
                                }
                            }
                            Box(Modifier.fillMaxSize().playerSwipe(current.id, 0, horizontal = false,
                                previous = { actions.add("previous") }, next = { actions.add("next") },
                                down = { actions.add("close"); expanded = false })
                                .clickable { actions.add("lyrics") }
                                .drawWithContent {
                                    drawContent()
                                    if (peeking) preview.countDown()
                                    if (active) opened.countDown()
                                }) {
                                ExpandingCover(Modifier.align(Alignment.Center).size(128.dp), current,
                                    Color.Blue, true) {
                                    Box(it.background(Color.Blue))
                                }
                            }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(latch: CountDownLatch, description: String) {
                    assertTrue(description, latch.await(5, TimeUnit.SECONDS))
                    instrumentation.waitForIdleSync()
                }
                await(ready, "Capsule not placed")
                lateinit var drag: Drag
                scenario.onActivity { drag = Drag(view, 0f, -step) }
                await(preview, "No shared cover drawn during the held drag")
                scenario.onActivity {
                    assertTrue(actions.isEmpty())
                    drag.finish(MotionEvent.ACTION_CANCEL)
                }
                await(cancelled, "Cancelled preview did not unmount")
                scenario.onActivity {
                    assertTrue(actions.isEmpty())
                    quiet = true
                }
                await(quietReady, "Battery saver did not disable motion")
                scenario.onActivity {
                    Drag(view, -step, 0f).finish()
                    Drag(view, step, 0f).finish()
                    assertEquals(listOf("next", "previous"), actions)
                    drag = Drag(view, -step, 0f)
                    song = Track("fixture-b", "乙")
                }
                await(changed, "Replacement track was not observed")
                scenario.onActivity {
                    drag.finish()
                    assertEquals(listOf("next", "previous"), actions)
                    Drag(view, 0f, -step).finish()
                }
                await(opened, "Committed drag did not open the overlay")
                scenario.onActivity {
                    Drag(view, -step, 0f).finish()
                    Drag(view, step, 0f).finish()
                    assertEquals("Horizontal drags on the full cover must not skip or open lyrics",
                        listOf("next", "previous", "open"), actions)
                    Drag(view, 0f, step).finish()
                }
                await(closed, "Downward drag did not close the overlay")
                scenario.onActivity { assertEquals(listOf("next", "previous", "open", "close"), actions) }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    /** Keep down and move separate from release so assertions observe the held gesture. */
    private class Drag(
        private val view: View, private val dx: Float, private val dy: Float,
        private val x0: Float = view.width / 2f, private val y0: Float = view.height / 2f
    ) {
        private val start = SystemClock.uptimeMillis()

        init {
            send(MotionEvent.ACTION_DOWN, 0f, 0f)
            send(MotionEvent.ACTION_MOVE, dx, dy)
        }

        fun finish(action: Int = MotionEvent.ACTION_UP) = send(action, dx, dy)

        private fun send(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                x0 + x, y0 + y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { view.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }
}
