package cn.flc.bk

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Both rectangles share a single lazy item. The second is already composed before
 * entering the viewport. At 2x density the requested offset must still be 30 px.
 */
@RunWith(AndroidJUnit4::class)
class ScrollRevealDeviceTest {
    @Test fun clippedCardEntersDuringScrollAndReducedMotionSettlesImmediately() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        var motion by mutableStateOf(true)
        var horizontal by mutableStateOf(false)
        var focused = false
        var origin: Offset? = null
        lateinit var view: View
        lateinit var position: LazyListState
        lateinit var scroll: (Float) -> Unit
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val listener = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.CREATED) activity.setContent {
                view = LocalView.current
                focused = LocalWindowInfo.current.isWindowFocused
                val list = rememberLazyListState()
                val rail = rememberLazyListState()
                position = if (horizontal) rail else list
                val scope = rememberCoroutineScope()
                scroll = { distance ->
                    scope.launch {
                        position.scroll {
                            scrollBy(distance)
                            repeat(3) { withFrameNanos {} }
                        }
                    }
                }
                CompositionLocalProvider(LocalDensity provides Density(2f), LocalWindowMotion provides motion) {
                    Box(Modifier.fillMaxSize()) {
                        RevealColumn(Modifier.size(60.dp).background(Color.Black)
                            .onGloballyPositioned { origin = it.positionInRoot() }, list, PaddingValues(0.dp)) {
                            item {
                                if (horizontal) {
                                    val viewport = rememberRevealViewport(rail)
                                    LazyRow(Modifier.size(60.dp), rail) {
                                        items(50) { index ->
                                            Box(Modifier.size(60.dp).scrollReveal(viewport)
                                                .background(if (index == 0) Color(0xff808080) else Color.White))
                                        }
                                    }
                                } else Column {
                                    Box(Modifier.size(60.dp, 20.dp).scrollReveal().background(Color.White))
                                    Spacer(Modifier.height(40.dp))
                                    Box(Modifier.size(60.dp, 20.dp).scrollReveal().background(Color.White))
                                }
                            }
                            items(1000) { Spacer(Modifier.height(20.dp)) }
                        }
                    }
                }
            }
        }
        val stripe = Bitmap.createBitmap(1, 120, Bitmap.Config.ARGB_8888)
        val runner = InstrumentationRegistry.getInstrumentation()
        fun await(label: String, timeout: Long = 4_000, check: (Int, Int) -> Boolean) {
            val stop = SystemClock.elapsedRealtime() + timeout
            var top = -1
            var intensity = 0
            do {
                var matched = false
                runner.runOnMainSync {
                    val start = origin ?: return@runOnMainSync
                    if (!focused) return@runOnMainSync
                    val canvas = Canvas(stripe)
                    canvas.translate(-start.x - 50f, -start.y)
                    view.draw(canvas)
                    top = (0 until stripe.height).firstOrNull { (stripe.getPixel(0, it) and 255) > 0 } ?: -1
                    intensity = if (top < 0) 0 else stripe.getPixel(0, minOf(top + 5, stripe.height - 1)) and 255
                    matched = check(top, intensity)
                }
                if (matched) return
                SystemClock.sleep(12)
            } while (SystemClock.elapsedRealtime() < stop)
            fail("$label focused=$focused top=$top intensity=$intensity")
        }
        monitor.addLifecycleCallback(listener)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                await("Static initial header") { y, ink -> y == 0 && ink == 255 }
                runner.runOnMainSync { scroll(100f) }
                await("Card rising by 30 physical pixels") { y, ink ->
                    ink in 20..210 && kotlin.math.abs(y - (20 + (1f - ink / 255f) * 30f)) < 2f
                }
                await("Fully visible card") { y, ink -> y == 20 && ink == 255 }
                runner.runOnMainSync { scroll(-100f) }
                await("Returning title") { y, ink -> y in 1..30 && ink in 1..225 }
                // Reverse while the first rectangle is still rising. Its visible part
                // and the returning second rectangle must both be opaque straight away.
                runner.runOnMainSync { scroll(12f) }
                await("Reversal settles before another fade can complete", 220) { y, ink ->
                    position.firstVisibleItemScrollOffset == 12 && y == 0 && ink == 255 &&
                        (stripe.getPixel(0, 108) and 255) == 255
                }
                assertEquals("No translated tail", 0, stripe.getPixel(0, 31) and 255)
                runner.runOnMainSync { scroll(88f) }
                await("Card after reversal") { y, ink -> y == 20 && ink == 255 }
                SystemClock.sleep(400)
                runner.runOnMainSync { scroll(-100f) }
                await("Later scroll can animate again") { y, ink -> y in 1..30 && ink in 1..225 }
                runner.runOnMainSync { motion = false }
                await("Reduced motion") { y, ink -> y == 0 && ink == 255 }
                runner.runOnMainSync { horizontal = true; motion = true }
                await("Initial horizontal item") { y, ink -> y == 0 && ink == 128 }
                runner.runOnMainSync { scroll(360f) }
                await("A fresh horizontal item inherits the fling", 220) { y, ink ->
                    position.firstVisibleItemIndex == 3 && y == 0 && ink == 255
                }
            }
        } finally {
            monitor.removeLifecycleCallback(listener)
            stripe.recycle()
        }
    }
}
