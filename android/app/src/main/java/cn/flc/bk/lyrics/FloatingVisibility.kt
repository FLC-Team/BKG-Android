package cn.flc.bk.lyrics

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import cn.flc.bk.player.LyricClock
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.Track
import cn.flc.bk.player.canSampleWords
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/** Each started lyric pane owns its own token. An outgoing activity must not expose an
 * overlay over its replacement during rotation, folding or an animated scene change.
 * The pane lifecycle and all calls here run on the main thread.
 */
internal class LyricPanePresence {
    private val panes = mutableSetOf<Any>()
    private var pending: AutoCloseable? = null
    private val active = MutableStateFlow(false)
    val visible: StateFlow<Boolean> get() = active

    fun enter(): AutoCloseable {
        val token = Any()
        panes.add(token)
        pending?.close()
        pending = null
        active.value = true
        return AutoCloseable { if (panes.remove(token)) active.value = panes.isNotEmpty() }
    }

    /** Android may stop the old activity before starting its replacement. Bridge only
     * that handoff. A new pane invalidates the timeout, including after a second rotation.
     */
    fun handoff(lease: AutoCloseable, defer: (() -> Unit) -> Unit) {
        val bridge = enter()
        lease.close()
        pending = bridge
        defer {
            if (pending === bridge) {
                pending = null
                bridge.close()
            }
        }
    }
}

internal val fullLyrics = LyricPanePresence()

@Composable
internal fun ObserveFullLyricsVisibility(active: Boolean) {
    val activity = LocalContext.current as? Activity
    if (active) LifecycleStartEffect(Unit) {
        val pane = fullLyrics.enter()
        onStopOrDispose {
            if (activity?.isChangingConfigurations == true) {
                fullLyrics.handoff(pane) { expire -> Handler(Looper.getMainLooper()).postDelayed({ expire() }, 600L) }
            } else pane.close()
        }
    }
}

/** Only a confirmed active playback can supply lyrics. An idle restored queue is not a
 * lyric request. The optional pause rule also hides temporary focus-loss pauses.
 */
internal fun PlaybackState.eligibleFloatingTrack(options: FloatingOptions, inside: Boolean): Track? {
    if (!sessionActive || options.hideInside && inside || options.hidePaused && !playWhenReady) return null
    return current
}

/** A floating window can outlive the activity. Observe the device only while explicitly
 * enabled, including the interval between waking the display and unlocking it.
 */
internal fun Context.overlayScreen(): Flow<Boolean> = callbackFlow {
    val power = getSystemService(PowerManager::class.java)
    val guard = getSystemService(KeyguardManager::class.java)
    fun visible() = power?.isInteractive == true && guard?.isKeyguardLocked == false
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                trySend(intent.action != Intent.ACTION_SCREEN_OFF && visible())
            } catch (error: RuntimeException) {
                close(error)
            }
        }
    }
    ContextCompat.registerReceiver(this@overlayScreen, receiver, IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_SCREEN_ON)
        addAction(Intent.ACTION_USER_PRESENT)
    }, ContextCompat.RECEIVER_NOT_EXPORTED)
    try {
        trySend(visible())
        awaitClose()
    } finally {
        unregisterReceiver(receiver)
    }
}

/** Disabled means no receiver and no tick subscription. A sleeping screen cancels the
 * window immediately. On wake, the state flows provide just the latest confirmed selection.
 */
internal suspend fun <T> FloatingLyricSession.observeSelections(
    enabled: Flow<Boolean>,
    screen: Flow<Boolean>,
    selections: Flow<Pair<Track, T>?>,
    show: suspend (Track, T, () -> Boolean) -> Unit
) {
    enabled.distinctUntilChanged().collectLatest { on ->
        if (on) screen.distinctUntilChanged().collectLatest { awake ->
            if (awake) try {
                selections.distinctUntilChanged().collect { selection ->
                    if (selection == null) close()
                    else replace { current -> show(selection.first, selection.second, current) }
                }
            } finally {
                close()
            }
        }
    }
}

/** Line replacement, pagination and fill use one absolute media position. A whole-line
 * setting can still promote the next line, and efficient mode still paints timed words
 * on public ticks. Neither change requires estimating a clock or retaining a queue.
 */
