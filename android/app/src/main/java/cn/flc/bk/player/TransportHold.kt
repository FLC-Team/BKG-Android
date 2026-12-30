package cn.flc.bk.player

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.GestureCue
import cn.flc.bk.rememberGestureFeedback
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Resolve a touch tap and a hold in the same pass. The underlying icon keeps
 * its press ripple, keyboard, mouse and accessibility actions.
 * Before timeout a drag belongs to the strip. After timeout consume even a
 * cancelled release, so it cannot turn into a skip or a play/pause click.
 */
@Composable
internal fun Modifier.holdButton(
    label: String, tap: () -> Unit, accessible: () -> Boolean, perform: suspend () -> Unit,
    finish: (Boolean) -> Unit = {}
): Modifier {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val window = LocalWindowInfo.current
    val active by rememberUpdatedState(LocalPlayerActive.current && lifecycle == Lifecycle.State.RESUMED &&
        !LocalPlayerReading.current && window.isWindowFocused)
    val feedback by rememberUpdatedState(rememberGestureFeedback())
    val start by rememberUpdatedState(perform)
    val click by rememberUpdatedState(tap)
    val end by rememberUpdatedState(finish)
    return semantics { onLongClick(label, accessible) }.pointerInput(label) {
        coroutineScope {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (!active || down.isConsumed || down.type == PointerType.Mouse) return@awaitEachGesture
                var claimed = false
                var commit = false
                val timeout = viewConfiguration.longPressTimeoutMillis
                val owner = start
                val release = end
                val timer = launch {
                    delay(timeout)
                    if (!active || !window.isWindowFocused) return@launch
                    claimed = true
                    feedback(GestureCue.Hold)
                    owner()
                }
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val point = event.changes.singleOrNull()
                        if (point == null || point.id != down.id || point.isConsumed) {
                            if (claimed || point == null) event.changes.forEach { it.consume() }
                            break
                        }
                        val distance = (point.position - down.position).getDistance()
                        if (!claimed) {
                            if (!point.pressed) {
                                val tapped = event.type == PointerEventType.Release && point.changedToUp() &&
                                    distance <= viewConfiguration.touchSlop && active && window.isWindowFocused
                                point.consume()
                                if (tapped) click()
                                break
                            }
                            if (distance > viewConfiguration.touchSlop) break
                            continue
                        }
                        val up = point.changedToUp()
                        point.consume()
                        if (!active || !window.isWindowFocused || distance > 32.dp.toPx()) break
                        if (!point.pressed) {
                            commit = up
                            break
                        }
                    }
                } finally {
                    timer.cancel()
                    if (claimed) release(commit && active && window.isWindowFocused)
                }
            }
        }
    }
}

@Composable
internal fun Modifier.timerHold(open: () -> Unit): Modifier =
    holdButton("定时关闭", Playback::toggle, { open(); true }, { open() })

/** Accelerate a local preview only. The same guard as timeline scrubbing owns
 * automatic handoff; one release commits at most one seek on the original turn.
 */
@Composable
internal fun Modifier.transportHold(
    direction: Int, state: PlaybackState, preview: (Long?) -> Unit, seek: (Long) -> Unit
): Modifier {
    val target = remember(state.playbackTurn, state.currentIndex) { SeekTarget(state.playbackTurn, state.currentIndex) }
    val latest by rememberUpdatedState(state)
    val report by rememberUpdatedState(preview)
    val active by rememberUpdatedState(LocalPlayerActive.current && LocalWindowInfo.current.isWindowFocused)
    val feedback by rememberUpdatedState(rememberGestureFeedback())
    fun valid(): Boolean = active && latest.durationMs > 0 && !latest.changingQuality && latest.pending == null &&
        !latest.interrupted && target.matches(latest.playbackTurn, latest.currentIndex) &&
        latest.seekRevision == state.seekRevision && latest.sessionActive == state.sessionActive
    val label = if (direction > 0) "快进" else "快退"
    var held: ScrubGuard.Drag? = null
    var value: Long? = null
    return holdButton("$label 10 秒", if (direction < 0) Playback::previous else Playback::next, {
        valid().also { ok -> if (ok) seek((latest.positionMs + direction * 10_000L)
            .coerceIn(0, latest.durationMs - 1)) }
    }, perform = {
        if (valid()) {
            if (state.sessionActive) held = Playback.beginScrub(target, state.seekRevision)
            if (!state.sessionActive || held != null) {
                val start = latest.positionMs
                val since = SystemClock.uptimeMillis()
                var band = 0
                while (valid()) {
                    val elapsed = SystemClock.uptimeMillis() - since
                    val next = heldPosition(start, direction, latest.durationMs, elapsed)
                    val speed = when { elapsed >= 4_000 -> 2; elapsed >= 1_500 -> 1; else -> 0 }
                    if (speed != band) feedback(GestureCue.Tick)
                    band = speed
                    value = next
                    report(next)
                    if (next == 0L || next >= latest.durationMs - 1) {
                        while (valid()) delay(150L)
                        break
                    }
                    delay(100L)
                }
                // A lost focus or a different seek invalidates the preview even
                // when the finger stays down until after the interruption ends.
                held?.let { Playback.endScrub(it, null) }
                held = null
                if (value != null) report(null)
                value = null
            }
        }
    }, finish = { released ->
        val result = value?.takeIf { released && valid() }
        val drag = held
        if (drag != null) Playback.endScrub(drag, result)
        else if (result != null) seek(result)
        if (value != null) report(null)
        value = null
        held = null
    })
}
