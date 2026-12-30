package cn.flc.bk.player

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.DesktopStyle
import cn.flc.bk.LocalDesktopStyle
import cn.flc.bk.MainActivity
import cn.flc.bk.PlayerCoverData
import cn.flc.bk.motionDuration
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Only the synthetic album square is sampled, with no real recording or image requests. */
@RunWith(AndroidJUnit4::class)
class InkCoverDeviceTest {
    private fun solid(color: Int): PlayerCoverData {
        val source = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        return try {
            source.eraseColor(color)
            val bytes = ByteArrayOutputStream()
            assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            PlayerCoverData(bytes.toByteArray())
        } finally {
            source.recycle()
        }
    }

    @Test fun newPixelsBloomOverPreviousImageAndRapidChangesSettleOnLatestCover() {
        val red = solid(Color.RED)
        val blue = solid(Color.BLUE)
        val green = solid(Color.GREEN)
        var track by mutableStateOf(Track("red", "甲"))
        var data by mutableStateOf(red)
        var lowPower by mutableStateOf(false)
        var style by mutableStateOf(DesktopStyle())
        var capsule by mutableStateOf(false)
        var peeking by mutableStateOf(false)
        var leaving by mutableStateOf(false)
        var slot: CapsuleArtwork? = null
        var motion = false
        var duration = 0
        val bounds = Rect()
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                MaterialTheme {
                    motion = !lowMemoryPlayer() && ValueAnimator.areAnimatorsEnabled()
                    CompositionLocalProvider(LocalDesktopStyle provides style) {
                        PlayerStage(Modifier.size(144.dp), expanded = false, lowPower = lowPower) {
                            slot = LocalCapsuleArtwork.current
                            val animate = LocalPlayerMotion.current
                            duration = if (animate) motionDuration(600) else 0
                            if (capsule) InkCover(track, red, animate, Modifier.size(42.dp), capsule = true)
                            key(peeking) {
                                CompositionLocalProvider(LocalPlayerActive provides !leaving) {
                                    InkCover(track, data, animate, Modifier.size(144.dp).onGloballyPositioned {
                                        val area = it.boundsInWindow()
                                        bounds.set(area.left.toInt(), area.top.toInt(), area.right.toInt(), area.bottom.toInt())
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(32 * 32)
        val main = Handler(Looper.getMainLooper())
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var window: Window
                scenario.onActivity { window = it.window }
                // ActivityScenario.onActivity waits for idle, which skips the intermediate
                // frames on a busy device. Keep sampling and retargeting on the UI queue.
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                fun update(action: Runnable) = instrumentation.runOnMainSync(action)
                fun await(label: String, matches: () -> Boolean) {
                    val start = SystemClock.elapsedRealtime()
                    val until = start + 6_000
                    val samples = mutableListOf<String>()
                    do {
                        val copied = CountDownLatch(1)
                        var success = false
                        main.post {
                            if (bounds.isEmpty) copied.countDown()
                            else PixelCopy.request(window, Rect(bounds), bitmap, { status ->
                                success = status == PixelCopy.SUCCESS
                                copied.countDown()
                            }, main)
                        }
                        assertTrue(copied.await(2, TimeUnit.SECONDS))
                        if (success) {
                            bitmap.getPixels(pixels, 0, 32, 0, 0, 32, 32)
                            if (matches()) return
                            val elapsed = SystemClock.elapsedRealtime() - start
                            if (samples.size < 18) {
                                val redCount = pixels.count { Color.red(it) > 245 && Color.blue(it) < 10 }
                                val blueCount = pixels.count { Color.blue(it) > 245 && Color.red(it) < 10 }
                                samples.add("$elapsed:$redCount/$blueCount " +
                                    "${pixels[528].toUInt().toString(16)} ${pixels[66].toUInt().toString(16)}")
                            }
                        }
                        SystemClock.sleep(12)
                    } while (SystemClock.elapsedRealtime() < until)
                    fail("$label, area=$bounds, duration=$duration, elapsed:red/blue center edge $samples")
                }
                await("Initial image") { pixels.count { it == Color.RED } > 940 }
                update { track = Track("blue", "乙"); data = PlayerCoverData(loading = true) }
                SystemClock.sleep(260)
                if (motion) await("Base while loading") { pixels.count { it == Color.RED } > 940 }
                update { leaving = true; data = blue }
                if (motion) await("Expected separate dry and flooded regions") {
                    pixels.count { it == Color.RED } > 30 && pixels.count { it == Color.BLUE } > 30
                }
                update { leaving = false; track = Track("green", "丙"); data = green }
                await("Latest image") { pixels.count { it == Color.GREEN } > 940 }
                update { lowPower = true; track = Track("red", "甲"); data = red }
                await("Static cover") { pixels.count { it == Color.RED } > 940 }
                update { track = Track("pending", "待定"); data = PlayerCoverData(loading = true) }
                await("Low power bypasses the old frame") { pixels.none { it == Color.RED } }
                update { lowPower = false; style = DesktopStyle(transitionMs = 0); data = blue }
                await("Theme disabled motion") { pixels.count { it == Color.BLUE } > 940 }
                update { track = Track("empty", "丁"); data = PlayerCoverData(loading = true) }
                await("Zero duration bypasses the old frame") { pixels.none { it == Color.BLUE } }
                update { style = DesktopStyle(); data = red }
                await("Cover before failed read") { pixels.count { it == Color.RED } > 940 }
                update { track = Track("empty", "丁"); data = PlayerCoverData() }
                await("Missing artwork retires stale cover") { pixels.none { it == Color.RED } }
                update {
                    track = Track("red", "甲")
                    data = PlayerCoverData(loading = true)
                    peeking = true
                    capsule = true
                }
                await("Opening borrows the thumbnail") { pixels.count { it == Color.RED } > 940 }
                scenario.moveToState(Lifecycle.State.CREATED)
                assertNull(checkNotNull(slot).current)
                scenario.moveToState(Lifecycle.State.RESUMED)
                await("Capsule restored") { pixels.count { it == Color.RED } > 940 }
                update { capsule = false }
                await("No thumbnail after capsule disposal") { pixels.none { it == Color.RED } }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            bitmap.recycle()
        }
    }
}
