package cn.flc.bk.lyrics

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.FilledTonalButton
import cn.flc.bk.GestureCue
import cn.flc.bk.rememberGestureFeedback
import cn.flc.bk.TextButton
import cn.flc.bk.Catalog
import cn.flc.bk.LocalDesktopStyle
import cn.flc.bk.songMenuInput
import cn.flc.bk.player.LocalLyricReturn
import cn.flc.bk.player.LocalPlayerActive
import cn.flc.bk.player.LocalPlayerLyricTools
import cn.flc.bk.player.LocalPlayerMotion
import cn.flc.bk.player.LocalPlayerPreview
import cn.flc.bk.player.LocalPlayerReading
import cn.flc.bk.player.LyricEditor
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlayerLyricTools
import cn.flc.bk.player.Track
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val LocalCoverTap = compositionLocalOf<(() -> Boolean)?> { null }

/** Give a queued tap or accessibility action one exact lifetime. Replacing just the
 * action must neither restart the lyric list nor let the old callback target its successor.
 */
@Composable
internal fun rememberLyricPageAction(owner: Any, action: (() -> Unit)?): (() -> Boolean)? {
    val window = LocalWindowInfo.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase by lifecycle.currentStateAsState()
    if (action == null || !window.isWindowFocused || phase != Lifecycle.State.RESUMED) return null
    val latest by rememberUpdatedState(action)
    val target = remember(owner, window, lifecycle) {
        PageAction {
            if (window.isWindowFocused && lifecycle.currentState == Lifecycle.State.RESUMED) {
                latest()
                true
            } else false
        }
    }
    DisposableEffect(target) { onDispose { target.retired = true } }
    return target
}

private class PageAction(private val run: () -> Boolean) : () -> Boolean {
    var retired = false
    override fun invoke(): Boolean = !retired && run()
}

/** The enclosing surface only sees unclaimed taps (margins, intervals and empty states).
 * A timed row owns its down event and resolves a single tap with its existing double-tap
 * detector. Buttons, scrolling and the row's accessibility seek action take priority.
 */
@Composable
internal fun LyricPage(
    modifier: Modifier, owner: Any, onCover: (() -> Unit)?, content: @Composable () -> Unit
) {
    val back = rememberLyricPageAction(owner, onCover)
    val surface = if (back == null) modifier else modifier
        .semantics {
            contentDescription = "歌词区域"
            onClick("返回封面", back)
        }
        .pointerInput(back) { detectTapGestures(onTap = { back() }) }
    CompositionLocalProvider(LocalCoverTap provides back) {
        Box(surface) { content() }
    }
}

/** Keep the reader, not the list or its word clock, when the user goes back to the cover. */
@Composable
internal fun fullLyricsForPlayer(
    track: Track, turn: Long, revision: Int, style: Int, active: Boolean, showing: Boolean, covered: Boolean,
    onDisplay: (Int, LoadedLyrics?) -> Unit
): FullLyrics {
    val context = LocalContext.current.applicationContext
    val account = Catalog.active.collectAsState().value
    val page = remember(account, track, turn, revision) { FullLyrics() }
    val display by rememberUpdatedState(onDisplay)
    ObserveFullLyrics(page, active && account?.isCurrentSession() == true, showing, covered, style) {
        fun selected() = account?.isCurrentSession() == true && Playback.state.value.playbackTurn == turn &&
            Playback.state.value.current == track && Catalog.lyricRevision.value == revision
        if (!selected()) return@ObserveFullLyrics
        observeLyrics(context, track, revision, fullScreen = true, hint = hint,
            onVerified = { source, check -> confirm(source) { selected() && check() } }) { result, problem ->
            if (selected() && publish(result, problem) && result?.display == null) display(revision, null)
        }
    }
    // A private copy can be rechecked by another surface while covered. Lend the final
    // timeline only after this pane becomes visible, even when no new read is necessary.
    if (active && showing && !covered) {
        val value = page.loaded?.takeIf { page.current(style) }
        val cue = remember(value) { value?.copy(display = null) }
        SideEffect { display(revision, cue.takeIf { page.current(LyricSettingsRevision.value) }) }
    }
    return page
}

/** Use only confirmed player time or an explicit seek preview. A file revision invalidates older fetches. */
@Composable
internal fun LyricPane(
    page: FullLyrics,
    positionMs: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = false,
    previewing: Boolean = false,
    seekRevision: Long = 0L,
    mirrorWheel: Boolean = false,
    wordClock: (() -> Long?)? = null,
    durationMs: Long = 0L,
    covered: Boolean = false,
    onPlayLine: (Long) -> Unit = onSeek,
    onReady: @Composable (Modifier) -> Modifier = { it },
    onInteraction: (Boolean) -> Unit = {}
) {
    ObserveFullLyricsVisibility(LocalPlayerActive.current)
    val active = LocalPlayerActive.current
    val style by LyricSettingsRevision.collectAsState()
    key(page, page.attempt) {
        val notice = page.notice
        val value = page.loaded
        // Keep a paused exit frame, never a source to restore on re-entry. A change in the
        // masking policy must also hide text in an outgoing animation.
        var exit by remember { mutableStateOf<LoadedLyrics?>(null, referentialEqualityPolicy()) }
        // An outgoing pane must keep its own last painted clock. A different turn's
        // seek callback or revision would reset the frame to an older public sample.
        var priorSeek by remember { mutableStateOf(onSeek) }
        var priorRevision by remember { mutableLongStateOf(seekRevision) }
        LifecycleResumeEffect(page) { onPauseOrDispose { exit = null } }
        val source = if (active) value else exit
        val current = !active || page.confirmed()
        // An uninterrupted visible observer already checks the new policy under importLock.
        // Do not blink on unrelated style edits. A new pane must wait for that check.
        val safe = source == null || !source.settings.showProfanity || (active && source === exit) ||
            source.settingsRevision == style
        val loaded = if (current && safe) source else remember(source) { source?.emptyView() }
        if (active) SideEffect {
            exit = loaded
            priorSeek = onSeek
            priorRevision = seekRevision
        }
        if (loaded != null) {
            // Delay the entrance until the verified display copy replaces the loader.
            // Never keep an old version on screen during verification or masking.
            val content = if (loaded.display != null) onReady(modifier) else modifier
            val proof = page.verification
            val verified = remember(page, proof, active) {
                { active && page.verification === proof && page.current(LyricSettingsRevision.value) }
            }
            TimedLyrics(loaded, positionMs, if (active) onSeek else priorSeek, content, reduceMotion, previewing, onInteraction,
                seekRevision = if (active) seekRevision else priorRevision, mirrorWheel = mirrorWheel, wordClock = wordClock,
                durationMs = durationMs, onPlayLine = onPlayLine, verified = verified)
        } else {
            val tools = LocalPlayerLyricTools.current
            if (active && notice != null) SideEffect { tools?.cancel() }
            Box(modifier, contentAlignment = Alignment.Center) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (notice == null) {
                        var waiting by remember { mutableStateOf(false) }
                        val loading = active && !covered && page.reading
                        LaunchedEffect(loading) {
                            waiting = false
                            if (loading) {
                                delay(140)
                                waiting = true
                            }
                        }
                        val motion = !reduceMotion && LocalPlayerMotion.current && LocalWindowInfo.current.isWindowFocused
                        if (loading) AnimatedVisibility(waiting, enter = fadeIn(tween(if (motion) 140 else 0)),
                            exit = fadeOut(tween(0))) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (motion) CircularProgressIndicator(
                                    Modifier.width(18.dp).height(18.dp).clearAndSetSemantics { }, strokeWidth = 2.dp
                                )
                                Text("正在读取歌词")
                            }
                        }
                    } else {
                        Text(notice.message, textAlign = TextAlign.Center)
                        if (!notice.instrumental) {
                            TextButton(page::retry, enabled = active) { Text("重试") }
                        }
                    }
                }
            }
        }
    }
}

