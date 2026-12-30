package cn.flc.bk.lyrics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.flc.bk.OutlinedButton
import cn.flc.bk.TextButton
import kotlin.math.abs
import kotlin.math.roundToInt

private const val LIMIT = 500
private const val STEP = 50

/** Match the desktop grid even for a continuous accessibility progress action. */
internal fun lyricTimingStep(value: Float): Int =
    (value.coerceIn(-LIMIT.toFloat(), LIMIT.toFloat()) / STEP).roundToInt() * STEP

internal fun timingLabel(ms: Int): String = when {
    ms > 0 -> "提前 $ms ms"
    ms < 0 -> "延后 ${abs(ms)} ms"
    else -> "同步 0 ms"
}

internal data class TimingPreview(val label: String, val line: LyricLine, val word: LyricWord?, val current: Boolean)

/** Read the same clock as the player without seeking. Before the first lyric or during
 * an instrumental break, preview the next real line and its adjusted start time.
 */
internal fun LyricTimeline.timingPreview(positionMs: Long, offset: Int, words: Boolean): TimingPreview? {
    if (rows.size == 0) return null
    val source = activeIndex(positionMs, offset)
    val interval = rows.interval(positionMs, source, offset, calibrated = true)
    val index = rows.sourceAt(interval?.slot ?: rows.target(source), null)
    if (index < source) return null // a trailing blank marker has no successor
    val line = lines[index]
    val label = when {
        interval != null -> "${interval.label} · 下一句"
        index != source -> "下一句"
        else -> "当前句"
    }
    val current = interval == null && index == source && line.text.isNotBlank()
    val word = if (words && current && line.hasKrcTiming) line.wordAt(positionMs + offset) else null
    return TimingPreview(label, line, word, current)
}

internal fun timingClock(ms: Long): String {
    val minutes = (ms / 60_000).toString().padStart(2, '0')
    val seconds = (ms / 1_000 % 60).toString().padStart(2, '0')
    return "$minutes:$seconds.${(ms % 1_000).toString().padStart(3, '0')}"
}

@Composable
private fun Preview(frame: TimingPreview?, offset: Int, font: String) {
    val colors = MaterialTheme.colorScheme
    val text = remember(frame, colors) {
        buildAnnotatedString {
            if (frame == null) append("当前没有歌词")
            else {
                val line = frame.line
                append(line.text.ifBlank { line.translation.ifBlank { line.reading } })
                frame.word?.let {
                    addStyle(SpanStyle(color = colors.primary), it.from, it.until)
                }
            }
        }
    }
    val heading = remember(frame?.line?.startMs, frame?.label, offset) {
        if (frame == null) "校准预览"
        else "${frame.label} · ${timingClock(frame.line.seekMs(offset))}"
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainerHighest, contentColor = colors.onSurface) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(heading, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            // Keep the buttons stationary as the live text changes, including short lines.
            Text(text, style = MaterialTheme.typography.titleMedium, fontFamily = lyricFontFamily(font),
                fontWeight = lyricWeight(frame?.current == true),
                minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The editor owns a draft. It has no player control, file picker or persistence callback. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LyricTimingControl(
    timeline: LyricTimeline, positionMs: Long, settings: LyricSettings, animated: Boolean,
    enabled: Boolean, change: ((Int) -> Int) -> Unit
) {
    val offset = settings.offset
    val label = timingLabel(offset)
    Preview(timeline.timingPreview(positionMs, offset, animated && settings.highlightWords), offset, settings.font)
    Text("本版歌词 · $label", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
    Slider(
        offset.toFloat(), { value -> if (value.isFinite()) change { lyricTimingStep(value) } },
        Modifier.semantics {
            contentDescription = "歌词偏移"
            stateDescription = label
        },
        enabled = enabled, valueRange = -LIMIT.toFloat()..LIMIT.toFloat(), steps = LIMIT * 2 / STEP - 1
    )
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
        for (delta in listOf(-STEP, STEP)) {
            // Apply each press to the latest draft, even before the next frame is drawn.
            OutlinedButton({ change { (it + delta).coerceIn(-LIMIT, LIMIT) } },
                enabled = enabled && offset != (if (delta < 0) -LIMIT else LIMIT),
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(timingLabel(delta))
            }
        }
        TextButton({ change { 0 } }, enabled = enabled && offset != 0,
            contentPadding = PaddingValues(horizontal = 6.dp)) { Text("重置") }
    }
    Text("歌词慢了选提前，快了选延后。最多调整 500 ms，不改变播放进度。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 8.dp))
}
