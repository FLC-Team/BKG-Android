package cn.flc.bk

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Sample actual touch feedback on black, with no playback or account access. */
@RunWith(AndroidJUnit4::class)
class ButtonRippleDeviceTest {
    @Test fun tapOriginsFadeClippingAndReducedMotion() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        val runner = InstrumentationRegistry.getInstrumentation()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        var motion by mutableStateOf(true)
        lateinit var host: View
        var icon = Rect.Zero
        var ordinary = Rect.Zero
        var row = Rect.Zero
        var count = 0
        var reduced = false
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalWindowMotion provides motion) {
                    MaterialTheme {
                        ButtonFeedback {
                            val allowed = LocalWindowMotion.current
                            SideEffect { reduced = !allowed }
                            Column(Modifier.padding(64.dp).background(Color.Black)) {
                                IconButton({ count++ }, Modifier.onGloballyPositioned { icon = it.boundsInRoot() }) {
                                    check(LocalMinimumInteractiveComponentSize.current == 48.dp)
                                }
                                androidx.compose.material3.IconButton({},
                                    Modifier.onGloballyPositioned { ordinary = it.boundsInRoot() }) {}
                                Box(Modifier.size(120.dp, 48.dp).onGloballyPositioned { row = it.boundsInRoot() }
                                    .clickable { count++ })
                            }
                        }
                    }
                }
            }
        }
        val sample = Bitmap.createBitmap(120, 48, Bitmap.Config.ARGB_8888)
        fun pixels(area: Rect): List<Int> {
            val canvas = Canvas(sample)
            canvas.translate(-area.left, -area.top)
            host.draw(canvas)
            return listOf(10 to 24, area.width.toInt() - 10 to 24, 5 to 5).map { (x, y) ->
                sample.getPixel(x, y) and 255
            }
        }
        fun tap(area: Rect) {
            val time = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action,
                    area.left + 10, area.top + 24, 0)
                try { host.dispatchTouchEvent(event) } finally { event.recycle() }
            }
        }
        fun await(label: String, ready: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 4000
            do {
                var done = false
                runner.runOnMainSync { done = ready() }
                if (done) return
                SystemClock.sleep(10)
            } while (SystemClock.uptimeMillis() < until)
            fail("$label icon=$icon ordinary=$ordinary row=$row clicks=$count")
        }
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                await("Laid out") { !row.isEmpty && !icon.isEmpty && !ordinary.isEmpty && host.hasWindowFocus() }
                assertEquals(ordinary.size, icon.size)
                assertEquals(48f, icon.width, 0f)
                for (target in listOf(icon, row)) {
                    runner.runOnMainSync { tap(target) }
                    await("First light at the touch") {
                        val (near, far) = pixels(target)
                        near > 15 && far == 0
                    }
                    await("Expanded wave, clipped at icon corners") {
                        val (_, far, corner) = pixels(target)
                        far > 5 && (target != icon || corner == 0)
                    }
                    await("After fade") { pixels(target).all { it == 0 } }
                }
                assertEquals(2, count)
                runner.runOnMainSync { motion = false }
                await("Reduced motion") { reduced }
                runner.runOnMainSync { tap(icon) }
                SystemClock.sleep(120)
                var resting = emptyList<Int>()
                runner.runOnMainSync { resting = pixels(icon) }
                assertEquals(3, count)
                assertTrue(resting.toString(), resting.all { it == 0 })
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
            sample.recycle()
        }
    }
}