/** Render an already loaded version. Only a deliberate row activation calls the seek callback. */
@Composable
internal fun TimedLyrics(
    loaded: LoadedLyrics,
    positionMs: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier,
    reduceMotion: Boolean,
    previewing: Boolean,
    onInteraction: (Boolean) -> Unit,
    state: LazyListState? = null,
    seekRevision: Long = 0L,
    mirrorWheel: Boolean = false,
    wordClock: (() -> Long?)? = null,
    durationMs: Long = 0L,
    onPlayLine: (Long) -> Unit = onSeek,
    verified: () -> Boolean = { true }
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible = LocalPlayerActive.current && lifecycle.isAtLeast(Lifecycle.State.STARTED)
    val time = remember { mutableLongStateOf(positionMs) }
    val publication = remember(loaded.offsetKey) { LyricPublication(positionMs) }
    val discontinuity = visible && publication.jumpsTo(positionMs)
    if (visible) {
        time.longValue = positionMs
        SideEffect { publication.previous = positionMs }
    }
    // A closing panel retains the last wheel geometry throughout its exit transition.
    val animated = lifecycle == Lifecycle.State.RESUMED && !reduceMotion &&
        LocalPlayerMotion.current && ValueAnimator.areAnimatorsEnabled()
    // The editor owns a focused window. Pause the obscured list without disabling its preview.
    val listMotion = animated && LocalWindowInfo.current.isWindowFocused
    // Measure the current verse first. A verification placeholder has no rows and
    // must not seed the real list. Ticks and caption changes keep a drag in place.
    val rows = loaded.timeline.rows
    val list = state ?: key(loaded.offsetKey, rows.size > 0) {
        val first = remember {
            rows.target(loaded.timeline.screenFrame(positionMs, loaded.settings.offset, animated = false))
        }
        rememberLazyListState(initialFirstVisibleItemIndex = first)
    }
    LyricList(loaded, time, onSeek, modifier, visible, listMotion, previewing, onInteraction, list,
        seekRevision, mirrorWheel, wordClock, dialogMotion = animated, durationMs = durationMs,
        discontinuity = discontinuity, onPlayLine = onPlayLine, verified = verified)
}

/** Separate the live word clock from line changes. Only active KRC voices, a visible
 * interval bar or an open calibration editor needs to observe individual position samples.
 */
