package cn.flc.bk.lyrics

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/** A temporary row before the next sung line. Its clock is the supplied playback time only. */
internal data class LyricInterval(
    val slot: Int,
    val startMs: Long,
    val endMs: Long,
    val positionMs: Long
) {
    val label get() = if (slot == 0) "前奏" else "间奏"
    val seconds get() = (endMs - positionMs + 999) / 1000
    val progress get() = (positionMs - startMs).toFloat() / (endMs - startMs)
}

/** A static countdown changes at the actual remaining-second boundary. Keep the raw
 * playback sample out of the list state so unrelated rows do not redraw on every tick.
 */
internal data class IntervalDisplay(
    val slot: Int, val label: String, val seconds: Long, val progress: Float?,
    val startMs: Long, val endMs: Long
)
internal data class LyricFrame(val index: Int, val interval: IntervalDisplay?)

internal fun LyricTimeline.screenFrame(timeMs: Long, offset: Int, animated: Boolean): LyricFrame {
    val index = activeIndex(timeMs, offset)
    val interval = rows.interval(timeMs, index, offset, calibrated = true)?.let {
        IntervalDisplay(it.slot, it.label, it.seconds, if (animated) it.progress else null, it.startMs, it.endMs)
    }
    return LyricFrame(index, interval)
}

/** Preserve all source indices, including empty timestamps used by the floating window.
 * Index non-empty rows once so a long run of instrumental markers never costs a scan per tick.
 */
internal class LyricRows(private val lines: List<LyricLine>) {
    private val indices = IntArray(lines.size)
    // A shorter answering voice can finish before the held KRC row above it.
    // Cache the latest end so finding a break never scans backwards on a frame.
    private val krcEnds = LongArray(lines.size)
    var size = 0
        private set
    var hasTranslation = false
        private set
    var hasReading = false
        private set

    init {
        lines.forEachIndexed { index, line ->
            // Presence belongs to the whole selected version, not the current verse.
            if (!hasTranslation && line.translation.isNotBlank()) hasTranslation = true
            if (!hasReading && line.reading.isNotBlank()) hasReading = true
            if (line.text.isNotBlank() || line.translation.isNotBlank() || line.reading.isNotBlank()) {
                indices[size] = index
                val end = if (line.hasKrcTiming) line.lastWordEndMs else null
                krcEnds[size] = maxOf(krcEnds.getOrNull(size - 1) ?: Long.MIN_VALUE, end ?: Long.MIN_VALUE)
                size++
            }
        }
    }

    private fun search(source: Int) = indices.binarySearch(source, 0, size)

    /** The first layout and subsequent following share the same list coordinate.
     * An intro or interlude inserts its own row before the next sung line.
     */
    fun target(frame: LyricFrame): Int = frame.interval?.slot ?: target(frame.index)

    /** Blank markers outside a long break point forward, without showing a phantom lyric. */
    fun target(source: Int): Int {
        val at = search(source)
        return if (at >= 0) at else (-at - 1).coerceAtMost((size - 1).coerceAtLeast(0))
    }

    /** A negative key identifies the temporary progress row. Other keys remain stable on insertion. */
    fun sourceAt(row: Int, slot: Int?): Int = when {
        row == slot -> -1
        slot != null && row > slot -> indices[row - 1]
        else -> indices[row]
    }

    /** Full-screen eligibility follows the displayed timestamps, including the clamp at
     * zero. The floating view keeps its source-based cut-off. Blank markers never split a gap.
     */
    fun interval(positionMs: Long, source: Int, offsetMs: Int, calibrated: Boolean = false): LyricInterval? {
        val at = search(source)
        val next = if (at >= 0) at + 1 else -at - 1
        if (next >= size) return null
        val following = lines[indices[next]]
        val end = following.seekMs(offsetMs)
        val thresholdEnd = if (calibrated) end else following.startMs
        val start = if (next == 0) {
            if (thresholdEnd <= MAX_LYRIC_ESTIMATE_MS) return null
            0L
        } else {
            val line = lines[indices[next - 1]]
            val onset = if (calibrated) line.seekMs(offsetMs) else line.startMs
            if (thresholdEnd - onset <= MAX_LYRIC_ESTIMATE_MS ||
                line.text.isBlank() || following.text.isBlank() ||
                isLyricCredit(line.text) || isLyricCredit(following.text)) return null
            val finish = line.sungUntilMs
                ?: if (line.krc || line.hasSourceWords) return null else line.startMs + LYRIC_FALLBACK_MS
            // Neither view may enter an instrumental break while an earlier KRC voice is held.
            val lastVoice = maxOf(finish, krcEnds[next - 1])
            (lastVoice - offsetMs.coerceIn(-500, 500)).coerceAtLeast(0L)
        }
        if (end - start < 1_000 || positionMs !in start until end) return null
        return LyricInterval(next, start, end, positionMs)
    }
}

/** Only rows that leave room for two neighbours contribute to the shared wheel pitch.
 * Keep that minimum even during a fallback so switching modes cannot resize the list.
 */
internal fun lyricPitch(previous: Int, measured: Int, viewport: Int): Int =
    if (measured > previous && measured <= viewport / 3) measured else previous

/** The desktop names the opening by the pivot side. An explicit side survives a pane swap. */
internal fun wheelMirrored(opening: String, paneOnRight: Boolean) = when (opening) {
    "left" -> false
    "right" -> true
    else -> paneOnRight
}

