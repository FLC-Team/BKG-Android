package cn.flc.bk.player

import androidx.compose.ui.geometry.Rect
import kotlin.math.abs

internal enum class PlayerAxis { Horizontal, Vertical }

/** Distances are measured from the original pointer, not the moving graphics layer. */
internal class PlayerDrag(private val slop: Float) {
    var axis: PlayerAxis? = null
        private set
    var distance: Float = 0f
        private set
    private var across = 0f
    private var moved = false

    /** Taking a diagonal path back to the start must not turn a cancelled drag into a tap. */
    val canSeek: Boolean
        get() = !moved || axis == PlayerAxis.Horizontal && (abs(across) <= slop || abs(distance) > abs(across))

    /** Lock only after a clear intent. Reversing a gesture can bring it back below the commit threshold. */
    fun move(x: Float, y: Float) {
        if (axis == null) {
            if (x * x + y * y > slop * slop) moved = true
            if (maxOf(abs(x), abs(y)) <= slop) return
            axis = when {
                abs(x) > abs(y) * 1.2f -> PlayerAxis.Horizontal
                abs(y) > abs(x) * 1.2f -> PlayerAxis.Vertical
                else -> return
            }
        }
        distance = if (axis == PlayerAxis.Horizontal) x else y
        across = if (axis == PlayerAxis.Horizontal) y else x
    }

    /** A diagonal finish, an unsupported direction or a system cancellation must not dispatch a transport. */
    fun released(threshold: Float): Int {
        if (axis == null || abs(distance) <= threshold || abs(distance) <= abs(across)) return 0
        return if (distance > 0f) 1 else -1
    }

    /** The same travel distance is used for expanding and collapsing, regardless of which surface was touched. */
    fun progress(from: Float, travel: Float): Float {
        if (axis != PlayerAxis.Vertical || travel <= 0f) return from
        return (from - distance / travel).coerceIn(0f, 1f)
    }
}

internal fun playerMotionAllowed(animations: Boolean, lowPower: Boolean, reading: Boolean, foreground: Boolean) =
    animations && !lowPower && !reading && foreground

/** Rebase at the last visible bounds when a tablet rail or pinned queue changes the destination mid-flight. */
internal class CoverRoute {
    private var origin: Rect? = null
    private var destination: Rect? = null
    private var last: Rect? = null
    private var lastAmount = 0f
    private var pivot: Rect? = null
    private var at = 0f

    fun frame(from: Rect, to: Rect, amount: Float, expanded: Boolean): Rect {
        if (amount == 0f || amount == 1f && expanded) pivot = null
        else if (origin != from || destination != to) {
            at = lastAmount
            pivot = last?.takeIf { at > 0f && (at < 1f || !expanded) }
        }
        origin = from
        destination = to
        val held = pivot
        lastAmount = amount
        return when {
            held == null -> between(from, to, amount)
            amount <= at -> between(from, held, amount / at)
            else -> between(held, to, (amount - at) / (1f - at))
        }.also { last = it }
    }

    private fun between(a: Rect, b: Rect, t: Float): Rect {
        if (t <= 0f) return a
        if (t >= 1f) return b
        fun mix(first: Float, last: Float) = first + (last - first) * t
        return Rect(mix(a.left, b.left), mix(a.top, b.top), mix(a.right, b.right), mix(a.bottom, b.bottom))
    }
}

/** A failed pending preview returns toward the confirmed cover. No direction is invented for direct picks. */
internal fun TrackChange.rollback(): TrackChange = when (this) {
    TrackChange.PREVIOUS -> TrackChange.NEXT
    TrackChange.NEXT -> TrackChange.PREVIOUS
    else -> TrackChange.AUTO
}
