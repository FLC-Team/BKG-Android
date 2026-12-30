package cn.flc.bk

import android.app.Instrumentation
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowManager
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise real Compose dialog windows with synthetic insets and folding features.
 * The square is a geometric placeholder, with no login, QR generation or service request.
 */
@RunWith(AndroidJUnit4::class)
class PaneDialogDeviceTest {
    @Test fun secureDialogMovesBetweenPanesAndResetsOnUnfold() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val ready = List(6) { CountDownLatch(1) }
        var phase by mutableIntStateOf(0)
        var dismissed = 0
        var codeVisible = false
        var presented: Window? = null
        var pane: DialogPane? = null
        val secure = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                activity.setContent {
                    val density = LocalDensity.current
                    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                        val current = phase
                        val w = constraints.maxWidth
                        val h = constraints.maxHeight
                        val width = minOf(w * 4 / 5, with(density) { 300.dp.roundToPx() })
                        val height = minOf(h * 4 / 5, with(density) { 216.dp.roundToPx() })
                        val viewport = IntRect(0, 0, w, h)
                        val target = when (current) {
                            1 -> DialogPane(viewport, IntRect(0, 0, width, h))
                            2 -> DialogPane(viewport, IntRect(w - width, 0, w, h))
                            4 -> DialogPane(viewport, IntRect(0, h - height, w, h))
                            5 -> DialogPane(viewport, IntRect(0, 0, w, height))
                            else -> null
                        }
                        val probe: @Composable () -> Unit = {
                            val view = LocalView.current
                            val window = (view.parent as DialogWindowProvider).window
                            DisposableEffect(view, current) {
                                // Read attributes only after the window manager and Compose have
                                // both applied this frame's placement and measured dimensions.
                                val observe = Runnable {
                                    presented = window
                                    pane = target
                                    ready[current].countDown()
                                }
                                view.post { view.postOnAnimation { view.post(observe) } }
                                onDispose { view.removeCallbacks(observe) }
                            }
                        }
                        CompositionLocalProvider(LocalDialogPane provides target) {
                            when (current) {
                                4 -> PaneDialog(
                                    onDismissRequest = { dismissed++ },
                                    properties = DialogProperties(dismissOnBackPress = false,
                                        dismissOnClickOutside = false, usePlatformDefaultWidth = false,
                                        securePolicy = SecureFlagPolicy.SecureOn)
                                ) {
                                    probe()
                                    Surface(Modifier.fillMaxSize()) { Text("合成列表") }
                                }
                                5 -> PaneLoginDialog(
                                    onDismissRequest = { dismissed++ },
                                    properties = secure,
                                    title = { Text("合成图") },
                                    text = {
                                        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                                            Box(Modifier.fillMaxWidth().aspectRatio(1f).background(Color.Black)
                                                .onGloballyPositioned {
                                                    val visible = it.boundsInWindow()
                                                    codeVisible = it.size.width > 0 && it.size.height == it.size.width &&
                                                        visible.width >= it.size.width - 1 && visible.height >= it.size.height - 1
                                                })
                                            Text("仅用于窗口尺寸检查")
                                        }
                                    },
                                    confirmButton = probe,
                                    dismissButton = { TextButton({ dismissed++ }) { Text("取消") } }
                                )
                                else -> PaneAlertDialog(
                                    onDismissRequest = { dismissed++ }, properties = secure,
                                    title = { Text("窗口位置") },
                                    text = { Text("测试正文", Modifier.fillMaxWidth()) },
                                    confirmButton = { probe(); TextButton({ dismissed++ }) { Text("关闭") } }
                                )
                            }
                        }
                    }
                }
            }
        }
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var initial: Window? = null
                var originalGravity = 0
                for (step in ready.indices) {
                    scenario.onActivity { phase = step }
                    assertTrue("Missing dialog at stage $step", ready[step].await(6, TimeUnit.SECONDS))
                    scenario.onActivity {
                        val dialog = checkNotNull(presented)
                        val attrs = dialog.attributes
                        assertTrue(attrs.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                        if (step == 0) {
                            initial = dialog
                            originalGravity = attrs.gravity
                        }
                        if (step <= 3) assertSame(initial, dialog)
                        val current = pane
                        val target = current?.dialogOffset() ?: IntOffset.Zero
                        assertEquals(if (current == null) originalGravity else Gravity.CENTER, attrs.gravity)
                        assertEquals(target, IntOffset(attrs.x, attrs.y))
                        if (current != null) {
                            assertTrue("width overflow", dialog.decorView.width in 1..current.area.width)
                            assertTrue("height overflow", dialog.decorView.height in 1..current.area.height)
                        }
                        if (step == 5) assertTrue("Square image was cropped", codeVisible)
                        if (step >= 4) {
                            (dialog.callback as OnBackPressedDispatcherOwner).onBackPressedDispatcher.onBackPressed()
                            assertEquals(if (step == 4) 0 else 1, dismissed)
                        }
                    }
                    if (step >= 4) {
                        instrumentation.waitForIdleSync()
                        var outside: IntOffset? = null
                        scenario.onActivity { activity ->
                            outside = outsidePoint(activity.window.decorView, checkNotNull(presented).decorView)
                        }
                        tap(instrumentation, checkNotNull(outside))
                        instrumentation.waitForIdleSync()
                        scenario.onActivity {
                            assertEquals("Outside touch at stage $step", if (step == 4) 0 else 2, dismissed)
                        }
                    }
                }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    /** Stay inside the hosted activity's visible display frame and away from gesture bars.
     * Steps 4 and 5 leave an unobstructed strip above or below the real floating window.
     */
    private fun outsidePoint(host: View, dialog: View): IntOffset {
        fun bounds(view: View): Rect {
            val origin = IntArray(2)
            view.getLocationOnScreen(origin)
            return Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
        }
        val frame = Rect()
        host.getWindowVisibleDisplayFrame(frame)
        assertTrue(frame.intersect(bounds(host)))
        val panel = bounds(dialog)
        val above = panel.top - frame.top
        val below = frame.bottom - panel.bottom
        val y = if (above > below) frame.top + above / 2 else frame.bottom - below / 2
        val point = IntOffset(frame.centerX(), y)
        val slop = ViewConfiguration.get(host.context).scaledWindowTouchSlop
        panel.inset(-slop, -slop)
        assertTrue("Target must be inside the application", frame.contains(point.x, point.y))
        assertFalse("Target must clear the dialog touch slop", panel.contains(point.x, point.y))
        return point
    }

    /** Send a complete touchscreen gesture through Android input dispatch on the test thread.
     * Calling Window.Callback directly skips window routing and local coordinate conversion.
     */
    private fun tap(instrumentation: Instrumentation, point: IntOffset) {
        val start = SystemClock.uptimeMillis()
        val finger = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
        val coords = MotionEvent.PointerCoords().apply {
            x = point.x.toFloat()
            y = point.y.toFloat()
            size = 1f
        }
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            coords.pressure = if (action == MotionEvent.ACTION_DOWN) 1f else 0f
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 1, arrayOf(finger),
                arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
    }
}
