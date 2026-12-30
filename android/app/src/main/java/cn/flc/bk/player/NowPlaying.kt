package cn.flc.bk.player

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.IconButton
import cn.flc.bk.TextButton
import cn.flc.bk.ActionSheet
import cn.flc.bk.Catalog
import cn.flc.bk.GestureCue
import cn.flc.bk.GestureHint
import cn.flc.bk.rememberGestureFeedback
import cn.flc.bk.MenuAction
import cn.flc.bk.MenuCard
import cn.flc.bk.MenuIcons
import cn.flc.bk.MenuRow
import cn.flc.bk.MenuSection
import cn.flc.bk.PlayerCoverData
import cn.flc.bk.QualityHint
import cn.flc.bk.QualityNotice
import cn.flc.bk.R
import cn.flc.bk.SongArtist
import cn.flc.bk.rememberQualityInfo
import cn.flc.bk.playerCoverData
import cn.flc.bk.motionDuration
import cn.flc.bk.songMenuInput
import cn.flc.bk.lyrics.ControlInk
import cn.flc.bk.lyrics.LyricPage
import cn.flc.bk.lyrics.rememberLyricPageAction
import cn.flc.bk.lyrics.LyricPane
import cn.flc.bk.lyrics.fullLyricsForPlayer
import cn.flc.bk.lyrics.LyricSettingsRevision
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToLong

