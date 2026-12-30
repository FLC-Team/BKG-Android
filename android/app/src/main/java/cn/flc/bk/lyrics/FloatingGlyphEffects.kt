package cn.flc.bk.lyrics

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.util.Log
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/** Desktop drop-shadow uses a clockwise angle in screen coordinates. Ignore any alpha
 * carried by an artwork sample. Only the explicit opacity controls the shadow.
 */
internal data class FloatingGlyphStyle(
    val strokePx: Float, val dx: Float, val dy: Float, val radiusPx: Float, val shadowArgb: Int
)

internal fun FloatingEffects.glyphStyle(density: Float, accent: Int?): FloatingGlyphStyle {
    val radians = Math.toRadians(shadowDirection.toDouble())
    val depth = shadowDepth * density
    val alpha = if (shadowEnabled) (shadowOpacity * 255f / 100f).roundToInt() else 0
    val rgb = accent?.takeIf { shadowColorMode == "cover" } ?: shadowColor.substring(1).toInt(16)
    return FloatingGlyphStyle(strokeWidth * density / 100f,
        (cos(radians) * depth).toFloat(), (sin(radians) * depth).toFloat(), shadowRadius * density,
        (alpha shl 24) or (rgb and 0xffffff))
}

/** Signed extra space on one physical axis. Let the shadow use existing padding first.
 * Keep at least half the available area and one glyph/line for text, even at large font scales.
 * A blur may fade at the window edge. Its halo must not displace the words.
 */
internal fun FloatingGlyphStyle.shadowInset(
    offset: Float, size: Int, before: Int, after: Int, minimum: Int
): Int {
    if (shadowArgb ushr 24 == 0 || abs(offset) < .5f) return 0
    val inner = size - before - after
    val required = ceil(abs(offset) + strokePx * .5f).toInt() - if (offset < 0f) before else after
    val extra = minOf(required, inner / 2, inner - minimum).coerceAtLeast(0)
    return if (offset < 0f) -extra else extra
}

/** A bounded alpha-only silhouette for the visible rows. Reduce only the blurred copy
 * for large radii. Reserve its filter halo before allocating, independently of text length.
 */
internal fun floatingMaskStep(width: Int, height: Int, radiusPx: Float): Int {
    require(width > 0 && height > 0 && radiusPx in 0f..Int.MAX_VALUE.toFloat())
    var step = 1
    val budget = if (radiusPx > 0f) 384 * 1024 else 1024 * 1024
    while (radiusPx / step > 20f) step *= 2
    while (true) {
        val radius = radiusPx / step
        val halo = if (radius > 0f) 2 * (ceil(4f * radius).toInt() + 2) else 0
        val w = (width - 1) / step + 1L + halo
        val h = (height - 1) / step + 1L + halo
        if (w <= 4096 && h <= 4096 && w * h <= budget) return step
        step *= 2
    }
}

/** Cache only one page. Layout supplies the same bidi runs, caption spans and fallback
 * fonts as the fill. Alpha masks keep the span colors out of the stroke and shadow.
 */
internal class FloatingGlyphEffects {
    private class Layer(val pixels: Bitmap, val bounds: RectF)
    private val outline = Paint(Paint.FILTER_BITMAP_FLAG).apply { color = 0xe6000000.toInt() }
    private val shadow = Paint(Paint.FILTER_BITMAP_FLAG)
    private var silhouette: Layer? = null
    private var blurred: Layer? = null
    private var layout: Layout? = null
    private var layoutWidth = -1
    private var first = -1
    private var last = -1
    private var limited = false

    fun reset() {
        // A hardware display list may still own a previous frame. Drop our references
        // instead of recycling a bitmap already passed to its canvas.
        silhouette = null
        blurred = null
        layout = null
    }

