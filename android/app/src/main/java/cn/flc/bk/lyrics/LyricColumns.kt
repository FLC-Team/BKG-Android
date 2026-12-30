package cn.flc.bk.lyrics

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The reserves belong to this version, not this line. Keep captions readable on a phone
 * and allow authored multiline captions and accessibility fonts to extend the row.
 */
internal data class CaptionType(val size: TextUnit, val leading: TextUnit, val lines: Int)

internal fun LyricSettings.captionType(reading: Boolean, translationLines: Int = 2): CaptionType {
    val base = lyricSize.value
    val size = if (reading) maxOf(12f, base * .48f) else maxOf(13f, base * .55f)
    return CaptionType(size.sp, (size * if (reading) 1.45f else 1.4f).sp, if (reading) 1 else translationLines)
}

internal data class LyricColumns(val width: Dp, val translationLines: Int = 2)

private data class LyricMeasurements(
    val original: Dp, val reading: Dp, val translation: Dp, val translationLines: Int
)

/** Measure advances once per version/font on a worker. A long original is still one line.
 * Stop when both width and caption depth have reached the viewport limits. Do not retain
 * text, glyph paths or a separate Compose layout for every line of a large document.
 */
@Composable
internal fun rememberLyricColumns(
    timeline: LyricTimeline, settings: LyricSettings, width: Dp, inset: Dp
): LyricColumns {
    if (!settings.wheel) return LyricColumns(width)
    val density = LocalDensity.current
    val family = lyricFontFamily(settings.font)
    val resolver = LocalFontFamilyResolver.current
    val normal by resolver.resolve(family, FontWeight.Normal)
    val strong by resolver.resolve(family, FontWeight.SemiBold)
    val inner = (width - inset * 2).coerceAtLeast(1.dp)
    val limit = minOf(inner, maxOf(320.dp, width * .76f))
    val rows = timeline.rows
    // Toggling a caption must never start a second pass or drop the previous
    // translation height partway through its exit.
    return key(rows, density, normal, strong, settings.size, width, inset) {
        val measured by produceState<LyricMeasurements?>(null) {
            value = withContext(Dispatchers.Default) {
                val main = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = strong as Typeface
                    textSize = with(density) { settings.lyricSize.toPx() }
                }
                fun caption(reading: Boolean) = Paint(main).apply {
                    typeface = normal as Typeface
                    textSize = with(density) { settings.captionType(reading).size.toPx() }
                }
                val reading = caption(true)
                val translation = caption(false)
                val max = with(density) { limit.toPx() }
                var original = with(density) { minOf(limit, 172.dp * fontScale).toPx() }
                var phonetic = 0f
                var translated = 0f
                fun Paint.advance(text: String): Float = when {
                    text.isEmpty() -> 0f
                    text.length > 1024 || '\n' in text -> max
                    else -> ceil(measureText(text)) + 2f
                }
                for (line in timeline.lines) {
                    ensureActive()
                    if (original < max) original = maxOf(original, main.advance(line.text))
                    if (rows.hasReading && phonetic < max) phonetic = maxOf(phonetic, reading.advance(line.reading))
                    if (rows.hasTranslation && translated < max)
                        translated = maxOf(translated, translation.advance(line.translation))
                    if (original >= max && (!rows.hasTranslation || translated >= max)) break
                }
                with(density) {
                    LyricMeasurements(original.toDp(), phonetic.toDp(), translated.toDp(),
                        if (translated >= max) 2 else 1)
                }
            }
        }
        val widest = measured?.let {
            maxOf(it.original, if (settings.reading) it.reading else 0.dp,
                if (settings.translation) it.translation else 0.dp)
        } ?: limit
        LyricColumns(minOf(width, minOf(widest, limit) + inset * 2), measured?.translationLines ?: 2)
    }
}

private val captionEase = CubicBezierEasing(.25f, .1f, .25f, 1f)

internal class CaptionStage(
    val type: CaptionType, val visible: Boolean, val moving: Boolean, val reserve: Dp,
    val reveal: State<Float>, val opacity: State<Float>
)

/** One transition per field for the entire list. Lazy rows entering the viewport join
 * the current phase instead of replaying a fade. Dismissed text immediately loses semantics.
 */
@Composable
internal fun captionStage(
    settings: LyricSettings, field: CaptionField, rows: LyricRows, lines: Int, motion: Boolean
): CaptionStage? {
    if (!field.present(rows)) return null
    val reading = field == CaptionField.READING
    val visible = field.shown(settings)
    val type = settings.captionType(reading, lines)
    val height = with(LocalDensity.current) { type.leading.toDp() * type.lines + 4.dp }
    if (!motion) {
        if (!visible) return null
        val one = remember { mutableFloatStateOf(1f) }
        return CaptionStage(type, true, false, height, one, one)
    }
    val transition = updateTransition(visible, label = field.label)
    val reveal = transition.animateFloat({
        tween(if (reading) 200 else 240, easing = captionEase)
    }, label = "副行展开") { if (it) 1f else 0f }
    val opacity = transition.animateFloat({
        tween(if (reading) 200 else 180, easing = captionEase)
    }, label = "副行淡入") { if (it) 1f else 0f }
    val moving = transition.currentState != visible || transition.isRunning
    if (!visible && !moving) return null
    return remember(type, visible, moving, height, reveal, opacity) {
        CaptionStage(type, visible, moving, height, reveal, opacity)
    }
}

@Composable
internal fun LyricCaption(
    text: String, stage: CaptionStage?, settings: LyricSettings, color: Color, reading: Boolean,
    softness: State<Float>? = null
) {
    if (stage == null) return
    val type = stage.type
    val extend = LocalDensity.current.fontScale > 1.15f || '\n' in text
    Box(Modifier.fillMaxWidth().clipToBounds().layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        val height = (child.height * stage.reveal.value).roundToInt().coerceAtLeast(0)
        layout(child.width, height) { child.place(0, 0) }
    }.heightIn(min = stage.reserve).padding(top = 4.dp)
        .then(if (!stage.visible) Modifier.clearAndSetSemantics { } else Modifier)
        .graphicsLayer {
            alpha = stage.opacity.value
            if (reading) translationY = -3.dp.toPx() * (1f - alpha)
        }) {
        if (text.isNotBlank()) {
            val layout = remember(text) { mutableStateOf<TextLayoutResult?>(null) }
            Text(
                text, Modifier.fillMaxWidth().lyricGlyphs(softness, layout, color),
                color = color, fontFamily = lyricFontFamily(settings.font),
                fontSize = type.size, lineHeight = type.leading, letterSpacing = 0.sp,
                fontWeight = FontWeight.Normal, textAlign = settings.textAlign,
                maxLines = if (extend) Int.MAX_VALUE else type.lines, overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout.value = it }
            )
        }
    }
}
