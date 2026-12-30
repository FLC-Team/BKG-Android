package cn.flc.bk.player

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import cn.flc.bk.PlayerCoverData
import cn.flc.bk.lyrics.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Compare both washes in the same window, with local pixels, the real expanding
 * cover, and a mid-song lyric list. Window timings are diagnostic, not panel FPS.
 */
@RunWith(AndroidJUnit4::class)
class CoverLyricsCadenceDeviceTest {
    private fun picture(color: Int): PlayerCoverData {
        val image = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        return try {
            image.eraseColor(color)
            val bytes = ByteArrayOutputStream()
            check(image.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            PlayerCoverData(bytes.toByteArray())
        } finally {
            image.recycle()
        }
    }

    private data class Sample(val time: Long, val intended: Long, val total: Long, val draw: Long, val dropped: Int)

    @Test fun compareMaskAndLyricPage() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        assumeTrue(Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 1f)
        val songs = listOf(Track("one", "样本甲"), Track("two", "样本乙"))
        val art = listOf(picture(0xff336699.toInt()), picture(0xffddaa55.toInt()))
        val lines = LyricTimeline(List(120) { LyricLine(2_000L * it, "歌词性能测量 第${it + 1}行") })
        val blur = InstrumentationRegistry.getArguments().getString("lyricBlur") != "off"
        val loaded = LoadedLyrics(lines, "synthetic", LyricSettings(size = 20, blurEnabled = blur))
        var track by mutableIntStateOf(0)
        var lyrics by mutableStateOf(false)
        var coverMounted = false
        var wordsMounted = false
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                        val width = minOf(maxWidth, 390.dp)
                        val height = minOf(maxHeight, 520.dp)
                        val side = minOf(width * .88f, height * .91f)
                        CoverLyricsTransition(lyrics, true, Modifier.size(width, height), { panel, wash ->
                            DisposableEffect(Unit) {
                                coverMounted = true
                                onDispose { coverMounted = false }
                            }
                            BoxWithConstraints(panel, contentAlignment = Alignment.Center) {
                                ExpandingCover(wash.coverSquare(side, constraints), songs[track], Color.Cyan, true) { cover ->
                                    Box(cover.background(Color.DarkGray)) {
                                        InkCover(songs[track], art[track], true, Modifier.fillMaxSize())
                                    }
                                }
                            }
                        }) { panel ->
                            DisposableEffect(Unit) {
                                wordsMounted = true
                                onDispose { wordsMounted = false }
                            }
                            TimedLyrics(loaded, 121_000, {}, panel, false, false, {})
                        }
                    }
                }
            }
        }
        val worker = HandlerThread("InkFrames").apply { start() }
        val frames = ConcurrentLinkedQueue<Sample>()
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, dropped ->
            frames.add(Sample(frame.getMetric(FrameMetrics.VSYNC_TIMESTAMP),
                frame.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP), frame.getMetric(FrameMetrics.TOTAL_DURATION),
                frame.getMetric(FrameMetrics.DRAW_DURATION), dropped))
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.window.addOnFrameMetricsAvailableListener(listener, Handler(worker.looper)) }
                SystemClock.sleep(1200)
                fun sample(name: String, change: () -> Unit) {
                    var start = 0L
                    scenario.onActivity {
                        check(it.hasWindowFocus())
                        start = System.nanoTime()
                        change()
                    }
                    // Keep cold shader compilation visible even if it exceeds the entire animation.
                    SystemClock.sleep(if (name == "lyrics0") 2600 else 1100)
                    scenario.onActivity {
                        assertTrue("Target page did not settle: $name", coverMounted != lyrics && wordsMounted == lyrics)
                    }
                    val batch = frames.filter { it.time >= start }
                    val gaps = batch.zipWithNext { a, b -> b.time - a.time }.sorted()
                    check(gaps.isNotEmpty()) { "No window timings for $name" }
                    val first = batch.first()
                    Log.i("BKInkFrames", "$name frames=${batch.size} missedReports=${batch.sumOf { it.dropped }} " +
                        "firstUs=${(first.intended + first.total - start) / 1000} p95GapUs=${gaps[(gaps.size - 1) * 95 / 100] / 1000} " +
                        "maxGapUs=${gaps.last() / 1000} totalUs=${batch.map { it.total }.average().toLong() / 1000} " +
                        "maxTotalUs=${batch.maxOf { it.total } / 1000} maxDrawUs=${batch.maxOf { it.draw } / 1000}")
                    frames.clear()
                }
                repeat(4) { pass ->
                    sample("lyrics$pass") { lyrics = true }
                    sample("cover$pass") { lyrics = false }
                    sample("track$pass") { track = 1 - track }
                }
                scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
            worker.quitSafely()
        }
    }
}
