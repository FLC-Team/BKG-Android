package cn.flc.bk.player

import android.view.KeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.IconButton
import cn.flc.bk.ActionSheet
import cn.flc.bk.Catalog
import cn.flc.bk.MenuAction
import cn.flc.bk.MenuGrid
import cn.flc.bk.MenuIcons
import cn.flc.bk.MenuSection
import cn.flc.bk.R
import cn.flc.bk.SettingsIcons
import cn.flc.bk.TabCommand
import cn.flc.bk.TabKeys
import cn.flc.bk.canFindTitle
import cn.flc.bk.catalogueRequest
import cn.flc.bk.libraryHash
import cn.flc.bk.lyrics.ControlInk
import cn.flc.bk.searchWord
import cn.flc.bk.shareText
import cn.flc.bk.songMenuInput
import cn.flc.bk.unavailable

/** Phone controls leave the overflow and skipping actions on long press and swipe.
 * Tablet controls still adapt to the space left by the rail and pinned queue.
 */
internal class CapsuleLayout(width: Float, fontScale: Float, quality: Boolean, favorite: Boolean, phone: Boolean) {
    val previous = width >= 450f
    private val fitsNext = width >= 298f
    val next = !phone && fitsNext
    // On phones the title takes the old next-track slot. Do not promote another button into it.
    private val transport = 48 * (3 + (if (previous) 1 else 0) + (if (fitsNext) 1 else 0))
    private val badge = if (previous && quality) maxOf(68f, 32f + 46f * fontScale) else 0f
    private val title = if (width >= 640f) 202f else maxOf(86f, 76f * fontScale)
    private val available = width - transport - 8f - badge
    private val slots = when {
        available >= title + 144f -> 3
        available >= title + 96f -> 2
        available >= maxOf(72f, 64f * fontScale) + 48f -> 1
        else -> 0
    }
    val heart = favorite && slots >= 2
    val mode = slots >= if (favorite) 3 else 2
    val more = !phone && !mode && slots > 0
    val search = mode && available >= title + (if (heart) 192f else 144f)
    // Budget every occupied slot, including the tablet disclosure. Leave the phone's
    // title space alone unless a muted player needs a one-tap way back to audio.
    private fun slot(show: Boolean) = if (show) 48f else 0f
    private val remaining = available + slot(phone && fitsNext) - slot(heart) - slot(mode) -
        slot(mode && !phone || more) - slot(search)
    val volume = !phone && mode && remaining >= title + 48f
    val unmute = volume || remaining >= maxOf(68f, 56f * fontScale) + 48f
}

/** Identity of the confirmed row, not the title temporarily shown during source preparation. */
internal data class PlayerMenuTarget(
    val turn: Long, val index: Int, val track: Track?, val pending: Track?, val failed: Track?,
    val changingQuality: Boolean, val mode: PlayMode
) {
    constructor(state: PlaybackState) : this(state.playbackTurn, state.currentIndex, state.current,
        state.pending, state.failed, state.changingQuality, state.mode)

    val confirmable get() = turn != 0L && index >= 0 && track != null && track.id.isNotBlank() &&
        !track.unavailable && pending == null && failed == null && !changingQuality

    fun matches(live: PlaybackState?) = live != null && live.playbackTurn == turn &&
        live.currentIndex == index && live.current == track && live.pending == pending &&
        live.failed == failed && live.changingQuality == changingQuality && live.mode == mode
}

/** A popup callback may outlive its animation, the activity, login, or a repeated occurrence
 * of the same recording. Consume only a matching, still-open popup, at most once.
 */
internal class PlayerMenu(
    val target: PlayerMenuTarget,
    val enabled: Boolean,
    val liked: Boolean?,
    private val live: () -> PlaybackState?,
    private val cycleMode: () -> Unit,
    private val selectMode: (PlayMode) -> Unit,
    private val favorite: ((Track, Boolean) -> Unit)?
) {
    var token by mutableStateOf<Any?>(null)
        private set
    private var retired = false
    val offersFavorite get() = favorite != null
    val canFavorite get() = enabled && offersFavorite && liked != null && target.confirmable
    val favoriteLabel get() = if (liked == true) "取消喜欢" else "喜欢"
    private val query by lazy(LazyThreadSafetyMode.NONE) {
        if (enabled && target.confirmable) target.track?.takeIf { it.canFindTitle() }?.let { searchWord(it.title) }
        else null
    }
    val canSearch get() = query != null
    fun current() = !retired && enabled && target.matches(live())
    fun open(): Boolean {
        if (!current()) return false
        if (token == null) token = Any()
        return true
    }
    fun dismiss() { token = null }
    fun retire() { retired = true; dismiss() }
    private fun accept(expected: Any?): Boolean {
        if (token !== expected) return false
        dismiss()
        return current()
    }
    fun cycle() { if (accept(null)) cycleMode() }
    fun choose(expected: Any, mode: PlayMode) { if (accept(expected)) selectMode(mode) }
    fun like(expected: Any? = null) {
        if (canFavorite && accept(expected)) favorite?.invoke(checkNotNull(target.track), checkNotNull(liked))
    }
    fun tool(expected: Any, open: () -> Unit) {
        if (accept(expected)) open()
    }
    /** Use only the checked, visible title. Local imports may already use a display name
     * without its extension as the title. Never append a URI, artist or pending selection.
     */
    fun findTitle(expected: Any?, submit: (String) -> Unit): Boolean {
        val title = query ?: return false
        if (!accept(expected)) return false
        submit(title)
        return true
    }
}