    fun draw(canvas: Canvas, rows: Layout, page: IntRange, style: FloatingGlyphStyle) {
        val cast = style.shadowArgb ushr 24 != 0
        if (limited || !cast && style.strokePx == 0f) return
        // TextView can widen an existing Layout in place, moving aligned lines.
        if (rows !== layout || rows.width != layoutWidth || page.first != first || page.last != last) {
            reset()
            layout = rows
            layoutWidth = rows.width
            first = page.first
            last = page.last
            try {
                prepare(rows, style, cast)
            } catch (_: OutOfMemoryError) {
                // No retry loop on the playback clock. The original layout remains usable.
                reset()
                limited = true
                Log.w("FloatingLyrics", "Glyph effects disabled for this window due to memory pressure")
                return
            }
        }
        if (cast) blurred?.let {
            shadow.color = style.shadowArgb
            canvas.drawBitmap(it.pixels, null, it.bounds, shadow)
        }
        if (style.strokePx > 0f) silhouette?.let {
            canvas.drawBitmap(it.pixels, null, it.bounds, outline)
        }
    }

    private fun prepare(rows: Layout, style: FloatingGlyphStyle, cast: Boolean) {
        var left = rows.width.toFloat()
        var right = 0f
        for (i in first..last) {
            left = minOf(left, rows.getLineLeft(i))
            right = maxOf(right, rows.getLineRight(i))
        }
        if (right <= left) return
        val margin = ceil(maxOf(rows.paint.textSize * .25f, style.strokePx)).toInt()
        val bounds = RectF(maxOf(0f, floor(left) - margin), rows.getLineTop(first).toFloat(),
            minOf(rows.width.toFloat(), ceil(right) + margin), rows.getLineBottom(last).toFloat())
        val width = bounds.width().toInt()
        val height = bounds.height().toInt()
        if (width <= 0 || height <= 0) return
        val step = floatingMaskStep(width, height, 0f)
        val softStep = if (cast) floatingMaskStep(width, height, style.radiusPx) else step
        if (style.strokePx > 0f) silhouette = Layer(mask(rows, bounds, step, style.strokePx), bounds)
        if (!cast) return
        val source = silhouette?.pixels?.takeIf { step == softStep } ?: mask(rows, bounds, softStep, style.strokePx)
        val target = RectF(bounds).apply { offset(style.dx, style.dy) }
        if (style.radiusPx == 0f) {
            blurred = Layer(source, target)
            return
        }
        val offset = IntArray(2)
        val paint = Paint().apply {
            maskFilter = BlurMaskFilter(style.radiusPx / softStep, BlurMaskFilter.Blur.NORMAL)
        }
        val pixels = try {
            source.extractAlpha(paint, offset)
        } catch (error: RuntimeException) {
            // Some Android versions report a native filter allocation failure this way.
            // Keep any existing outline and skip the failed layer for this page.
            Log.w("FloatingLyrics", "Shadow mask unavailable: " + error.javaClass.simpleName)
            return
        }
        val sx = bounds.width() / source.width
        val sy = bounds.height() / source.height
        target.offset(offset[0] * sx, offset[1] * sy)
        target.right = target.left + pixels.width * sx
        target.bottom = target.top + pixels.height * sy
        blurred = Layer(pixels, target)
    }

    /** Draw the combined silhouette before the opaque text. Never let a neighboring
     * page project onto this one, even with a large blur or a short scaled last line.
     */
    private fun mask(rows: Layout, bounds: RectF, step: Int, stroke: Float): Bitmap {
        val width = (bounds.width().toInt() - 1) / step + 1
        val height = (bounds.height().toInt() - 1) / step + 1
        val pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
        val canvas = Canvas(pixels)
        canvas.scale(width / bounds.width(), height / bounds.height())
        canvas.translate(-bounds.left, -bounds.top)
        canvas.clipRect(bounds)
        val paint = rows.paint
        val original = paint.style
        val weight = paint.strokeWidth
        val join = paint.strokeJoin
        try {
            paint.style = if (stroke > 0f) Paint.Style.FILL_AND_STROKE else Paint.Style.FILL
            paint.strokeWidth = stroke
            paint.strokeJoin = Paint.Join.ROUND
            rows.draw(canvas)
        } finally {
            paint.style = original
            paint.strokeWidth = weight
            paint.strokeJoin = join
        }
        return pixels
    }
}
