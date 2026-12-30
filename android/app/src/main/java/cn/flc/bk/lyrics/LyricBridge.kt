package cn.flc.bk.lyrics

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

/** Desktop dots open into three strokes and close before the next line. Always derive
 * the geometry from media time so pauses, reverse seeks and calibration remain exact.
 */
internal fun bridgeOpening(elapsedMs: Long, durationMs: Long): Float {
    if (durationMs <= 0) return 0f
    val quarter = durationMs * .25f
    val phase = minOf(1f, elapsedMs / minOf(800f, quarter),
        (durationMs - elapsedMs) / minOf(1_200f, quarter)).coerceAtLeast(0f)
    return phase * phase * (3 - 2 * phase)
}

internal fun bridgeClock(seconds: Long): String =
    (seconds / 60).toString().padStart(2, '0') + ":" + (seconds % 60).toString().padStart(2, '0')

/** The meter paints per decoder sample. Semantics change at whole percentages
 * and countdown seconds without invalidating other lyrics or the layout.
 */
@Composable
private fun IntervalRow(
    interval: IntervalDisplay, settings: LyricSettings, inset: Dp, clock: LongState, motion: Boolean
) {
    val ink = LocalLyricInk.current
    val color = ink?.translation ?: MaterialTheme.colorScheme.onSurface
    val foreground = ink?.accent ?: MaterialTheme.colorScheme.primary
    val marks = remember(foreground) {
        listOf(Color(0xFF38C892), Color(0xFFE8B345), Color(0xFFFF6767)).map { lerp(it, foreground, .72f) }
    }
    val span = (interval.endMs - interval.startMs).coerceAtLeast(1L)
    val percent by remember(clock, interval.startMs, span) {
        derivedStateOf {
            ((clock.longValue - interval.startMs).coerceIn(0L, span) * 100f / span).roundToInt()
        }
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clearAndSetSemantics {
                contentDescription = interval.label
                stateDescription = "距离下一句还有 ${interval.seconds} 秒"
                progressBarRangeInfo = ProgressBarRangeInfo(percent / 100f, 0f..1f)
            }.padding(horizontal = inset, vertical = settings.spacing.dp / 2),
        contentAlignment = when {
            settings.centered -> Alignment.Center
            settings.alignEnd -> Alignment.CenterEnd
            else -> Alignment.CenterStart
        }
    ) {
        val scale = LocalDensity.current.fontScale
        val compact = maxWidth < 172.dp * scale
        val showLabel = maxWidth >= 110.dp * scale
        val meterWidth = if (compact) (maxWidth * .36f).coerceAtMost(56.dp) else 56.dp
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 12.dp)) {
            if (showLabel) {
                Text(interval.label, color = color, fontSize = 14.sp,
                    fontWeight = FontWeight.Medium, fontFamily = lyricFontFamily(settings.font),
                    textAlign = settings.textAlign, maxLines = 1)
            }
            Canvas(Modifier.width(meterWidth).height(16.dp)) {
                val height = minOf(4.dp.toPx(), size.width / 5f)
                val radius = CornerRadius(height / 2)
                val full = ((size.width - height * 2) / 3).coerceAtLeast(height)
                val now = if (motion) clock.longValue else 0L
                if (motion && clock is WordTime) clock.markPainted(now)
                val elapsed = if (motion) (now - interval.startMs).coerceIn(0L, span)
                    else (span - interval.seconds * 1000).coerceAtLeast(0L)
                val open = if (motion) bridgeOpening(elapsed, span) else 1f
                val width = height + (full - height) * open
                val progress = elapsed.toFloat() / span
                for (i in 0..2) {
                    val start = Offset(center.x + (i - 1) * (width + height) - width / 2, center.y - height / 2)
                    drawRoundRect(color.copy(alpha = .24f), start, Size(width, height), radius)
                    val fraction = (progress * 3f - i).coerceIn(0f, 1f)
                    if (fraction > 0f) drawRoundRect(marks[i], start, Size(width * fraction, height), radius)
                }
            }
            Text(bridgeClock(interval.seconds), color = color, fontSize = 13.sp,
                fontFamily = FontFamily.Monospace, textAlign = settings.textAlign, maxLines = 1)
        }
    }
}