@Composable
internal fun LyricList(
    loaded: LoadedLyrics,
    time: LongState,
    onSeek: (Long) -> Unit,
    modifier: Modifier,
    visible: Boolean,
    animated: Boolean,
    previewing: Boolean,
    onInteraction: (Boolean) -> Unit,
    state: LazyListState,
    seekRevision: Long,
    mirrorWheel: Boolean,
    wordClock: (() -> Long?)? = null,
    dialogMotion: Boolean = animated,
    durationMs: Long = 0L,
    discontinuity: Boolean = false,
    onPlayLine: (Long) -> Unit = onSeek,
    verified: () -> Boolean = { true }
) {
    val timeline = loaded.timeline
    val rows = timeline.rows
    val draft = remember(loaded.offsetKey) { mutableStateOf<CaptionEdit?>(null) }
    val edit = draft.value
    val pending = edit?.takeIf { it.field.present(rows) && !it.confirmed(loaded) }
    if (edit != null && edit.confirmed(loaded)) SideEffect { if (draft.value === edit) draft.value = null }
    // A settings popup takes window focus. Suspend sampling without changing the
    // underlying layout, text size or blur while the popup covers the player.
    val authored = remember(loaded.settings, dialogMotion, pending) {
        val value = pending?.preview(loaded.settings) ?: loaded.settings
        if (dialogMotion) value else value.copy(highlightWords = false, blurEnabled = false, wheel = false)
    }
    val settings = authored.forCurrentWindow()
    // A local document can change while backgrounded without a new in-app revision.
    var editor by remember(loaded.offsetKey) { mutableStateOf<LyricEditor?>(null) }
    var browsing by remember(loaded.offsetKey, onSeek) { mutableStateOf(false) }
    var returning by remember(loaded.offsetKey, onSeek) { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    var pressing by remember { mutableStateOf(false) }
    var lastTouch by remember { mutableIntStateOf(0) }
    var keyHeld by remember(loaded.offsetKey, onSeek) { mutableStateOf(false) }
    val readingWithTouch = LocalPlayerReading.current
    val focusManager = LocalFocusManager.current
    val dragged by state.interactionSource.collectIsDraggedAsState()
    val copy = rememberLyricCopy(loaded, onSeek, state,
        visible && !previewing && !returning && editor == null && !LocalPlayerPreview.current, verified)
    val copying = copy?.menu != null
    var alignedSeek by remember { mutableLongStateOf(seekRevision) }
    val seeking = shouldFollowSeek(seekRevision, alignedSeek, visible, previewing, pressing || dragged, editor != null || copying)
    val alignRevision = if (seeking) seekRevision else alignedSeek
    // A resting hardware focus follows the same five-second timeout as a drag.
    // Keep screen readers, held keys and the first focus frame in control.
    val holdFocus = focused && (!browsing || readingWithTouch || keyHeld)
    val follow = if (visible && seekRevision != alignedSeek && !previewing && !seeking) LyricFollow.HOLD
    else lyricFollow(browsing, dragged, holdFocus, editor != null || copying, state.isScrollInProgress,
        previewing || seeking, pressing)
    val exploring = !returning && follow != LyricFollow.FOLLOW
    // A menu holds the follow clock, but opening it on the current line is not a
    // scroll. Keep the original row anchor, contrast and footer under the popup.
    val showReturn = exploring && (!copying || browsing || focused || dragged)
    val notify by rememberUpdatedState(onInteraction)
    DisposableEffect(exploring) {
        notify(exploring)
        onDispose { notify(false) }
    }
    val coarse by remember(timeline, time, settings.offset) {
        derivedStateOf(structuralEqualityPolicy()) { timeline.screenFrame(time.longValue, settings.offset, animated = false) }
    }
    val resumeFollow = {
        if (focused) focusManager.clearFocus()
        browsing = false
    }
    // A browse return never jumps the audio. Disable the current pointer/activation handlers
    // through the entire return so a held drag or pending key-up cannot take over.
    val returnToCurrent = {
        returning = true
        resumeFollow()
    }
    val back = LocalLyricReturn.current
    val valid by rememberUpdatedState(verified)
    val tools = LocalPlayerLyricTools.current
    if (tools != null && visible) {
        // The menu has its own focused window. Check the version again at activation,
        // without retaining a second document or turning the playback clock into UI state.
        val busy = edit != null || editor != null || previewing || copying
        val ready = !busy && rows.size > 0 && verified()
        DisposableEffect(tools, loaded.offsetKey, busy, ready) {
            val open: ((LyricEditor) -> Boolean)? = if (!ready) null else { mode ->
                if (draft.value == null && editor == null && valid()) {
                    editor = mode
                    true
                } else false
            }
            val detach = tools.attach(PlayerLyricTools.Pane(busy, open))
            onDispose(detach)
        }
    }
    val focusedWindow = LocalWindowInfo.current
    if (back != null && visible && !LocalPlayerPreview.current && focusedWindow.isWindowFocused &&
        rows.size > 0 && !previewing && !seeking && !returning && editor == null && !copying && (exploring || pressing)) {
        DisposableEffect(back, state, loaded.offsetKey, onSeek, seekRevision) {
            val turn = Playback.state.value.playbackTurn
            val detach = back.register(valid = {
                !returning && editor == null && focusedWindow.isWindowFocused &&
                    turn == Playback.state.value.playbackTurn && valid() &&
                    (browsing || pressing || focused || dragged)
            }, follow = returnToCurrent)
            onDispose { detach() }
        }
    }
    val userScroll = remember(loaded.offsetKey, onSeek) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) browsing = true
                return Offset.Zero
            }
        }
    }
    val canTimeout = visible && focusedWindow.isWindowFocused
    LaunchedEffect(follow, dragged, focused, previewing, lastTouch, seeking, returning, pressing, canTimeout) {
        // A tap, system seek or keyboard command has no preview phase. It must return to
        // follow even when the confirmed position still falls within the same lyric line.
        if (returning || previewing || seeking) {
            resumeFollow()
            if (previewing || seeking || !visible) returning = false
            return@LaunchedEffect
        }
        if (dragged || focused) browsing = true
        if (canTimeout && follow == LyricFollow.COUNTDOWN) {
            delay(5_000)
            returnToCurrent()
        }
    }
    Column(modifier) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
            if (rows.size == 0) {
                Text("正在核对歌词", Modifier.align(Alignment.Center))
                return@BoxWithConstraints
            }
            val density = LocalDensity.current
            val viewport = with(density) { maxHeight.roundToPx() }
            val width = with(density) { maxWidth.roundToPx() }
            val inset = lyricInset(maxWidth, settings.wheel)
            val columns = rememberLyricColumns(timeline, settings, maxWidth, inset)
            val gutter = (maxWidth - columns.width) / 2
            val columnWidth = with(density) { columns.width.roundToPx() }
            val reading = key(loaded.offsetKey) {
                captionStage(settings, CaptionField.READING, rows, 1, animated && visible)
            }
            val translation = key(loaded.offsetKey) {
                captionStage(settings, CaptionField.TRANSLATION, rows, columns.translationLines, animated && visible)
            }
            val changing = reading?.moving == true || translation?.moving == true
            val extra = if (settings.wheel && (reading != null || translation != null)) 7.dp else 0.dp
            val captions = (reading?.reserve ?: 0.dp) + (translation?.reserve ?: 0.dp) + extra
            val captionPixels = with(density) { captions.toPx() }
            var pitch by remember(timeline, settings.wheel, settings.size, settings.spacing, settings.font,
                settings.reading, settings.translation, inset, columnWidth, viewport, density, changing, captions) {
                val estimate = with(density) {
                    maxOf(48.dp, settings.lyricHeight.toDp() + settings.lyricGap + captions).roundToPx()
                }
                mutableIntStateOf(if (settings.wheel) lyricPitch(0, estimate, viewport) else 0)
            }
            // Only a visible oversized row flattens the wheel. Ignore prefetched rows and
            // keep all row heights identical in either mode to avoid oscillating at an edge.
            val fits by remember(state, viewport) {
                derivedStateOf {
                    val info = state.layoutInfo
                    info.visibleItemsInfo.none {
                        it.size > viewport / 3 && it.offset < info.viewportEndOffset &&
                            it.offset + it.size > info.viewportStartOffset
                    }
                }
            }
            val wheel = rememberWheel(settings, columnWidth, viewport, pitch, inset + gutter, mirrorWheel)
                ?.takeIf { fits && rows.size > 1 }
            val direction = LocalLayoutDirection.current
            val aligned = remember(wheel, settings, direction) { settings.atWheel(wheel, direction) }
            var wideSource by remember(timeline, columnWidth, density, settings.size, settings.font, inset) {
                mutableIntStateOf(-1)
            }
            val panning = wideSource >= 0 && wideSource == coarse.index && coarse.interval == null
            // A live meter can appear between real rows while browsing. Keep the same
            // physical slot for its frame clock and drawing until following resumes.
            var pinned by remember(rows) { mutableStateOf<Int?>(null) }
            val paint = rememberWordPaint(state, wheel, timeline, coarse, time, settings.offset, visible,
                wordClock?.takeIf { animated && !previewing && editor == null && !copying }, onSeek, seekRevision,
                panEnd = if (panning) timeline.panEnd(wideSource, durationMs) else null,
                highlight = settings.highlightWords, meterSlot = if (exploring) pinned else coarse.interval?.slot)
            val index = paint.screen.index
            val interval = paint.screen.interval
            val slot = if (exploring) pinned else interval?.slot
            SideEffect { if (!exploring) pinned = slot }
            val minHeight = with(density) { pitch.toDp() }
            val target = rows.target(paint.screen)
            val browseCenter by remember(state) {
                derivedStateOf {
                    state.layoutInfo.visibleItemsInfo.minByOrNull { abs(it.offset + it.size / 2) }?.index
                }
            }
            val depthCenter = if (showReturn) browseCenter ?: target else target
            var anchor by remember(index, rows, slot, settings, viewport, maxWidth) { mutableStateOf<Int?>(null) }
            var lastTarget by remember(rows, settings, width, viewport, pitch, visible) {
                mutableIntStateOf(-1)
            }
            var wasPreview by remember(rows) { mutableStateOf(false) }
            // Cancelling a preview is a short move too. Keep the same timing for both
            // scroll and scale until the next line, including during recomposition.
            val shortShift = remember(rows, target, slot, previewing, alignRevision) {
                previewing || seeking || wasPreview || discontinuity
            }
            SideEffect { wasPreview = previewing }
            // Like the PC player, reserve time to read a fast line after it moves.
            // Sample once per transition so new frames cannot restart the easing.
            val remainingMs = remember(timeline, target, slot, shortShift, alignRevision, settings.offset, visible, durationMs) {
                when {
                    shortShift || !visible -> null
                    lastTarget >= 0 && abs(target - lastTarget) > 1 -> 0L
                    else -> timeline.wheelRemaining(paint.screen, paint.time.longValue, settings.offset, durationMs)
                }
            }
            // Half a viewport above and below the text lets the first and last rows reach center.
            LaunchedEffect(target, slot, exploring, maxHeight, maxWidth, pitch, settings, animated, anchor, changing, columns,
                previewing, visible, alignRevision, returning) {
                if (visible && !exploring && rows.size > 0) {
                    if (returning) state.stopScroll(MutatePriority.PreventUserInput)
                    val previous = if (returning) browseCenter ?: lastTarget else lastTarget
                    lastTarget = target
                    // A distant scrub has no measured starting position. Bring just the target
                    // into view from the correct side, then finish the same short PC transition.
                    // Never walk all the skipped rows, or animate an initial position from zero.
                    val key = rows.sourceAt(target, slot)
                    val existing = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target && it.key == key }
                    val enter = existing == null && (shortShift || returning) && previous >= 0 &&
                        target != previous && animated && wheel == null && anchor == null
                    if (existing == null) {
                        val lead = if (enter) target.compareTo(previous) * (viewport / 3) else 0
                        state.scrollToItem(target, -lead)
                    }
                    val row = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }
                    val center = lyricAnchor(row?.size ?: 0, viewport, anchor)
                    when {
                        !animated || changing || anchor != null || row == null || previous < 0 ||
                            (existing == null && !enter) || (shortShift && wheel != null) ->
                            state.scrollToItem(target, center)
                        row.offset + center == 0 -> Unit
                        // Travel the measured distance, including wrapped captions.
                        // A cancelled movement resumes from the actual on-screen position.
                        wheel == null -> state.animateScrollBy((row.offset + center).toFloat(), lyricShift(shortShift || returning, remainingMs))
                        (!returning && abs(target - previous) > 1) || abs(row.offset + center) > pitch * 1.5f ->
                            state.scrollToItem(target, center)
                        else -> {
                            // One cancellable list motion drives every row. A subsequent seek or a
                            // change of target cancels it, while a finger drag wins by priority.
                            val spec = WheelPace.from(settings.wheelPace).spec(if (returning) null else remainingMs)
                            state.animateScrollBy((row.offset + center).toFloat(), spec)
                        }
                    }
                    if (seeking) alignedSeek = seekRevision
                    if (returning) returning = false
                    // While the caption bands expand, correct only the active anchor. A drag,
                    // seek, document replacement or the end of the transition cancels this job.
                    if (changing) snapshotFlow {
                        state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.let { it.size to it.offset }
                    }.collect { sizeAndOffset ->
                        if (sizeAndOffset != null) {
                            val (height, offset) = sizeAndOffset
                            val at = lyricAnchor(height, viewport, anchor)
                            if (offset + at != 0) state.scrollToItem(target, at)
                        }
                    }
                }
            }
            val canBrowse = visible && !previewing && !returning && editor == null
            val verticalInset = maxHeight / 2
            val intervalHeight = maxOf(48.dp, minHeight, with(density) { settings.lyricHeight.toDp() } +
                settings.lyricGap + captions)
            Box(Modifier.fillMaxSize().lyricEdges(wheel != null, dialogMotion && !focused)) {
                LazyColumn(
                    state = state,
                    userScrollEnabled = canBrowse,
                    contentPadding = PaddingValues(vertical = verticalInset),
                    modifier = Modifier.fillMaxSize()
                        .nestedScroll(userScroll)
                        .pointerInput(state, canBrowse, loaded.offsetKey, onSeek) {
                            if (!canBrowse) return@pointerInput
                            // Observe without consuming. A touch while browsing restarts the idle
                            // countdown on release, even if it never becomes a swipe or a double tap.
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                pressing = true
                                try {
                                    while (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }) Unit
                                } finally {
                                    pressing = false
                                    // Down and up may be delivered together before recomposition.
                                    if (browsing) lastTouch++
                                }
                            }
                        }
                        .onPreviewKeyEvent {
                            keyHeld = it.type == KeyEventType.KeyDown
                            lastTouch++
                            false
                        }
                        .onFocusChanged {
                            focused = it.hasFocus
                            if (!focused) keyHeld = false
                        }.focusGroup()
                ) {
                    items(rows.size + if (slot != null) 1 else 0, key = { rows.sourceAt(it, slot) }) { i ->
                        val source = rows.sourceAt(i, slot)
                        if (source < 0) {
                            Spacer(Modifier.fillMaxWidth().height(intervalHeight))
                            return@items
                        }
                        val motion = if (settings.wheel) {
                            Modifier.padding(horizontal = gutter).onSizeChanged {
                                if (!changing) pitch = lyricPitch(pitch, it.height, viewport)
                            }.heightIn(min = minHeight)
                        } else Modifier
                        val inBounds by remember(wheel, state, i) {
                            derivedStateOf { wheel == null || wheel.canFocus(state.distanceFromCenter(i)) }
                        }
                        val painted = wheel != null || !dialogMotion || focused || abs(i - depthCenter) <= 8
                        val enabled = painted && inBounds && canBrowse
                        val placed = motion.wheelRow(wheel, state, i, captionPixels)
                            .then(if (painted) Modifier else Modifier.graphicsLayer { alpha = 0f })
                            .then(if (painted && inBounds) Modifier else Modifier.clearAndSetSemantics { })
                        val line = timeline.lines[source]
                        val active = source == index && interval == null
                        // A new centered row does not cut off a held syllable above it. Subscribe
                        // only across a real overlap, and recompose once at its trailing edge.
                        val end = line.lastWordEndMs
                        val held = if (settings.highlightWords && interval == null && source < index &&
                            line.hasKrcTiming && end != null && end > timeline.lines[index].startMs) {
                            remember(end, paint.time, settings.offset) {
                                derivedStateOf { paint.time.longValue + settings.offset < end }
                            }.value
                        } else false
                        LyricRow(
                            line, aligned, active, inset, relative = i - depthCenter,
                            reading = reading, translation = translation, extra = extra,
                            emphasize = dialogMotion,
                            animate = animated && visible, seeking = shortShift || returning, remainingMs = remainingMs,
                            neighbours = if (settings.wheel) wheel?.neighbours ?: 0 else null,
                            wheelPosition = wheel?.let { { state.distanceFromCenter(i) / pitch } },
                            wordTime = if (active || held) paint.time else null,
                            panEnd = timeline.panEnd(source, durationMs), continuous = dialogMotion,
                            onOverflow = { wideSource = if (it) source else -1 },
                            viewport = viewport, onAnchor = { anchor = it },
                            enabled = enabled, centerFocus = if (visible && wheel != null && !previewing && !seeking) i else null,
                            state = state, seekOwner = onSeek, copy = copy, source = source,
                            onJump = {
                                if (valid()) {
                                    resumeFollow()
                                    onSeek(line.seekMs(settings.offset))
                                }
                            },
                            modifier = placed
                        )
                    }
                }
                key(rows, loaded.offsetKey, onSeek) {
                    BridgeLayer(interval, rows, slot, state, wheel, aligned, inset,
                        Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = gutter),
                        captionPixels, paint.time, animated && visible)
                }
            }
            // Overlay the actions so revealing a timestamp cannot move the centre row.
            // An interval is not a line. Never activate a row the user scrolled past.
            if (showReturn) {
                val source = browseCenter?.takeIf { it in 0 until (rows.size + if (slot == null) 0 else 1) }
                    ?.let { rows.sourceAt(it, slot) }
                val at = source?.let { timeline.lines.getOrNull(it) }?.seekMs(settings.offset)
                val playable = at != null && canBrowse && !copying && !LocalPlayerPreview.current &&
                    (durationMs <= 0 || at < durationMs)
                if (playable) {
                    val marker = Modifier.width(minOf(8.dp, inset / 2)).height(2.dp)
                        .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(1.dp))
                    Spacer(Modifier.align(Alignment.CenterStart).then(marker))
                    Spacer(Modifier.align(Alignment.CenterEnd).then(marker))
                }
                Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (at != null && playable) key(loaded.offsetKey, onSeek, source, at) {
                        val owner = rememberCoroutineScope()
                        val feedback = rememberGestureFeedback()
                        val stamp = timingClock(at).substringBefore('.')
                        FilledTonalButton(onClick = {
                            if (owner.isActive && browsing && !returning && !state.isScrollInProgress &&
                                !pressing && focusedWindow.isWindowFocused && valid() && browseCenter == depthCenter) {
                                returnToCurrent()
                                feedback(GestureCue.Tick)
                                onPlayLine(at)
                            }
                        }, modifier = Modifier.semantics { contentDescription = "从这句播放 $stamp" },
                            enabled = !state.isScrollInProgress && !pressing) {
                            Icon(Icons.Default.PlayArrow, null, Modifier.width(18.dp))
                            Text(stamp, maxLines = 1)
                        }
                    }
                    if (!rows.hasTranslation && !rows.hasReading) {
                        FilledTonalButton(returnToCurrent) { Text("回到当前句", maxLines = 1) }
                    }
                }
            }
        }
        val failed = pending?.failed == true
        if (rows.hasTranslation || rows.hasReading) Row(
            Modifier.fillMaxWidth().horizontalScroll(key(loaded.offsetKey, failed) { rememberScrollState() }),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            key(loaded.offsetKey) {
                CaptionControls(rows, settings, draft, visible && !previewing && editor == null, verified)
            }
            if (showReturn) TextButton(returnToCurrent, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text("回到当前句")
            }
        }
    }
    editor?.takeIf { visible }?.let { mode ->
        key(loaded.offsetKey, mode) {
            LyricSettingsDialog(
                loaded, time.longValue, dialogMotion, timingOnly = mode == LyricEditor.TIMING, mirrorWheel = mirrorWheel,
                onSaved = { resumeFollow(); editor = null },
                onDismiss = { editor = null }
            )
        }
    }
}

