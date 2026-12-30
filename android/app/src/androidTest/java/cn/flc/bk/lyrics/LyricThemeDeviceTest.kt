package cn.flc.bk.lyrics

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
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
import cn.flc.bk.AppPalette
import cn.flc.bk.MainActivity
import cn.flc.bk.palette
import cn.flc.bk.parseTheme
import cn.flc.bk.player.ControlStrip
import cn.flc.bk.player.ControlVisibility
import cn.flc.bk.player.FailedCapsule
import cn.flc.bk.player.ModeButton
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.PlayerArtwork
import cn.flc.bk.player.PlayerBackdrop
import cn.flc.bk.player.PlayerBackground
import cn.flc.bk.player.PlayerFavorite
import cn.flc.bk.player.PlayerLayout
import cn.flc.bk.player.PlayerSurface
import cn.flc.bk.player.Track
import cn.flc.bk.player.rememberPlayerScene
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Render only synthetic rows in memory. No document picker, preferences, account or media source. */
@RunWith(AndroidJUnit4::class)
class LyricThemeDeviceTest {
    @Test fun importedRolesReachThePlayerAndReducedMotionKeepsTheWholeRowHighlighted() {
        val theme = parseTheme("""{"format":"betterkugou-theme","schemaVersion":1,"version":"1.0.0",
            "id":"sample-ink","name":"色样","base":"dark","tokens":{
            "--color-primary":"#73bcff","--lyric-accent":"#ffce56","--lyric-pending":"#c6e6ff",
            "--lyric-line":"rgba(245,233,255,0.82)","--lyric-translation":"#8af9ce",
            "--transition-base":"540ms ease-in-out"}}""").palette
        val colors = checkNotNull(theme.lyricInk())
        val sample = LoadedLyrics(LyricTimeline(listOf(
            LyricLine(0, "方块圆形", words = listOf(LyricWord(0, 2, 0, 1000), LyricWord(2, 4, 2000, 3000)),
                translation = "形状示例", krc = true),
            // Include enough straight strokes for fully covered pixels even at low
            // densities, where the regular-weight next row is scaled to 92%.
            LyricLine(4000, "矩形 方块 圆形 三角形")
        )), "test", LyricSettings(size = 20, spacing = 6, blurEnabled = false))
        var reduced by mutableStateOf(false)
        lateinit var view: View
        var bounds = Rect.Zero
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                AppPalette(theme, 1f) {
                    val art = remember { PlayerArtwork() }
                    val scene = rememberPlayerScene(PlayerBackground(strength = 0), art)
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        PlayerSurface(scene.colors, Modifier.size(260.dp, 290.dp)
                            .onGloballyPositioned { bounds = it.boundsInRoot() }) {
                            PlayerBackdrop(scene, Color.White, playing = false, reduced = true)
                            TimedLyrics(sample, 1500, {}, Modifier.fillMaxSize(),
                                reduceMotion = reduced, previewing = true, onInteraction = {})
                        }
                    }
                }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun verify(pending: Boolean) {
                    // In a seek preview the next row now retains the desktop 85% opacity.
                    // Compare composited pixels on this device's canvas. With reduced
                    // motion, keep checking the exact, undimmed theme color.
                    val next = if (pending) nextRowColor(colors) else colors.line
                    val deadline = SystemClock.uptimeMillis() + 4000
                    var counts = emptyList<Int>()
                    do {
                        scenario.onActivity {
                            if (!bounds.isEmpty) counts = sampleColors(view, bounds,
                                listOf(colors.accent, next, colors.translation, colors.pending))
                        }
                        if (counts.size == 4 && counts.take(3).all { it >= 4 } &&
                            (if (pending) counts.last() >= 4 else counts.last() == 0)) return
                        SystemClock.sleep(40)
                    } while (SystemClock.uptimeMillis() < deadline)
                    fail("Expected lyric pixels for accent, other, translation and pending=$pending, found $counts")
                }
                verify(ValueAnimator.areAnimatorsEnabled())
                scenario.onActivity { reduced = true }
                verify(false)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    @Test fun themedTransportIsScopedToThePlayerAndClearsWhenTheDefaultIsRestored() {
        val theme = parseTheme("""{"format":"betterkugou-theme","schemaVersion":1,"version":"1.0.0",
            "id":"control-example","name":"播放控件","base":"dark","tokens":{
            "--lyric-background":"#101624","--lyric-text":"#f9ec61","--lyric-text-muted":"#e0c7ff",
            "--lyric-control":"#96ebff","--lyric-track":"#94a1c5","--lyric-favorite":"#ff89b6"}}""").palette
        val colors = checkNotNull(theme.controlInk())
        val samples = listOf(colors.background, colors.progress, colors.track, colors.control, colors.favorite)
        assertEquals(samples.size, samples.distinct().size)
        val song = Track("fixture", "色样")
        val state = PlaybackState(listOf(song), currentIndex = 0, durationMs = 90_000)
        var restored by mutableStateOf(false)
        var liked by mutableStateOf(true)
        lateinit var view: View
        var player = Rect.Zero
        var heart = Rect.Zero
        var ordinary = Rect.Zero
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                view = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val scale = minOf(constraints.maxWidth / 348f, constraints.maxHeight / 350f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1f)) {
                        AppPalette(if (restored) palette(true) else theme, 1f) {
                            val scene = rememberPlayerScene(PlayerBackground(strength = 0), remember { PlayerArtwork() })
                            Column {
                                PlayerSurface(scene.colors, Modifier.size(340.dp, 180.dp)
                                    .onGloballyPositioned { player = it.boundsInRoot() }) {
                                    PlayerBackdrop(scene, Color.White, playing = false, reduced = true)
                                    Column {
                                        Box(Modifier.onGloballyPositioned { heart = it.boundsInRoot() }) {
                                            PlayerFavorite(liked, false, scene.controls) {}
                                        }
                                        ControlStrip(state, 38_000, {}, {}, remember { ControlVisibility() },
                                            hidden = false, layout = PlayerLayout(360f, 600f, 1f, false),
                                            animated = false, queueVisible = false, seek = {}, ink = scene.controls)
                                    }
                                }
                                Column(Modifier.size(340.dp, 150.dp).onGloballyPositioned { ordinary = it.boundsInRoot() }) {
                                    ModeButton(state)
                                    FailedCapsule(song, {}, {})
                                }
                            }
                        }
                    }
                }
            }
        }
        // The heart is the first focusable button in this host. Do not capture an inherited
        // keyboard focus state layer over the icon when this test runs first or after key input.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun verify(favorite: Boolean, themed: Boolean) {
                    val end = SystemClock.uptimeMillis() + 4_000L
                    var full = emptyList<Int>()
                    var other = emptyList<Int>()
                    var button = emptyList<Int>()
                    do {
                        scenario.onActivity {
                            if (!player.isEmpty && !ordinary.isEmpty && !heart.isEmpty && view.hasWindowFocus()) {
                                full = sampleColors(view, player, samples)
                                other = sampleColors(view, ordinary, samples)
                                button = sampleColors(view, heart, samples)
                            }
                        }
                        val buttonMatches = button.isNotEmpty() && when {
                            !themed -> button.all { it == 0 }
                            favorite -> button.last() >= 4
                            else -> button[3] >= 4 && button.last() == 0
                        }
                        if (buttonMatches && full.size == samples.size && other.all { it == 0 } && full.indices.all {
                            if (themed && (favorite || it != samples.lastIndex)) full[it] >= 4 else full[it] == 0
                        }) return
                        SystemClock.sleep(40)
                    } while (SystemClock.uptimeMillis() < end)
                    var common = ""
                    scenario.onActivity {
                        if (!heart.isEmpty) sampleColors(view, heart, emptyList()) { pixels ->
                            common = pixels.asSequence().groupingBy { it }.eachCount().entries
                                .sortedByDescending { it.value }.take(6).joinToString { "${it.key.toUInt().toString(16)} x${it.value}" }
                        }
                    }
                    fail("Unexpected player colors for favorite=$favorite theme=$themed, full=$full outside=$other " +
                        "heart=$heart matches=$button most frequent=$common expected=${samples.map { it.toArgb().toUInt().toString(16) }}")
                }
                verify(favorite = true, themed = true)
                scenario.onActivity { liked = false }
                verify(favorite = false, themed = true)
                scenario.onActivity { restored = true }
                verify(favorite = false, themed = false)
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
        }
    }

    private fun nextRowColor(colors: LyricInk): Color {
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(pixel)
            canvas.drawColor(colors.background.toArgb())
            canvas.saveLayerAlpha(null, (255 * .85f).toInt())
            canvas.drawColor(colors.line.toArgb())
            canvas.restore()
            Color(pixel.getPixel(0, 0))
        } finally {
            pixel.recycle()
        }
    }

    /** Read only the isolated composable. Do not capture or store the device screen. */
    private fun sampleColors(view: View, bounds: Rect, colors: List<Color>, inspect: ((IntArray) -> Unit)? = null): List<Int> {
        val bitmap = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left, -bounds.top)
            view.draw(canvas)
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            inspect?.invoke(pixels)
            colors.map { color ->
                val argb = color.toArgb()
                pixels.count { it == argb }
            }
        } finally {
            bitmap.recycle()
        }
    }
}