@Composable
internal fun rememberPlayerMenu(
    state: PlaybackState, enabled: Boolean = true, liked: Boolean? = null,
    onFavorite: ((Track, Boolean) -> Unit)? = null
): PlayerMenu {
    val session = remember { Catalog.active.value }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase by lifecycle.currentStateAsState()
    val active = enabled && LocalQueueActive.current && LocalPlayerActive.current &&
        !LocalPlayerPreview.current && phase == Lifecycle.State.RESUMED
    val target = PlayerMenuTarget(state)
    val apply by rememberUpdatedState(onFavorite)
    val menu = remember(target, active, liked, onFavorite != null, LocalQueuePlacement.current, lifecycle) {
        PlayerMenu(target, active, liked, live = {
            if (session?.isCurrentSession() == true && lifecycle.currentState == Lifecycle.State.RESUMED)
                Playback.state.value else null
        }, Playback::cycleMode, Playback::selectMode,
            if (onFavorite != null) { song, before -> apply?.invoke(song, before) } else null)
    }
    DisposableEffect(menu) { onDispose { menu.retire() } }
    return menu
}

/** Space belongs to the focused action, never the enclosing play/pause shortcut. */
@Composable
internal fun Modifier.playerButtonKeys(enabled: Boolean, action: () -> Unit): Modifier {
    val view = LocalView.current
    val keys = remember(enabled) { TabKeys() }
    return onFocusChanged { if (!it.isFocused) keys.reset() }.onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        if (event.keyCode != KeyEvent.KEYCODE_SPACE) return@onPreviewKeyEvent false
        val result = keys.handle(event.keyCode, event.action, !event.hasNoModifiers(), event.repeatCount,
            event.isCanceled, false, event.deviceId, view.hasWindowFocus())
        if (enabled && result == TabCommand.Activate) action()
        result != TabCommand.Pass
    }
}

internal const val FIND_PLAYER_TITLE = "查找同名歌曲"

private fun PlayerMenu.searchItem(token: Any, submit: (String) -> Unit) =
    MenuAction(FIND_PLAYER_TITLE, MenuIcons.search) { findTitle(token, submit) }

internal enum class PlayerSongAction { Details, AddToPlaylist, Share }

/** Only the two player surfaces provide these actions. The same mode chooser is
 * also used in the queue, where a menu belongs to a specific row instead.
 */
internal val LocalPlayerSongActions = compositionLocalOf<PlayerSongActions?> { null }

internal class PlayerSongActions(
    private val onDetails: (Track) -> Unit,
    private val onShare: (Track) -> Unit,
    private val onAdd: ((Track) -> Unit)? = null
) {
    /** Bind to the exact occurrence at presentation. Only a current sheet may
     * dispatch it, even if the next track has the same title or recording ID.
     */
    fun command(menu: PlayerMenu, token: Any, action: PlayerSongAction,
                current: () -> Boolean): (() -> Unit)? {
        if (!menu.enabled || !menu.target.confirmable) return null
        val song = menu.target.track ?: return null
        val send = when (action) {
            PlayerSongAction.Details -> onDetails
            PlayerSongAction.AddToPlaylist -> onAdd?.takeIf {
                song.libraryHash != null && song.catalogueRequest() != null
            }
            PlayerSongAction.Share -> onShare.takeIf { song.shareText() != null }
        } ?: return null
        return { menu.tool(token) { if (current()) send(song) } }
    }
}

/** Check public labels and write capability only while the sheet is open. */
@Composable
private fun songItems(menu: PlayerMenu, token: Any): List<MenuAction> {
    val actions = LocalPlayerSongActions.current
    val latest by rememberUpdatedState(actions)
    return remember(menu, token, actions) {
        if (actions == null) emptyList() else PlayerSongAction.entries.mapNotNull { action ->
            val run = actions.command(menu, token, action) { latest === actions } ?: return@mapNotNull null
            when (action) {
                PlayerSongAction.Details -> MenuAction("歌曲资料", SettingsIcons.about, run = run)
                PlayerSongAction.AddToPlaylist -> MenuAction(QueueLibraryAction.AddToPlaylist.label,
                    MenuIcons.addPlaylist, run = run)
                PlayerSongAction.Share -> MenuAction("分享歌曲信息", MenuIcons.share, run = run)
            }
        }
    }
}

