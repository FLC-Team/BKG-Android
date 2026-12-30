package cn.flc.bk.lyrics

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.allViews
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real settings dialog, isolated preferences. No music, floating-window permission or account edits. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class FloatingOptionsDeviceTest {
    private fun SemanticsNode.tree(): Sequence<SemanticsNode> =
        sequenceOf(this) + children.asSequence().flatMap { it.tree() }

    private fun nodes() = WindowInspector.getGlobalWindowViews().asSequence()
        .filter { it.hasWindowFocus() && it.isShown }.flatMap { it.allViews }.filterIsInstance<RootForTest>()
        .flatMap { it.semanticsOwner.rootSemanticsNode.tree() }

    private fun label(name: String) = nodes().firstOrNull { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == name } == true ||
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true
    }

    private fun inputs() = nodes().filter { SemanticsActions.SetText in it.config }.toList()
    private fun field(index: Int) =
        inputs().getOrNull(index)?.config?.getOrNull(SemanticsProperties.EditableText)?.text

    private fun preview() = WindowInspector.getGlobalWindowViews().asSequence()
            .filter { it.hasWindowFocus() && it.isShown }.flatMap { it.allViews }
            .filterIsInstance<FloatingLyricText>().firstOrNull { it.width > 0 && it.height > 0 }

    /** Inspect the actual view in the settings dialog without capturing any other surface. */
    private fun highlightedPixels(): Int {
        val text = preview() ?: return -1
        assertNull(text.background)
        val image = Bitmap.createBitmap(text.width, text.height, Bitmap.Config.ARGB_8888)
        try {
            text.draw(Canvas(image))
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            val active = FloatingOptions().ink.active
            return pixels.count { it == active }
        } finally {
            image.recycle()
        }
    }

    @Test fun incompleteInkSurvivesRotationAndConflictsCannotOverwriteANewerImport() =
        exerciseEditor(effects = false)

    @Test fun editShadowRestoreDraftRejectBadInputAndKeepTheOutlineOnReset() =
        exerciseEditor(effects = true)

    @Test fun previewLinesRetainDisabledChoicesAndKeepWordProgressInEfficientMode() =
        exerciseEditor(effects = false, motion = true)

    /** Exercise all groups with the same private preferences and injected write failure. */
    private fun exerciseEditor(effects: Boolean, motion: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val name = "floating-options-" + UUID.randomUUID()
        val saved = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val reject = AtomicBoolean(false)
        val isolated = object : SharedPreferences by saved {
            override fun edit(): SharedPreferences.Editor {
                val editor = saved.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit() = editor.commit() && !reject.getAndSet(false)
                }
            }
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) {
                val context = object : ContextWrapper(activity) {
                    override fun getApplicationContext() = this
                    override fun getSharedPreferences(name: String, mode: Int) =
                        if (name == "lyrics") isolated else super.getSharedPreferences(name, mode)
                }
                activity.setContent {
                    CompositionLocalProvider(LocalContext provides context) {
                        MaterialTheme { FloatingOptionsButton() }
                    }
                }
            }
        }
        instrumentation.setInTouchMode(true)
        monitor.addLifecycleCallback(hook)
        try {
            val offset = lyricOffsetKey("guest:sample", "fixture")
            check(saved.edit().putBoolean("highlightWords", false).putInt(offset, -150).commit())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun await(description: String, ready: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 6000
                    do {
                        var found = false
                        // ActivityScenario waits for an idle UI and can skip an entire animation.
                        instrumentation.runOnMainSync { found = ready() }
                        if (found) return
                        SystemClock.sleep(30)
                    } while (SystemClock.uptimeMillis() < end)
                    var detail = ""
                    if (motion) instrumentation.runOnMainSync {
                        detail = listOf("节能模式", "换句动画", "换句模糊效果").joinToString(prefix = " • ") {
                            val config = label(it)?.config
                            if (config == null) "$it missing"
                            else "$it ${config.getOrNull(SemanticsProperties.ToggleableState)} " +
                                "enabled=${SemanticsProperties.Disabled !in config}"
                        }
                    }
                    fail("Missing $description$detail")
                }
                fun press(text: String) {
                    await(text) { label(text)?.let { SemanticsActions.OnClick in it.config &&
                        SemanticsProperties.Disabled !in it.config } == true }
                    instrumentation.runOnMainSync {
                        assertTrue(checkNotNull(label(text)).config[SemanticsActions.OnClick].action?.invoke() == true)
                    }
                }
                fun enter(index: Int, text: String) {
                    await("color controls") { inputs().size == if (effects) 1 else 3 }
                    instrumentation.runOnMainSync {
                        val action = inputs()[index].config[SemanticsActions.SetText]
                        assertTrue(action.action?.invoke(AnnotatedString(text)) == true)
                    }
                    await("changed input $index") { field(index) == text }
                }
                fun selected(text: String) = label(text)?.config?.getOrNull(SemanticsProperties.Selected) == true
                fun invalid() = label("请输入 #RRGGBB 或留空") != null &&
                    label("保存")?.let { SemanticsProperties.Disabled in it.config } == true

                press("悬浮歌词显示设置")
                // A selected chip can be visible one frame before the AndroidView has
                // applied the new fill. Compare with the initially complete line.
                var whole = 0
                await("initial whole-line preview") {
                    whole = highlightedPixels()
                    whole > 0 && selected("跟随通用")
                }
                if (motion) {
                    fun toggle(name: String, checked: Boolean, enabled: Boolean): Boolean {
                        val config = label(name)?.config ?: return false
                        val state = if (checked) ToggleableState.On else ToggleableState.Off
                        return config.getOrNull(SemanticsProperties.ToggleableState) == state &&
                            (SemanticsProperties.Disabled !in config) == enabled
                    }
                    fun showing(first: String) = preview()?.text?.startsWith(first) == true
                    val blur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    press("逐字")
                    press("换句与节能")
                    await("motion defaults") {
                        toggle("节能模式", false, true) && toggle("换句动画", true, true) &&
                            toggle("换句模糊效果", true, blur) && showing("云边的书签")
                    }
                    press("预览换句")
                    await("next synthetic line") { showing("下一句示例") }
                    press("预览换句")
                    await("back to first line") { showing("云边的书签") }
                    // Force two actions in a single frame so the second cannot accidentally
                    // replace the first with an earlier copy of the full options object.
                    instrumentation.runOnMainSync {
                        fun toggleNow(name: String) {
                            val config = checkNotNull(label(name)).config
                            assertTrue(SemanticsProperties.Disabled !in config)
                            assertTrue(config[SemanticsActions.OnClick].action?.invoke() == true)
                        }
                        if (blur) toggleNow("换句模糊效果")
                        toggleNow("换句动画")
                    }
                    await("animation off keeps the blur choice") {
                        toggle("换句动画", false, true) && toggle("换句模糊效果", !blur, false)
                    }
                    press("节能模式")
                    await("animation choice disabled") { toggle("换句动画", false, false) }
                    scenario.recreate()
                    await("restored unsaved motion choices") {
                        selected("换句与节能") && toggle("节能模式", true, true) &&
                            toggle("换句动画", false, false) && toggle("换句模糊效果", !blur, false)
                    }
                    assertEquals(2, saved.all.size)
                    press("节能模式")
                    await("restored independent animation choice") { toggle("换句动画", false, true) }
                    press("换句动画")
                    await("restored independent blur choice") { toggle("换句模糊效果", !blur, blur) }
                    press("节能模式")
                    await("temporarily disabled") {
                        toggle("换句动画", true, false) && toggle("换句模糊效果", !blur, false)
                    }
                    press("预览换句")
                    await("instant switch") { showing("下一句示例") }
                    press("文字与显示")
                    var before = 0
                    await("still word mode") {
                        before = highlightedPixels()
                        selected("逐字") && showing("云边的书签") && before in 1 until whole
                    }
                    press("预览逐字")
                    await("normal progress starts") { highlightedPixels() in 0 until before }
                    await("normal progress advances") { highlightedPixels() > before }
                    reject.set(true)
                    press("保存")
                    await("motion rollback") { label("保存失败，已保留原设置，请稍后重试") != null }
                    assertEquals(FloatingOptions(), saved.floatingOptions())
                    press("保存")
                    val expected = FloatingOptions(karaoke = "word", transitionBlur = !blur, efficientMode = true)
                    await("saved motion") { label("文字与显示") == null && saved.floatingOptions() == expected }
                    press("悬浮歌词显示设置")
                    press("换句与节能")
                    press("节能模式")
                    await("reloaded choices") { toggle("换句动画", true, true) && toggle("换句模糊效果", !blur, blur) }
                    press("取消")
                    await("dismissed") { label("换句与节能") == null }
                    assertEquals(expected, saved.floatingOptions())
                    assertEquals(-150, saved.getInt(offset, 0))
                    assertFalse(saved.getBoolean("highlightWords", true))
                    return@use
                }
                if (effects) {
                    fun adjust(name: String, value: Int) {
                        fun slider() = nodes().singleOrNull {
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true &&
                                SemanticsActions.SetProgress in it.config
                        }
                        await("slider $name") { slider() != null }
                        instrumentation.runOnMainSync {
                            val action = checkNotNull(slider()).config[SemanticsActions.SetProgress]
                            assertTrue(action.action?.invoke(value.toFloat()) == true)
                        }
                        await("updated $name") {
                            slider()?.config?.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current == value.toFloat()
                        }
                    }
                    await("loaded preview") { preview()?.text?.startsWith("云边的书签") == true }
                    var initial: FloatingLyricText? = null
                    instrumentation.runOnMainSync { initial = preview() }
                    press("描边与阴影")
                    await("preview survives the shorter shadow page") {
                        selected("描边与阴影") && preview() === initial &&
                            preview()?.text?.startsWith("云边的书签") == true
                    }
                    adjust("描边宽度", 169)
                    press("歌词阴影")
                    await("fallback color") { selected("跟随封面") && field(0) == "#000000" }
                    press("自定义颜色")
                    adjust("阴影深度", 9)
                    adjust("阴影方向", 40)
                    adjust("阴影模糊半径", 2)
                    adjust("阴影不透明度", 81)
                    enter(0, "#32")
                    await("reject incomplete shadow") { invalid() }
                    scenario.recreate()
                    await("shadow and tab restored") {
                        field(0) == "#32" && invalid() && selected("描边与阴影") && selected("自定义颜色")
                    }
                    assertEquals(2, saved.all.size)
                    enter(0, "#3277EA")
                    await("corrected shadow") { !invalid() && label("保存") != null }
                    reject.set(true)
                    press("保存")
                    await("rollback") { label("保存失败，已保留原设置，请稍后重试") != null }
                    assertEquals(FloatingOptions(), saved.floatingOptions())
                    press("保存")
                    val expected = FloatingEffects(169, true, "custom", "#3277EA", 9, 40, 81, 2)
                    await("saved effects") { label("描边宽度") == null && saved.floatingOptions().effects == expected }
                    press("悬浮歌词显示设置")
                    press("描边与阴影")
                    await("read persisted") { field(0) == "#3277EA" }
                    press("恢复阴影参数")
                    await("restored shadow only") { selected("跟随封面") && field(0) == "#000000" }
                    press("文字与显示")
                    await("lyrics only") { label("仅显示歌名和歌手") == null && label("暂停时隐藏") != null }
                    press("暂停时隐藏")
                    press("保存")
                    await("second save") { label("文字与显示") == null && saved.floatingOptions().hidePaused }
                    assertEquals(FloatingOptions(hidePaused = true, effects = expected.resetShadow()), saved.floatingOptions())
                    assertEquals(-150, saved.getInt(offset, 0))
                    return@use
                }
                press("逐字")
                var initialFill = 0
                await("split preview") {
                    initialFill = highlightedPixels()
                    selected("逐字") && initialFill in 1 until whole
                }
                press("预览逐字")
                await("preview begins") { highlightedPixels() in 0 until initialFill }
                await("preview fills the line") { highlightedPixels() > initialFill }
                press("自定义文字颜色")
                enter(0, "#12")
                await("invalid color blocks save") { invalid() && selected("逐字") }
                scenario.recreate()
                await("invalid input restored") { invalid() && field(0) == "#12" && selected("逐字") }
                assertEquals(2, saved.all.size)
                enter(0, "#010203")
                enter(1, "#FFFFFF")
                press("选择第二行颜色")
                press("天蓝")
                await("swatch color") { field(2) == "#63D8FF" }
                await("adjusted ink notice") {
                    nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { text ->
                        text.text.startsWith("为保持文字清晰")
                    } == true }
                }
                reject.set(true)
                press("保存")
                await("write rollback") { label("保存失败，已保留原设置，请稍后重试") != null }
                assertEquals(FloatingOptions(), saved.floatingOptions())
                press("保存")
                await("saved") { label("高亮方式") == null && saved.floatingOptions().karaoke == "word" }
                val expected = FloatingOptions(karaoke = "word", activeColor = "#010203",
                    textColor = "#FFFFFF", translationColor = "#63D8FF")
                assertEquals(expected, saved.floatingOptions())
                assertFalse(saved.getBoolean("highlightWords", true))
                assertEquals(-150, saved.getInt(offset, 0))
                press("悬浮歌词显示设置")
                press("整句")
                press("自定义文字颜色")
                press("恢复预设文字色")
                await("reset preview") { selected("整句") && (0..2).all { field(it) == "" } }
                val imported = expected.copy(karaoke = "follow", activeColor = "#ffbb77")
                check(saved.edit().apply { writeFloatingOptions(imported) }.commit())
                press("保存")
                press("重新读取")
                await("new baseline") { selected("跟随通用") && field(0) == "#ffbb77" }
                press("逐字")
                press("取消")
                await("closed") { label("高亮方式") == null }
                assertEquals(imported, saved.floatingOptions())
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
            app.deleteSharedPreferences(name)
        }
    }
}