/** The checked item is a preference. Only a confirmed source can populate the actual-quality line. */
@Composable
private fun QualityMenu(state: PlaybackState, controls: ControlVisibility? = null, ink: ControlInk? = null) {
    val track = state.pending ?: state.current ?: return
    if (!track.supportsQuality) return
    if (if (state.pending == null) state.localOnly else state.pendingLocalOnly) {
        Text("仅本机", Modifier.padding(horizontal = 6.dp).semantics {
            contentDescription = "本曲仅使用本机文件"
        }, color = ink?.secondary ?: MaterialTheme.colorScheme.primary, fontSize = 11.sp,
            lineHeight = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        return
    }
    val preferred by Playback.quality.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // A failed preference write can reopen the sheet before the next frame.
    // Give the retry its own set of clickable actions even in that case.
    var opening by remember(track.id) { mutableStateOf<Any?>(null) }
    val expanded = opening != null
    val switching = controls != null && state.changingQuality
    DisposableEffect(controls, expanded) {
        controls?.quality = expanded
        onDispose { controls?.quality = false }
    }
    var unsaved by remember(track.id) { mutableStateOf<String?>(null) }
    val local = state.localMatch && state.pending == null && track.id == state.current?.id
    val label = if (local) "本机文件"
        else when (preferred) { "320" -> "320K"; "flac" -> "FLAC"; "high" -> "HIGH"; else -> "128K" }
    Box {
        TextButton(onClick = { opening = Any() }, contentPadding = PaddingValues(horizontal = 6.dp),
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .semantics {
                    contentDescription = if (local) "本机文件，点按选择在线音质" else "首选音质 $label，点按切换"
                    if (switching) stateDescription = "正在切换音质"
                }) {
            val badge = if (ink == null) Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(.1f))
                else Modifier.border(1.dp, ink.track, CircleShape)
            val color = ink?.secondary ?: LocalContentColor.current
            val spin = switching && !expanded && LocalPlayerActive.current && LocalPlayerMotion.current &&
                !state.lowPower && LocalWindowInfo.current.isWindowFocused
            Box(badge.padding(horizontal = 7.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
                // Keep the original label's width and a stable touch target while the source changes.
                Text(label, if (spin) Modifier.graphicsLayer { alpha = 0f }.clearAndSetSemantics { } else Modifier,
                    fontSize = 11.sp, color = color, lineHeight = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                if (spin) {
                    val phase = rememberInfiniteTransition(label = "音质切换").animateFloat(
                        0f, 360f, infiniteRepeatable(tween(700, easing = LinearEasing)), label = "切换角度"
                    )
                    Canvas(Modifier.size(11.dp)) {
                        drawArc(color, phase.value, 270f, false, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round))
                    }
                }
            }
        }
        if (!expanded) return@Box
        key(opening) {
            ActionSheet("首选音质", { opening = null }, track) {
                val info = rememberQualityInfo(track, expanded)
                Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    MenuSection("首选音质")
                    Text(state.qualityStatus(track), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (local) Text("选择音质将在线获取音源", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    unsaved?.let { Text("未能保存 ${qualityOptions[it]}，请重试", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall) }
                }
                MenuCard {
                    qualityOptions.forEach { (key, name) ->
                        MenuRow(MenuAction(name, MenuIcons.music, checked = preferred == key) {
                            val target = Playback.qualityTarget(state)
                            opening = null
                            unsaved = null
                            scope.launch {
                                if (!Playback.chooseQuality(key, target)) {
                                    unsaved = key
                                    opening = Any()
                                }
                            }
                        }) { QualityHint(info, key) }
                    }
                }
                QualityNotice(info, Modifier.padding(horizontal = 4.dp))
            }
        }
    }
}

@Composable
private fun TransportIcon(
    asset: Int, description: String, action: () -> Unit, modifier: Modifier = Modifier,
    ink: ControlInk? = null, motion: Boolean = false
) {
    val source = remember { MutableInteractionSource() }
    IconButton(action, modifier.size(PlayerTarget), interactionSource = source) {
        Icon(painterResource(asset), description, Modifier.size(PlayerGlyph).transportPress(source, motion),
            tint = ink?.control ?: LocalContentColor.current)
    }
}

private const val focusNotice = "音频中断 · 等待恢复"

@Composable
private fun MainButton(
    requested: Boolean, interrupted: Boolean, large: Boolean, animated: Boolean, ink: ControlInk? = null,
    full: Boolean = false
) {
    val c = MaterialTheme.colorScheme
    var timer by remember { mutableStateOf(false) }
    if (timer) SleepTimerButtonDialog { timer = false }
    val source = remember { MutableInteractionSource() }
    val emphasized = ink?.themedPlay == true &&
        (source.collectIsHoveredAsState().value || source.collectIsPressedAsState().value)
    IconButton(
        onClick = Playback::toggle,
        interactionSource = source,
        modifier = Modifier.size(if (large) 68.dp else PlayerTarget).timerHold { timer = true }.semantics {
            // Keep one accessible action even while both glyphs are on screen.
            contentDescription = when {
                interrupted -> "取消自动恢复"
                requested -> "暂停"
                else -> "播放"
            }
            if (interrupted) {
                stateDescription = "音频中断，结束后将自动恢复播放"
                liveRegion = LiveRegionMode.Polite
            }
        },
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = when {
                ink?.themedPlay == true -> if (emphasized) ink.playHover else ink.progress
                large -> c.primary
                else -> Color.Transparent
            },
            contentColor = when {
                ink?.themedPlay == true -> ink.playIcon
                large -> c.onPrimary
                else -> c.onSurface
            }
        )
    ) {
        if (full) {
            val asset = if (requested) R.drawable.bk_pause else R.drawable.bk_play
            val glyph = rememberTransportIcon(asset, animated,
                Modifier.size(if (large) PlayGlyphLarge else PlayerGlyph), LocalContentColor.current)
            Box(Modifier.transportPress(source, animated)) { glyph() }
        } else Crossfade(requested, animationSpec = tween(if (animated) 150 else 0), label = "播放状态") { on ->
            Icon(painterResource(if (on) R.drawable.bk_pause else R.drawable.bk_play),
                null, Modifier.size(if (large) PlayGlyphLarge else PlayerGlyph))
        }
    }
}

/** No cover lookup, implicit play action or queue mutation is appropriate before the first confirmation. */
@Composable
internal fun FailedCapsule(song: Track, retry: () -> Unit, dismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
        .background(colors.errorContainer, CircleShape).heightIn(min = 62.dp)
        .padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
            Text("播放失败", fontWeight = FontWeight.SemiBold, color = colors.onErrorContainer, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(song.title, style = MaterialTheme.typography.bodySmall, color = colors.onErrorContainer,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(onClick = retry) { Text("重试", color = colors.onErrorContainer, maxLines = 1) }
        IconButton(onClick = dismiss) {
            Icon(Icons.Default.Close, "关闭播放失败提示", Modifier.size(PlayerGlyph), tint = colors.onErrorContainer)
        }
    }
}

/** The capsule previews a candidate while the lyrics and actual progress still belong to the old song. */
@Composable
fun MiniPlayer(
    state: PlaybackState, open: () -> Unit, queue: () -> Unit,
    onArtist: ((Track, SongArtist) -> Unit)? = null,
    liked: Boolean? = null, onFavorite: ((Track, Boolean) -> Unit)? = null,
    controlsEnabled: Boolean = true, onFindTitle: ((String) -> Unit)? = null, phone: Boolean = true
) {
    val failure = state.firstFailure
    if (failure != null) {
        FailedCapsule(failure, { Playback.retryFirstFailure(failure) }, { Playback.dismissFirstFailure(failure) })
        return
    }
    val menu = rememberPlayerMenu(state, controlsEnabled, liked, onFavorite)
    PlaybackCapsule(state, open, queue, onArtist, menu, onFindTitle, phone)
}

/** Long-press the capsule for the same controls when there is no space for an overflow icon.
 * Keep the original artwork tap, title tap and horizontal / vertical swipe surface intact.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PlaybackCapsule(
    state: PlaybackState, open: () -> Unit, queue: () -> Unit,
    onArtist: ((Track, SongArtist) -> Unit)?, menu: PlayerMenu, onFindTitle: ((String) -> Unit)? = null,
    phone: Boolean = true
) {
    if (state.pending == null && state.current == null) return
    val retry = state.pending == null && state.failed != null
    val c = MaterialTheme.colorScheme
    // The parent can recompose while the constrained row keeps the same dimensions.
    // Invalidate its subcomposition on a new playback target, even with identical titles.
    val latestState = rememberUpdatedState(state)
    val latestMenu = rememberUpdatedState(menu)
    val neighbour = rememberNeighbourSwipe(state)
    var scrub by remember(state.playbackTurn, state.currentIndex) { mutableStateOf<Long?>(null) }
    val window = LocalWindowInfo.current
    // The first proposal has no full player to show. Never queue an expansion for
    // confirmation, and recheck the session and occurrence when a gesture completes.
    val expand: (() -> Unit)? = if (state.current == null || !menu.enabled) null else {
        { if (window.isWindowFocused && menu.current()) open() }
    }
    val activation = when {
        expand != null -> Modifier.combinedClickable(interactionSource = null, indication = null,
            onClickLabel = "展开播放器", onClick = expand,
            onLongClickLabel = "更多播放操作", onLongClick = { menu.open() })
        menu.enabled -> Modifier.pointerInput(menu) {
            detectTapGestures(onLongPress = { menu.open() })
        }.focusable()
        else -> Modifier
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            .playerSwipe(state.current?.id, state.currentIndex, state.pending?.id, up = expand, neighbour = neighbour)
            .playerInput(PlayerArea.Capsule, expandTurn = state.playbackTurn.takeIf { expand != null }) {
                if (it == PlayerKey.Expand) expand?.invoke()
            }
            .capsuleFocus()
            .semantics {
                customActions = buildList {
                    add(CustomAccessibilityAction("上一首") { Playback.previous(); true })
                    add(CustomAccessibilityAction("下一首") { Playback.next(); true })
                    if (menu.enabled) add(CustomAccessibilityAction("更多播放操作", menu::open))
                    if (menu.enabled) add(CustomAccessibilityAction("调节应用音量", menu::open))
                    if (menu.canSearch && onFindTitle != null) add(CustomAccessibilityAction(FIND_PLAYER_TITLE) {
                        window.isWindowFocused && menu.findTitle(null, onFindTitle)
                    })
                    if (retry) add(CustomAccessibilityAction("重试播放") { Playback.retry(); true })
                }
            }
            .shadow(9.dp, CircleShape, ambientColor = c.primary, spotColor = c.onSurface.copy(.17f))
            .background(c.surface)
            .then(activation)
            .padding(start = 8.dp, end = 5.dp, top = 7.dp, bottom = 7.dp)
    ) {
        val state = latestState.value
        val song = state.pending ?: state.current ?: return@BoxWithConstraints
        val menu = latestMenu.value
        val animated = LocalPlayerMotion.current && !state.lowPower && LocalWindowInfo.current.isWindowFocused
        val picture = key(song.id) { playerCoverData(song) }
        val capsuleWidth = maxWidth
        val layout = CapsuleLayout(maxWidth.value, LocalDensity.current.fontScale,
            song.supportsQuality, menu.offersFavorite, phone)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(42.dp).capsuleAnchor(song, picture.bytes != null).clip(CircleShape)) {
                    InkCover(song, picture, animated, Modifier.fillMaxSize(), capsule = true)
                }
                if (state.pending != null) {
                    if (animated) CircularProgressIndicator(modifier = Modifier.fillMaxSize(), strokeWidth = 2.dp)
                    else Box(Modifier.fillMaxSize().border(2.dp, c.primary, CircleShape))
                } else CircularProgressIndicator(
                    progress = { ((scrub ?: state.positionMs).toFloat() / state.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxSize(), strokeWidth = 2.dp, trackColor = c.primary.copy(.12f)
                )
                if (!layout.unmute) MutedCoverBadge(Modifier.align(Alignment.BottomEnd))
            }
            Box(Modifier.padding(start = 8.dp).weight(1f).songMenuInput("capsule") { menu.open() }) {
                val arriving = neighbour.arriving(song)
                SwipeSongInfo(neighbour, animated, arriving) {
                    TrackLayer(song, state.previewChange, animated && arriving == null,
                        Modifier.fillMaxWidth(), capsule = true, label = "曲目") { shown ->
                        PlayerSongLabel(state, shown, layout = null, onArtist = onArtist, capsuleWidth = capsuleWidth,
                            covered = !menu.enabled)
                    }
                }
                scrub?.let {
                    Box(Modifier.matchParentSize().background(c.surface), contentAlignment = Alignment.CenterStart) {
                        Text(clock(it), color = c.primary, maxLines = 1)
                    }
                }
            }
            if (layout.previous) QualityMenu(state)
            val glyph = if (layout.mode) rememberModeGlyph(menu.target.mode, animated) else null
            key(menu) {
                if (layout.search && menu.canSearch && onFindTitle != null) PlayerSearchButton(menu, onFindTitle)
                if (layout.unmute) PlayerVolumeButton(menu, always = layout.volume)
                if (layout.heart) PlayerFavorite(menu.liked == true, animated, null, menu.canFavorite) { menu.like() }
                when {
                    layout.mode -> ModeControls(menu, disclosure = if (phone) ModeDisclosure.None else ModeDisclosure.Button,
                        onFindTitle = onFindTitle, separateSearch = layout.search, glyph = glyph)
                    layout.more -> MorePlaybackButton(menu, onFindTitle)
                    else -> PlayerMenuPopup(menu, withFavorite = true, onFindTitle = onFindTitle)
                }
            }
            if (layout.previous) TransportIcon(R.drawable.bk_previous, "上一首", Playback::previous,
                modifier = Modifier.transportHold(-1, state, { scrub = it }, state.timelineSeek()))
            MainButton(state.playWhenReady, state.interrupted, large = false, animated = animated)
            if (layout.next) TransportIcon(R.drawable.bk_next, "下一首", Playback::next,
                modifier = Modifier.transportHold(1, state, { scrub = it }, state.timelineSeek()))
            TransportIcon(R.drawable.bk_playlist, "播放队列", queue)
        }
    }
}

/** At an end of the scrolling credits the scrollable may consume no movement. Stop that
 * same horizontal drag from becoming a skip. Leave vertical capsule expansion untouched.
 */
private fun Modifier.creditDragBoundary(): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val start = awaitFirstDown(requireUnconsumed = false)
        val gesture = PlayerDrag(viewConfiguration.touchSlop)
        while (true) {
            val point = awaitPointerEvent().changes.singleOrNull() ?: break
            if (point.id != start.id || !point.pressed || point.isConsumed) break
            val delta = point.position - start.position
            gesture.move(delta.x, delta.y)
            if (gesture.axis == PlayerAxis.Vertical) break
            if (gesture.axis == PlayerAxis.Horizontal) point.consume()
        }
    }
}

