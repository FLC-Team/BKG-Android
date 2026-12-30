package cn.flc.bk.lyrics

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.view.animation.PathInterpolator
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

/** Visible text bounds relative to the top of the transparent window. The split is the
 * first secondary row, or the bottom of the text if the page has no secondary row.
 */
internal data class FloatingStage(
    val width: Int, val height: Int, val top: Float, val split: Float, val bottom: Float,
    val primaryLeft: Float, val secondaryLeft: Float, val alignment: Float
)

internal data class FloatingShift(
    val exitY: Float, val entryY: Float, val entryX: Float, val scale: Float, val secondaryY: Float
)

/** Desktop lyricLineMotion.js lifts the actual next line, never an annotation that
 * happens to have the same spelling. Text origins include gravity, RTL and wrapping.
 */
internal fun FloatingStage.shiftTo(target: FloatingStage, promote: Boolean, gap: Float): FloatingShift {
    val lift = promote && split < bottom
    val enter = target.height - target.top + gap
    val exit = -(if (lift) split else bottom) - gap
    if (!lift) return FloatingShift(exit, enter, 0f, 1f, enter)
    val x = secondaryLeft + (target.width - width) * alignment - .8f * target.primaryLeft
    val y = (split + bottom - target.top - target.split) * .5f
    return FloatingShift(exit, y, x, .8f, target.height - target.split + gap)
}

/** Short-lived recording of the previous text only. No underlying app pixels, additional
 * windows, timers between lines, or retiring Android views with accessible/clickable text.
 */
internal class FloatingLineMotion(
    val previous: FloatingStage,
    private val promote: Boolean,
    blur: Boolean,
    private val density: Float,
    capture: (Canvas) -> Unit
) {
    private val old = Picture().apply {
        val canvas = beginRecording(previous.width, previous.height)
        try {
            if (promote) canvas.clipRect(0f, 0f, previous.width.toFloat(), previous.split)
            capture(canvas)
        } finally {
            endRecording()
        }
    }
    private val layers = if (blur && Build.VERSION.SDK_INT >= 31) SoftLayers(density) else null
    private val animator = ValueAnimator.ofFloat(0f, 1f)
    var progress = 0f
        private set
    var liveHeight = 0
    var held = false

    fun start(invalidate: () -> Unit, end: () -> Unit) {
        if (animator.isStarted) return
        animator.duration = 320
        animator.interpolator = PathInterpolator(.25f, .65f, .3f, 1f)
        animator.addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) = end()
        })
        animator.start()
    }

    fun stop() {
        animator.removeAllUpdateListeners()
        animator.removeAllListeners()
        animator.cancel()
    }

    /** All three layers share a single easing value. Only the current document is
     * repainted, using the live word position and the existing stroke and shadow.
     */
    fun draw(canvas: Canvas, target: FloatingStage, paint: (Canvas) -> Unit) {
        val offset = previous.shiftTo(target, promote, 2 * density)
        val t = progress
        val left = 1f - t
        val height = maxOf(target.height, previous.height)
        val width = maxOf(target.width, previous.width)
        fun layer(index: Int, alpha: Float, softness: Float, x: Float, y: Float, zoom: Float,
                  block: (Canvas) -> Unit) {
            if (alpha <= 0f) return
            val mark = canvas.save()
            try {
                canvas.translate(x, y)
                canvas.scale(zoom, zoom, 0f, (target.top + target.split) * .5f)
                if (Build.VERSION.SDK_INT >= 31 && layers != null && canvas.isHardwareAccelerated) {
                    layers.draw(canvas, index, width, height, alpha, softness, block)
                } else {
                    if (alpha < 1f) canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(),
                        (alpha * 255f).roundToInt())
                    block(canvas)
                }
            } finally {
                canvas.restoreToCount(mark)
            }
        }
        layer(0, left, t, (target.width - previous.width) * previous.alignment, offset.exitY * t, 1f) {
            it.drawPicture(old)
        }
        val split = promote && target.split < target.bottom
        layer(1, if (promote) 1f else t, left, offset.entryX * left, offset.entryY * left,
            1f - left * (1f - offset.scale)) {
            if (split) it.clipRect(0f, 0f, width.toFloat(), target.split)
            paint(it)
        }
        if (split) layer(2, t, left, 0f, offset.secondaryY * left, 1f) {
            it.clipRect(0f, target.split, width.toFloat(), height.toFloat())
            paint(it)
        }
    }
}

/** Independent filters preserve the existing glyph shadow. Limit the cache to the
 * desktop's 0–3 dp range in eighth-dp steps and release it when this transition ends.
 */
@RequiresApi(31)
private class SoftLayers(private val density: Float) {
    private val effects = arrayOfNulls<RenderEffect>(25)
    private val nodes = Array(3) { RenderNode("floating-lyric-$it") }

    fun draw(canvas: Canvas, index: Int, width: Int, height: Int, alpha: Float, softness: Float,
             block: (Canvas) -> Unit) {
        val node = nodes[index]
        node.setPosition(0, 0, width, height)
        node.setAlpha(alpha)
        val step = (softness * 24).roundToInt().coerceIn(0, 24)
        if (step != 0 && effects[step] == null) {
            val radius = step * density / 8
            effects[step] = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL)
        }
        node.setRenderEffect(effects[step])
        val layer = node.beginRecording()
        try {
            block(layer)
        } finally {
            node.endRecording()
        }
        canvas.drawRenderNode(node)
    }
}
