package cn.flc.bk

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.animation.*
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import cn.flc.bk.player.rememberTouchExploration
import kotlinx.coroutines.delay

internal enum class SongSwipeAction(val label: String) {
    Queue("加入插播"), Actions("显示快捷操作"), Favorite("喜欢或取消喜欢"), Disabled("关闭")
}
internal enum class GestureCue { Threshold, Hold, Tick, Success, Error }
internal enum class TouchStrength(val label: String, val scale: Float) {
    Off("关闭", 0f), Light("轻柔", .35f), Normal("标准", .65f), Strong("较强", 1f)
}
internal enum class SwipeDistance(val label: String, val factor: Float) {
    Long("稳妥", 1.32f), Normal("标准", 1f), Short("灵敏", .8f)
}

internal data class GesturePreferences(
    val swipeRight: SongSwipeAction = SongSwipeAction.Queue,
    val swipeLeft: SongSwipeAction = SongSwipeAction.Actions,
    val strength: TouchStrength = TouchStrength.Normal,
    val distance: SwipeDistance = SwipeDistance.Normal
) {
    val sensitivity get() = distance.factor

    companion object {
        fun read(values: Map<String, *>): GesturePreferences = GesturePreferences(
            SongSwipeAction.entries.find { it.name == values["right"] } ?: SongSwipeAction.Queue,
            SongSwipeAction.entries.find { it.name == values["left"] } ?: SongSwipeAction.Actions,
            TouchStrength.entries.find { it.name == values["strength"] } ?: TouchStrength.Normal,
            SwipeDistance.entries.find { it.name == values["distance"] } ?: SwipeDistance.Normal
        )
    }
}

internal val LocalGesturePreferences = compositionLocalOf { GesturePreferences() }
private val LocalSaveGestures = staticCompositionLocalOf<(GesturePreferences) -> Unit> { {} }
private fun Context.gestureStore() = getSharedPreferences("touch_preferences", Context.MODE_PRIVATE)

/** Share the same preferences across dialogs, configuration changes and simultaneous activity windows. */
@Composable
internal fun GestureEnvironment(content: @Composable () -> Unit) {
    val store = LocalContext.current.gestureStore()
    var prefs by remember(store) { mutableStateOf(GesturePreferences.read(store.all)) }
    DisposableEffect(store) {
        val observer = android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, _ ->
            prefs = GesturePreferences.read(p.all)
        }
        store.registerOnSharedPreferenceChangeListener(observer)
        onDispose { store.unregisterOnSharedPreferenceChangeListener(observer) }
    }
    val save: (GesturePreferences) -> Unit = remember(store) {
        { p ->
            store.edit().putString("right", p.swipeRight.name).putString("left", p.swipeLeft.name)
                .putString("distance", p.distance.name).putString("strength", p.strength.name).apply()
        }
    }
    CompositionLocalProvider(LocalGesturePreferences provides prefs, LocalSaveGestures provides save) {
        val feedback = rememberGestureFeedback()
        val haptics = remember(feedback) {
            object : HapticFeedback {
                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                    feedback(if (hapticFeedbackType == HapticFeedbackType.LongPress) GestureCue.Hold else GestureCue.Tick)
                }
            }
        }
        CompositionLocalProvider(LocalHapticFeedback provides haptics, content = content)
    }
}

/** One gate per window. A nested handler must not double-fire a hold or buzz on every motion event. */
internal class TouchRateLimit {
    private var last = -1000L
    fun accept(now: Long, cue: GestureCue): Boolean {
        if (now - last < if (cue == GestureCue.Tick) 52L else 38L) return false
        last = now
        return true
    }
}

private val pulseWindows = java.util.WeakHashMap<View, TouchRateLimit>()

@Composable
internal fun rememberGestureFeedback(): (GestureCue) -> Unit {
    val view = LocalView.current
    val strength by rememberUpdatedState(LocalGesturePreferences.current.strength)
    return remember(view) {
        val gate = pulseWindows.getOrPut(view) { TouchRateLimit() }
        val pulse: (GestureCue) -> Unit = { cue -> deliverTouch(view, gate, cue, strength) }
        pulse
    }
}

/** Use short, motor-calibrated primitives only on hardware that supports them. No waveform fallback
 * or override flags. Platform haptics handle older motors and vendor-specific feedback policies.
 */
