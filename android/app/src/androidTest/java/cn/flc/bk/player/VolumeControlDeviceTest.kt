package cn.flc.bk.player

import android.os.SystemClock
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.flc.bk.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real compact strip with in-memory state only. Never call the playback
 * service, Android volume manager or the app's persisted volume setter.
 */
@RunWith(AndroidJUnit4::class)
class VolumeControlDeviceTest {
    private fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun largeTypeMuteSliderAndNumericDraftKeepTheLastAudiblePercentage() {
        var volume by mutableStateOf(PlayerVolume(64))
        var host: View? = null
        var scale = 1f
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val hook = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.CREATED && activity is MainActivity) activity.setContent {
                host = LocalView.current
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    scale = minOf(constraints.maxWidth / 202f, constraints.maxHeight / 240f)
                    CompositionLocalProvider(LocalDensity provides Density(scale, 1.8f)) {
                        MaterialTheme {
                            Box(Modifier.width(198.dp)) {
                                PlayerVolumeStrip(volume, { volume = volume.adjust(it) }, { volume = volume.toggle() })
                            }
                        }
                    }
                }
            }
        }
        fun nodes() = (host as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.tree().orEmpty()
        fun find(label: String) = nodes().firstOrNull {
            val interactive = if (label == "调节应用音量") SemanticsActions.SetProgress in it.config
                else SemanticsActions.OnClick in it.config
            interactive && it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        fun editor() = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.SetText)?.action != null }
        fun click(label: String) {
            val button = checkNotNull(find(label)) { label }
            assertTrue(button.config[SemanticsActions.OnClick].action?.invoke() == true)
        }
        fun adjust(value: Float) {
            val slider = checkNotNull(find("调节应用音量"))
            assertTrue(slider.config[SemanticsActions.SetProgress].action?.invoke(value) == true)
        }
        fun type(text: String) {
            assertTrue(checkNotNull(editor()).config[SemanticsActions.SetText].action?.invoke(AnnotatedString(text)) == true)
        }
        monitor.addLifecycleCallback(hook)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun main(action: () -> Unit) {
                    var result: Result<Unit>? = null
                    scenario.onActivity { result = runCatching(action) }
                    checkNotNull(result).getOrThrow()
                }
                fun await(label: String, expected: () -> Boolean) {
                    val end = SystemClock.uptimeMillis() + 5_000
                    do {
                        var ready = false
                        main { ready = expected() }
                        if (ready) return
                        SystemClock.sleep(25)
                    } while (SystemClock.uptimeMillis() < end)
                    fail(label)
                }
                val labels = listOf("静音", "输入音量", "调节应用音量")
                await("initial controls") { labels.all { (find(it)?.boundsInRoot?.height ?: 0f) > 0f } }
                main {
                    val bounds = labels.associateWith { checkNotNull(find(it)).boundsInRoot }
                    for ((label, rect) in bounds) {
                        assertTrue("$label rect=$rect scale=$scale target=${48 * scale}px",
                            rect.height >= 48 * scale - 1 && rect.width >= 48 * scale - 1)
                        for ((other, area) in bounds) if (other != label) {
                            assertFalse("$label and $other overlap $bounds", rect.overlaps(area))
                        }
                    }
                    click("静音")
                }
                await("mute retains the slider") { find("取消静音") != null }
                main {
                    assertTrue(volume.muted)
                    assertEquals(64, volume.percent)
                    assertEquals(64f, checkNotNull(find("调节应用音量"))
                        .config[SemanticsProperties.ProgressBarRangeInfo].current, .01f)
                    click("取消静音")
                }
                await("unmute") { volume == PlayerVolume(64) && find("静音") != null }
                main { adjust(37f) }
                await("slider") { find("输入音量")?.config?.getOrNull(SemanticsProperties.StateDescription) == "37%" }
                main { adjust(0f) }
                await("drag to zero") { find("取消静音") != null }
                main { click("取消静音") }
                await("zero restores 37") { volume == PlayerVolume(37) && find("静音") != null }
                main { click("输入音量") }
                await("editor") { editor() != null }
                main { type("101") }
                await("invalid value") { find("确认音量")?.config?.getOrNull(SemanticsProperties.Disabled) != null }
                main {
                    assertEquals(PlayerVolume(37), volume)
                    click("取消输入")
                }
                await("cancel numeric edit") { editor() == null && find("输入音量") != null }
                main { click("输入音量") }
                await("reopen editor") { editor() != null }
                main { type("85") }
                await("valid draft") {
                    editor()?.config?.getOrNull(SemanticsProperties.EditableText)?.text == "85"
                }
                main {
                    assertEquals(PlayerVolume(37), volume)
                    click("确认音量")
                }
                await("confirmed edit") { editor() == null && volume == PlayerVolume(85) && find("静音") != null }
            }
        } finally {
            monitor.removeLifecycleCallback(hook)
        }
    }
}