private fun WheelPace.spec(remainingMs: Long? = null) =
    tween<Float>(duration(remainingMs), easing = CubicBezierEasing(x1, y1, x2, y2))

/** Reserve the same horizontal space in a temporary straight layout. Rewrapping a large
 * caption every time the wheel switches on would otherwise make the layout oscillate.
 */
@Composable
private fun lyricInset(width: Dp, wheel: Boolean): Dp {
    val theme = LocalDesktopStyle.current.space("md", 14)
    return if (wheel) maxOf(theme, minOf(width * .08f, 32.dp)) else theme
}

@Composable
private fun rememberWheel(
    settings: LyricSettings, width: Int, height: Int, pitch: Int, inset: Dp, mirror: Boolean
): LyricWheel? {
    if (!settings.wheel || pitch <= 0) return null
    val insetPx = with(LocalDensity.current) { inset.roundToPx() }
    return remember(settings, width, height, pitch, insetPx, mirror) {
        LyricWheel(width, height, pitch, wheelMirrored(settings.wheelOpening, mirror),
            settings.wheelArcDegrees, settings.wheelSpacingPercent, insetPx).takeIf { it.neighbours > 0 }
    }
}

/** A bounded, non-scrollable sample. Only its button moves the synthetic lines, once per
 * press. The settings sheet keeps vertical gestures and no player time or lyrics are read.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun LyricWheelPreview(
    settings: LyricSettings, animated: Boolean, mirrorWheel: Boolean, modifier: Modifier = Modifier
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val motion = animated && lifecycle == Lifecycle.State.RESUMED && LocalWindowInfo.current.isWindowFocused &&
        ValueAnimator.areAnimatorsEnabled()
    val density = LocalDensity.current
    val size = settings.size.coerceAtMost(22)
    val lineHeight = (size * 1.34f).sp
    val pitch = with(density) { maxOf(48.dp, lineHeight.toDp() + settings.spacing.dp) }
    val samples = remember { listOf("小圆点", "方格纸", "三角尺", "平行线") }
    val blurCache = rememberLyricBlur()
    var target by remember { mutableIntStateOf(1) }
    val ink = LocalLyricInk.current
    val colors = MaterialTheme.colorScheme
    val preview = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    Column(modifier.fillMaxWidth().bringIntoViewRequester(preview), horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(
            Modifier.fillMaxWidth().height(minOf(244.dp, pitch * 4.75f)).clipToBounds()
                .clearAndSetSemantics { contentDescription = "轮盘预览，当前句为${samples[target]}" },
            contentAlignment = Alignment.Center
        ) {
            val inset = lyricInset(maxWidth, wheel = true)
            val row = with(density) { pitch.roundToPx() }
            val wheel = rememberWheel(settings, constraints.maxWidth, constraints.maxHeight, row, inset, mirrorWheel)
                ?.takeIf { motion }
            val cursor = if (wheel == null) null else animateFloatAsState(target.toFloat(),
                animationSpec = WheelPace.from(settings.wheelPace).spec(), label = "预览换句")
            samples.forEachIndexed { index, text ->
                val current = index == target
                Box(
                    Modifier.fillMaxWidth().height(pitch).graphicsLayer {
                        val distance = (index - (cursor?.value ?: target.toFloat())) * row
                        translationY = distance + (wheel?.y(distance) ?: 0f)
                        translationX = wheel?.x(distance) ?: 0f
                        rotationZ = wheel?.degrees(distance) ?: 0f
                        alpha = wheel?.opacity(distance) ?: if (abs(distance) <= row) 1f else 0f
                    }.padding(horizontal = inset),
                    contentAlignment = Alignment.Center
                ) {
                    val inkLayer = if (wheel == null) Modifier else Modifier.graphicsLayer {
                        wheelInk(index - (cursor?.value ?: target.toFloat()), wheel.neighbours,
                            if (current) 0 else settings.activeBlur, blurCache)
                    }
                    Text(text, Modifier.fillMaxWidth().then(inkLayer), fontSize = size.sp, lineHeight = lineHeight,
                        color = if (current) ink?.accent ?: colors.primary else ink?.line ?: colors.onSurfaceVariant,
                        fontFamily = lyricFontFamily(settings.font), fontWeight = lyricWeight(current),
                        textAlign = settings.atWheel(wheel, LocalLayoutDirection.current).textAlign,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        TextButton({
            scope.launch {
                // On phones the sliders can push the active sample above the dialog viewport.
                preview.bringIntoView()
                target = 3 - target
            }
        }) { Text("预览换句") }
    }
}

private fun LazyListState.distanceFromCenter(index: Int): Float {
    val info = layoutInfo
    val row = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return Float.NaN
    // Half-viewport content padding puts the origin at the centre. Use precisely the
    // same integer anchor as scrollToItem, even when an odd row height rounds down.
    return (row.offset + row.size / 2).toFloat()
}

private fun Modifier.wheelRow(
    wheel: LyricWheel?, state: LazyListState, index: Int, captionPixels: Float
): Modifier {
    if (wheel == null) return this
    return graphicsLayer {
        val distance = state.distanceFromCenter(index)
        if (!distance.isFinite()) {
            alpha = 0f
            return@graphicsLayer
        }
        translationX = wheel.x(distance)
        translationY = wheel.y(distance)
        // The original's baseline remains on the same ray even for missing captions.
        transformOrigin = TransformOrigin(.5f, (.5f - captionPixels / (2f * size.height)).coerceAtLeast(0f))
        rotationZ = wheel.degrees(distance)
        alpha = wheel.opacity(distance)
    }
}

@Composable
private fun LyricRow(
    line: LyricLine,
    settings: LyricSettings,
    active: Boolean,
    inset: Dp,
    relative: Int,
    reading: CaptionStage?,
    translation: CaptionStage?,
    extra: Dp,
    emphasize: Boolean,
    animate: Boolean,
    seeking: Boolean,
    remainingMs: Long?,
    neighbours: Int?,
    wheelPosition: (() -> Float)?,
    wordTime: LongState?,
    panEnd: Long,
    continuous: Boolean,
    onOverflow: (Boolean) -> Unit,
    viewport: Int,
    onAnchor: (Int?) -> Unit,
    enabled: Boolean,
    centerFocus: Int?,
    state: LazyListState,
    seekOwner: (Long) -> Unit,
    copy: LyricCopy?,
    source: Int,
    onJump: () -> Unit,
    modifier: Modifier
) {
    // A replay can reuse the exact same document and text. Never retarget an old reader
    // action, held activation key or half-finished double tap to the new occurrence.
    val jump by key(seekOwner) { rememberUpdatedState(onJump) }
    val cover = LocalCoverTap.current
    val window = LocalWindowInfo.current
    val hasBody = remember(line.text) { line.text.isNotBlank() }
    val canCopy = enabled && copy != null && hasBody
    val life = key(copy, source, canCopy, enabled, seekOwner) { rememberCoroutineScope() }
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val openMenu: () -> Boolean = {
        canCopy && life.isActive && window.isWindowFocused && copy?.open(source) == true
    }
    val menuInput = if (canCopy) Modifier.songMenuInput("lyric:${copy.hashCode()}:$source") {
        openMenu()
    } else Modifier
    val align = settings.textAlign
    val content = MaterialTheme.colorScheme.onSurface
    val ink = LocalLyricInk.current
    val accent = ink?.accent ?: MaterialTheme.colorScheme.primary
    val fill = wordTime != null && settings.highlightWords && line.hasKrcTiming && hasBody
    val baseColor = when {
        fill -> ink?.pending ?: content.copy(alpha = .62f)
        active -> accent
        else -> ink?.line ?: content.copy(alpha = .68f)
    }
    val caption = ink?.translation ?: if (active) content else content.copy(alpha = .64f)
    val family = lyricFontFamily(settings.font)
    var focused by remember { mutableStateOf(false) }
    var armed by remember(seekOwner) { mutableStateOf<Key?>(null) }
    LaunchedEffect(focused, centerFocus) {
        if (focused && centerFocus != null) {
            val row = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == centerFocus }
            if (row != null) state.scrollToItem(centerFocus, row.size / 2)
        }
    }
    // A weight change can alter glyph advances. Never clip the newly active text with
    // the previous weight's cached word paths or horizontal overflow measurement.
    val weight = lyricWeight(active && hasBody)
    val layout = remember(line, settings.lyricSize, family, weight, align) { mutableStateOf<TextLayoutResult?>(null) }
    // Only timed or overflowing rows use glyph metrics. When a neighbour fits,
    // its first layout need not recompose the row during the cover transition.
    val overflow by remember(layout) {
        derivedStateOf(structuralEqualityPolicy()) {
            layout.value?.takeIf { it.getLineRight(0) - it.getLineLeft(0) > it.size.width }
        }
    }
    val result = if (active || wordTime != null) layout.value else overflow
    val pan = remember(result) {
        result?.let {
            val left = it.getLineLeft(0)
            // A left-to-right UI can give a fully RTL line an LTR paragraph. Follow
            // the opening glyph run, using the same direction as the timed fragments.
            val start = it.layoutInput.text.indexOfFirst { ch -> !ch.isWhitespace() }.coerceAtLeast(0)
            LyricPan(left, it.getLineRight(0) - left, it.size.width.toFloat(),
                it.getBidiRunDirection(start) == ResolvedTextDirection.Rtl)
        }?.takeIf { it.scrolls }
    }
    // Hiding the accent changes only the paint. A wide original with word
    // timestamps still has a measured reading position, including silent gaps.
    val followInk = wordTime != null && pan != null && continuous && line.hasKrcTiming
    val brush = if ((fill || followInk) && result != null) remember(line, result, settings.offset) {
        WordBrush(line.clippedForPlayback(settings.offset), result)
    } else null
    if (active && result != null) {
        val padding = with(LocalDensity.current) { (settings.lyricGap / 2).roundToPx() }
        val focus = if (result.size.height + 2 * padding > viewport) padding + result.size.height / 2 else null
        SideEffect {
            onAnchor(focus)
            onOverflow(pan != null)
        }
    }
    Box(
        modifier.fillMaxWidth().heightIn(min = 48.dp)
            .then(if (focused) Modifier.border(2.dp, accent, RoundedCornerShape(10.dp)) else Modifier)
            .semantics(mergeDescendants = true) {
                if (active) stateDescription = "当前句"
                if (enabled) onClick("跳转到这句 ${timingClock(line.seekMs(settings.offset))}") {
                    if (!life.isActive || !window.isWindowFocused) return@onClick false
                    jump()
                    true
                }
                if (canCopy) onLongClick("歌词复制菜单", openMenu)
            }
            .then(menuInput)
            .onKeyEvent {
                if (!enabled || (it.key != Key.Enter && it.key != Key.NumPadEnter &&
                    it.key != Key.DirectionCenter && it.key != Key.Spacebar)) return@onKeyEvent false
                val event = it.nativeKeyEvent
                if (it.type == KeyEventType.KeyDown) {
                    if (event.repeatCount == 0) armed = it.key.takeIf { event.hasNoModifiers() && !event.isCanceled }
                } else if (it.type == KeyEventType.KeyUp) {
                    val activate = armed == it.key && !event.isCanceled && event.hasNoModifiers()
                    armed = null
                    if (activate) jump()
                }
                true
            }
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) armed = null
            }
            .hoverable(hover, enabled = enabled)
            .focusable(enabled)
            .pointerInput(line, enabled, seekOwner, cover, life) {
                if (enabled) detectTapGestures(
                    onLongPress = if (canCopy) ({ _ -> openMenu() }) else null,
                    onDoubleTap = { jump() },
                    onTap = { if (!state.isScrollInProgress) cover?.invoke() }
                )
            }
            .padding(horizontal = inset, vertical = settings.lyricGap / 2),
        contentAlignment = Alignment.Center
    ) {
        val layer = lyricDepthLayer(
            settings, relative, emphasize, animate, seeking, neighbours, wheelPosition, remainingMs,
            current = active, clear = focused || hovered || fill
        )
        Column(Modifier.fillMaxWidth().then(layer.transform)) {
            // Clip just the voice line. Translate its base and timed ink in the same draw
            // pass, keeping the GPU layer, gestures, captions and accessibility bounds fixed.
            val body = if (pan == null && brush == null) {
                // Whole-line mode can still advance several times inside one public tick.
                // Freeze the last visible line on exit, including an onset with no timed ink.
                if (wordTime is WordTime) SideEffect { wordTime.markPainted(wordTime.longValue) }
                Modifier.clipToBounds()
            } else
                Modifier.graphicsLayer().drawWithContent {
                    val ms = wordTime?.longValue
                    if (wordTime is WordTime && ms != null) wordTime.markPainted(ms)
                    val position = if (ms == null) line.startMs else ms + settings.offset
                    // Compute the ink once, before translating either layer. Only authored
                    // KRC timing steers the viewport. LRC always uses the line clock.
                    val follow = followInk && brush != null
                    val simultaneous = brush?.overlapping?.maskAt(position)
                    val current = if (simultaneous == null) brush?.at(position, follow) else null
                    val edge = if (follow) {
                        current?.edge ?: brush?.overlapping?.edgeAt(position)
                            ?: pan?.origin?.takeIf { position <= line.words.first().startMs }
                    } else null
                    val x = pan?.translation(position, line.startMs, panEnd, continuous, edge) ?: 0f
                    clipRect {
                        translate(left = x) {
                            this@drawWithContent.drawContent()
                            if (!fill || brush == null || result == null) return@translate
                            if (simultaneous != null) {
                                if (!simultaneous.isEmpty) clipPath(simultaneous) { drawText(result, accent) }
                                return@translate
                            }
                            if (current == null) return@translate
                            if (current.completed > 0) {
                                clipPath(brush.prefix(current.completed)) { drawText(result, accent) }
                            }
                            if (current.fraction > 0f && current.fraction < 1f) {
                                val part = current.fragment
                                clipPath(brush.fragment(part)) {
                                    clipRect(left = current.clipLeft, right = current.clipRight) {
                                        drawText(result, accent)
                                    }
                                }
                            }
                        }
                    }
                }
            Text(
                line.text.ifBlank { "···" },
                body.fillMaxWidth().lyricGlyphs(layer.softness, layout, baseColor),
                maxLines = 1, softWrap = false, overflow = TextOverflow.Visible,
                color = baseColor,
                fontSize = settings.lyricSize,
                fontFamily = family,
                fontWeight = weight,
                lineHeight = settings.lyricHeight,
                textAlign = align,
                onTextLayout = { layout.value = it }
            )
            if (extra > 0.dp) Spacer(Modifier.height(extra))
            LyricCaption(line.reading, reading, settings, caption, reading = true, softness = layer.softness)
            LyricCaption(line.translation, translation, settings, caption, reading = false, softness = layer.softness)
        }
        if (canCopy) copy.menu?.takeIf { it.source == source }?.let { request ->
            key(request) { LyricCopyMenu(copy, request) }
        }
    }
}

/** Hold only the active token and the two current clips. Reusing paths matters for long
 * lines where rebuilding the full prefix on each display frame would be expensive.
 */
