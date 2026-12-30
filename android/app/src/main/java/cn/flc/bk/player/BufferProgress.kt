package cn.flc.bk.player

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Sample the same decoder once per idle window. Only a new buffered high-water
 * mark buys another full window. The owner cancels this wait on a seek, pause,
 * focus change or replacement, so a stale decoder is never needed after cancellation.
 */
internal suspend fun awaitBufferTimeout(idleMs: Long = 15_000L, bufferedPosition: () -> Long) {
    require(idleMs > 0)
    currentCoroutineContext().ensureActive()
    var highWater = bufferedPosition().coerceAtLeast(0L)
    while (true) {
        delay(idleMs)
        val position = bufferedPosition()
        if (position <= highWater) return
        highWater = position
    }
}
