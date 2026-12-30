package cn.flc.bk.lyrics

import android.content.Context
import android.content.res.Configuration
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** A small transparent touch target for the actual text, never a screen-width strip.
 * The window manager aligns the wrap-content bounds, so short lines keep the chosen edge.
 */
internal class FloatingBar(context: Context, private val resize: () -> Unit = {}) : FrameLayout(context) {
    val line = FloatingLyricText(context)
    val horizontal get() = Gravity.getAbsoluteGravity(line.gravity, layoutDirection) and Gravity.HORIZONTAL_GRAVITY_MASK

    init {
        background = null
        val inset = dp(4)
        line.setPadding(inset, 0, inset, 0)
        line.minWidth = dp(48)
        line.setAccessibilityDelegate(object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "长句翻页"))
            }
        })
        addView(line, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val screen = resources.displayMetrics.widthPixels
        val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) screen
            else MeasureSpec.getSize(widthMeasureSpec)
        val cap = minOf(available, dp(480), (screen - dp(24)).coerceAtLeast(1))
        super.onMeasure(MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST), heightMeasureSpec)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        requestLayout()
        post { if (isAttachedToWindow) resize() }
    }
}

/** Keep drag displacement in physical screen coordinates, independently of text alignment.
 * Android interprets x from the right edge for RIGHT and relative to center for CENTER.
 */
internal fun floatingX(horizontal: Int, screen: Int, width: Int, inset: Int, displacement: Int): Int {
    val room = (screen - width).coerceAtLeast(0)
    return when (horizontal) {
        Gravity.LEFT -> (inset + displacement).coerceIn(0, room)
        Gravity.RIGHT -> (inset - displacement).coerceIn(0, room)
        else -> displacement.coerceIn(-room / 2, room / 2)
    }
}
