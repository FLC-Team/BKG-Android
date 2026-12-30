package cn.flc.bk

import androidx.compose.ui.unit.IntRect
import kotlin.math.roundToInt

/** Window-relative pixels. A separating fold may be a zero-width line. */
internal data class FoldBarrier(val bounds: IntRect, val vertical: Boolean)

internal data class SafePanes(val primary: IntRect, val secondary: IntRect? = null)

/** Partition the already inset window. Ignore stale features outside the viewport, including
 * the part covered by the keyboard. Never infer a physical separator from width or aspect ratio.
 */
internal fun safePanes(viewport: IntRect, barriers: List<FoldBarrier>, density: Float): SafePanes {
    if (barriers.isEmpty() || viewport.isEmpty) return SafePanes(viewport)
    var areas = listOf(viewport)
    for ((bounds, vertical) in barriers) {
        if (bounds.right < bounds.left || bounds.bottom < bounds.top) continue
        areas = areas.flatMap { area ->
            if (bounds.right <= area.left || bounds.left >= area.right ||
                bounds.bottom <= area.top || bounds.top >= area.bottom) return@flatMap listOf(area)
            val parts = if (vertical) listOf(
                area.copy(right = bounds.left), area.copy(left = bounds.right)
            ) else listOf(
                area.copy(bottom = bounds.top), area.copy(top = bounds.bottom)
            )
            parts.filterNot { it.isEmpty }.ifEmpty { listOf(area) }
        }
    }
    val wideEnough = (280 * density).roundToInt()
    val tallEnough = (216 * density).roundToInt()
    val usable = areas.filter { it.width >= wideEnough && it.height >= tallEnough }
    if (usable.size < 2) return SafePanes(usable.firstOrNull() ?: areas.maxBy { it.width.toLong() * it.height })
    // Keep the first reading pane stable even when system bars make the opposite side slightly larger.
    val main = usable.first()
    return SafePanes(main, usable.drop(1).maxBy { it.width.toLong() * it.height })
}
