package cn.flc.bk.widget

/** Minimum content area in dp, excluding any padding imposed by the launcher. */
internal enum class WidgetSize(val width: Int, val height: Int) {
    NARROW(168, 96),
    COMPACT(234, 96),
    LARGE(270, 152);

    companion object {
        fun fitting(width: Int, height: Int): WidgetSize = when {
            width >= LARGE.width && height >= LARGE.height -> LARGE
            width >= COMPACT.width -> COMPACT
            else -> NARROW
        }
    }
}

internal data class WidgetOrientations(val portrait: WidgetSize, val landscape: WidgetSize)

/** Before Android 12 launchers report the narrow/tall and wide/short extents per widget.
 * A missing upper bound can only promise the lower bound. Unknown or contradictory
 * dimensions must never force a layout that needs more space than the host can provide.
 */
internal fun widgetOrientations(
    minWidth: Int = 0, maxWidth: Int = 0, minHeight: Int = 0, maxHeight: Int = 0
): WidgetOrientations {
    fun lower(min: Int, max: Int) = if (max > 0) minOf(min, max) else min
    fun upper(min: Int, max: Int) = if (max > 0) max else min
    return WidgetOrientations(
        portrait = WidgetSize.fitting(lower(minWidth, maxWidth), upper(minHeight, maxHeight)),
        landscape = WidgetSize.fitting(upper(minWidth, maxWidth), lower(minHeight, maxHeight))
    )
}
