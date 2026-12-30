package cn.flc.bk.lyrics

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import cn.flc.bk.TextButton
import cn.flc.bk.hexColor
import kotlin.math.roundToInt

@Composable
private fun EffectSlider(
    label: String, value: Int, suffix: String, max: Int, enabled: Boolean, update: (Int) -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text("$value$suffix", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
    }
    Slider(value.toFloat(), { progress ->
        if (progress.isFinite()) update(progress.roundToInt().coerceIn(0, max))
    }, Modifier.semantics {
        contentDescription = label
        stateDescription = if (suffix == "°") "$value 度" else "$value$suffix"
    }, enabled = enabled, valueRange = 0f..max.toFloat(), steps = max - 1,
        colors = SliderDefaults.colors(activeTickColor = androidx.compose.ui.graphics.Color.Transparent,
            inactiveTickColor = androidx.compose.ui.graphics.Color.Transparent))
}

/** Edit only the drawing parameters. Leave the draft text and the display permission alone.
 * A malformed hex draft stays visible and can be corrected even if the shadow is turned off.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FloatingEffectsEditor(
    value: FloatingEffects, raw: String, accent: Int?, busy: Boolean, edit: (String) -> Unit,
    change: ((FloatingEffects) -> FloatingEffects) -> Unit
) {
    EffectSlider("描边宽度", value.strokeWidth, "%", 200, !busy) { width ->
        change { it.copy(strokeWidth = width) }
    }
    FloatingToggle("歌词阴影", value.shadowEnabled, !busy) { enabled ->
        change { it.copy(shadowEnabled = enabled) }
    }
    if (!value.shadowEnabled && validFloatingColor(raw)) {
        Text("描边为黑色，调至 0% 可关闭。阴影关闭后保留已选参数。",
            style = MaterialTheme.typography.bodySmall)
        return
    }
    val follow = value.shadowColorMode == "cover"
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(follow, { change { it.copy(shadowColorMode = "cover") } },
            label = { Text("跟随封面") }, enabled = !busy)
        FilterChip(!follow, { change { it.copy(shadowColorMode = "custom") } },
            label = { Text("自定义颜色") }, enabled = !busy)
    }
    val rgb = value.shadowColor.substring(1).toInt(16)
    FloatingColorField(if (follow) "备用阴影颜色" else "自定义阴影颜色",
        raw, rgb or 0xff000000.toInt(), null, busy, edit)
    Text(when {
        !follow -> "点圆点选色或输入 #RRGGBB。留空使用黑色。"
        !value.needsCover -> "无可用封面时使用备用颜色。"
        accent != null -> "当前封面取色 ${accent.hexColor().uppercase()}，缺图时使用备用颜色。"
        else -> "暂无可用的封面主色，使用备用颜色。"
    }, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
    EffectSlider("阴影深度", value.shadowDepth, " dp", 30, !busy) { depth ->
        change { it.copy(shadowDepth = depth) }
    }
    EffectSlider("阴影方向", value.shadowDirection, "°", 360, !busy) { direction ->
        change { it.copy(shadowDirection = direction) }
    }
    EffectSlider("阴影不透明度", value.shadowOpacity, "%", 100, !busy) { opacity ->
        change { it.copy(shadowOpacity = opacity) }
    }
    EffectSlider("阴影模糊半径", value.shadowRadius, " dp", 40, !busy) { radius ->
        change { it.copy(shadowRadius = radius) }
    }
    TextButton({
        change { it.resetShadow() }
        edit(FloatingEffects().shadowColor)
    }, enabled = !busy && (value != value.resetShadow() || raw != value.shadowColor)) { Text("恢复阴影参数") }
}
