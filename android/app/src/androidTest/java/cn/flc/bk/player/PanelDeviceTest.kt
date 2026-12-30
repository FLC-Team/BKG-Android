package cn.flc.bk.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.sheetBackground
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** Isolate the actual overlay and AndroidX back dispatcher. No player, catalogue or file input. */
@RunWith(AndroidJUnit4::class)
class PanelDeviceTest {
    private fun withHost(
        content: @Composable () -> Unit,
        run: (ActivityScenario<MainActivity>) -> Unit
    ) {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) {
                activity.setContent { MaterialTheme { content() } }
            }
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use(run)
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }

    private fun ActivityScenario<MainActivity>.await(label: String, ready: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 5_000
        do {
            var done = false
            onActivity { done = ready() }
            if (done) return
            SystemClock.sleep(24)
        } while (SystemClock.elapsedRealtime() < until)
        fail(label)
    }

    @Test fun reversingSystemBackSettlesAndOnlyACommitClosesTheTopLayer() {
        val panel = PanelMotion(true)
        var visible by mutableStateOf(true)
        var searching by mutableStateOf(true)
        var readyForBack = false
        val actions = mutableListOf<String>()
        fun event(progress: Float) = BackEventCompat(12f, 40f, progress, BackEventCompat.EDGE_LEFT)
        withHost({
            BackHandler { actions.add("page") }
            PanelBackHandler(visible && !searching, panel) {
                actions.add("panel")
                visible = false
            }
            BackHandler(enabled = searching) {
                actions.add("search")
                searching = false
            }
            LaunchedEffect(searching) {
                if (!searching) withFrameNanos { readyForBack = true }
            }
            LaunchedEffect(visible, panel.revision) {
                panel.settle(visible, motion = false, enterMs = 300, exitMs = 225)
            }
        }) { scenario ->
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            scenario.await("search must close before the panel") { !searching && visible && readyForBack }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                it.onBackPressedDispatcher.dispatchOnBackStarted(event(0f))
                it.onBackPressedDispatcher.dispatchOnBackProgressed(event(.63f))
            }
            scenario.await("preview did not follow back progress") { abs(panel.progress - .37f) < .001f }
            scenario.onActivity { it.onBackPressedDispatcher.dispatchOnBackProgressed(event(.2f)) }
            scenario.await("gesture failed to reverse in place") { abs(panel.progress - .8f) < .001f }
            scenario.onActivity { it.onBackPressedDispatcher.dispatchOnBackCancelled() }
            scenario.await("cancel did not settle") { panel.progress == 1f }
            scenario.onActivity {
                assertEquals(listOf("search"), actions)
                it.onBackPressedDispatcher.dispatchOnBackStarted(event(0f))
                it.onBackPressedDispatcher.dispatchOnBackProgressed(event(.75f))
                it.onBackPressedDispatcher.onBackPressed()
            }
            scenario.await("commit did not dismiss") { !visible && panel.progress == 0f }
            scenario.onActivity {
                assertEquals(listOf("search", "panel"), actions)
                it.onBackPressedDispatcher.onBackPressed()
                assertEquals(listOf("search", "panel", "page"), actions)
            }
        }
    }

    @Test fun exchangingColumnsKeepsTheLyricSessionAndControlsMounted() {
        var swapped by mutableStateOf(false)
        val mounts = IntArray(2)
        val releases = IntArray(2)
        val positions = FloatArray(2) { Float.NaN }
        withHost({
            @Composable fun Pane(modifier: Modifier, index: Int) {
                DisposableEffect(Unit) {
                    mounts[index]++
                    onDispose { releases[index]++ }
                }
                Box(modifier.onGloballyPositioned { positions[index] = it.positionInRoot().x })
            }
            DualPlayerPanes(Modifier.fillMaxSize(), swapped, { Pane(it, 0) }, { Pane(it, 1) })
        }) { scenario ->
            scenario.await("controls must start on the left") { positions[0] < positions[1] }
            repeat(4) { step ->
                scenario.onActivity { swapped = !swapped }
                scenario.await("panes did not exchange") {
                    if (step % 2 == 0) positions[1] < positions[0] else positions[0] < positions[1]
                }
                scenario.onActivity {
                    assertArrayEquals(intArrayOf(1, 1), mounts)
                    assertArrayEquals(intArrayOf(0, 0), releases)
                }
            }
        }
    }

    /** Hold the finger stationary after the sheet has moved under it. The release is in
     * the same screen position as the last move, but its local position has changed.
     */
    @Test fun releasingAfterAFrameOfRealTranslationStillClosesTheDrawer() {
        var visible by mutableStateOf(false)
        var ready = false
        var animated = false
        var child: LayoutCoordinates? = null
        var scale = 1f
        lateinit var view: View
        withHost({
            view = LocalView.current
            scale = LocalDensity.current.density
            val focused = LocalWindowInfo.current.isWindowFocused
            SideEffect { ready = focused }
            Box(Modifier.fillMaxSize()) {
                QueueOverlay(visible, side = false, 500.dp, lowPower = false, close = { visible = false }) { area ->
                    val allowed = LocalPlayerMotion.current
                    SideEffect { animated = allowed }
                    DisposableEffect(Unit) { onDispose { child = null } }
                    Box(area.onGloballyPositioned { child = it })
                }
            }
        }) { scenario ->
            scenario.await("window is not in front") { ready }
            scenario.onActivity { visible = true }
            scenario.await("queue did not enter") {
                child?.let { it.isAttached && abs(it.positionInRoot().y - (view.height * .14f + scale * 24)) < 2 } == true
            }
            val start = SystemClock.uptimeMillis()
            var top = 0f
            fun send(action: Int, delta: Int) {
                val e = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                    view.width * .5f, top + (delta - 12) * scale, 0)
                e.source = InputDevice.SOURCE_TOUCHSCREEN
                try { view.dispatchTouchEvent(e) } finally { e.recycle() }
            }
            scenario.onActivity {
                top = checkNotNull(child).positionInRoot().y
                send(MotionEvent.ACTION_DOWN, 0)
                send(MotionEvent.ACTION_MOVE, 90)
            }
            scenario.await("drag did not follow the finger") {
                !animated || abs(checkNotNull(child).positionInRoot().y - top - 90 * scale) < 2
            }
            scenario.onActivity {
                assertTrue(visible)
                send(MotionEvent.ACTION_UP, 90)
                assertFalse(visible)
            }
            scenario.await("drawer should unmount") { child == null }
        }
    }

    @Test fun floatingAndFixedQueuesMatchTheActionSheetGradientInBothThemes() {
        var dark by mutableStateOf(false)
        var applied: Boolean? = null
        lateinit var view: View
        var panel: LayoutCoordinates? = null
        withHost({
            view = LocalView.current
            val night = dark
            MaterialTheme(colorScheme = if (night) darkColorScheme() else lightColorScheme()) {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    val slot = Modifier.size(96.dp, 180.dp)
                    Row(Modifier.background(Color.Black)) {
                        Box(slot.sheetBackground())
                        Box(slot) {
                            QueueOverlay(true, side = night, height = 180.dp, lowPower = true, close = {}) { area ->
                                Box(area.onGloballyPositioned { panel = it })
                            }
                        }
                        FixedQueue(if (night) QueuePlacement.Fold else QueuePlacement.Pinned, true, slot) { Box(it) }
                    }
                    SideEffect { applied = night }
                }
            }
        }) { scenario ->
            for (night in listOf(false, true)) {
                scenario.onActivity { dark = night }
                scenario.await("Queue background not positioned") {
                    applied == night && panel?.takeIf { it.isAttached }?.positionInRoot() == Offset(96f, 0f)
                }
                scenario.onActivity {
                    val image = Bitmap.createBitmap(288, 180, Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(Canvas(image))
                        assertNotEquals(image.getPixel(48, 16), image.getPixel(48, 164))
                        for (y in listOf(16, 90, 164)) {
                            val reference = image.getPixel(48, y)
                            assertEquals(reference, image.getPixel(144, y))
                            assertEquals(reference, image.getPixel(240, y))
                        }
                    } finally { image.recycle() }
                }
            }
        }
    }

    @Test fun queueGripCancelsShortAndInterruptedDragsAndUsesOnlyItsOwnAxis() {
        var visible by mutableStateOf(true)
        var side by mutableStateOf(false)
        var dismissals = 0
        var coordinates: LayoutCoordinates? = null
        var scale = 1f
        lateinit var view: View
        withHost({
            view = LocalView.current
            scale = LocalDensity.current.density
            Box(Modifier.fillMaxSize()) {
                QueueOverlay(visible, side, 500.dp, lowPower = true, close = {
                    dismissals++
                    visible = false
                }) { area ->
                    DisposableEffect(Unit) { onDispose { coordinates = null } }
                    Box(area.onGloballyPositioned { coordinates = it })
                }
            }
        }) { scenario ->
            fun swipe(dx: Int, dy: Int, cancel: Boolean = false) {
                val origin = checkNotNull(coordinates).positionInRoot()
                val initial = origin + Offset(54 * scale, -12 * scale)
                val start = SystemClock.uptimeMillis()
                fun send(action: Int, x: Int, y: Int) {
                    val e = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                        initial.x + x * scale, initial.y + y * scale, 0)
                    e.source = InputDevice.SOURCE_TOUCHSCREEN
                    try { view.dispatchTouchEvent(e) } finally { e.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, 0, 0)
                send(MotionEvent.ACTION_MOVE, dx, dy)
                send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, dx, dy)
            }
            for (horizontal in listOf(false, true)) {
                scenario.onActivity { side = horizontal; visible = true }
                scenario.await("queue not positioned") {
                    coordinates?.takeIf { it.isAttached }?.let { it.positionInRoot().y < view.height / 2f } == true
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val before = dismissals
                    swipe(10, 10)
                    swipe(if (horizontal) 0 else 90, if (horizontal) 90 else 0)
                    swipe(if (horizontal) 90 else 0, if (horizontal) 0 else 90, cancel = true)
                    assertEquals(before, dismissals)
                    swipe(if (horizontal) 90 else 0, if (horizontal) 0 else 90)
                    assertEquals(before + 1, dismissals)
                }
                scenario.await("closed queue remained mounted") { coordinates == null }
            }
        }
    }
}
