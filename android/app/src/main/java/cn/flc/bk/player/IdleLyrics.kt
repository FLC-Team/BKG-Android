package cn.flc.bk.player

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal const val IDLE_LYRICS_MS = 60_000L

/** Progress and queue tail changes do not restart the minute. Replaying the same row does. */
internal data class IdleTarget(val turn: Long, val index: Int, val id: String, val format: String)

internal fun PlaybackState.idleLyricsTarget(): IdleTarget? {
    val confirmed = current ?: return null
    if (!sessionActive || playbackTurn == 0L || !playing || !playWhenReady || interrupted ||
        pending != null || changingQuality || error != null || failed != null) return null
    return IdleTarget(playbackTurn, currentIndex, confirmed.id, actualFormat)
}

internal interface IdleTime {
    fun now(): Long
    suspend fun sleep(ms: Long)
}

private object Uptime : IdleTime {
    override fun now() = SystemClock.uptimeMillis()
    override suspend fun sleep(ms: Long) = delay(ms)
}

/** Input only moves a monotonic deadline. A stream of hover events must not launch jobs. */
internal class IdleDelay(private val time: IdleTime) {
    private val clock = ControlClock()

    fun reset() = clock.restart(time.now())

    suspend fun await() {
        reset()
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = clock.remaining(time.now(), IDLE_LYRICS_MS)
            if (remaining == 0L) return
            time.sleep(remaining)
        }
    }
}

/** Separate expiry from navigation. A turn can change after the timer wakes but before
 * the browser commits the next frame, including a pause on the same main-thread tick.
 */
internal class IdleCandidate(val target: IdleTarget) {
    val confirmed = CompletableDeferred<Boolean>()
}

@Stable
internal class IdleLyrics(time: IdleTime) {
    private val timer = IdleDelay(time)
    private var pressed by mutableStateOf(false)
    var candidate by mutableStateOf<IdleCandidate?>(null)
        private set
    var request by mutableStateOf<Long?>(null)
        private set

    fun consume(turn: Long) {
        if (request == turn) request = null
    }

    fun interact() {
        timer.reset()
        candidate?.let {
            candidate = null
            it.confirmed.complete(false)
        }
    }

    /** Observe before the child handles a gesture. A held finger blocks automatic navigation. */
    val input: Modifier = Modifier.onPreviewKeyEvent { interact(); false }.pointerInput(this) {
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val down = event.changes.any { it.pressed }
                    if (pressed != down || event.type == PointerEventType.Move ||
                        event.type == PointerEventType.Scroll) interact()
                    pressed = down
                }
            }
        } finally {
            pressed = false
        }
    }

    /** Drop the playback subscription while hidden. Input while awaiting frame confirmation
     * may leave both flows unchanged, so explicitly start another minute after that veto.
     */
    suspend fun observe(playback: StateFlow<PlaybackState>, available: () -> Boolean) {
        snapshotFlow { !pressed && available() }.collectLatest { ready ->
            if (ready) playback.map { it.idleLyricsTarget() }.distinctUntilChanged().collectLatest { target ->
                while (target != null && !pressed && available() && playback.value.idleLyricsTarget() == target) {
                    timer.await()
                    if (pressed || !available() || playback.value.idleLyricsTarget() != target) break
                    val offer = IdleCandidate(target)
                    candidate = offer
                    try {
                        if (offer.confirmed.await()) break
                    } finally {
                        if (candidate === offer) candidate = null
                    }
                }
            }
        }
    }

    /** Only the still-pending offer can open the player. Check the live flow rather than a
     * playback snapshot collected in the previous composition, then dispatch without suspending.
     */
    fun confirm(offer: IdleCandidate, playback: StateFlow<PlaybackState>, available: () -> Boolean, open: () -> Unit) {
        if (candidate !== offer) return
        candidate = null
        val accepted = !pressed && available() && playback.value.idleLyricsTarget() == offer.target
        offer.confirmed.complete(accepted)
        if (accepted) {
            request = offer.target.turn
            open()
        }
    }
}

/** This effect belongs to the browsing window. No timer or pending turn survives its disposal. */
@Composable
internal fun rememberIdleLyrics(
    enabled: Boolean, expanded: Boolean, blocked: () -> Boolean,
    playback: StateFlow<PlaybackState> = Playback.state, time: IdleTime = Uptime,
    reading: Boolean = rememberTouchExploration(),
    onOpen: () -> Unit
): IdleLyrics {
    val idle = remember(time) { IdleLyrics(time) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase = lifecycle.currentStateAsState()
    val window = LocalWindowInfo.current
    val busy by rememberUpdatedState(blocked)
    val available = {
        enabled && !expanded && !reading &&
            phase.value == Lifecycle.State.RESUMED && lifecycle.currentState == Lifecycle.State.RESUMED &&
            window.isWindowFocused && !busy()
    }
    LaunchedEffect(idle, lifecycle, window, playback, enabled, expanded, reading) {
        if (!expanded) idle.request?.let(idle::consume)
        if (enabled && !expanded && !reading) idle.observe(playback, available)
    }
    idle.candidate?.let { offer ->
        SideEffect { idle.confirm(offer, playback, available, onOpen) }
    }
    return idle
}

/** Open on the lyric pane on the first committed frame, even if a drag preview mounted first.
 * Only the normal page choice is saveable. A late request must not switch another recording.
 */
@Composable
internal fun enteringIdleLyrics(
    state: PlaybackState, request: Long?, consumed: (Long) -> Unit, select: () -> Unit
): Boolean {
    if (request == null || !LocalPlayerActive.current || LocalPlayerPreview.current) return false
    val accepted = state.idleLyricsTarget()?.turn == request
    SideEffect {
        if (accepted) select()
        consumed(request)
    }
    return accepted
}