/** The pending title must not replace the confirmed song. Suppress accessibility for
 * its 140 ms visual exit and avoid retaining any label under a covering panel.
 */
@Composable
private fun PlayerStatus(status: String?, motion: Boolean, content: @Composable (String) -> Unit) {
    if (!motion) {
        if (status != null) content(status)
        return
    }
    AnimatedContent(status, transitionSpec = {
        val spec = tween<Float>(140, easing = TrackMotion.fadeEase)
        (fadeIn(spec) togetherWith fadeOut(spec)) using null
    }, label = "播放状态") { message ->
        if (message != null) Box(Modifier.inactivePlayer(message != status)) { content(message) }
    }
}

/** Full player and wide capsule share the public-credit rules. Bind a press to the confirmed
 * occurrence, including a replay of the same queue row. Never retain the whole queue in a click.
 */
@Composable
internal fun PlayerSongLabel(
    state: PlaybackState, shown: Track, layout: PlayerLayout?, onArtist: ((Track, SongArtist) -> Unit)?,
    information: (() -> Unit)? = null, ink: ControlInk? = null, covered: Boolean = false,
    capsuleWidth: Dp = 0.dp, live: () -> PlaybackState = { Playback.state.value }
) {
    val capsule = layout == null
    val compact = layout?.compact == true
    val short = layout?.short == true
    val colors = MaterialTheme.colorScheme
    val retry = state.pending == null && state.failed != null
    val loading = if (capsule) state.loadingNotice() else null
    val upcoming = if (capsule && !covered && shown == state.current) nextTrackNotice(state) else null
    val notice = when {
        state.interrupted && (layout == null || layout.narrow || layout.titleInHeader) -> focusNotice
        !capsule -> null
        retry && state.selectionFailed -> "切换失败 · 在队列中重试"
        retry -> "播放失败 · 在队列中重试"
        loading != null -> loading
        upcoming != null -> upcoming
        capsuleWidth < 450.dp && state.localOnly && shown.id == state.current?.id ->
            "仅本机 · " + shown.artist.ifBlank { "未知歌手" }
        capsuleWidth < 450.dp && state.localMatch && shown.id == state.current?.id ->
            "本机文件 · " + shown.artist.ifBlank { "未知歌手" }
        else -> null
    }
    val offer = onArtist != null && notice == null && (!capsule || capsuleWidth >= 640.dp)
    val credits = remember(offer, shown) { if (offer) shown.playerArtists() else emptyList() }
    val visible = shown == (if (capsule) state.pending ?: state.current else state.current)
    val target = remember(state.playbackTurn, state.currentIndex) { SeekTarget(state.playbackTurn, state.currentIndex) }
    val window = LocalWindowInfo.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase by lifecycle.currentStateAsState()
    val interactive = visible && !covered && LocalPlayerActive.current && !LocalPlayerPreview.current &&
        phase == Lifecycle.State.RESUMED && window.isWindowFocused
    val ready = interactive && shown == state.current && state.pending == null && !state.changingQuality &&
        state.playbackTurn != 0L
    val subtitleColor = when {
        !capsule -> ink?.secondary ?: colors.onSurfaceVariant
        retry -> colors.error
        loading != null -> colors.primary
        else -> colors.onSurfaceVariant
    }
    val subtitleStyle = if (capsule) MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 18.sp)
        else MaterialTheme.typography.bodyMedium
    BoxWithConstraints(Modifier.fillMaxWidth().inactivePlayer(!visible)) {
        val beside = capsule || compact && maxWidth >= maxOf(240f, 200 * LocalDensity.current.fontScale).dp
        val links = credits.isNotEmpty() && maxWidth >= (when {
            capsule -> 200.dp
            beside -> 240.dp
            else -> 48.dp
        }) && (!short || beside)
        key(shown, target, ready, links) {
            val scope = rememberCoroutineScope()
            val open by rememberUpdatedState(onArtist)
            val details by rememberUpdatedState(information)
            fun current(): Boolean {
                if (!scope.isActive || !ready || !window.isWindowFocused || lifecycle.currentState != Lifecycle.State.RESUMED)
                    return false
                val now = live()
                return target.matches(now.playbackTurn, now.currentIndex) && now.current == shown &&
                    now.pending == null && !now.changingQuality
            }
            val title: @Composable (Modifier) -> Unit = { area ->
                val touch = if (capsule) area else area.heightIn(min = 48.dp).clickable(
                    enabled = ready && information != null, onClickLabel = "歌曲资料"
                ) { if (current()) details?.invoke() }
                Column(touch, verticalArrangement = Arrangement.Center) {
                    Text(if (short && notice != null) "等待恢复 · ${shown.title}" else shown.title,
                        color = if (capsule) colors.onSurface else ink?.title ?: LocalContentColor.current,
                        fontSize = if (capsule) 15.sp else if (compact) 18.sp else 24.sp,
                        lineHeight = if (capsule) 21.sp else if (compact) 24.sp else 32.sp,
                    fontWeight = FontWeight.Medium, maxLines = if (layout?.twoLineTitle == true) 2 else 1,
                    overflow = TextOverflow.Ellipsis)
                    if (!links && !short) Text(notice ?: shown.artist.ifBlank { "未知歌手" },
                        modifier = if (loading != null && visible && !covered)
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                        color = subtitleColor, style = subtitleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            val names: @Composable (Modifier) -> Unit = { area ->
                PlayerArtistLinks(credits, { artist ->
                    if (current() && artist in credits) open?.invoke(shown, artist)
                }, if (capsule && ready) area.creditDragBoundary() else area,
                    enabled = ready, color = subtitleColor, style = subtitleStyle)
            }
            when {
                !links -> title(Modifier.fillMaxWidth())
                beside -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    title(Modifier.weight(1f))
                    names(Modifier.weight(1f).padding(start = 8.dp))
                }
                else -> Column(Modifier.fillMaxWidth()) {
                    title(Modifier.fillMaxWidth())
                    names(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

private fun clock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return (seconds / 60).toString().padStart(2, '0') + ":" + (seconds % 60).toString().padStart(2, '0')
}

/** A tap seeks on release. Only a horizontal drag owns preview, leaving vertical motion to the strip. */
@Composable
private fun Timeline(
    position: Long, state: PlaybackState, queueVisible: Boolean,
    preview: (Long?) -> Unit, seek: (Long) -> Unit, ink: ControlInk?, modifier: Modifier = Modifier
) {
    val c = MaterialTheme.colorScheme
    val fill = ink?.progress ?: c.primary
    val clockColor = ink?.muted ?: c.onSurfaceVariant
    val duration = state.durationMs
    var precision by remember { mutableIntStateOf(1) }
    val feedback by rememberUpdatedState(rememberGestureFeedback())
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = LocalPlayerActive.current && LocalWindowInfo.current.isWindowFocused &&
        lifecycle.isAtLeast(Lifecycle.State.STARTED)
    val report by rememberUpdatedState(preview)
    val commit by rememberUpdatedState(seek)
    val fraction = (position.toFloat() / duration.coerceAtLeast(1)).coerceIn(0f, 1f)
    val now by rememberUpdatedState(position)
    val labelStyle = MaterialTheme.typography.labelSmall
    var focused by remember { mutableStateOf(false) }
    val elapsed = clock(position)
    val total = if (duration > 0) clock(duration) else "--:--"
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // A split-screen resize cancels the gesture. A change in the width of the clock digits does not.
        val availableWidth = maxWidth
        val clocks = clocksFit(availableWidth.value, LocalDensity.current.fontScale, maxOf(elapsed.length, total.length))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (clocks) Text(elapsed, Modifier.clearAndSetSemantics { }, color = clockColor,
                style = labelStyle, maxLines = 1)
            Canvas(
                Modifier.weight(1f).height(48.dp).padding(horizontal = 4.dp)
                .then(if (focused) Modifier.border(2.dp, fill, CircleShape) else Modifier)
                .progressSemantics(fraction)
                .semantics {
                    contentDescription = "播放进度"
                    stateDescription = if (duration > 0) "已播放 $elapsed，共 $total" else "时长未知"
                    if (duration > 0) {
                        customActions = listOf(
                            CustomAccessibilityAction("后退 5 秒") { seek(now - 5000); true },
                            CustomAccessibilityAction("快进 5 秒") { seek(now + 5000); true }
                        )
                        setProgress { value ->
                            if (!value.isFinite()) return@setProgress false
                            seek((value.coerceIn(0f, 1f) * duration).roundToLong())
                            true
                        }
                    }
                }
                .onKeyEvent {
                    if (it.type != KeyEventType.KeyDown || duration <= 0 || it.nativeKeyEvent.isCanceled ||
                        it.isCtrlPressed || it.isShiftPressed || it.isAltPressed || it.isMetaPressed) false
                    else when (it.key) {
                        Key.DirectionLeft -> { seek(now - 5000); true }
                        Key.DirectionRight -> { seek(now + 5000); true }
                        else -> false
                    }
                }.onFocusChanged { focused = it.isFocused }.focusable(duration > 0)
                .pointerInput(duration, active, state.pending?.id, state.seekRevision, state.sessionActive,
                    queueVisible, availableWidth) {
                    if (duration <= 0 || !active) return@pointerInput
                    val inset = 10.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        val drag = PlayerDrag(viewConfiguration.touchSlop)
                        val scrub = PrecisionScrub(duration, inset, size.width.toFloat(), 40.dp.toPx(),
                            viewConfiguration.touchSlop)
                        var held: ScrubGuard.Drag? = null
                        var release: Long? = null
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val point = event.changes.singleOrNull() ?: break
                                if (point.id != down.id || point.isConsumed) break
                                val delta = point.position - down.position
                                val unlocked = drag.axis == null
                                drag.move(delta.x, delta.y)
                                if (drag.axis == PlayerAxis.Vertical) break
                                if (point.changedToUp()) {
                                    point.consume()
                                    val target = scrub.update(point.position.x, -delta.y)
                                    if (scrub.canRelease(drag)) {
                                        if (held == null) commit(target) else release = target
                                    }
                                    break
                                }
                                if (!point.pressed) break
                                if (drag.axis != PlayerAxis.Horizontal) continue
                                point.consume()
                                if (unlocked && state.sessionActive) {
                                    held = Playback.beginScrub(SeekTarget(state.playbackTurn, state.currentIndex),
                                        state.seekRevision)
                                }
                                val target = scrub.update(point.position.x, -delta.y)
                                if (precision != scrub.scale) {
                                    precision = scrub.scale
                                    feedback(GestureCue.Tick)
                                }
                                report(target)
                            }
                        } finally {
                            held?.let { Playback.endScrub(it, release) }
                            precision = 1
                            if (drag.axis == PlayerAxis.Horizontal) report(null)
                        }
                    }
                }
            ) {
                val start = Offset(10.dp.toPx(), if (clocks) center.y else size.height * .75f)
                val end = Offset((size.width - start.x).coerceAtLeast(start.x), start.y)
                val current = start + (end - start) * fraction
                val width = 4.dp.toPx()
                drawLine(ink?.track ?: c.onSurface.copy(.12f), start, end,
                    if (ink == null) width else 3.dp.toPx(), StrokeCap.Round)
                drawLine(fill, start, current, width, StrokeCap.Round)
                if (ink != null) drawCircle(ink.background, 8.dp.toPx(), current)
                drawCircle(fill, 6.dp.toPx(), current)
            }
            if (clocks) Text(total, Modifier.clearAndSetSemantics { }, color = clockColor,
                style = labelStyle, maxLines = 1)
        }
        if (precision > 1 || !clocks) Text(if (precision > 1) "$elapsed · 1/$precision" else elapsed,
            Modifier.align(Alignment.TopCenter).heightIn(max = 24.dp).clearAndSetSemantics { },
            color = if (precision > 1) fill else clockColor, style = labelStyle, maxLines = 1)
    }
}

@Composable
private fun PlayerCover(
    state: PlaybackState, track: Track, tint: Color, picture: PlayerCoverData,
    toggle: () -> Unit, close: () -> Unit, position: LyricPosition?, modifier: Modifier,
    enabled: Boolean,
    animated: Boolean, placement: Modifier = Modifier, cue: String? = null, wash: Modifier = Modifier
) {
    // A horizontal drag should cancel the tap without moving the cover or switching songs.
    BoxWithConstraints(modifier.playerSwipe(track.id, state.currentIndex, state.pending?.id, down = close,
        horizontal = false),
        contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth * .88f, maxHeight * .91f, 480.dp)
        val tap = Modifier.semantics {
            contentDescription = "歌曲封面"
            if (position != null) stateDescription = if (position == LyricPosition.RIGHT) "歌词在右侧" else "歌词在左侧"
        }.playerButtonKeys(enabled, toggle)
            .clickable(interactionSource = null, indication = null, enabled = enabled,
                onClickLabel = if (position == null) "查看歌词" else "互换封面与歌词位置", onClick = toggle)
        ExpandingCover(placement.then(wash.coverSquare(side, constraints)), track, tint, picture.bytes != null) { cover ->
            Box(cover.background(MaterialTheme.colorScheme.surface).then(tap)) {
                InkCover(track, picture, animated, Modifier.fillMaxSize())
            }
        }
        if (cue != null) ScrubCue(cue, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
        else if (enabled && maxHeight >= 136.dp && !LocalPlayerReading.current)
            GestureHint("player", "下滑收起 · 长按播放键定时",
                Modifier.align(Alignment.BottomCenter).padding(8.dp))
    }
}

@Composable
internal fun PlayerFavorite(
    liked: Boolean, animated: Boolean, ink: ControlInk?, enabled: Boolean = true, full: Boolean = false, favorite: () -> Unit
) {
    val c = MaterialTheme.colorScheme
    IconButton(favorite, enabled = enabled, modifier = Modifier.size(PlayerTarget).playerButtonKeys(enabled, favorite)
        .semantics { contentDescription = if (liked) "取消喜欢" else "喜欢" }) {
        if (full) {
            val target = if (liked) ink?.favorite ?: c.error else ink?.control ?: c.onSurface
            val tint = animateColorAsState(target, tween(if (animated) 140 else 0, easing = TrackMotion.fadeEase),
                label = "喜欢")
            Icon(if (liked) Icons.Default.Favorite else Icons.Default.FavoriteBorder, null,
                Modifier.size(PlayerGlyph), tint = tint.value)
        } else AnimatedContent(liked, transitionSpec = {
            if (animated) (scaleIn() + fadeIn()) togetherWith (scaleOut() + fadeOut())
            else EnterTransition.None togetherWith ExitTransition.None
        }, label = "收藏") { selected ->
            Icon(if (selected) Icons.Default.Favorite else Icons.Default.FavoriteBorder, null, Modifier.size(PlayerGlyph),
                tint = if (!enabled) c.onSurface.copy(alpha = .38f)
                    else if (selected) ink?.favorite ?: c.error else ink?.control ?: c.onSurface)
        }
    }
}

/** Keep one swipe target across wake-up and layout variants. The pinned queue must not be toggled shut. */
@Composable
internal fun ControlStrip(
    state: PlaybackState, time: Long, preview: (Long?) -> Unit, queue: () -> Unit,
    controls: ControlVisibility, hidden: Boolean, layout: PlayerLayout, animated: Boolean,
    queueVisible: Boolean, seek: (Long) -> Unit, ink: ControlInk? = null,
    modeMenu: PlayerMenu = rememberPlayerMenu(state, enabled = !hidden)
) {
    val mouse = remember { MutableInteractionSource() }
    val hovered by mouse.collectIsHoveredAsState()
    DisposableEffect(hovered) {
        controls.hovered = hovered
        onDispose { controls.hovered = false }
    }
    val swipe = if (queueVisible || LocalPlayerReading.current) Modifier else Modifier.playerSwipe(
        state.current?.id, state.currentIndex, state.pending?.id, up = queue, horizontal = false
    )
    Box(Modifier.fillMaxWidth().height(layout.stripHeight.dp).hoverable(mouse).then(swipe)) {
        AnimatedVisibility(!hidden,
            enter = fadeIn(tween(if (animated) 180 else 0, easing = controlEase)),
            exit = fadeOut(tween(if (animated) 180 else 0, easing = controlEase))) {
            val inactive = Modifier.inactivePlayer(hidden)
            val buttons: @Composable (Modifier) -> Unit = { area ->
                Row(area,
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (layout.simple) Arrangement.SpaceEvenly else Arrangement.SpaceBetween) {
                    if (!layout.simple) ModeControls(modeMenu, ink, ModeDisclosure.None, fullMotion = animated)
                    TransportIcon(R.drawable.bk_previous, "上一首", Playback::previous,
                        Modifier.transportHold(-1, state, preview, seek), ink, animated)
                    MainButton(state.playWhenReady, state.interrupted, layout.large, animated, ink, full = true)
                    TransportIcon(R.drawable.bk_next, "下一首", Playback::next,
                        Modifier.transportHold(1, state, preview, seek), ink, animated)
                    if (!layout.simple) TransportIcon(R.drawable.bk_playlist, "播放队列", queue, ink = ink, motion = animated)
                }
            }
            if (layout.inline) {
                Row(inactive.fillMaxWidth()) {
                    key(state.current?.id, state.currentIndex, state.playbackTurn) {
                        Timeline(time, state, queueVisible, preview, seek, ink, Modifier.weight(1f))
                    }
                    buttons(Modifier)
                }
            } else {
                Column(inactive) {
                    key(state.current?.id, state.currentIndex, state.playbackTurn) {
                        Timeline(time, state, queueVisible, preview, seek, ink)
                    }
                    buttons(Modifier.fillMaxWidth())
                }
            }
        }
        if (hidden) {
            Box(Modifier.matchParentSize().clickable(onClick = controls::wake),
                contentAlignment = if (layout.dual) Alignment.BottomCenter else Alignment.Center) {
                Text("显示播放控件", Modifier.padding(vertical = 12.dp), color = ink?.secondary ?: MaterialTheme.colorScheme.primary,
                    maxLines = 1, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** Reorder both keyed slots at the dimmest point of a short inward movement. Keep
 * focus, manual browsing and the existing lyric subscription throughout the swap.
 */
@Composable
internal fun DualPlayerPanes(
    modifier: Modifier, swapped: Boolean,
    controls: @Composable (Modifier) -> Unit, words: @Composable (Modifier) -> Unit,
    exchange: State<Float>? = null
) {
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        for (first in listOf(true, false)) {
            val showWords = first == swapped
            key(showWords) {
                val base = Modifier.weight(1f).fillMaxHeight()
                val pane = if (exchange == null) base else base.graphicsLayer {
                    val distance = 1f - abs(exchange.value * 2f - 1f)
                    val inward = if (first == ltr) 1 else -1
                    translationX = inward * distance * 18.dp.toPx()
                    alpha = 1f - distance
                }
                if (showWords) words(pane) else controls(pane)
            }
        }
    }
}

/** Bind slider, keyboard, accessibility and lyric actions to the exact confirmed occurrence. */
internal fun PlaybackState.timelineSeek(): (Long) -> Unit {
    val target = SeekTarget(playbackTurn, currentIndex)
    return { ms -> Playback.seekFrom(target, ms) }
}

/** Width changes reuse playback and lyric time. Both panes share the same transient slider preview. */
@Composable
fun NowPlaying(
    state: PlaybackState, track: Track, liked: Boolean, favorite: () -> Unit,
    close: () -> Unit, queue: () -> Unit, pickLrc: () -> Unit, information: () -> Unit,
    queueVisible: Boolean = false, queueCoversPlayer: Boolean = queueVisible,
    idleRequest: Long? = null, onIdleConsumed: (Long) -> Unit = {},
    onArtist: ((Track, SongArtist) -> Unit)? = null, onFindTitle: ((String) -> Unit)? = null
) {
    val reading = LocalPlayerReading.current
    val active = LocalPlayerActive.current
    val peeking = LocalPlayerPreview.current
    val allowed = LocalPlayerMotion.current && !state.lowPower
    val window = LocalWindowInfo.current
    val animated = allowed && window.isWindowFocused
    val picture = key(track.id) { playerCoverData(track) }
    val artwork = picture.bytes
    val savedControls = rememberControlPreferences()
    val preferences = savedControls ?: ControlPreferences()
    var settings by rememberSaveable { mutableStateOf(false) }
    val lowMemory = lowMemoryPlayer()
    val reduced = !animated || lowMemory
    val pageMotion = !reduced && active && !queueCoversPlayer && motionDuration(600) > 0
    val art = rememberPlayerArtwork(artwork, savedControls != null, preferences.background.detail(settings), lowMemory)
    val scene = rememberPlayerScene(preferences.background, art)
    val c = scene.colors
    val ink = scene.controls
    val tint by animateColorAsState(
        art.accent?.let { Color(it or 0xff000000.toInt()) } ?: MaterialTheme.colorScheme.primary,
        tween(if (reduced) 0 else 450), label = "封面取色"
    )
    val interaction = remember { ControlVisibility() }
    var lyricPage by rememberSaveable { mutableStateOf(false) }
    val lyrics = enteringIdleLyrics(state, idleRequest, onIdleConsumed) { lyricPage = true } || lyricPage
    var preview by remember(track.id, state.currentIndex, state.playbackTurn) { mutableStateOf<Long?>(null) }
    val seek = remember(state.playbackTurn, state.currentIndex) { state.timelineSeek() }
    val playLine = remember(state.playbackTurn, state.currentIndex) {
        val target = SeekTarget(state.playbackTurn, state.currentIndex)
        return@remember { ms: Long -> Playback.playFrom(target, ms) }
    }
    val lyricClock = remember(state.playbackTurn, state.seekRevision) {
        LyricClock(state.playbackTurn, state.seekRevision)
    }
    val time = preview ?: state.positionMs
    val scrubSource by Catalog.lyricRevision.collectAsState()
    val scrubStyle by LyricSettingsRevision.collectAsState()
    val application = LocalContext.current.applicationContext
    val sides = remember(application) { LyricPositionStore.device(application) }
    val position = rememberLyricPosition(sides, scrubStyle)
    val swap = rememberLyricSwap(sides)
    val scrubLyrics = rememberScrubLyrics(track, state.playbackTurn, active && !peeking, scrubSource, scrubStyle)
    PlayerSurface(c, Modifier.fillMaxSize().observePlayerInput(interaction).semantics { paneTitle = "全屏播放器" }) {
        Box(Modifier.fillMaxSize().playerReveal()) {
            PlayerBackdrop(scene, tint, active && state.playing && !settings && !queueVisible, reduced)
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val keyboard = LocalInputModeManager.current
            val returnButton = remember { FocusRequester() }
            LaunchedEffect(queueVisible, active) {
                if (active && !queueVisible && keyboard.inputMode == InputMode.Keyboard) returnButton.requestFocus()
            }
            val fontScale = LocalDensity.current.fontScale
            val showStrip = preferences.show || reading || state.interrupted || preview != null
            val layout = remember(maxWidth, maxHeight, fontScale, preferences.compact, showStrip) {
                PlayerLayout(maxWidth.value, maxHeight.value, fontScale, preferences.compact || !showStrip)
            }
            val dual = layout.dual
            val direction = LocalLayoutDirection.current
            val side = position ?: LyricPosition.RIGHT
            val target = side.firstIn(direction)
            val exchange = key(dual, direction) {
                animateFloatAsState(if (target) 1f else 0f,
                    tween(if (dual && animated) 285 else 0), label = "歌词与封面换边")
            }
            val first by remember(exchange) { derivedStateOf { exchange.value >= .5f } }
            val swapped = if (animated) first else target
            val wordsOnRight = if (dual) swapped == LyricPosition.RIGHT.firstIn(direction)
                else side == LyricPosition.RIGHT
            val compact = layout.compact
            val simple = layout.simple
            val narrow = layout.narrow
            val modeMenu = rememberPlayerMenu(state, !queueCoversPlayer && !settings && preview == null)
            val tools = rememberPlayerMenu(state, track == state.current && !queueCoversPlayer &&
                !settings && preview == null && !interaction.quality && modeMenu.token == null)
            val sourceRevision = scrubSource
            val lyricTools = remember(tools, sourceRevision) {
                PlayerLyricTools { tools.current() && Catalog.lyricRevision.value == sourceRevision }
            }
            val showingCover = !dual && !lyrics
            val fullLyrics = fullLyricsForPlayer(track, state.playbackTurn, scrubSource, scrubStyle,
                active && !peeking, !showingCover, queueCoversPlayer) { revision, loaded ->
                scrubLyrics?.show(revision, loaded)
            }
            if (showingCover) SideEffect { lyricTools.cancel() }
            val available = active && !queueCoversPlayer && !settings && preview == null &&
                !interaction.quality && modeMenu.token == null && tools.token == null && (!dual || position != null)
            val page = remember(dual, lyrics, state.playbackTurn) { Any() }
            val changePage = rememberLyricPageAction(page, if (!available) null else {
                { if (dual) swap() else lyricPage = !lyrics }
            })
            val switchable = changePage != null
            val switchLyrics: () -> Unit = { changePage?.invoke() }
            val hidden = interaction.shouldHide(state, preferences, reading,
                blocked = !active || settings || queueVisible || preview != null ||
                    modeMenu.token != null || tools.token != null,
                dual = dual, lyrics = lyrics)
            val lift = animateFloatAsState(if (hidden && dual && animated) 1f else 0f,
                tween(if (animated) 180 else 0, easing = controlEase), label = "封面栏居中")
            val centered = if (!dual || layout.inline) Modifier else Modifier.graphicsLayer {
                translationY = lift.value * layout.stripHeight.dp.toPx() / 2
            }
            val heading: @Composable (Modifier) -> Unit = { area ->
                Row(area, verticalAlignment = Alignment.CenterVertically) {
                    TrackLayer(track, state.change, animated, Modifier.weight(1f).heightIn(min = 48.dp),
                        alignment = Alignment.CenterStart, label = "当前歌曲") { shown ->
                        PlayerSongLabel(state, shown, layout, onArtist, information, ink,
                            covered = queueCoversPlayer || settings || interaction.quality || preview != null)
                    }
                    QualityMenu(state, interaction, ink)
                    PlayerFavorite(liked, animated, ink, full = true, favorite = favorite)
                }
            }
            val gutter = if (dual) 16.dp else 8.dp
            val showVolume = maxWidth >= if (layout.titleInHeader) 700.dp else 600.dp
            val fitsUnmute = if (layout.titleInHeader) showVolume else !narrow || maxWidth >= 260.dp
            val notice = if (state.interrupted) focusNotice else state.loadingNotice(withTitle = true)
            val status = notice ?: if (active && !queueCoversPlayer && !settings && preview == null)
                nextTrackNotice(state) else null
            Column(Modifier.fillMaxSize().padding(horizontal = gutter)
                .playerInput(PlayerArea.Full) {
                    when (it) {
                        PlayerKey.Lyrics -> switchLyrics()
                        PlayerKey.Close -> if (queueVisible) queue() else close()
                        else -> Unit
                    }
                }) {
                Row(Modifier.fillMaxWidth().zIndex(1f).playerReveal()
                    .playerSwipe(track.id, state.currentIndex, state.pending?.id, down = close, horizontal = false),
                    horizontalArrangement = if (narrow) Arrangement.SpaceBetween else Arrangement.Start,
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = close, modifier = Modifier.size(PlayerTarget).focusRequester(returnButton)) {
                        Icon(painterResource(R.drawable.bk_down), "收起播放器", Modifier.size(PlayerGlyph),
                            tint = ink?.control ?: LocalContentColor.current)
                    }
                    if (simple) ModeControls(modeMenu, ink,
                        if (narrow || layout.titleInHeader) ModeDisclosure.Hint else ModeDisclosure.Button, fullMotion = animated)
                    if (layout.titleInHeader) heading(Modifier.weight(1f).padding(start = 8.dp))
                    else if (!narrow && state.failed != null && state.pending == null) {
                        TextButton(onClick = Playback::retry, modifier = Modifier.weight(1f)) {
                            Text(if (state.selectionFailed) "切换失败 · 重试" else "播放失败 · 重试",
                                color = c.error, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    } else if (!narrow) Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                        PlayerStatus(status, animated && !queueCoversPlayer) { message ->
                            Text(message,
                                modifier = if (!queueCoversPlayer) Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                                    else Modifier,
                                fontSize = 11.sp, lineHeight = 15.sp, color = ink?.muted ?: c.primary,
                                letterSpacing = 1.4.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (simple) TransportIcon(R.drawable.bk_playlist, "播放队列", queue, ink = ink, motion = animated)
                    if (fitsUnmute) PlayerVolumeButton(tools, always = showVolume, ink = ink)
                    PlayerHeaderTools(tools, savedControls != null, { settings = true }, onFindTitle, ink, lyricTools,
                        cover = showingCover, reveal = { lyricPage = true }, versions = pickLrc)
                }
                if (narrow || layout.titleInHeader) PlayerStatus(
                    status.takeUnless { state.interrupted }, animated && !queueCoversPlayer && !state.interrupted
                ) { message ->
                    // Keep the confirmed title and artist links while the stream or a candidate loads.
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(message, Modifier.weight(1f)
                            .semantics { if (!queueCoversPlayer) liveRegion = LiveRegionMode.Polite },
                            color = ink?.secondary ?: c.primary, style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (notice != null) {
                            val bar = Modifier.width(48.dp).clearAndSetSemantics { }
                            if (animated) LinearProgressIndicator(bar)
                            else Box(bar.height(3.dp).background(ink?.secondary ?: c.primary))
                        }
                    }
                }
                val lyricPane: @Composable (Modifier) -> Unit = pane@{ box ->
                    // Browsing up from the capsule must not start a lyric lookup until the drag commits.
                    if (peeking) {
                        Spacer(box)
                        return@pane
                    }
                    val switching = animated && active && !queueCoversPlayer && !settings && preview == null && !lowMemory
                    val entrance = rememberLyricEntrance(track, state.change, switching)
                    LyricTrackLayer(track, fullLyrics, sourceRevision, state.change, switching, box.playerReveal()) { page, leaving ->
                        LyricPane(page, time, seek, Modifier.fillMaxSize().inactivePlayer(leaving),
                            onPlayLine = playLine,
                            onReady = { if (leaving) it else entrance(it) }, covered = queueCoversPlayer,
                            reduceMotion = !allowed, previewing = preview != null,
                            seekRevision = state.seekRevision, mirrorWheel = wordsOnRight, durationMs = state.durationMs,
                            wordClock = lyricClock.takeIf {
                                !leaving && state.canSampleWords() && !settings && !queueCoversPlayer
                            },
                            onInteraction = { if (!leaving) interaction.browsing = it })
                    }
                }
                val controls: @Composable (Modifier) -> Unit = { area ->
                    Column(area, horizontalAlignment = Alignment.CenterHorizontally) {
                        if (dual) {
                            PlayerCover(state, track, tint, picture, switchLyrics, close, side,
                                Modifier.weight(1f).fillMaxWidth(), switchable, animated, centered)
                        } else {
                            CoverLyricsTransition(lyrics, pageMotion, Modifier.weight(1f).fillMaxWidth(),
                                cover = { panel, wash ->
                                    val cue = if (preview != null && !lyrics) scrubLyrics?.cue(
                                        time, scrubSource, scrubStyle
                                    ) else null
                                    PlayerCover(state, track, tint, picture, switchLyrics, close, null, panel,
                                        !lyrics && switchable, animated, cue = cue, wash = wash)
                                }) { panel ->
                                LyricPage(panel, seek, switchLyrics.takeIf { lyrics && switchable }) {
                                    lyricPane(Modifier.fillMaxSize())
                                }
                            }
                        }
                        Column(Modifier.widthIn(max = 504.dp).fillMaxWidth().playerReveal()
                            .padding(horizontal = if (compact) 6.dp else 16.dp, vertical = if (compact) 0.dp else 14.dp)) {
                            if (!layout.titleInHeader) heading(Modifier.fillMaxWidth().zIndex(1f).then(centered))
                            if (showStrip) ControlStrip(state, time, { preview = it }, queue, interaction, hidden, layout, animated,
                                queueVisible, seek, ink, modeMenu)
                        }
                    }
                }
                CompositionLocalProvider(LocalPlayerLyricTools provides lyricTools) {
                    if (dual) {
                        DualPlayerPanes(Modifier.weight(1f).fillMaxWidth(), swapped, controls, lyricPane,
                            exchange.takeIf { animated })
                    } else controls(Modifier.weight(1f).fillMaxWidth())
                }
            }
        }
    }
    if (active && settings && savedControls != null) {
        ControlSettingsDialog(savedControls, state.sessionActive, art, tint, state.playing, !allowed || lowMemory, afterExit = {
            settings = false
            close()
        }) { settings = false }
    }
}