@Suppress("DEPRECATION")
private fun deliverTouch(view: View, gate: TouchRateLimit, cue: GestureCue, strength: TouchStrength) {
    if (strength == TouchStrength.Off || !view.isHapticFeedbackEnabled || !view.hasWindowFocus() ||
        !view.isShown || !gate.accept(SystemClock.uptimeMillis(), cue)) return
    val context = view.context
    if (Build.VERSION.SDK_INT >= 30) {
        try {
            if (Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0) return
            val motor = context.getSystemService(Vibrator::class.java)
            if (motor != null && primitivePulse(motor, cue, strength.scale)) return
        } catch (e: RuntimeException) {
            android.util.Log.w("GestureFeedback", "Motor feedback unavailable: ${e.javaClass.simpleName}")
        }
    }
    val key = when (cue) {
        GestureCue.Threshold -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
            else HapticFeedbackConstants.VIRTUAL_KEY
        GestureCue.Tick -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK
            else HapticFeedbackConstants.CLOCK_TICK
        GestureCue.Hold -> HapticFeedbackConstants.LONG_PRESS
        GestureCue.Success -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.KEYBOARD_TAP
        GestureCue.Error -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
    }
    view.performHapticFeedback(key)
}

@RequiresApi(30)
@Suppress("DEPRECATION")
private fun primitivePulse(motor: Vibrator, cue: GestureCue, strength: Float): Boolean {
    val primitive = if (cue == GestureCue.Tick) VibrationEffect.Composition.PRIMITIVE_TICK
        else VibrationEffect.Composition.PRIMITIVE_CLICK
    if (motor.arePrimitivesSupported(primitive).firstOrNull() != true) return false
    val amplitude = strength * when (cue) {
        GestureCue.Tick -> .42f
        GestureCue.Threshold -> .72f
        GestureCue.Success -> .85f
        else -> 1f
    }
    val pattern = VibrationEffect.startComposition().addPrimitive(primitive, amplitude)
    if (cue == GestureCue.Error) pattern.addPrimitive(primitive, amplitude * .7f, 75)
    val effect = pattern.compose()
    if (Build.VERSION.SDK_INT >= 33) motor.vibrate(effect,
        VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_TOUCH).build())
    else motor.vibrate(effect, android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build())
    return true
}

@Composable
internal fun GestureSettings() {
    val p = LocalGesturePreferences.current
    val save = LocalSaveGestures.current
    val actions = SongSwipeAction.entries.map { it.label }
    SettingsChoice("歌曲右滑", actions, p.swipeRight.ordinal, "从歌曲中间起滑，避开系统返回区域") {
        save(p.copy(swipeRight = SongSwipeAction.entries[it]))
    }
    SettingsDivider()
    SettingsChoice("歌曲左滑", actions, p.swipeLeft.ordinal, "多选时停用左右滑动") {
        save(p.copy(swipeLeft = SongSwipeAction.entries[it]))
    }
    SettingsDivider()
    SettingsChoice("滑动灵敏度", SwipeDistance.entries.map { it.label }, p.distance.ordinal,
        "稳妥需要滑得更远。滑回原位可取消操作。") {
        save(p.copy(distance = SwipeDistance.entries[it]))
    }
    SettingsDivider()
    SettingsChoice("触觉反馈", TouchStrength.entries.map { it.label }, p.strength.ordinal,
        "遵循系统触感设置。支持的马达可调强度，其他设备使用系统反馈。") {
        save(p.copy(strength = TouchStrength.entries[it]))
    }
    Text("长按播放键可定时关闭，长按前后曲可快退或快进。横拖进度条后向上移动可精调。",
        Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Passive overlay, with no pointer interceptor. Do not mark hints seen on a transient layout. */
@Composable
internal fun GestureHint(key: String, text: String, modifier: Modifier = Modifier) {
    val store = LocalContext.current.gestureStore()
    val id = "shown_$key"
    var eligible by remember(id) { mutableStateOf(!store.contains(id)) }
    if (!eligible || !LocalWindowInfo.current.isWindowFocused || rememberTouchExploration()) return
    var visible by remember(id) { mutableStateOf(false) }
    val motion = motionDuration(180) > 0
    LaunchedEffect(id) {
        delay(550)
        if (store.contains(id)) { eligible = false; return@LaunchedEffect }
        visible = true
        delay(1800)
        store.edit().putBoolean(id, true).apply()
        delay(1200)
        visible = false
        delay(300)
        eligible = false
    }
    AnimatedVisibility(visible, modifier, enter = if (motion) slideInVertically { it / 3 } + fadeIn() else EnterTransition.None,
        exit = if (motion) fadeOut() else ExitTransition.None) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface, shadowElevation = 3.dp) {
            Text(text, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = MaterialTheme.typography.labelMedium)
        }
    }
}
