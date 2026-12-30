package cn.flc.bk.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One result per confirmed media item, including a negative result. Media IDs are
 * random per resolution; the song ID alone would confuse two files or qualities.
 * Only the main looper can replace the owner. PCM remains inside the IO decoder.
 */
internal class TrailingSilence {
    private var item: String? = null
    private var duration = 0L
    private var job: Job? = null
    var skipAt: Long? = null
        private set

    fun clear() {
        job?.cancel()
        job = null
        item = null
        skipAt = null
    }

    fun analyze(scope: CoroutineScope, id: String, length: Long, read: suspend () -> Long?) {
        if (item == id && duration == length) return
        clear()
        item = id
        duration = length
        job = scope.launch {
            val result = read()
            if (isActive && item == id && duration == length) skipAt = result
        }
    }
}

/** Only measured natural playback counts. A seek, gap in sampling, pause, drag or
 * focus interruption needs new evidence. A failed automatic choice cannot be retried
 * by the next tick or by the old player's later ENDED callback.
 */
internal class TailAdvance {
    private var natural = 0L
    var issued = false
        private set

    fun reset() {
        issued = false
        natural = 0L
    }

    fun observe(previous: Long?, position: Long, skipAt: Long?, eligible: Boolean): Boolean {
        val delta = if (previous != null) position - previous else 0L
        if (!eligible || issued || previous == null || delta !in 0L..999L) {
            natural = 0L
            return false
        }
        natural = (natural + delta).coerceAtMost(250L)
        return skipAt != null && delta > 0 && natural >= 250L && position >= skipAt
    }

    fun claim() {
        issued = true
    }
}
