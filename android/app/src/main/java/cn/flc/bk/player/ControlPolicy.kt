package cn.flc.bk.player

/** Unknown or absent settings from older backups use the original five-button layout. */
internal data class ControlPreferences(
    val compact: Boolean = false,
    val autoHide: Boolean = false,
    val background: PlayerBackground = PlayerBackground(),
    val show: Boolean = true
) {
    val density: String get() = if (compact) "compact" else "full"

    companion object {
        fun from(density: String?, autoHide: Boolean) =
            ControlPreferences(compact = density == "compact", autoHide = autoHide)
    }
}

internal const val CONTROLS_IDLE_MS = 3_000L

/** A stable pause can time out just like playback. During buffering, an interruption,
 * a menu or a scrub the controls must stay available. Screen readers always take priority.
 */
internal fun PlaybackState.allowControlTimeout(
    preferences: ControlPreferences,
    foreground: Boolean,
    reading: Boolean,
    busy: Boolean
): Boolean = preferences.show && preferences.autoHide && foreground && !reading && !busy &&
    playing == playWhenReady && current != null && pending == null && error == null && !changingQuality && !interrupted

/** Based on uptime, independent of track position. Repeated mouse motion need not restart a coroutine. */
internal class ControlClock {
    private var lastInteraction = 0L

    fun restart(now: Long) {
        lastInteraction = now
    }

    fun remaining(now: Long, timeout: Long): Long =
        (timeout - (now - lastInteraction).coerceAtLeast(0L)).coerceAtLeast(0L)
}