/** A short line must settle before its successor. Time is sampled only when the target changes. */
internal enum class WheelPace(
    val ms: Int, val x1: Float, val y1: Float, val x2: Float, val y2: Float
) {
    OLD(450, .22f, 1f, .36f, 1f),
    SOFT(440, .28f, .1f, .28f, 1f),
    BRISK(320, .24f, .22f, .22f, 1f);

    fun duration(remainingMs: Long?): Int = if (remainingMs == null) ms
        else minOf(ms, (remainingMs.coerceAtLeast(0) * .62).toInt())

    companion object {
        fun from(name: String) = when (name) {
            "old" -> OLD
            "soft" -> SOFT
            else -> BRISK
        }
    }
}

/** Time to the next visual change, including an upcoming instrumental break or its end.
 * Work on indexed rows so a long run of blank timestamps never delays the transition.
 */
internal fun LyricTimeline.wheelRemaining(
    frame: LyricFrame, timeMs: Long, offset: Int, durationMs: Long = 0L
): Long? {
    if (rows.size == 0) return null
    val display = frame.interval
    val slot = display?.slot ?: rows.target(frame.index).let {
        if (rows.sourceAt(it, null) <= frame.index) it + 1 else it
    }
    val tail = durationMs.takeIf { it > 0L }?.let { (it - timeMs).coerceAtLeast(0L) }
    if (slot !in 0 until rows.size) return tail
    val end = lines[rows.sourceAt(slot, null)].seekMs(offset)
    val bridge = if (display == null) rows.interval(end - 1, frame.index, offset, calibrated = true) else null
    val remaining = (bridge?.startMs ?: end) - timeMs
    return if (tail != null) minOf(remaining, tail) else remaining
}

private data class WheelFit(val count: Int, val angle: Double, val radius: Double)

/** Fit entire rectangles, including annotations and the touch target. The inner edge needs
 * at least one row of clearance. The far edge must stay within the available half-height.
 * Reduce angle first, then remove one neighbour on each side. A short pane stays linear.
 */
private fun fitWheel(width: Double, height: Int, row: Double, arc: Int, spacing: Int, inset: Double): WheelFit? {
    val available = (height - row) / 2
    if (width <= 0 || available <= row) return null
    val spread = (spacing - 100) / 50.0
    val requested = (2 + (arc - 36) / 36.0).roundToInt()
    for (count in requested downTo 1) {
        // Compress the extra gap in a very short pane, but never the actual row.
        val gap = minOf(row * spacing / 100, if (count == 1) (row + available) / 2 else available)
        if (count * gap > available) continue
        val floor = when (count) {
            1 -> 4
            2 -> 12
            else -> 20
        }
        val ceiling = minOf(72, arc * 2 / count)
        fun at(step: Double): WheelFit? {
            val outerAngle = count * step
            val minRadius = width / 2 + gap / (2 * tan(step / 2))
            val maxRadius = available / sin(outerAngle) - width / 2
            if (minRadius > maxRadius) return null
            // The desktop spreads the radius within the feasible interval for this step.
            val radius = minRadius + (maxRadius - minRadius) * (.25 + .7 * spread)
            // At the pivot side a rotated corner can pass the edge of the pane. Use only
            // the existing horizontal padding, preserving the text width across mode changes.
            val inward = (radius - width / 2) * (1 - cos(outerAngle)) + row / 2 * sin(outerAngle)
            if (inward > inset * cos(outerAngle)) return null
            return WheelFit(count, step, radius)
        }
        for (quarter in ceiling downTo floor) {
            val step = Math.toRadians(quarter / 4.0)
            val widest = at(step) ?: continue
            // A very short phone pane can fit only one neighbour. Keep the arc slider
            // responsive there even when every setting would hit the same safety cap.
            if (count == 1 && height < row * 7) {
                return at(step * (.55 + .45 * (arc - 36) / 108)) ?: widest
            }
            return widest
        }
        // An unusually wide, shallow landscape pane may have less than one degree
        // of travel, but still fit three full touch targets.
        if (count == 1) for (quarter in 3 downTo 1) {
            at(Math.toRadians(quarter / 4.0))?.let { return it }
        }
    }
    return null
}

/** Every row rotates about one pivot, including during a drag or a change of line. */
internal class LyricWheel(
    width: Int, height: Int, pitch: Int, val mirrored: Boolean = false,
    arcDegrees: Int = 54, spacingPercent: Int = 120, insetPx: Int = (pitch * .3).roundToInt()
) {
    private val direction = if (mirrored) -1 else 1
    private val row = pitch.coerceAtLeast(1).toDouble()
    private val fit = fitWheel(width.toDouble(), height, row, arcDegrees.coerceIn(36, 144),
        spacingPercent.coerceIn(100, 150), insetPx.coerceAtLeast(0).toDouble())
    val neighbours = fit?.count ?: 0
    private val step = fit?.angle ?: 0.0
    private val radius = fit?.radius ?: 0.0
    private fun radians(distance: Float) = distance / row * step
    private fun center(distance: Float) = radius * sin(radians(distance))

    fun degrees(distance: Float) = direction * Math.toDegrees(radians(distance)).toFloat()
    fun x(distance: Float) = direction * (radius * (cos(radians(distance)) - 1)).toFloat()
    fun y(distance: Float) = (center(distance) - distance).toFloat()
    fun canFocus(distance: Float) = abs(distance) <= neighbours * row + 1
    fun opacity(distance: Float): Float {
        if (!distance.isFinite()) return 0f
        // Keep the extra visual row as it turns into view. Only the fitted arc
        // receives touch, keyboard or accessibility actions (see canFocus).
        val edge = ((neighbours + 1.0 - abs(distance) / row) / if (neighbours > 0) .85 else .5)
            .toFloat().coerceIn(0f, 1f)
        return edge * edge * (3f - 2f * edge)
    }
}