private val PlayMode.symbol get() = when (this) {
    PlayMode.LOOP -> R.drawable.bk_repeat_all
    PlayMode.SINGLE -> R.drawable.bk_repeat_one
    PlayMode.SHUFFLE -> R.drawable.bk_shuffle
}

/** The settings sheet and the mode chooser operate on the same confirmed turn. */
@Composable
private fun ModeChoices(menu: PlayerMenu, token: Any) {
    MenuSection("播放模式")
    MenuGrid(PlayMode.entries.map { mode ->
        MenuAction(mode.label, ImageVector.vectorResource(mode.symbol), checked = mode == menu.target.mode) {
            menu.choose(token, mode)
        }
    })
}

@Composable
internal fun PlayerSearchButton(menu: PlayerMenu, submit: (String) -> Unit) {
    key(menu) {
        val window = LocalWindowInfo.current
        val search: () -> Unit = { if (window.isWindowFocused) menu.findTitle(null, submit) }
        IconButton(search, modifier = Modifier.size(PlayerTarget).playerButtonKeys(true, search)) {
            Icon(Icons.Default.Search, FIND_PLAYER_TITLE, Modifier.size(PlayerGlyph))
        }
    }
}

/** Full-screen title lookup stays inside the settings sheet at every window width. */
@Composable
internal fun PlayerHeaderTools(
    menu: PlayerMenu, settingsReady: Boolean, onSettings: () -> Unit,
    onFindTitle: ((String) -> Unit)?, ink: ControlInk?, lyrics: PlayerLyricTools,
    cover: Boolean, reveal: () -> Unit, versions: () -> Unit
) {
    val submit = onFindTitle?.takeIf { menu.canSearch }
    key(menu, lyrics, cover, submit != null) {
        DisposableEffect(menu) { onDispose { menu.dismiss() } }
        val window = LocalWindowInfo.current
        val token = menu.token
        val enabled = menu.enabled && (window.isWindowFocused || token != null)
        val show: () -> Unit = {
            if (window.isWindowFocused && menu.open()) lyrics.cancel()
        }
        Box {
            IconButton(show, modifier = Modifier.size(PlayerTarget).playerButtonKeys(enabled, show)
                .semantics { onClick("打开播放设置", null) }, enabled = enabled) {
                Icon(Icons.Default.Settings, "播放设置", Modifier.size(PlayerGlyph),
                    tint = ink?.control?.takeIf { menu.enabled } ?: LocalContentColor.current)
            }
            if (token != null) ActionSheet("播放设置", menu::dismiss, menu.target.track) {
                val pane = lyrics.pane
                val songs = songItems(menu, token)
                val ready = menu.enabled && menu.target.track != null && menu.target.pending == null &&
                    !menu.target.changingQuality && pane?.busy != true
                MenuGrid(buildList {
                    add(MenuAction("歌词版本", SettingsIcons.lyrics, ready) {
                        if (ready) menu.tool(token) { lyrics.versions(pane, versions) }
                    })
                    for (mode in LyricEditor.entries) {
                        val editable = ready && (cover || pane?.open != null)
                        val icon = if (mode == LyricEditor.TIMING) MenuIcons.timing else MenuIcons.edit
                        add(MenuAction(mode.label, icon, editable) {
                            if (editable) menu.tool(token) { lyrics.edit(mode, pane, cover, reveal) }
                        })
                    }
                    add(MenuAction("播放控件设置", MenuIcons.tune, settingsReady) {
                        if (settingsReady) menu.tool(token, onSettings)
                    })
                    if (submit != null) add(menu.searchItem(token, submit))
                    addAll(songs)
                })
                PlaybackVolumeSection(menu, token)
                ModeChoices(menu, token)
            }
        }
    }
}

@Composable
internal fun PlayerMenuPopup(menu: PlayerMenu, withFavorite: Boolean, onFindTitle: ((String) -> Unit)? = null) {
    val token = menu.token ?: return
    ActionSheet("播放操作", menu::dismiss, menu.target.pending ?: menu.target.track) {
        val songs = songItems(menu, token)
        MenuGrid(buildList {
            if (onFindTitle != null && menu.canSearch) add(menu.searchItem(token, onFindTitle))
            if (withFavorite && menu.offersFavorite) {
                val icon = if (menu.liked == true) Icons.Default.Favorite else MenuIcons.favorite
                add(MenuAction(menu.favoriteLabel, icon, menu.canFavorite) { menu.like(token) })
            }
            addAll(songs)
        })
        PlaybackVolumeSection(menu, token)
        ModeChoices(menu, token)
    }
}

