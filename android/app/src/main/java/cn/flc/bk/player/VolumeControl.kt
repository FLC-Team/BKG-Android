package cn.flc.bk.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.ActionSheet
import cn.flc.bk.MenuCard
import cn.flc.bk.MenuSection
import cn.flc.bk.lyrics.ControlInk
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

private fun speaker(muted: Boolean) = ImageVector.Builder(
    if (muted) "Muted" else "Volume", 24.dp, 24.dp, 24f, 24f
).apply {
    path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
        moveTo(2.5f, 9f)
        horizontalLineTo(6.5f)
        lineTo(12f, 4.5f)
        verticalLineTo(19.5f)
        lineTo(6.5f, 15f)
        horizontalLineTo(2.5f)
        close()
        if (muted) {
            moveTo(16f, 9.5f)
            lineTo(21f, 14.5f)
            moveTo(21f, 9.5f)
            lineTo(16f, 14.5f)
        } else {
            moveTo(15.5f, 8.5f)
            curveTo(17.5f, 10.5f, 17.5f, 13.5f, 15.5f, 15.5f)
            moveTo(18.5f, 5.5f)
            curveTo(22.2f, 9f, 22.2f, 15f, 18.5f, 18.5f)
        }
    }
}.build()

private val sound = speaker(false)
private val silent = speaker(true)
private val PlayerVolume.glyph get() = if (muted) silent else sound
private val PlayerVolume.level get() = if (muted) 0 else percent
private val PlayerVolume.description get() = if (muted) "已静音，恢复到 $lastAudible%" else "$percent%"

/** Keep the action and its semantics on the entire 48 dp surface, independently
 * of the compact speaker glyph and the Material icon's default visual size.
 */
@Composable
private fun VolumeButton(
    label: String, action: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    Box(modifier.sizeIn(minWidth = PlayerTarget, minHeight = PlayerTarget).clip(CircleShape)
        .playerButtonKeys(enabled, action)
        .semantics { contentDescription = label }
        .clickable(enabled = enabled, role = Role.Button, onClick = action),
        contentAlignment = Alignment.Center) {
        CompositionLocalProvider(LocalContentColor provides
            if (enabled) LocalContentColor.current else MaterialTheme.colorScheme.onSurface.copy(.38f), content = content)
    }
}

/** A tiny capsule cannot give another button a safe hit area. Keep its cover tappable. */
@Composable
internal fun MutedCoverBadge(modifier: Modifier) {
    val volume by Playback.volume.collectAsStateWithLifecycle()
    if (volume.muted) Icon(silent, null, modifier.background(MaterialTheme.colorScheme.surface, CircleShape)
        .padding(2.dp).size(PlayerGlyph), tint = MaterialTheme.colorScheme.primary)
}

/** A muted shortcut restores sound directly. On a wide player the same slot opens
 * a dedicated control sheet and stays in place while the user adjusts the slider.
 */
