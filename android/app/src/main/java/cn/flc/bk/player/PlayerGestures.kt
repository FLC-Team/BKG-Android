package cn.flc.bk.player

import kotlin.math.abs
import kotlin.math.roundToLong

/** Once a horizontal scrub owns the pointer, lifting changes the scale of future
 * deltas only. Going straight up after a short drag is still the old cancel gesture.
 */
internal class PrecisionScrub(
    private val duration: Long, private val inset: Float, width: Float,
    private val step: Float, private val slop: Float
) {
    private val span = (width - inset * 2).coerceAtLeast(1f)
    private var lastX: Float? = null
    private var firstFineX: Float? = null
    private var movedFine = false
    private var position = 0.0
    var scale = 1
        private set

    fun update(x: Float, lift: Float): Long {
        val previous = lastX
        if (previous == null) {
            position = ((x - inset) / span).coerceIn(0f, 1f).toDouble() * duration
        } else {
            val band = when {
                lift >= step * 3 -> 10
                lift >= step * 2 -> 4
                lift >= step -> 2
                else -> 1
            }
            // A small dead zone only on descent keeps a hovering finger in the same band.
            val floor = when (scale) { 10 -> 3; 4 -> 2; 2 -> 1; else -> 0 }
            if (band >= scale || lift < step * floor - slop) scale = band
            if (scale > 1) {
                val from = firstFineX ?: x.also { firstFineX = it }
                if (abs(x - from) >= slop) movedFine = true
            } else {
                firstFineX = null
                movedFine = false
            }
            position = (position + (x - previous).toDouble() * duration / span / scale)
                .coerceIn(0.0, duration.toDouble())
        }
        lastX = x
        return position.roundToLong()
    }

    fun canRelease(drag: PlayerDrag) =
        drag.canSeek || drag.axis == PlayerAxis.Horizontal && scale > 1 && movedFine
}

/** Use elapsed time rather than pointer event cadence, so a stationary hold and
 * a shaky finger advance identically. Never drag into the next recording.
 */
internal fun heldPosition(start: Long, direction: Int, duration: Long, elapsed: Long): Long {
    val ms = elapsed.coerceIn(0L, 86_400_000L)
    val delta = 2_000L + minOf(ms, 1_500) * 4 + (ms - 1_500).coerceIn(0, 2_500) * 12 +
        (ms - 4_000).coerceAtLeast(0) * 30
    return (start + direction * delta).coerceIn(0, (duration - 1).coerceAtLeast(0))
}

/** Only predict a natural continuation. A user seek or a pending load owns the display. */
internal fun PlaybackState.approachingEnd(stopAtEnd: Boolean): Boolean =
    !stopAtEnd && mode != PlayMode.SINGLE && playing && playWhenReady && current != null &&
        pending == null && failed == null && !interrupted && !changingQuality && !rebuffering &&
        durationMs >= 12_000 && (durationMs - positionMs) in 1L..6_000L