private class FloatingPaint(
    private val timeline: LyricTimeline,
    private val settings: LyricSettings,
    private val options: FloatingOptions,
    private val render: (FloatingFrame, Boolean) -> Unit,
    private val fill: (LyricWord?, Float) -> Unit,
    private val fillOverlaps: (OverlappingWords, LyricWord?, Long) -> Unit,
    private val transitionReady: () -> Boolean,
    private val stopTransition: () -> Unit
) {
    private var previous: FloatingFrame? = null
    private var painted: LyricWord? = null
    private var fraction = -1f
    private var overlaps: OverlappingWords? = null
    private var paintedOverlaps = false
    private var overlapMoving = false
    private var turn = 0L
    private var seek = 0L
    private var lastPosition = -1L
    private var advancing = false
    private var promoted = false

    fun interrupt() {
        advancing = false
        if (promoted) {
            promoted = false
            stopTransition()
        }
    }

    /** Request a frame only inside a timed token or within one public tick of the next onset.
     * A completed token remains painted across gaps. Plain lines have no artificial timing.
     */
    fun draw(position: Long, state: PlaybackState, motion: Boolean): Boolean {
        val step = timeline.floatingStep(position, settings)
        val frame = step.frame
        val line = timeline.lines.getOrNull(frame.index)
        val time = position + settings.offset
        val moving = motion && !state.lowPower
        val timed = moving && settings.highlightWords && line?.hasKrcTiming == true
        val word = step.started.takeIf { timed }
        val progress = if (timed) word?.progress(time) ?: 0f else 1f
        val old = previous
        val changed = old?.index != frame.index
        val moved = position != lastPosition
        // Match the desktop discontinuity bound. Equal metadata ticks do not interrupt
        // an animation. A line reached via seek, pause, blank interval or replay never glides in.
        val eligible = options.animateLines && motion && state.canSampleWords() &&
            frame.index >= 0 && transitionReady()
        val continuous = advancing && eligible && turn == state.playbackTurn &&
            seek == state.seekRevision && position - lastPosition in 0L..500L
        val promote = continuous && old != null && frame.index == old.index + 1 && position > lastPosition
        if (!continuous || changed && !promote) interrupt()
        advancing = eligible
        turn = state.playbackTurn
        seek = state.seekRevision
        lastPosition = position
        if (previous != frame) {
            if (promote) {
                // The final sample may straddle the line boundary. Finish only a token
                // whose end has actually passed before recording the retiring page.
                val last = painted
                if (paintedOverlaps) {
                    if (overlapMoving) overlaps?.let { fillOverlaps(it, last, time) }
                } else if (last != null && fraction < 1f && time >= last.endMs) fill(last, 1f)
                promoted = true
            }
            render(frame, promote)
            previous = frame
        }
        if (changed) {
            overlaps = if (settings.highlightWords && line?.hasKrcTiming == true && line.hasOverlappingWords)
                OverlappingWords(line.clippedForPlayback(settings.offset).words) else null
        }
        // The last onset still controls pagination. It need not be the last token
        // to finish, so use absolute time until every simultaneous voice has stopped.
        val group = if (timed) overlaps else null
        val active = group != null && time < (line?.lastWordEndMs ?: Long.MIN_VALUE) && group.activeAt(time)
        if (group != null) {
            if (changed || !paintedOverlaps || word != painted || moved && (active || overlapMoving)) {
                fillOverlaps(group, word, time)
            }
        } else if (changed || paintedOverlaps || word != painted || fraction != progress) {
            fill(word, progress)
        }
        painted = word
        fraction = progress
        paintedOverlaps = group != null
        overlapMoving = active
        if (!moving || !settings.highlightWords || options.efficientMode || !state.canSampleWords()) return false
        if (active || word != null && progress < 1f) return true
        if (timed && line.words.last().startMs > time &&
            (line.wordAt(time + WORD_LOOKAHEAD_MS)?.startMs ?: Long.MIN_VALUE) > time) return true
        val index = if (frame.index >= 0) frame.index else timeline.activeIndex(position, settings.offset)
        return timeline.upcomingWord(index, position, settings.offset) != null
    }
}

/** Keep one foreground lease while visible and playing, including in efficient mode.
 * Each public state supersedes the pending word sample. Line motion is independent of
 * that optional reader and ends with the visible, verified copy that started it.
 */
internal suspend fun LoadedLyrics.followFloating(
    visible: StateFlow<Boolean>,
    playback: StateFlow<PlaybackState>,
    current: () -> Boolean,
    observe: () -> AutoCloseable,
    motion: () -> Boolean = { true },
    fill: (LyricWord?, Float) -> Unit = { _, _ -> },
    nextFrame: suspend () -> Unit = { awaitFrame() },
    sample: (LyricClock) -> Long? = { it() },
    options: FloatingOptions = FloatingOptions(),
    transitionReady: () -> Boolean = { true },
    stopTransition: () -> Unit = {},
    fillOverlaps: (OverlappingWords, LyricWord?, Long) -> Unit = { _, _, _ -> },
    render: (FloatingFrame, Boolean) -> Unit
) {
    if (timeline.rows.size == 0) return
    val words = options.highlightWords(settings)
    val style = if (settings.highlightWords == words) settings else settings.copy(highlightWords = words)
    visible.collectLatest { shown ->
        if (!shown || !current()) return@collectLatest
        var token: AutoCloseable? = null
        val paint = FloatingPaint(timeline, style, options, render, fill, fillOverlaps, transitionReady, stopTransition)
        var reader: LyricClock? = null
        var lastTick = -1L
        var displayedPosition = -1L
        try {
            playback.collectLatest tick@{ state ->
                fun valid() = visible.value && playback.value === state && current()
                val live = valid()
                if (!live) paint.interrupt()
                if (!live || !state.playing) {
                    token?.close()
                    token = null
                } else if (token == null) token = observe()
                // Acquiring a lease may synchronously publish a more recent position.
                if (!valid()) return@tick
                // A metadata update or motion change may repeat the public tick after
                // an intervening frame already crossed a line. Honor a new seek immediately.
                val same = reader?.accepts(state.playbackTurn, state.seekRevision) == true
                if (!same || !state.playing || lastTick != state.positionMs) displayedPosition = state.positionMs
                lastTick = state.positionMs
                if (!same || !state.playing) reader = null
                if (!paint.draw(displayedPosition, state, motion())) return@tick
                val clock = reader ?: LyricClock(state.playbackTurn, state.seekRevision)
                reader = clock
                while (true) {
                    nextFrame()
                    if (!valid()) return@tick
                    if (!motion()) {
                        paint.draw(displayedPosition, state, false)
                        return@tick
                    }
                    val position = sample(clock) ?: return@tick
                    if (!valid()) return@tick
                    displayedPosition = position
                    if (!paint.draw(position, state, true)) return@tick
                }
            }
        } finally {
            token?.close()
            paint.interrupt()
        }
    }
}