private class WordBrush(private val line: LyricLine, private val layout: TextLayoutResult) {
    val overlapping = if (line.hasOverlappingWords) OverlapBrush(line, layout) else null

    private var word: LyricWord? = null
    private var parts = emptyList<LyricFragment>()
    private var completed = -1
    private lateinit var completedPath: Path
    private var partial: LyricFragment? = null
    private lateinit var partialPath: Path

    fun at(ms: Long, follow: Boolean): LyricFill? {
        val token = (if (follow) line.lastPaintedWord(ms) else line.wordAt(ms)) ?: return null
        if (token !== word) {
            parts = layout.fragments(token)
            word = token
        }
        return parts.fillAt(token.progress(ms))
    }

    fun prefix(until: Int): Path {
        if (completed != until) {
            completedPath = layout.getPathForRange(0, until)
            completed = until
        }
        return completedPath
    }

    fun fragment(part: LyricFragment): Path {
        if (partial !== part) {
            partialPath = layout.getPathForRange(part.from, part.until)
            partial = part
        }
        return partialPath
    }
}

/** A held word can still be filling after a later word has ended. Build a single
 * clip in the original single-line layout, so both fragments pan with the text.
 */
private class OverlapBrush(line: LyricLine, private val layout: TextLayoutResult) {
    private val timing = OverlappingWords(line.words)
    private val mask = Path()
    private val glyphs = HashMap<LyricWord, LyricFragment>()
    private var last: LyricWord? = null
    private var prefixEnd = -1
    private lateinit var prefix: Path

