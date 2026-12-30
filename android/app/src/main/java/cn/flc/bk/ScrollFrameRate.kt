package cn.flc.bk

import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.Window
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource

internal val LocalScrollFrameRate = staticCompositionLocalOf<ScrollFrameRate?> { null }

/** Use an actual supported rate on older displays, including fractional 119.88 Hz modes.
 * Prefer the first mode reaching 120 Hz and leave faster active displays alone.
 */
internal fun scrollRefreshRate(rates: List<Float>, current: Float): Float {
    val candidates = rates.filter { it.isFinite() && it > 60.5f }
    val target = candidates.filter { it >= 119.5f }.minOrNull() ?: candidates.maxOrNull() ?: return 0f
    return if (current > target + .5f) 0f else target
}

/** One hint for the whole Compose window. Nested scrolling includes the inertial tail.
 * The thumb also calls moved() because requestScrollToItem bypasses nested scroll.
 * Keep a single delayed callback across continuous scrolls, even with two visible panes.
 */
internal class ScrollFrameRate(private val view: View, private val window: Window) :
    NestedScrollConnection, Runnable {
    private var raisedView = false
    private var windowRate = 0f
    private var expires = 0L
    private var enabled = false

    fun enable() { enabled = true }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (consumed != Offset.Zero) moved()
        return Offset.Zero
    }

    fun moved() {
        if (!enabled) return
        val running = expires != 0L
        expires = SystemClock.uptimeMillis() + 180L
        if (running) return
        request()
        view.postDelayed(this, 180L)
    }

    override fun run() {
        val remaining = expires - SystemClock.uptimeMillis()
        if (remaining > 0) view.postDelayed(this, remaining) else release()
    }

    fun disable() {
        enabled = false
        view.removeCallbacks(this)
        release()
    }

    private fun release() {
        expires = 0L
        if (Build.VERSION.SDK_INT >= 35 && raisedView &&
            view.requestedFrameRate == View.REQUESTED_FRAME_RATE_CATEGORY_HIGH) {
            view.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
        }
        raisedView = false
        val live = window.attributes
        if (windowRate > 0f && live.preferredRefreshRate == windowRate) {
            live.preferredRefreshRate = 0f
            window.attributes = live
        }
        windowRate = 0f
    }

    /** Preserve another owner's explicit preference, also if it changes during a fling. */
    private fun request() {
        val params = window.attributes
        if (params.preferredDisplayModeId != 0 || params.preferredRefreshRate != 0f) return
        // CATEGORY_DEFAULT is NaN. Some API 35 devices lack adaptive refresh and
        // ignore View votes, so also use a supported window rate on multi-mode screens.
        if (Build.VERSION.SDK_INT >= 35 && view.requestedFrameRate.isNaN()) {
            view.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            raisedView = true
        }
        val display = view.display ?: return
        val mode = display.mode
        val rates = display.supportedModes.filter {
            it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight
        }.map { it.refreshRate }
        if (rates.size < 2 && display.refreshRate >= mode.refreshRate - .5f) return
        windowRate = scrollRefreshRate(rates, display.refreshRate)
        if (windowRate == 0f) return
        params.preferredRefreshRate = windowRate
        window.attributes = params
    }
}