@Composable
internal fun MorePlaybackButton(menu: PlayerMenu, onFindTitle: ((String) -> Unit)? = null) {
    Box {
        IconButton(onClick = { menu.open() }, enabled = menu.enabled,
            modifier = Modifier.size(PlayerTarget).playerButtonKeys(menu.enabled) { menu.open() }) {
            Icon(Icons.Default.MoreVert, "更多播放操作", Modifier.size(PlayerGlyph))
        }
        PlayerMenuPopup(menu, withFavorite = true, onFindTitle = onFindTitle)
    }
}

/** The mode icon always supports direct selection via long press, keyboard and accessibility. */
internal enum class ModeDisclosure { None, Hint, Button }

@Composable
internal fun ModeButton(state: PlaybackState, ink: ControlInk? = null) =
    ModeControls(rememberPlayerMenu(state), ink, ModeDisclosure.Button)

/** Keep the motion outside the menu key. A mode change retires all old action callbacks
 * immediately, while the confirmed replacement glyph can still settle into its slot.
 */
@Composable
internal fun rememberModeGlyph(mode: PlayMode, enabled: Boolean): @Composable (Color) -> Unit {
    var previous by remember { mutableStateOf(mode) }
    val enter = remember(mode) { Animatable(if (enabled && previous != mode) 0f else 1f) }
    SideEffect { previous = mode }
    LaunchedEffect(enter, enabled) {
        if (!enabled) enter.snapTo(1f)
        else if (enter.value < 1f) enter.animateTo(1f, tween(175))
    }
    val area = Modifier.size(PlayerGlyph).graphicsLayer {
        alpha = .55f + .45f * enter.value
        scaleX = .74f + .26f * enter.value
        scaleY = scaleX
    }
    return { tint -> Icon(painterResource(mode.symbol), null, area, tint = tint) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ModeControls(
    menu: PlayerMenu, ink: ControlInk? = null, disclosure: ModeDisclosure, onFindTitle: ((String) -> Unit)? = null,
    separateSearch: Boolean = false, fullMotion: Boolean? = null, glyph: (@Composable (Color) -> Unit)? = null
) {
    val mode = menu.target.mode
    val icon = mode.symbol
    val color = ink?.control ?: LocalContentColor.current
    val rotating = fullMotion?.let { rememberTransportIcon(icon, it, Modifier.size(PlayerGlyph), color) }
    val normal = if (fullMotion == null) glyph
        ?: rememberModeGlyph(mode, LocalPlayerMotion.current && LocalWindowInfo.current.isWindowFocused) else null
    key(menu) {
        val source = remember { MutableInteractionSource() }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                Box(Modifier.size(PlayerTarget).clip(CircleShape)
                    .songMenuInput("play-mode") { menu.open() }
                    .playerButtonKeys(menu.enabled, menu::cycle)
                    .semantics {
                        contentDescription = "${mode.label}，切换模式"
                        customActions = listOf(CustomAccessibilityAction("选择播放模式", menu::open))
                    }
                    .combinedClickable(interactionSource = source, indication = LocalIndication.current,
                        enabled = menu.enabled, role = Role.Button,
                        onLongClickLabel = "选择播放模式", onLongClick = { menu.open() }, onClick = menu::cycle),
                    contentAlignment = Alignment.Center) {
                    if (rotating != null) Box(Modifier.transportPress(source, fullMotion == true)) { rotating() }
                    else normal?.invoke(color)
                    if (disclosure == ModeDisclosure.Hint) Icon(Icons.Default.KeyboardArrowDown, null,
                        Modifier.align(Alignment.BottomCenter).size(14.dp), tint = color)
                }
                PlayerMenuPopup(menu, withFavorite = false, onFindTitle = onFindTitle)
            }
            if (disclosure == ModeDisclosure.Button) IconButton(onClick = { menu.open() }, enabled = menu.enabled,
                modifier = Modifier.size(PlayerTarget).playerButtonKeys(menu.enabled) { menu.open() }) {
                val hasSongs = LocalPlayerSongActions.current != null && menu.target.confirmable
                if (onFindTitle != null && (hasSongs || !separateSearch && menu.canSearch))
                    Icon(Icons.Default.MoreVert, "更多播放操作", Modifier.size(PlayerGlyph), tint = color)
                else Icon(painterResource(R.drawable.bk_down), "选择播放模式", Modifier.size(PlayerGlyph), tint = color)
            }
        }
    }
}