@Composable
internal fun PlayerVolumeButton(menu: PlayerMenu, always: Boolean, ink: ControlInk? = null) {
    val volume by Playback.volume.collectAsStateWithLifecycle()
    if (!always && !volume.muted) return
    var open by remember(menu, always) { mutableStateOf(false) }
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val muted = volume.muted
    val click: () -> Unit = {
        if (scope.isActive && view.hasWindowFocus() && menu.current() && menu.token == null &&
            Playback.volume.value.muted == muted) {
            if (muted) Playback.toggleMute() else open = true
        }
    }
    VolumeButton(if (muted) "取消静音" else "应用音量", click,
        Modifier.semantics { stateDescription = volume.description }, menu.enabled) {
        Icon(volume.glyph, null, Modifier.size(PlayerGlyph),
            tint = ink?.control?.takeIf { menu.enabled } ?: LocalContentColor.current)
    }
    if (open) ActionSheet("应用音量", { open = false }) {
        PlaybackVolumeSection(menu, null)
        Text("仅调节 BetterKuGou 的音量", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Validate the host and the still-open menu before accepting a slider or IME action.
 * The physical volume keys and the Android media stream are left to the system.
 */
@Composable
internal fun PlaybackVolumeSection(menu: PlayerMenu, token: Any?) {
    val volume = Playback.volume.collectAsStateWithLifecycle().value
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    fun active() = scope.isActive && view.hasWindowFocus() && menu.token === token && menu.current()
    if (token != null) MenuSection("应用音量")
    MenuCard {
        PlayerVolumeStrip(volume, set = { if (active()) Playback.setVolume(it) }, toggle = {
            if (active() && Playback.volume.value == volume) Playback.toggleMute()
        })
    }
}

/** Numeric input is a draft until explicitly accepted. A change in another window
 * retires the draft rather than committing a stale percentage over that change.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerVolumeStrip(volume: PlayerVolume, set: (Int) -> Unit, toggle: () -> Unit) {
    var draft by remember(volume) { mutableStateOf<TextFieldValue?>(null) }
    val latest by rememberUpdatedState(volume)
    val field = draft
    if (field != null) {
        val focus = remember { FocusRequester() }
        val percent = field.text.toIntOrNull()?.takeIf { it in 0..100 }
        val apply: () -> Unit = {
            if (percent != null && draft == field && volume == latest) {
                draft = null
                set(percent)
            }
        }
        LaunchedEffect(focus) { focus.requestFocus() }
        Column(Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(field, { next ->
                    if (next.text.length <= 3 && next.text.all { it in '0'..'9' }) draft = next
                }, Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = "音量百分比" },
                    singleLine = true, isError = field.text.isNotEmpty() && percent == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { apply() }))
                VolumeButton("确认音量", apply, enabled = percent != null) {
                    Icon(Icons.Default.Check, null, Modifier.size(PlayerGlyph))
                }
                VolumeButton("取消输入", { draft = null }) {
                    Icon(Icons.Default.Close, null, Modifier.size(PlayerGlyph))
                }
            }
            Text("输入 0 到 100 的整数，0 为静音", style = MaterialTheme.typography.bodySmall,
                color = if (field.text.isNotEmpty() && percent == null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxOf(58f, 48f * LocalDensity.current.fontScale).dp
        val split = maxWidth < width + 146.dp
        val slider: @Composable (Modifier) -> Unit = { modifier ->
            // Temporary mute dims the preserved thumb position. The number beside
            // it shows the actual output. Moving the thumb explicitly restores sound.
            val tint = if (volume.muted) MaterialTheme.colorScheme.onSurfaceVariant.copy(.55f)
                else MaterialTheme.colorScheme.primary
            Slider(volume.percent.toFloat(), { set(it.roundToInt().coerceIn(0, 100)) },
                modifier.heightIn(min = PlayerTarget).semantics {
                    contentDescription = "调节应用音量"
                    stateDescription = volume.description
                }, valueRange = 0f..100f, colors = SliderDefaults.colors(thumbColor = tint, activeTrackColor = tint),
                thumb = {
                    // The slider's actual pointer layer follows the tallest measured child.
                    Box(Modifier.size(4.dp, PlayerTarget), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(4.dp, 40.dp).background(tint, CircleShape))
                    }
                })
        }
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                VolumeButton(if (volume.muted) "取消静音" else "静音", toggle,
                    Modifier.semantics { stateDescription = volume.description }) {
                    Icon(volume.glyph, null, Modifier.size(PlayerGlyph))
                }
                if (split) Spacer(Modifier.weight(1f)) else slider(Modifier.weight(1f))
                VolumeButton("输入音量", {
                    val text = volume.percent.toString()
                    draft = TextFieldValue(text, TextRange(0, text.length))
                }, Modifier.width(width).semantics {
                    stateDescription = volume.description
                }) {
                    Text("${volume.level}%", maxLines = 1, style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                }
            }
            if (split) slider(Modifier.fillMaxWidth().padding(horizontal = 12.dp))
        }
    }
}