    private fun glyph(word: LyricWord) = glyphs.getOrPut(word) {
        val bounds = layout.getPathForRange(word.from, word.until).getBounds()
        LyricFragment(word.from, word.until, bounds.left, bounds.right,
            layout.getBidiRunDirection(word.from) == ResolvedTextDirection.Rtl)
    }

    /** Read the same mask's trailing glyph, including an already completed second voice. */
    fun edgeAt(ms: Long): Float? = last?.let { LyricFill(glyph(it), it.progress(ms)).edge }

    fun maskAt(ms: Long): Path {
        mask.reset()
        last = timing.paint(ms, completed = { from, until ->
            if (from == 0) {
                if (prefixEnd != until) {
                    prefix = layout.getPathForRange(0, until)
                    prefixEnd = until
                }
                mask.addPath(prefix)
            } else mask.addPath(layout.getPathForRange(from, until))
        }, partial = { word, progress ->
            val fill = LyricFill(glyph(word), progress)
            if (fill.clipRight > fill.clipLeft) {
                mask.addRect(Rect(fill.clipLeft, 0f, fill.clipRight, layout.size.height.toFloat()))
            }
        })
        return mask
    }
}

/** Measure once per token and text layout. Android already knows the wrap and glyph boundaries. */
private fun TextLayoutResult.fragments(word: LyricWord): List<LyricFragment> {
    val first = getLineForOffset(word.from)
    val last = getLineForOffset(word.until - 1)
    return (first..last).mapNotNull { line ->
        val from = maxOf(word.from, getLineStart(line))
        val until = minOf(word.until, getLineEnd(line))
        if (until <= from) return@mapNotNull null
        val bounds = getPathForRange(from, until).getBounds()
        LyricFragment(from, until, bounds.left, bounds.right, getBidiRunDirection(from) == ResolvedTextDirection.Rtl)
    }
}
