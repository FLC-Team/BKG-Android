package cn.flc.bk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated Compose surface with a synthetic bitmap. No real image, picker or preference writes. */
@RunWith(AndroidJUnit4::class)
class ThemeBackgroundDeviceTest {
    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text

    @Test fun manualAndThemeOpacityAffectRealPixelsAndResetRequiresExplicitOptInToClear() {
        val bitmap = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val sample = bitmap.asImageBitmap()
        val candidate = requireNotNull(runBlocking { sample.backgroundTheme() })
        assertTrue(candidate.generated && candidate.palette.dark)
        assertFalse(bitmap.isRecycled)
        fun theme(value: Double) = parseTheme(exportTheme(palette(false).copy(wallpaperOpacity = value)))
        var choice by mutableStateOf(AppearanceChoice().applying(theme(.75)))
        var draft by mutableStateOf(BackgroundChoice("content://fixture/synthetic", componentOpacity = 64))
        var step by mutableStateOf(0)
        var clear by mutableStateOf(false)
        var host: View? = null
        var bounds = Rect.Zero
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                val colors = choice.resolved(false)
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val fitted = Density(minOf(constraints.maxWidth / 280f, constraints.maxHeight / 600f), 1.4f)
                    CompositionLocalProvider(LocalDensity provides fitted) {
                        AppPalette(colors, draft.componentOpacity / 100f) {
                            when (step) {
                                0 -> Column(Modifier.width(280.dp)) {
                                    Box(Modifier.size(48.dp).background(colors["background"])
                                        .onGloballyPositioned { bounds = it.boundsInRoot() }) {
                                        BackgroundImage(draft, sample, colors, false)
                                    }
                                    BackgroundEffects(draft, false) { draft = it }
                                }
                                1 -> Box(Modifier.size(280.dp, 260.dp)) {
                                    ThemePreviewContent(colors, candidate, replacing = true, message = null,
                                        picture = BackgroundPreview(draft, sample))
                                }
                                else -> Column(Modifier.width(280.dp)) {
                                    ResetAppearanceContent(true, true, clear) { clear = it }
                                }
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.all().orEmpty()
        fun has(text: String) = nodes().any { it.text()?.contains(text) == true }
        fun press(text: String) {
            val button = nodes().single {
                it.text()?.contains(text) == true && it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertTrue(button.config[SemanticsActions.OnClick].action?.invoke() == true)
        }
        // Only paint the center pixel of our own isolated composable.
        fun red(): Int {
            if (bounds.isEmpty) return -1
            val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            return try {
                val canvas = Canvas(pixel)
                canvas.translate(-bounds.center.x, -bounds.center.y)
                checkNotNull(host).draw(canvas)
                Color.red(pixel.getPixel(0, 0))
            } finally {
                pixel.recycle()
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        instrumentation.waitForIdleSync()
        monitor.addLifecycleCallback(callback)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(label: String, condition: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 5000
                    do {
                        var ready = false
                        scenario.onActivity { ready = condition() }
                        if (ready) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(label)
                }
                // Light base red=245. With the veil, the black bitmap receives at most 24%.
                await("75% theme missing") { has("当前跟随主题") && abs(red() - 201) <= 2 }
                scenario.onActivity {
                    val slider = nodes().single {
                        it.config.getOrNull(SemanticsActions.SetProgress) != null &&
                            it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.range == 0f..100f
                    }
                    assertTrue(slider.config[SemanticsActions.SetProgress].action?.invoke(42f) == true)
                }
                await("42% manual opacity missing") { has("跟随主题默认 · 75%") && abs(red() - 220) <= 2 }
                scenario.onActivity { choice = choice.applying(theme(0.0)) }
                await("Reimport lost manual override") { has("跟随主题默认 · 0%") && abs(red() - 220) <= 2 }
                scenario.onActivity { press("跟随主题默认 · 0%") }
                await("Zero opacity still paints image") { has("当前跟随主题") && red() == 245 }
                scenario.onActivity {
                    assertFalse(draft.overridesTheme)
                    assertEquals(64, draft.componentOpacity)
                    press("重置效果")
                }
                await("Effects did not reset") { draft.componentOpacity == 100 && !draft.overridesTheme }
                scenario.onActivity { step = 1 }
                await("Generated comparison missing") {
                    has("应用后 · 深色") && has("主题默认图片不透明度 · 0% →") &&
                        has("此配色已保存，将直接切换。") && nodes().count { it.text() == "每日推荐" } == 2
                }
                scenario.onActivity {
                    assertNull(choice.generated)
                    step = 2
                }
                await("Reset disclosure missing") { has("柔和光晕") && has("同时清除已保存的个人主题") }
                scenario.onActivity {
                    assertFalse(clear)
                    press("同时清除已保存的个人主题")
                }
                await("Explicit clear warning missing") { clear && has("无法找回") }
            }
        } finally {
            monitor.removeLifecycleCallback(callback)
            bitmap.recycle()
        }
    }
}