/** The list owns a noninteractive spacer. The meter has its own lifetime so the next
 * line can advance immediately while the last three dots fade out. If a break starts
 * during a drag, put it between the two existing rows without moving either touch target.
 */
private fun LazyListState.bridgeDistance(rows: LyricRows, slot: Int?, index: Int): Float {
    val items = layoutInfo.visibleItemsInfo
    if (slot == index) {
        val item = items.firstOrNull { it.key == -1 } ?: return Float.NaN
        return (item.offset + item.size / 2).toFloat()
    }
    val next = items.firstOrNull { it.key == rows.sourceAt(index, null) }
    if (next != null) return next.offset + if (index == 0) next.size / 2f else 0f
    if (index == 0) return Float.NaN
    val previous = items.firstOrNull { it.key == rows.sourceAt(index - 1, null) } ?: return Float.NaN
    return (previous.offset + previous.size).toFloat()
}

/** The overlay may sit in a gap while browsing. Use the same physical bounds for
 * accessibility and for the decoder's frame subscription, even without a spacer.
 */
internal fun LazyListState.bridgeVisible(rows: LyricRows, slot: Int?, index: Int, wheel: LyricWheel?): Boolean {
    val distance = bridgeDistance(rows, slot, index)
    return distance.isFinite() && (wheel?.canFocus(distance) ?: (abs(distance) < layoutInfo.viewportSize.height / 2f))
}

@Composable
internal fun BridgeLayer(
    interval: IntervalDisplay?, rows: LyricRows, slot: Int?, state: LazyListState, wheel: LyricWheel?,
    settings: LyricSettings, inset: Dp, modifier: Modifier, captionPixels: Float, clock: LongState, motion: Boolean
) {
    var previous by remember(rows) { mutableStateOf<IntervalDisplay?>(null) }
    val display = interval ?: previous ?: return
    val visible = remember(rows, display.slot, display.startMs, motion) {
        MutableTransitionState(!motion && interval != null)
    }
    visible.targetState = interval != null
    if (interval != null) SideEffect { previous = interval }
    else if (!motion || visible.isIdle && !visible.currentState) {
        SideEffect { previous = null }
        return
    }
    val inView by remember(state, rows, slot, display.slot, wheel) {
        derivedStateOf { state.bridgeVisible(rows, slot, display.slot, wheel) }
    }
    // Freeze only the previous coordinate. An outgoing meter has no accessibility
    // actions, does not track new audio and cannot obscure a new lyric at another slot.
    val last = remember(rows, display.slot) { floatArrayOf(Float.NaN) }
    val outgoing = interval == null
    val region = modifier.graphicsLayer {
        val distance = if (outgoing) last[0] else state.bridgeDistance(rows, slot, display.slot)
        if (!outgoing) last[0] = distance
        if (!distance.isFinite()) {
            alpha = 0f
            return@graphicsLayer
        }
        translationX = wheel?.x(distance) ?: 0f
        translationY = distance + (wheel?.y(distance) ?: 0f) - if (wheel != null) captionPixels / 2 else 0f
        alpha = wheel?.opacity(distance) ?: 1f
    }.then(if (outgoing || !inView) Modifier.clearAndSetSemantics { } else Modifier)
    val travel = with(LocalDensity.current) { 3.dp.roundToPx() }
    val enter = tween<Float>(260, easing = CubicBezierEasing(0f, 0f, .58f, 1f))
    val leave = tween<Float>(180, easing = CubicBezierEasing(.42f, 0f, 1f, 1f))
    AnimatedVisibility(
        visibleState = visible, modifier = region,
        enter = fadeIn(enter) + slideInVertically(tween(260, easing = enter.easing)) { travel },
        exit = fadeOut(leave) + slideOutVertically(tween(180, easing = leave.easing)) { -travel }
    ) {
        val sample = if (outgoing) remember(display) { mutableLongStateOf(display.endMs) } else clock
        IntervalRow(display, settings, inset, sample, motion)
    }
}
