package cn.flc.bk.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-thread leases cover split windows and floating lyrics independently. Keep no View references. */
internal object PlaybackDisplay {
    private var readers = 0
    private val requested = MutableStateFlow(false)
    val visible = requested.asStateFlow()

    fun observe(): AutoCloseable {
        var open = true
        readers++
        requested.value = true
        return AutoCloseable {
            if (open) {
                open = false
                readers--
                requested.value = readers > 0
            }
        }
    }
}

/** A foreground lyric row holds only two numbers, never the queue or a decoder. The player
 * validates them on every read, including when a seek or replay reuses the same source.
 */
internal class LyricClock(private val turn: Long, private val seek: Long) : () -> Long? {
    fun accepts(currentTurn: Long, currentSeek: Long) =
        turn != 0L && turn == currentTurn && seek == currentSeek

    override fun invoke(): Long? = Playback.lyricPosition(this)
}

internal fun PlaybackState.canSampleWords() =
    playbackTurn != 0L && sessionActive && playing && playWhenReady && !interrupted && !lowPower

internal const val PREPARE_LEAD_MS = 20_000L

/** UI progress needs 100 ms updates. When no surface reads it, keep audio events synchronous
 * and sample at most a second apart. Wake at the preload boundary and well before the 600 ms
 * crossfade so the consecutive-position guard still observes normal progression.
 */
internal fun progressDelayMs(visible: Boolean, duration: Long, position: Long, skipAt: Long? = null): Long {
    if (visible) return 100L
    if (duration <= 0 || position !in 0 until duration) return 1_000L
    val remaining = duration - position
    val boundary = when {
        remaining > PREPARE_LEAD_MS -> PREPARE_LEAD_MS
        remaining > 2_000 -> 2_000L
        else -> return 100L
    }
    // Gather at least 250 ms of consecutive progress before a confirmed silent tail.
    val wake = if (skipAt == null) remaining - boundary else minOf(remaining - boundary, skipAt - position - 1_000L)
    return wake.coerceIn(100L, 1_000L)
}
