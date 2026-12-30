package cn.flc.bk

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import cn.flc.bk.player.*
import cn.flc.bk.lyrics.LyricTarget
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    internal var detailEscape: QueueEscapeKeys? = null
    internal var playerEscape: ((KeyEvent) -> Boolean)? = null
    internal var idleInput: (() -> Unit)? = null

    // System and hardware keys can reach the Activity without any Compose node holding focus.
    override fun onUserInteraction() {
        super.onUserInteraction()
        idleInput?.invoke()
    }

    /** A drawer opened by touch need not have any focused Compose node. Pair unhandled
     * keys at the Activity, keeping selection and predictive Back on one dispatcher.
     */
    private fun handleDetailKey(event: KeyEvent): Boolean {
        val keys = detailEscape ?: return false
        val result = keys.handle(event.keyCode, event.action, event.deviceId,
            event.isCtrlPressed || event.isAltPressed || event.isShiftPressed || event.isMetaPressed ||
                event.isSymPressed || event.isFunctionPressed,
            event.repeatCount, event.isCanceled, hasWindowFocus())
        if (result == PlayerKey.Close) onBackPressedDispatcher.onBackPressed()
        return result != PlayerKey.Pass
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        playerEscape?.invoke(event) == true || handleDetailKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        playerEscape?.invoke(event) == true || handleDetailKey(event) || super.onKeyUp(keyCode, event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) detailEscape?.reset()
        super.onWindowFocusChanged(hasFocus)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val host = ViewModelProvider(this)[BrowserHost::class.java]
        val appearance = host.appearance
        setContent {
            // Report the first usable navigation frame, including the user's selected theme.
            var ready by remember { mutableStateOf(false) }
            ReportDrawnWhen { ready }
            val startup = host.startupPage.collectAsStateWithLifecycle().value
            val style = appearance.collectAsStateWithLifecycle().value
            if (style == null) {
                // Keep the system launch surface while loading, without flashing the default palette.
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Image(painterResource(R.drawable.logo), "正在打开音乐库", Modifier.size(56.dp).clip(CircleShape))
                }
                return@setContent
            }
            MobileTheme(style, window) { scrollRate ->
                val light = MaterialTheme.colorScheme.background.luminance() > .5f
                LaunchedEffect(light) {
                    val bar = if (light) SystemBarStyle.light(0, 0x66000000) else SystemBarStyle.dark(0)
                    enableEdgeToEdge(bar, bar)
                }
                Surface(Modifier.nestedScroll(scrollRate), color = MaterialTheme.colorScheme.background) {
                    AppBackground()
                    val active by Catalog.active.collectAsStateWithLifecycle()
                    val navigation = rememberSaveable(saver = StartupNavigation.Saver) { StartupNavigation() }
                    if (active == null || startup == null) {
                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Image(painterResource(R.drawable.logo), null, Modifier.size(56.dp).clip(CircleShape))
                            Text("正在打开音乐库", Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else active?.let {
                        // Service, widget and tile launches must not start an update check.
                        LaunchedEffect(Unit) { (application as BKApplication).updates.start() }
                        key(it.owner, it.login) {
                            val model = remember(host, it) {
                                host.browser(it).also { browser ->
                                    navigation.attach(startup, browser.signedIn)?.let(browser::showLibraryPage)
                                }
                            }
                            val candidates by model.localAudio.candidates.collectAsStateWithLifecycle()
                            CompositionLocalProvider(LocalQualityDetails provides model.qualityDetails,
                                LocalAudioCandidates provides candidates) {
                                val edits = remember { BrowserEdits() }
                                val reselect = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
                                CompositionLocalProvider(LocalBrowserEdits provides edits, LocalTabReselect provides reselect) {
                                    MobileApp(model, navigation, rememberBarriers(this@MainActivity), ::refreshWindowAppearance)
                                }
                                SideEffect { ready = true }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal val LocalWindowMotion = compositionLocalOf { true }

private val LocalTabReselect = staticCompositionLocalOf<MutableSharedFlow<Unit>?> { null }

/** Non-replaying so the next page never consumes a tap from an outgoing destination. */
@Composable
internal fun OnReselectTab(scroll: suspend () -> Unit) {
    val events = LocalTabReselect.current ?: return
    val current by rememberUpdatedState(scroll)
    LaunchedEffect(events) { events.collectLatest { current() } }
}

/** More than one pane may have an active editor or selection. Only visible, mounted editors block auto-open. */
internal class BrowserEdits {
    var blockers by mutableIntStateOf(0)
        private set
    fun begin() { blockers++ }
    fun end() { blockers-- }
}

internal val LocalBrowserEdits = staticCompositionLocalOf<BrowserEdits?> { null }

/** A restored, paused queue may have no playback service. Observe the window's own motion
 * scale and power budget even then, without keeping a receiver alive in the background.
 */
@Composable
private fun MobileTheme(window: WindowAppearance, activityWindow: android.view.Window,
                        content: @Composable (ScrollFrameRate) -> Unit) {
    val context = LocalContext.current
    var lowPower by remember(context) { mutableStateOf(false) }
    LifecycleStartEffect(context) {
        val power = PowerMonitor(context) { lowPower = it }
        power.start()
        val reader = PlaybackDisplay.observe()
        onStopOrDispose {
            reader.close()
            power.close()
        }
    }
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor
    val animations = scale?.let { it > 0f } ?: android.animation.ValueAnimator.areAnimatorsEnabled()
    val reading = rememberTouchExploration()
    val view = LocalView.current
    val scrollRate = remember(view, activityWindow) { ScrollFrameRate(view, activityWindow) }
    if (!lowPower && LocalWindowInfo.current.isWindowFocused) LifecycleStartEffect(scrollRate) {
        scrollRate.enable()
        onStopOrDispose { scrollRate.disable() }
    }
    CompositionLocalProvider(LocalWindowMotion provides (animations && !lowPower && !reading),
        LocalScrollFrameRate provides scrollRate) {
        GestureEnvironment { BKTheme(window) { content(scrollRate) } }
    }
}

/** The navigation tree only depends on these changes. Progress ticks are read by the two
 * player surfaces directly, without rechecking every library row and dialog on each tick.
 */
internal data class BrowserPlayback(
    val current: Track?, val pending: Track?, val failed: Boolean, val empty: Boolean,
    val error: String?, val lowPower: Boolean
)

internal fun PlaybackState.browserPlayback() =
    BrowserPlayback(current, pending, failed != null, queue.isEmpty(), error, lowPower)

/** Overlays and layout changes share the same navigation and media owners. Back always dismisses the top layer. */
@Composable
private fun MobileApp(model: BrowseModel, navigation: StartupNavigation, barriers: List<FoldBarrier>, onTheme: () -> Unit) {
    val context = LocalContext.current
    val live = Playback.state.collectAsStateWithLifecycle()
    val state by remember(live) { derivedStateOf(structuralEqualityPolicy()) { live.value.browserPlayback() } }
    val current = state.current
    val snack = remember { SnackbarHostState() }
    val likedRows by model.likes.collectAsStateWithLifecycle()
    val likes = likedRows.value.orEmpty()
    val libraryPanels = rememberLibraryPanels(model.librarySelection)
    val library = libraryPanels[model.libraryPage]
    val currentLiked = current?.let { song -> model.isFavorite(song, likes.any { it.id == song.recordingId }) } == true
    AccountLibraryEffects(model)
    val tab = navigation.tab
    var search by rememberSaveable { mutableStateOf(false) }
    var full by rememberSaveable { mutableStateOf(false) }
    var queue by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var accountMenu by remember(model) { mutableStateOf(false) }
    var railRequest by remember(model) { mutableStateOf<RailProfileRequest?>(null) }
    var railProfile by rememberSaveable { mutableStateOf(RailProfileTarget.Mine) }
    val density = LocalDensity.current
    val keyboard = WindowInsets.ime
    val edits = LocalBrowserEdits.current
    val scanPrompt by model.loginScan.state.collectAsStateWithLifecycle()
    val mobilePrompt by model.mobileLogin.state.collectAsStateWithLifecycle()
    val overlay = search || full || queue || model.sheet != null || scanPrompt != null || mobilePrompt != null ||
        (edits?.blockers ?: 0) > 0 || model.blocksAutomaticLyrics()
    val shelf = model.libraryPage
    SideEffect { navigation.record(shelf, overlay) }
    val idle = rememberIdleLyrics(enabled = rememberAutoLyricsEnabled(), expanded = full, blocked = {
        full || queue || accountMenu || autoLyricsPreference.state.value != AutoLyricsStatus.ON ||
            (edits?.blockers ?: 0) > 0 || model.blocksAutomaticLyrics() ||
            keyboard.getBottom(density) > 0 || scanPrompt != null || mobilePrompt != null
    }) { full = true }
    DisposableEffect(context, idle) {
        val activity = context as? MainActivity
        val input = idle::interact
        activity?.idleInput = input
        onDispose { if (activity != null && activity.idleInput === input) activity.idleInput = null }
    }
    val homePosition = rememberLazyListState()
    val myPosition = rememberLazyListState()
    val profileState = rememberSaveableStateHolder()
    val position = when (tab) {
        2 -> library.position
        3 -> myPosition
        else -> homePosition
    }
    var musicParent by rememberSaveable { mutableIntStateOf(0) }
    var favoritesShortcut by rememberSaveable { mutableStateOf(tab == 2 && shelf == 6) }
    val favoritesOnly = tab == 2 && favoritesShortcut && (shelf == 6 || shelf == 1)
    var settingsOpen by remember { mutableStateOf(false) }
    val hasRail = remember { mutableStateOf(false) }
    val shelfPosition = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    val searchSession = model.searchUi
    val searches = key(searchSession, model.submitted) {
        searchKinds.mapIndexed { index, _ ->
            rememberSaveable(saver = SearchPosition.Saver) { SearchPosition.from(searchSession.positions.getOrNull(index)) }
        }
    }
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments()) { model.importMusic(it) }
    val permission = rememberLauncherForActivityResult(RequestPermission()) {
        if (it) model.importMusic() else model.notify("未授权扫描，仍可选择单个文件")
    }
    val scan: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, audioPermission) == PackageManager.PERMISSION_GRANTED)
            model.importMusic() else permission.launch(audioPermission)
    }
    val pick: () -> Unit = {
        try {
            files.launch(arrayOf("audio/*"))
        } catch (_: android.content.ActivityNotFoundException) {
            model.notify("系统文件选择器不可用，可尝试扫描音乐")
        } catch (_: SecurityException) {
            model.notify("系统未允许打开文件选择器，请检查权限或尝试扫描音乐")
        }
    }
    val pickLrc: () -> Unit = { current?.let { model.openLyrics(LyricTarget.playing(it)) } }
    val lyricTarget = model.lyricLibrary
    LaunchedEffect(model, lyricTarget, current?.recordingId) {
        if (lyricTarget != null && model.lyricLibrary === lyricTarget &&
            !lyricTarget.valid(model.owner, Playback.state.value.current)) model.lyricLibrary = null
    }
    val topScope = rememberCoroutineScope()
    val reselect = LocalTabReselect.current
    val animateTop = motionDuration(200) > 0
    fun navigate(index: Int, favorites: Boolean = false) {
        railRequest = null
        railProfile = RailProfileTarget.Mine
        favoritesShortcut = favorites
        model.leaveSection()
        search = false
        if (index == 2 && tab != 2) musicParent = if (tab == 3) 3 else 0
        navigation.select(index)
    }
    fun selectTab(index: Int, libraryTarget: Int? = null) {
        val favorite = libraryTarget == 6
        if (tab != index || search || settingsOpen || model.sheet != null || favoritesOnly != favorite ||
            libraryTarget != null && libraryTarget != shelf) {
            navigate(index, favorites = favorite)
            libraryTarget?.let(model::showLibraryPage)
        } else if (!queue && !full) {
            if (tab == 2 && reselect != null && reselect.subscriptionCount.value > 0) reselect.tryEmit(Unit)
            else topScope.launch {
                if (animateTop && position.firstVisibleItemIndex <= 15) position.animateScrollToItem(0)
                else position.scrollToItem(0)
            }
        }
    }
    // Profile, login and preferences share one destination. A new request also
    // handles tapping Mine while a nested settings page already owns that tab.
    fun openProfile(target: RailProfileTarget) {
        queue = false
        navigate(3)
        railProfile = target
        railRequest = RailProfileRequest(target)
    }
    fun back() {
        when {
            queue -> queue = false
            full -> full = false
            model.sheet != null -> model.backSheet()
            search -> search = model.returnFromSearch()
            navigation.tab == 2 -> navigation.select(if (hasRail.value) musicParent else 3)
            else -> navigation.select(0)
        }
    }
    BackHandler(queue || full || model.sheet != null || search || tab != 0) { back() }
    LaunchedEffect(Unit) { model.messages.collect { snack.currentSnackbarData?.dismiss(); snack.showSnackbar(it) } }
    val feedback = rememberGestureFeedback()
    LaunchedEffect(model, snack) {
        model.favoriteResults.collectLatest { result ->
            if (!result.valid(android.os.SystemClock.elapsedRealtime())) return@collectLatest
            feedback(GestureCue.Success)
            if (result.removed) {
                snack.currentSnackbarData?.dismiss()
                val reply = withTimeoutOrNull(5000L) {
                    snack.showSnackbar(if (result.cloud != null) "已从我喜欢移除" else "已从本机喜欢移除",
                        "撤销", duration = SnackbarDuration.Indefinite)
                }
                if (reply == SnackbarResult.ActionPerformed) model.restoreFavorite(result)
            }
        }
    }
    LaunchedEffect(state.error) {
        val error = state.error ?: return@LaunchedEffect
        feedback(GestureCue.Error)
        snack.currentSnackbarData?.dismiss()
        if (snack.showSnackbar(error, "重试", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) Playback.retry()
    }
    LaunchedEffect(state.empty, state.pending, current == null) {
        if (current == null) full = false
        if (state.empty && state.pending == null) queue = false
    }
    val find: (String) -> Unit = {
        if (model.findTitle(it, search, searches.map { position -> position.capture() })) search = true
    }
    val focus = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    var focusResults by remember { mutableStateOf(false) }
    val searchFromPlayer: (String) -> Unit = { title ->
        focus.clearFocus()
        focusResults = inputMode.inputMode == InputMode.Keyboard
        model.songInfo = null
        model.songPanel.close()
        full = false
        queue = false
        find(title)
    }
    val play: () -> Unit = {
        if (current != null && Playback.state.value.current == current) full = true
    }
    val list: () -> Unit = { queue = !queue }
    fun artistLink(song: Track, artist: SongArtist, inQueue: Boolean) {
        if (inQueue && !queue) return
        if (model.openPlayerArtist(song, artist, inQueue, Playback.state.value)) {
            queue = false
            full = false
        }
    }
    val playerArtist: (Track, SongArtist) -> Unit = { song, artist -> artistLink(song, artist, false) }
    val directory = if (queue || current != null) model.accountMusic else null
    val offline = (queue || current != null) && model.disconnected
    val collection = remember(likedRows, directory, offline) { QueueCollection(likedRows, directory, offline) }
    // The menu checks the exact playback turn. Also verify that this browser still
    // owns the confirmed queue before opening a dialog or leaving for the OS chooser.
    val songActions = remember(model, context, collection) {
        fun ready(song: Track) = model.canEditQueue(song) && model.prompt == null &&
            model.songInfo == null && model.songPanel.session == null && Playback.state.value.current == song &&
            Playback.restoredScope.value?.matches(model.owner, Catalog.active.value?.login) == true
        PlayerSongActions(
            onDetails = { song -> if (ready(song)) model.songInfo = song },
            onShare = { song -> if (ready(song)) context.shareSong(song, model) },
            onAdd = if (!offline && directory?.editable == true) { song ->
                if (ready(song)) model.fromQueue(collection, song, QueueLibraryAction.AddToPlaylist)
            } else null
        )
    }
    val queuePane = rememberQueuePane(
        onClose = { queue = false }, onDetails = { model.songInfo = it },
        membership = collection::membership,
        onLibrary = { song, action -> model.fromQueue(collection, song, action) },
        onFindTitle = { title ->
            val ready = queue && model.songInfo == null && model.songPanel.session == null
            if (ready) searchFromPlayer(title)
            ready
        },
        onShare = { song ->
            val ready = queue && model.songInfo == null && model.songPanel.session == null
            if (ready) context.shareSong(song, model)
            ready
        },
        onArtist = { song, artist -> artistLink(song, artist, true) }
    )
    val page = model.catalogPage
    val sheet = page?.sheet
    val openSearch by rememberUpdatedState(find)
    val latestLikes by rememberUpdatedState(likes)
    // Reparent the loaded page rather than starting a second request across a fence or rotation.
    val details = remember(model, page) {
        movableContentOf<() -> Unit> { dismiss ->
            if (page != null && sheet?.kind == Kind.ARTIST) {
                val section = page.artistSection.ordinal + if (page.showAlbums && page.hot) 1 else 0
                DestinationPage(section, Modifier.fillMaxSize(), visible = true) {
                    DetailPage(model, sheet, latestLikes, openSearch, dismiss)
                }
            } else if (sheet != null) DetailPage(model, sheet, latestLikes, openSearch, dismiss)
        }
    }
    val closeDetail: () -> Unit = { if (page != null && model.catalogPage === page) model.backSheet() }
    val c = MaterialTheme.colorScheme
    FoldWindow(barriers, Modifier.fillMaxSize().then(idle.input).windowInsetsPadding(WindowInsets.safeDrawing)
        .queueEscape(queue), keepSecondaryHost = page != null, secondary = { visible ->
            Surface(Modifier.fillMaxSize(), color = c.surface) {
                if (sheet != null) Box(Modifier.fillMaxSize().behindPlayer(queue)) {
                    if (visible) CompositionLocalProvider(LocalSelectionBackEnabled provides (!queue && !full)) {
                        details(closeDetail)
                    }
                }
                if (visible && queue) Surface(Modifier.fillMaxSize()) {
                    FixedQueue(QueuePlacement.Fold, state.lowPower, Modifier.fillMaxSize(), queuePane)
                } else if (visible && sheet == null) {
                    FoldShelf(model, shelfPosition, current, list) { full = false; navigate(2) }
                }
            }
        }) { separated, maxWidth, maxHeight ->
        val rail = maxWidth >= 600.dp
        SideEffect { hasRail.value = rail }
        val pinned = !separated && maxWidth >= 1200.dp && queue
        val railGap = maxWidth * .01f
        val placement = detailPlacement(maxWidth, separated, queue, page != null)
        val shortSearch = search && maxHeight < 360.dp && placement.sourceVisible
        Row(Modifier.fillMaxSize().behindPlayer(queue && !pinned && !separated)) {
            if (rail && !full) RailInset(expanded, railGap)
            PlayerStage(Modifier.weight(1f), full && current != null, lowPower = state.lowPower) {
                val covered = playerCoversBrowser()
                val showing = !full && !covered && (!queue || pinned || separated)
                // On a fold the queue replaces the secondary pane. The player covers only
                // the primary one. On a single screen the detail lives in the browser.
                val detailVisible = if (separated) !queue else showing
                val curated = sheet?.kind == Kind.CURATED && detailVisible
                LifecycleStartEffect(model, curated) {
                    model.curatedVisibility(curated)
                    onStopOrDispose { model.curatedVisibility(false) }
                }
                val singles = model.catalogPage?.takeIf { detailVisible && it.showSingles }?.singles
                LifecycleStartEffect(model, singles) {
                    model.artistSinglesVisibility(singles)
                    onStopOrDispose { model.artistSinglesVisibility(null) }
                }
                val animateCapsule = !covered && LocalPlayerMotion.current
                CompositionLocalProvider(LocalSelectionBackEnabled provides (!full && !queue),
                    LocalPlayerSongActions provides songActions.takeIf { showing },
                    LocalPlayerMotion provides animateCapsule) {
                    Column(Modifier.widthIn(max = 1320.dp).fillMaxSize().align(Alignment.TopCenter)
                        .drawWithContent { if (!covered) drawContent() }
                        .behindPlayer(full && current != null)) {
                        val searchPosition = if (search && model.searchUi.showingResults)
                            searches[searchKinds.indexOf(model.searchUi.kind)] else null
                        val sourceList = when {
                            searchPosition != null -> searchPosition.list
                            search -> null
                            else -> position
                        }
                        val destination = if (search) 4 else tab
                        DetailPane(Modifier.weight(1f).fillMaxWidth(), placement, page?.listening ?: page, showing,
                            closeDetail, details, sourceList, searchPosition,
                            pageOrder(destination, rail && !favoritesOnly) + model.navigationDepth) { exposed ->
                            val results = remember { FocusRequester() }
                            val window = LocalWindowInfo.current
                            if (focusResults) LaunchedEffect(search, exposed, window.isWindowFocused) {
                                if (!search || full || queue || model.sheet != null) focusResults = false
                                else if (exposed && window.isWindowFocused) {
                                    // The closing full player restores its capsule focus on this frame.
                                    // Give the new page the subsequent keyboard action, without opening the IME.
                                    withFrameNanos { }
                                    if (search && !full && !queue && window.isWindowFocused &&
                                        inputMode.inputMode == InputMode.Keyboard) results.requestFocus()
                                    focusResults = false
                                }
                            }
                            val area = if (search) Modifier.focusRequester(results).focusGroup() else Modifier
                            Box(area.fillMaxSize()) {
                                when (destination) {
                                    0 -> Home(model, homePosition, { title ->
                                        if (title.isNotEmpty()) {
                                            focus.clearFocus()
                                            focusResults = inputMode.inputMode == InputMode.Keyboard
                                        }
                                        find(title)
                                    }, { navigate(3) }, {
                                        model.allCharts = true
                                        if (model.ranks.count == 0 && !model.ranks.loading) model.charts()
                                    }, { navigate(2) }, exposed)
                                    2 -> Column(Modifier.fillMaxSize()) {
                                        val fixedTitle = !rail || favoritesOnly
                                        if (fixedTitle) MusicBackBar(
                                            { if (rail) back() else navigate(3) }, { find("") }, favoritesOnly,
                                            if (favoritesOnly && shelf == 6) ({ model.refreshLists() }) else null,
                                            top = rememberSongTop(library.position)
                                        )
                                        DestinationPage(model.libraryPage, Modifier.weight(1f).fillMaxWidth(), exposed) {
                                            CompositionLocalProvider(LocalFixedSongTitle provides fixedTitle) {
                                                LibraryPage(model, library.position, likedRows, find, pick, scan, library.input,
                                                    libraryPanels[6], showTitle = !fixedTitle, favoritesOnly = favoritesOnly)
                                            }
                                        }
                                    }
                                    3 -> SettingsPage(model, onTheme, { settingsOpen = it },
                                        railRequest, { railProfile = it; railRequest = null }) { profile, settings ->
                                        profileState.SaveableStateProvider("music") {
                                            ProfilePage(model, myPosition, profile, settings, { find("") }) { target ->
                                                navigate(2, favorites = target == 6 || target == 1)
                                                target?.let(model::showLibraryPage)
                                            }
                                        }
                                    }
                                    4 -> SearchPage(model, likes, find, ::back, searches)
                                }
                            }
                        }
                        AnimatedVisibility(!shortSearch && (current != null || state.pending != null || state.failed),
                            enter = if (animateCapsule) slideInVertically { it } + fadeIn() else EnterTransition.None,
                            exit = if (animateCapsule) shrinkVertically() + fadeOut() else ExitTransition.None) {
                            // The capsule still measures its return anchor under the full player.
                            // Read a snapshot instead of subscribing to its invisible progress clock.
                            val interactive = !full && !covered && (!queue || pinned || separated)
                            MiniPlayer(if (covered) remember(current, state.pending) { live.value } else live.value, play, list,
                                onArtist = playerArtist.takeIf { interactive },
                                liked = currentLiked.takeIf { current != null && (model.usesAccount(current) || likedRows.available) },
                                onFavorite = model::favoriteFromCapsule, controlsEnabled = interactive, phone = !rail,
                                onFindTitle = { title ->
                                    if (!full && !covered && (!queue || pinned || separated) && model.songInfo == null)
                                        searchFromPlayer(title)
                                })
                        }
                        if (!rail && !shortSearch) {
                            val visible = !settingsOpen || tab != 3 || search
                            val duration = motionDuration(260)
                            AnimatedVisibility(visible, Modifier.inactivePlayer(!visible),
                                enter = expandVertically(tween(duration)) + fadeIn(tween(duration)),
                                exit = shrinkVertically(tween(duration)) + fadeOut(tween(duration))) {
                                MainNavigation(tab.takeUnless { search }) { selectTab(it) }
                            }
                        }
                    }
                }
                PlayerBackHandler(full && current != null && !queue) { full = false }
                PlayerOverlay {
                    val visible = full && (!queue || pinned || separated)
                    CompositionLocalProvider(LocalPlayerSongActions provides songActions.takeIf { visible }) {
                        if (current != null) NowPlaying(live.value, current, currentLiked,
                            { model.favorite(current, currentLiked) }, { full = false }, list, pickLrc, { model.songInfo = current },
                            queueVisible = queue, queueCoversPlayer = queue && !pinned && !separated,
                            idleRequest = idle.request, onIdleConsumed = idle::consume,
                            onArtist = { song, artist -> if (full) playerArtist(song, artist) },
                            onFindTitle = { title ->
                                if (full && (!queue || pinned || separated) && model.songInfo == null)
                                    searchFromPlayer(title)
                            })
                    }
                }
            }
            if (pinned) FixedQueue(QueuePlacement.Pinned, state.lowPower,
                Modifier.width(355.dp).fillMaxHeight().background(c.surface), queuePane)
        }
        if (rail && !full) {
            val directory = rememberRailLibrary(model, favoritesOnly)
            TabletRail(expanded, { expanded = it }, railGap, tab.takeUnless { search },
                navigate = { index ->
                    if (index == 3 && (settingsOpen || railProfile != RailProfileTarget.Mine)) {
                        openProfile(RailProfileTarget.Mine)
                    } else if (index == 2 && directory.shortcut != null) {
                        // Leave the shortcut for the normal library landing page.
                        navigate(2)
                        model.showLibraryPage(if (model.signedIn) 6 else 0)
                    } else selectTab(index)
                },
                profile = railProfile,
                data = directory,
                accountOpen = accountMenu,
                choose = { pageIndex ->
                    queue = false
                    selectTab(2, pageIndex)
                },
                create = {
                    if (model.signedIn && model.session === Catalog.active.value?.login?.client &&
                        model.accountMusic?.editable == true && !model.disconnected && model.prompt == null) {
                        model.prompt = PlaylistPrompt.Create
                    }
                },
                open = { link ->
                    queue = false
                    if (model.sheet?.navigationKey != link.navigationKey) link.open(model)
                },
                account = {
                    if (model.signedIn) accountMenu = true else openProfile(RailProfileTarget.Account)
                },
                settings = { openProfile(RailProfileTarget.Settings) },
                avatar = { AccountAvatar(model, Modifier.size(24.dp)) },
                modifier = Modifier.behindPlayer(queue && !pinned && !separated))
        }
        if (accountMenu) RailAccountMenu(model, { accountMenu = false },
            { openProfile(RailProfileTarget.Account) }, { openProfile(RailProfileTarget.Settings) })
        if (!separated && maxWidth < 1200.dp) {
            QueueOverlay(queue, rail, maxHeight, state.lowPower, close = { queue = false }, content = queuePane)
        }
        SongDetailsDialog(model, likes, state.current?.recordingId, searchFromPlayer)
        PlaylistDialogs(model)
        ScanLogin(model.loginScan)
        MobileLoginDialog(model.mobileLogin)
        AccountActionDialogs(model)
        ArtworkPolicyDialog(model.artworkEditor, model.signedIn)
        DailyIssueDialog(model)
        model.information?.let { visit ->
            key(visit) {
                SongInformation(visit, model, dismiss = { if (model.viewing(visit)) model.songInfo = null },
                    find = { if (model.viewing(visit)) searchFromPlayer(it) }) { target ->
                    if (model.viewing(visit)) {
                        full = false
                        queue = false
                        model.songInfo = null
                        model.songPanel.close()
                        model.open(target, linked = true)
                    }
                }
            }
        }
        CommentDialog(model.discussion)
        if (model.savedLyricsOpen) cn.flc.bk.lyrics.SavedLyricsDialog(model)
        if (lyricTarget != null && lyricTarget.valid(model.owner, current)) {
            cn.flc.bk.lyrics.LyricLibraryDialog(model, lyricTarget) {
                if (model.lyricLibrary === lyricTarget) model.lyricLibrary = null
            }
        }
        val noticeInset = if (queue) 12.dp else if (full) 116.dp else if (current != null && !rail) 148.dp else 76.dp
        Column(Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp)
            .padding(bottom = minOf(noticeInset, maxHeight / 3)), horizontalAlignment = Alignment.CenterHorizontally) {
            SnackbarHost(snack)
            QueueUndoHost(lowPower = state.lowPower)
        }
    }
}
