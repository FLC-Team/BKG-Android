package cn.flc.bk

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import cn.flc.bk.player.Track
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackState
import cn.flc.bk.player.QueueLibraryAction
import cn.flc.bk.player.playerArtists
import cn.flc.bk.player.playbackBoolean
import cn.flc.bk.lyrics.LyricTarget
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.bk_core.CollectionInfo
import uniffi.bk_core.CollectionPage
import uniffi.bk_core.TrackPage
import uniffi.bk_core.BkClient
import uniffi.bk_core.DailyIssue
import java.time.LocalDate

/** Retain a single browser across rotations. On an account switch clear all jobs and private lists. */
class BrowserHost(app: Application) : AndroidViewModel(app), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    private val models = ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory(app))
    private var current: ActiveScope? = null
    internal val appearance by lazy { windowAppearance(viewModelScope) }
    // Each window reads once. Rotating, changing accounts or editing settings must not restart it.
    internal val startupPage = flow { emit(readStartupPage()) }.stateIn(viewModelScope, SharingStarted.Lazily, null)

    internal fun browser(scope: ActiveScope): BrowseModel {
        if (current !== scope) {
            viewModelStore.clear()
            current = scope
        }
        return models[BrowseModel::class.java]
    }

    override fun onCleared() = viewModelStore.clear()
}

enum class Kind(val label: String) {
    SONG("歌曲"), ARTIST("歌手"), ALBUM("专辑"), PLAYLIST("歌单"), LYRICS("歌词"), RANK("榜单"),
    USER("我的歌单"), DAILY("每日推荐"), FM("私人 FM"), CLOUD("我的云盘"), LISTEN("听歌排行"),
    ARCHIVE("往期推荐"), CURATED("为你精选")
}

data class Sheet(
    val kind: Kind, val item: CollectionInfo, val period: String = "", val issue: DailyIssue? = null,
    val followsToday: Boolean = false
) {
    val owner = checkNotNull(Catalog.owner)
    val key = "$owner:sheet:$kind:${item.id}" + if (period.isEmpty()) "" else "@$period"
    // A dated offline entry remains pinned even if the user changes the device clock.
    val archived get() = kind == Kind.DAILY && !followsToday
    internal val navigationKey get() = sheetDestination(key, archived)
}

/** A pinned daily snapshot shares storage with today's feed but must not follow tomorrow's feed. */
internal fun sheetDestination(key: String, archived: Boolean) = if (archived) "$key:offline" else key

/** The daily endpoint always returns today's selection, regardless of the snapshot being viewed. */
internal fun isArchivedDay(kind: Kind, id: String, today: java.time.LocalDate = java.time.LocalDate.now()) =
    kind == Kind.DAILY && id != today.toString()

data class Results(
    val tracks: List<Track> = emptyList(),
    val cards: List<CollectionInfo> = emptyList(),
    val total: Int = 0,
    val page: Int = 0,
    val loading: Boolean = false,
    val error: String? = null,
    val estimated: Boolean = false,
    val fromSnapshot: Boolean = false,
    val received: Int = tracks.size + cards.size,
    val searchCaptions: List<String> = emptyList(),
    // Only the public playlist endpoint can attest to an empty first page.
    val emptyPlaylistId: String? = null
) {
    val count get() = tracks.size + cards.size
    val more get() = total > received
}

/** A discovery page may omit malformed cards or overlap another page. A saved track list
 * must have every expected row. A missing total never replaces an earlier confirmed total.
 */
internal fun Results.plusPage(batch: Results, browse: Boolean = false, requested: Int? = null): Results {
    check(batch.page == page + 1 && batch.received >= batch.count && batch.total >= 0) { "缺少部分分页，请刷新" }
    check(requested == null || !batch.estimated || batch.received <= requested) { "分页条数异常，未更新快照" }
    if (batch.count == 0) {
        val empty = received == 0 && batch.total == 0
        val end = estimated && total == received + 1 &&
            (batch.total == received || browse && batch.estimated)
        check(batch.received == 0 && (empty || end)) { "未收到完整数据，请重试" }
        return copy(total = received, page = batch.page, estimated = false)
    }
    val unique = (tracks + batch.tracks).distinctBy { it.id }
    val albums = (cards + batch.cards).distinctBy { it.id }
    check(unique.size + albums.size > count) { "返回了重复页，请重试" }
    val confirmed = page > 0 && !estimated && batch.estimated
    val progress = if (browse) Math.addExact(received, batch.received) else unique.size + albums.size
    val nextTotal = when {
        confirmed -> total
        // Some discovery routes send more cards than requested. The next offset in the
        // estimate uses the requested page size, not the actual count observed so far.
        browse && batch.estimated -> progress + if (batch.received >= DISCOVERY_PAGE_SIZE) 1 else 0
        else -> batch.total
    }
    check(estimated || nextTotal >= total) { "列表已变化，请刷新" }
    if (!browse) {
        check(progress <= nextTotal && batch.received == batch.count) { "曲目总数不一致，未更新快照" }
        if (page > 0 && !estimated && !batch.estimated) {
            check(nextTotal == total) { "列表已变化，请刷新" }
        }
    }
    return Results(unique, albums, nextTotal, batch.page, estimated = !confirmed && batch.estimated, received = progress)
}

/** All pages are tied to a particular query or detail. Cancelled work cannot append to its successor. */
class BrowseModel(app: Application) : AndroidViewModel(app) {
    private val db = Catalog.db
    private val active = checkNotNull(Catalog.active.value)
    val owner = active.owner
    internal val historyPreference get() = active.historyPreference
    internal val preferenceTransfer = PreferenceTransfer(viewModelScope, ::notify)
    internal val artworkEditor = ArtworkPolicyEditor(viewModelScope, ::notify) { expected, next ->
        if (!current) false else ArtworkCache.setPolicy(app, active, expected, next)
    }
    internal val session = active.login?.client
    val profile = active.login?.profile
    internal val loginScan = LoginScan(
        viewModelScope,
        request = { withContext(Dispatchers.IO) { Catalog.guest.qrCode() } },
        checkCode = { key -> Catalog.guest.qrCheck(key) },
        accept = { bytes -> Account.accept(app, session, Catalog.guest, bytes) },
        now = android.os.SystemClock::elapsedRealtime,
        registration = Catalog.registration
    )
    internal val mobileLogin = MobileLogin(
        viewModelScope,
        // Loading the guest bindings can be deferred on a fresh offline launch. Dispatch
        // client creation alone so a cancelled verification never loses ownership of its bytes.
        prepare = { withContext(Dispatchers.IO) { Catalog.guest } },
        send = { phone -> Catalog.guest.sendMobileCode(phone) },
        verify = { phone, code -> Catalog.guest.loginByMobile(phone, code) },
        accept = { bytes -> Account.accept(app, session, Catalog.guest, bytes) },
        now = android.os.SystemClock::elapsedRealtime,
        current = { current },
        registration = Catalog.registration
    )

    override fun onCleared() {
        bookmarks.clear()
        loginScan.dispose()
        mobileLogin.dispose()
        songPanel.close()
        discussion.close()
    }

    internal fun registerInstallation(expected: RegistrationStatus) {
        val owner = active
        Catalog.registration.submit(expected) { owner.login == null && owner.isCurrentSession() }
    }
    private val current get() = active === Catalog.active.value && Account.client === session

    /** Recheck the login as well as modal state before taking over the current window. */
    internal fun blocksAutomaticLyrics() = !current || prompt != null || information != null ||
        lyricLibrary != null || savedLyricsOpen || songPanel.session != null || discussion.visible || showIssues || scanning ||
        artworkEditor.original != null
    private fun checkOwner() {
        if (!current) throw CancellationException("Session changed")
    }

    // A click from the previous composition must not enter a replacement login's queue.
    internal fun play(song: Track) { if (current && !song.unavailable) Playback.play(song) }

    /** Even a second guest window can own a different session after a login and logout. */
    internal fun canEditQueue(song: Track) = current && !song.unavailable &&
        (!song.isCloud || session != null && song.id.startsWith("cloud:$owner:"))

    /** Resolve the exact visible sheet again at click time. An obsolete row cannot turn a
     * background refresh, page change or a different login into a deferred queue replacement.
     */
    internal fun playFromCollection(shelf: String, displayed: List<Track>, song: Track) {
        if (!current) return
        val hearts = shelf == "$owner:hearts"
        val page = sheet?.takeIf { it.key == shelf }
        if (!usesCollectionPlayback(page?.kind, hearts)) return
        val original = if (hearts) accountMusic?.hearts?.takeIf { libraryPage == 6 } else detail.tracks
        if (original !== displayed) {
            notify("列表已更新，请重新点歌")
            return
        }
        val enabled = Catalog.prefs.playbackBoolean("enqueueFullPlaylist", true)
        when (val start = listStart(original, song, enabled, partial = !hearts && detail.more)) {
            is ListStart.Collection -> Playback.playAll(start.queue, start.index)
            is ListStart.Single -> {
                if (start.partial) notify("列表尚未载完，本次只播放选中的歌曲")
                Playback.play(start.track)
            }
            null -> notify("当前条目已不可用，请刷新列表")
        }
    }

    internal fun playAll(songs: List<Track>) {
        if (current) songs.playableRows().takeIf { it.isNotEmpty() }?.let { Playback.playAll(it) }
    }
    internal fun playNext(songs: List<Track>) {
        if (current) songs.playableRows().takeIf { it.isNotEmpty() }?.let { Playback.enqueueNext(it) }
    }
    private suspend fun <T> request(block: suspend BkClient.() -> T): T {
        checkOwner()
        return Catalog.request(session, block).also { checkOwner() }
    }
    internal val qualityDetails = QualityDetails(viewModelScope, { current }) { song ->
        request { qualityInfo(song.toApi()) }
    }
    private fun <T : Any> shelf(section: String, preview: Boolean = false, read: () -> Flow<T>) =
        observeLibrary(viewModelScope, section, { current }, preview, query = read)

    internal val library = shelf("本地音乐") { db.shelf("local") }
    internal val localAudio = LocalIndexControl(viewModelScope, active.localAudio, active::isCurrentSession)
    internal val likes = shelf("本机喜欢") { db.shelf("$owner:liked") }
    internal val recent = shelf("最近播放") { db.shelf("$owner:recent") }
    internal val recentPreview = shelf("最近播放", preview = true) { db.recentPreview(owner) }
    // Keep just the last six preview cards in this login. Returning to a short home page
    // must not clamp the restored scroll offset while Room recreates its subscriptions.
    internal val rotation = shelf("首页音乐", preview = true) { db.homeRotation(owner) }
    internal val history = db.history(owner)
    private val historyLock = Mutex()
    internal val cached = shelf("快捷访问") { db.savedSheets(owner) }
    internal val offlineLists = shelf("离线歌单") { db.offlineDirectory(owner).distinctUntilChanged() }
    internal var offlineMatches: OfflineMatches? = null

    /** A matching count is only an index hint. Recheck the exact directory, filter and login
     * before handing a recording to the player, which separately verifies the local bytes.
     */
    internal fun offlineSongSource(
        input: SongListInput, query: String, onlyLocal: Boolean, saved: List<OfflineList>,
        hearts: List<Track>, index: LocalCandidates, result: OfflineResult
    ): OfflineSongSource {
        fun valid(): Boolean {
            val rows = offlineLists.value
            return current && libraryPage == 3 && rows.available && rows.value == saved &&
                localAudio.candidates.value === index && accountMusic?.hearts.orEmpty() === hearts &&
                input.filter.value.trim() == query && input.matchedOnly.value == onlyLocal
        }
        return OfflineSongSource(
            read = { page -> db.offlineSongs(owner, result, hearts, index, page, ::valid) },
            verify = { song -> db.verifyOfflineSong(owner, song, result, hearts, index, ::valid) },
            current = ::valid, play = { track ->
                if (foreground && valid() && track in index && !Playback.waitingForService()) {
                    Playback.playLocalMatch(track)
                    true
                } else false
            }
        )
    }
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    internal val favoriteResults = MutableSharedFlow<FavoriteResult>(extraBufferCapacity = 1)
    var scanning by mutableStateOf(false)
    private fun newSearch() = SearchSession(
        viewModelScope, { current },
        record = { text -> editHistory { db.remember(Keyword(owner, text)) } },
        read = { term, type, page ->
            request {
                when (type) {
                    Kind.SONG -> search(term, page, SEARCH_SIZE).songs(page)
                    Kind.ARTIST -> searchArtists(term, page, SEARCH_SIZE).cards(page)
                    Kind.ALBUM -> searchAlbums(term, page, SEARCH_SIZE).cards(page)
                    Kind.PLAYLIST -> searchPlaylists(term, page, SEARCH_SIZE).cards(page)
                    Kind.LYRICS -> searchLyrics(term, page, SEARCH_SIZE).songs(page)
                    else -> error("此分类不支持搜索")
                }
            }
        },
        hot = { request { hotSearch() } },
        default = { request { searchDefault() } },
        suggestions = { word -> request { suggest(word) } }
    )
    private val visits = BrowseHistory<CatalogPage>({ it.sheet.navigationKey }, ::newSearch)
    internal val searchUi get() = visits.search
    val submitted get() = searchUi.submitted
    val ranks get() = discovery.charts.data
    val followed get() = actions?.followed ?: Results()
    var periods by mutableStateOf(Results())
    private var periodJob: Job? = null
    var libraryPage by mutableIntStateOf(if (session == null) 0 else 6)
        private set
    internal val librarySelection = mutableStateOf(emptySet<String>())
    private val orders = mutableMapOf<String, SongOrdering>()

    /** Both panes share a shelf preference. Saving survives navigation within this login. */
    internal fun ordering(shelf: String): SongOrdering {
        val favorite = accountMusic?.takeIf { it.verified }?.favorite?.listId
        val key = songOrderKey(owner, shelf, favorite)
        return orders.getOrPut(key) {
            SongOrdering(viewModelScope, { Catalog.prefs.getInt(key, 0) }) { value ->
                withContext(Dispatchers.IO) {
                    if (!current) return@withContext false
                    val edit = Catalog.prefs.edit()
                    if (value == 0) edit.remove(key) else edit.putInt(key, value)
                    edit.commit()
                }
            }
        }
    }

    /** Keep a selection through activity recreation but never carry rows to a different shelf. */
    internal fun showLibraryPage(index: Int) {
        if (libraryPage != index) librarySelection.value = emptySet()
        libraryPage = index
    }
    private val reads = ReconnectReads(viewModelScope, { current }, ::retryRead)
    internal val disconnected get() = reads.offline
    internal var listDraft = ""
    internal var privateDraft = false
    val signedIn get() = session != null

    internal val playlists = if (signedIn) PlaylistSync(AccountPlaylists(app, active), ::notify, ::onPlaylistChange) { id ->
        isRefreshingSheet && sheet?.let { it.kind == Kind.USER && it.item.id == id } == true
    } else null
    internal val accountMusic get() = playlists?.state
    private var dailySnapshot: Pair<Results, SnapshotVersion?>? = null
    internal val dailyFeed = DailyFeed(viewModelScope, { current && signedIn }, read = ::readDailyWithVersion)

    /** The home preview can start long before the detail opens. Bind the baseline to that
     * exact result, without publishing a snapshot merely because the home card is visible.
     */
    private suspend fun readDailyWithVersion(): Results = reads.read(VisibleRead.DAILY) {
        val initial = snapshotVersion("$owner:sheet:DAILY:${dailyFeed.date}")
        val result = request { Results().plusPage(daily().songs(1)) }
        currentCoroutineContext().ensureActive()
        checkOwner()
        dailySnapshot = result to initial
        result
    }
    private var foreground by mutableStateOf(false)
    private var homeVisible by mutableStateOf(false)
    private var nearPicks by mutableStateOf(false)
    private var curatedPane by mutableStateOf(false)
    private val showingPicks get() = foreground &&
        (homeVisible && nearPicks || curatedPane && sheet?.kind == Kind.CURATED)
    internal var allPicks by mutableStateOf(false)
    internal var allCharts by mutableStateOf(false)
    private val recommendations = HomeRecommendations(viewModelScope, { current && signedIn }) { ids ->
        reads.read(VisibleRead.CURATED) {
            request { Results().plusPage(forYou(ids).songs(1)) }
        }
    }
    internal val pickSeeds: List<String> get() =
        accountMusic?.takeIf { it.verified }?.let { recommendationIds(it.hearts) }.orEmpty()

    internal val homePicks: Results get() {
        val seeds = pickSeeds
        if (seeds.isEmpty()) return Results(error = if (accountMusic?.verified == true)
            "我喜欢的前 10 首中没有可用的曲库编号" else "请先同步账号的我喜欢")
        return recommendations.dataFor(seeds)
    }

    internal fun refreshPicks() {
        if (!current || !signedIn || !showingPicks) return
        recommendations.observe(true, pickSeeds)
        recommendations.refresh()
    }

    /** Check the session and the exact visible batch before any action, including recording
     * a song title in search history. The title has already been normalized by the catalogue.
     */
    internal fun selectPick(displayed: List<Track>, song: Track, action: HomePickAction, search: (String) -> Unit) {
        if (!current || !signedIn || !homeVisible || !foreground || !homePicks.acceptsPick(displayed, song)) return
        when (action) {
            HomePickAction.PLAY -> play(song)
            HomePickAction.SEARCH -> song.pickSearchWord()?.let(search)
            HomePickAction.ARTIST -> {
                val credit = song.performers().singleOrNull()
                if (credit != null && safeId(credit.id) && song.canOpenCatalogue()) {
                    open(Sheet(Kind.ARTIST, CollectionInfo(credit.id, credit.name, "")))
                } else information = SongDetails(song, fromArtist = true)
            }
        }
    }
    private var issuesDate: LocalDate? = null
    internal val issues = PersonalPages(viewModelScope) {
        val day = dailyFeed.date
        val rows = reads.read(VisibleRead.ISSUES) { request { dailyHistory() } }
        check(day == LocalDate.now() && day == dailyFeed.date) { "日期已变化，请刷新往期推荐" }
        issuesDate = day
        rows to ""
    }
    internal val newReleases = PersonalPages(viewModelScope) { cursor ->
        val page = request { followedReleases(cursor) }
        page.items to page.nextAlbumId
    }
    internal val remotePlays = PersonalPages(viewModelScope) { cursor ->
        val page = request { recentPlays(cursor) }
        page.tracks.map { it.toSong() } to page.nextCursor
    }
    internal val actions = if (signedIn) AccountActions(AccountActionClient(app, active), ::notify) {
        newReleases.invalidate()
        if (libraryPage == 8) newReleases.load()
    } else null
    init {
        actions?.let { instance ->
            viewModelScope.launch {
                try {
                    instance.restore()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("Account", "receipt: ${e.javaClass.simpleName}")
                    notify("无法检查上次账号操作，请重新核对")
                }
            }
        }
    }

    /** Let writes and read-backs finish across rotations. A replaced login cancels this scope. */
    internal fun accountAction(block: suspend AccountActions.() -> Unit) {
        val instance = actions ?: return
        if (!current) return
        viewModelScope.launch { instance.block() }
    }
    internal var showIssues by mutableStateOf(false)

    internal fun browseDays() {
        if (!current || !signedIn) return
        checkDay()
        showIssues = true
        if (!issues.loaded || issuesDate != dailyFeed.date) issues.load()
    }

    internal fun homeVisibility(visible: Boolean) {
        homeVisible = visible
        if (!visible || !current || !signedIn) return
        checkDay()
        dailyFeed.load()
    }

    internal fun homeViewport(near: Boolean) { nearPicks = near }
    internal fun curatedVisibility(visible: Boolean) { curatedPane = visible }

    /** A historical issue or a date explicitly selected from offline lists never follows today. */
    internal fun openToday() {
        if (!current || !signedIn) return
        checkDay()
        showToday()
    }

    private fun showToday() {
        if (sheet?.followsToday == true && sheet?.item?.id == dailyFeed.date.toString()) return
        val id = dailyFeed.date.toString()
        open(Sheet(Kind.DAILY, CollectionInfo(id, "每日推荐 · $id", ""), followsToday = true))
    }

    /** Called on foreground entry and when the device's civil date changes. Other homepage
     * resources, playback and historical editions are deliberately unaffected.
     */
    internal fun checkDay() {
        if (!current || !signedIn || !dailyFeed.changeDay()) return
        dailySnapshot = null
        reads.forget(VisibleRead.DAILY)
        visits.forEachHidden { if (it.sheet.followsToday) it.savedTracks = null }
        if (sheet?.followsToday == true) showToday()
        else if (homeVisible) dailyFeed.load()
        if (showIssues) viewModelScope.launch {
            snapshotFlow { issues.loading }.first { !it }
            if (current && showIssues && issuesDate != dailyFeed.date) issues.load()
        }
    }

    /** Re-read only on behalf of the still-visible consumer. No playlist editing operation
     * can be reached from this callback. Hidden parents are checked when they become visible.
     */
    private fun retryRead(key: VisibleRead) {
        if (!current) return
        when (key) {
            VisibleRead.CHARTS -> discovery.reconnectCharts()
            VisibleRead.CURATED -> {
                recommendations.observe(showingPicks, pickSeeds)
                recommendations.reconnect()
            }
            VisibleRead.DAILY -> {
                val value = sheet
                if (value?.followsToday == true && dailyFeed.accepts(value.item.id)) {
                    readTracks(value, same = true)
                } else if (homeVisible && signedIn) dailyFeed.load(refresh = true)
                else dailyFeed.retryOnNextVisit()
            }
            VisibleRead.ISSUES -> if (issues.error != null) {
                if (showIssues) issues.load() else issuesDate = null
            }
            VisibleRead.DESCRIPTION -> if (catalogPage?.infoError != null) describe()
            VisibleRead.SIMILAR -> if (catalogPage?.relatedError == true) loadSimilar()
            VisibleRead.SINGLES -> retryVisibleSingles()
            VisibleRead.DISCOVERY, VisibleRead.DISCOVERY_TAGS -> discovery.retryInterrupted()
            VisibleRead.TRACKS -> sheet?.let { value ->
                if (!value.archived && !value.followsToday && detail.error != null) {
                    readTracks(value, same = true)
                }
            }
        }
    }

    private var waitForDirectory: Job? = null
    internal fun observeNetwork(online: Boolean, entering: Boolean = false) {
        if (!current) return
        active.onNetwork(online)
        foreground = true
        val wasOffline = disconnected
        reads.observe(online)
        // The pane can become visible before the activity starts observing the network again.
        if (online) {
            retryVisibleSingles()
            discovery.retryInterrupted()
        }
        if (entering) checkDay()
        val sync = playlists ?: return
        if (!online) waitForDirectory?.cancel()
        if (!entering && !(wasOffline && online)) return
        val state = sync.state
        // The initial refresh also hydrates the cached hearts. A reconnect can outrun that
        // read's failure. Wait for it only on a real edge, never replay a mutation.
        if (state.busy && wasOffline && online) {
            waitForDirectory?.cancel()
            waitForDirectory = viewModelScope.launch {
                snapshotFlow { sync.state.busy }.first { !it }
                if (current && !disconnected && !sync.state.loaded) refreshLists()
            }
        } else if (!state.busy && (!state.loaded || state.pending != null && !state.inspected)) {
            refreshLists()
        }
    }

    internal fun stopObserving() {
        foreground = false
        waitForDirectory?.cancel()
        reads.stop()
    }
    internal var prompt by mutableStateOf<PlaylistPrompt?>(null)

    /** Replace visible rows only after a read-back. Invalidate an older open request for this list. */
    private fun onPlaylistChange(id: String, tracks: List<Track>?) {
        if (!current) return
        fun matches(page: CatalogPage) = page.sheet.kind == Kind.USER && page.sheet.item.id == id
        if (tracks == null) visits.removeHidden(::matches)
        else visits.forEachHidden { if (matches(it)) it.savedTracks = Results(tracks, total = tracks.size) }
        if (catalogPage?.let(::matches) == true) {
            detailJob?.cancel()
            if (tracks == null) closeSheet() else detail = Results(tracks, total = tracks.size)
        }
        if (tracks == null) bookmarks.dropUserPlaylist(id)
    }

    fun refreshLists(binding: String? = null) {
        val sync = playlists ?: return
        if (!sync.state.busy) viewModelScope.launch { sync.refresh(binding) }
    }

    internal fun changePlaylist(change: PlaylistChange) {
        val sync = playlists ?: return
        viewModelScope.launch {
            if (disconnected) return@launch notify("联网后才能修改账号歌单")
            val heart = (change as? PlaylistChange.Edit)?.takeIf {
                it.tracks.size == 1 && it.target.kind == "favorite" && it.target.listId == sync.state.heartId &&
                    sync.state.editable && sync.state.verified && sync.state.contains(it.tracks.single()) == it.remove
            }
            sync.edit(change)
            val after = sync.state
            if (heart != null && current && after.message == null && after.editable && after.verified &&
                after.heartId == heart.target.listId && after.contains(heart.tracks.single()) != heart.remove) {
                favoriteResults.emit(FavoriteResult(heart.tracks.single(), heart.remove, after))
            }
            if (change is PlaylistChange.Create && sync.state.pending == null && sync.state.message == null &&
                listDraft == change.name) {
                listDraft = ""
                privateDraft = false
            }
        }
    }

    internal fun acknowledgeResult() {
        viewModelScope.launch { playlists?.acknowledge() }
    }

    fun loadFollowed() {
        accountAction { loadArtists() }
    }

    /** Read past chart editions only when asked. Public chart IDs and edition IDs are distinct. */
    fun loadPeriods() {
        val id = sheet?.takeIf { it.kind == Kind.RANK }?.item?.id ?: return
        periodJob?.cancel()
        periods = Results(loading = true)
        periodJob = viewModelScope.launch {
            periods = try { Results(cards = request { rankPeriods(id) }, page = 1) }
            catch (e: Exception) { periods.failed(e) }
        }
    }
    internal val discovery = Discovery(viewModelScope, { request { playlistTags() } }, reads) { kind, tag, page ->
        if (kind == Kind.RANK) reads.read(VisibleRead.CHARTS) {
            Results(cards = request { ranks() }, page = 1)
        } else request {
            when (kind) {
                Kind.PLAYLIST -> topPlaylists(tag, page, DISCOVERY_PAGE_SIZE).cards(page)
                Kind.SONG -> newSongs(page, DISCOVERY_PAGE_SIZE).songs(page)
                Kind.ALBUM -> newAlbumsByRegion(tag, page, DISCOVERY_PAGE_SIZE).cards(page)
                else -> error("未知发现分类")
            }
        }
    }
    private val trail get() = visits.trail
    private val bookmarks = SongBookmarks(owner)
    internal val catalogPage get() = trail.current
    internal val navigationDepth get() = visits.navigationDepth
    val sheet get() = catalogPage?.sheet
    /** Keep the pending lookup with its dialog across rotation. Never restore it into another visit. */
    internal class SongDetails(val song: Track, initial: String = "", val fromArtist: Boolean = false) {
        var artistName by mutableStateOf(initial)
    }
    internal var information by mutableStateOf<SongDetails?>(null)
        private set
    internal var songInfo: Track?
        get() = information?.song
        set(song) { information = song?.let { SongDetails(it) } }
    internal fun viewing(visit: SongDetails) = current && information === visit
    internal val discussion = CommentBrowser(viewModelScope, active)
    internal val songPanel = SongPanel(viewModelScope, { current },
        resolve = { hash -> request { audio(hash).toSong() } },
        comments = active::readComments,
        query = { id, page -> request { audioRelated(id, page, 30) }.songs(page) })

    /** Comments on a version are a child sheet. Returning must not replace the original list. */
    internal fun showSongComments(song: Track) {
        val open = songPanel.session
        if (open != null && open.source.recordingId != song.recordingId) discussion.open(song)
        else songPanel.open(song, SongTab.COMMENTS)
    }
    private var regularDetail by mutableStateOf(Results())
    var detail: Results
        get() = if (sheet?.kind == Kind.CURATED) homePicks else regularDetail
        set(value) { regularDetail = value }

    // The two consumers can coexist on tablets. Observe verified favorites once, independent
    // of navigation, so a detached view cannot retain the previous recommendation batch.
    init {
        if (signedIn) viewModelScope.launch {
            snapshotFlow {
                showingPicks to pickSeeds
            }.collect { (visible, seeds) -> recommendations.observe(visible, seeds) }
        }
    }
    private var detailJob: Job? = null
    internal val isRefreshingSheet get() = detailJob?.isActive == true
    internal val lyricDrafts = cn.flc.bk.lyrics.LyricLibraryHost(active, viewModelScope, ::notify)
    internal var lyricLibrary by mutableStateOf<LyricTarget?>(null)
    internal var savedLyricsOpen by mutableStateOf(false)
    internal var savedLyricsQuery by mutableStateOf("")

    /** A menu fixes the selected recording. Only an editor opened by the player follows playback. */
    internal fun openLyrics(target: LyricTarget) {
        if (!current || lyricLibrary != null || !target.valid(owner, Playback.state.value.current)) return
        lyricLibrary = target
    }

    internal suspend fun savedLyrics() = cn.flc.bk.lyrics.readSavedLyrics(
        getApplication<Application>(), active, db
    )

    private fun TrackPage.songs(page: Int, playlist: String? = null) =
        Results(tracks.map {
            if (playlist != null) it.publicRow(playlist) else it.toSong()
        }, total = total, page = page, estimated = estimated, searchCaptions = searchCaptions,
            emptyPlaylistId = playlist?.takeIf { confirmedEmpty && page == 1 && !estimated &&
                tracks.isEmpty() && total == 0 && publicPlaylistId(it) })
    private fun CollectionPage.cards(page: Int) =
        Results(cards = items, total = total, page = page, estimated = estimated,
            received = rawCount.takeIf { it >= 0 } ?: items.size, searchCaptions = searchCaptions)

    fun charts() = discovery.charts.load()

    private fun Results.failed(e: Exception): Results {
        if (e is CancellationException) throw e
        return copy(loading = false, error = (e as? IllegalStateException)?.message ?: "读取失败，请重试")
    }

    internal fun submitSearch(session: SearchSession, word: String?, positions: List<SourceLocation>): Boolean {
        if (!current || session !== searchUi) return false
        return visits.submit(word, positions, ::parkDetail)
    }

    private fun parkDetail() {
        if (sheet == null) return
        saveParent()
        leavePage()
    }

    /** Explicit lookups from rows and the player return to the exact source visit. */
    internal fun findTitle(input: String, fromSearch: Boolean, positions: List<SourceLocation>): Boolean {
        if (!current) return false
        val word = searchWord(input)
        if (word == null && input.isNotBlank()) {
            notify("请使用 1 至 256 个字符搜索")
            return false
        }
        val same = fromSearch && sheet == null && (word == null ||
            searchUi.showingResults && searchUi.kind == Kind.SONG && searchUi.submitted == word)
        if (!same) {
            parkDetail()
            visits.enter(fromSearch, positions)
        }
        if (word != null) searchUi.submit(word, Kind.SONG)
        return true
    }

    internal fun returnFromSearch(): Boolean {
        val fromSearch = visits.back()
        catalogPage?.let { restorePage(it) }
        return fromSearch
    }

    internal fun leaveSection() {
        closeSheet()
        visits.clearOrigins()
    }

    private fun saveParent() {
        // Reopening FM or recommendations could select a new set.
        if (!detail.more && (!detail.loading && detail.error == null || detail.count > 0)) {
            catalogPage?.savedTracks = detail
        }
    }

    private fun leavePage() {
        detailJob?.cancel()
        reads.forget(VisibleRead.TRACKS)
        reads.forget(VisibleRead.DESCRIPTION)
        reads.forget(VisibleRead.SIMILAR)
        reads.forget(VisibleRead.SINGLES)
        periodJob?.cancel()
        periods = Results()
        catalogPage?.let { page ->
            page.leave()
            val value = page.sheet
            if (current && value.period.isEmpty()) {
                bookmarks.save(value.owner, value.kind, value.item.id, page.bookmark())
            }
        }
        detail = Results()
    }

    fun closeSheet() {
        leavePage()
        trail.reset()
    }

    internal fun backSheet() {
        leavePage()
        trail.back()
        catalogPage?.let { restorePage(it) }
    }

    /** Only explicit links within a record or song may add a parent to the back stack. */
    fun open(value: Sheet, linked: Boolean = false, filter: String? = null, matchedOnly: Boolean = false) {
        if (owner != value.owner || !current) return
        if (value.kind == Kind.LISTEN && ListeningPeriod.from(value.item.id) == null) return
        val same = value.navigationKey == sheet?.navigationKey
        if (same && linked) return
        if (!same) {
            if (linked) saveParent()
            leavePage()
            val bookmark = if (filter == null && !matchedOnly && value.period.isEmpty())
                bookmarks.read(value.owner, value.kind, value.item.id) else null
            val ranking = if (value.kind == Kind.LISTEN) ListeningRanks(owner, active) else null
            trail.open(CatalogPage(value, bookmark, ranking), linked)
        }
        val page = checkNotNull(catalogPage)
        if (filter != null || matchedOnly) page.focusMatches(filter.orEmpty(), matchedOnly)
        if (same && page.showAlbums) loadArtistAlbums()
        restorePage(page, refresh = same)
    }

    /** Keep the surrounding detail and its parent stack. A distinct page per
     * selection also invalidates deferred row actions and late network results.
     */
    internal fun selectListeningPeriod(page: CatalogPage, period: ListeningPeriod) {
        if (!current || catalogPage !== page || page.sheet.kind != Kind.LISTEN) return
        val visit = page.listening ?: return
        val from = ListeningPeriod.from(page.sheet.item.id) ?: return
        val saved = visit.switch(page.sheet.owner, active, from, period, detail) {
            leavePage()
            page.bookmark()
        } ?: return
        val next = CatalogPage(period.sheet(), saved.position, visit)
        next.savedTracks = saved.rows
        if (trail.replaceCurrent(page, next)) restorePage(next)
    }

    private fun restorePage(page: CatalogPage, refresh: Boolean = false) {
        if (page.sheet.kind == Kind.CURATED) {
            page.savedTracks = null
            if (refresh) refreshPicks()
            return
        }
        if (page.sheet.followsToday && !dailyFeed.accepts(page.sheet.item.id)) {
            openToday()
            return
        }
        if (page.info == null || refresh) describe()
        if (page.sheet.kind == Kind.PLAYLIST && (refresh || page.similar == null)) loadSimilar()
        if (page.showAlbums && page.albums.page == 0 && !page.albums.loading) loadArtistAlbums()
        if (page.showSingles && (refresh || page.singles.initial)) loadArtistSingles(page)
        val previous = page.savedTracks
        page.savedTracks = null
        if (previous != null && !refresh) {
            detail = previous.copy(loading = false)
            if (!page.sheet.archived && (previous.loading || previous.error != null || previous.fromSnapshot)) {
                readTracks(page.sheet, same = true)
            }
        } else readTracks(page.sheet, refresh)
    }

    internal fun describe() {
        val page = catalogPage ?: return
        val value = page.sheet
        if (value.kind !in setOf(Kind.ALBUM, Kind.ARTIST, Kind.RANK, Kind.PLAYLIST)) return
        val id = value.item.id
        page.describe(viewModelScope) {
            reads.read(VisibleRead.DESCRIPTION) {
                request {
                    when (value.kind) {
                        Kind.ALBUM -> albumDetail(id)
                        Kind.ARTIST -> artistDetail(id)
                        Kind.PLAYLIST -> playlistDetail(id)
                        else -> rankInfo(id, value.period)
                    }
                }
            }
        }
    }

    internal fun loadSimilar() {
        val page = catalogPage ?: return
        page.recommend(viewModelScope) { id ->
            reads.read(VisibleRead.SIMILAR) { request { similarPlaylists(id) } }
        }
    }

    internal fun selectArtistSection(page: CatalogPage, section: ArtistSection) {
        if (!current || catalogPage !== page || page.sheet.kind != Kind.ARTIST) return
        if (page.showSingles && section != ArtistSection.SINGLES) reads.forget(VisibleRead.SINGLES)
        page.selectArtistSection(section)
        if (page.showSingles && page.singles.initial) loadArtistSingles(page)
        if (page.showAlbums && page.albums.page == 0 && !page.albums.loading) loadArtistAlbums()
    }

    internal var visibleSingles by mutableStateOf<ArtistSingles?>(null)
        private set

    /** On a fold the detail can remain visible beside the player. A covering queue cannot
     * consume the interrupted request, nor can a newly opened artist inherit another's retry.
     */
    internal fun artistSinglesVisibility(singles: ArtistSingles?) {
        visibleSingles = singles
        if (singles != null) retryVisibleSingles()
    }

    private fun retryVisibleSingles() {
        val page = catalogPage ?: return
        if (page.showSingles && page.singles.needsRetry(visibleSingles, reads)) {
            loadArtistSingles(page, append = page.singles.nextAppend)
        }
    }

    /** Only the complete popular list in readTracks owns this artist's Room snapshot. */
    internal fun loadArtistSingles(page: CatalogPage, append: Boolean = false) {
        fun visible() = current && catalogPage === page && page.sheet.kind == Kind.ARTIST && page.showSingles
        page.singles.load(viewModelScope, append, ::visible, reads) { n ->
            request { artistSingles(page.sheet.item.id, n, DISCOVERY_PAGE_SIZE).songs(n) }
        }
    }

    internal fun loadArtistAlbums(append: Boolean = false, hot: Boolean? = null) {
        val page = catalogPage ?: return
        val popular = hot ?: page.hot
        page.listAlbums(viewModelScope, append, popular) { n ->
            request { artistAlbums(page.sheet.item.id, n, DISCOVERY_PAGE_SIZE, popular).cards(n) }
        }
    }

    /** Library and discovery roots start a detail trail. Within a collection validate the
     * exact parent and occurrence so a late menu cannot replace an unrelated page.
     */
    internal fun openSongLink(song: Track, kind: Kind, parent: CatalogPage? = null) {
        if (!current) return
        if (parent != null) {
            if (catalogPage !== parent || parent.showAlbums) return
            val rows = if (parent.showSingles) parent.singles.data.tracks else detail.tracks
            if (rows.none { it === song }) return
        }
        val links = song.catalogLinks() ?: return
        val card = when (kind) {
            Kind.ARTIST -> {
                if (links.artistLabel == null) return
                if (links.artist == null) {
                    information = SongDetails(song, fromArtist = true)
                    return
                }
                links.artist
            }
            Kind.ALBUM -> links.album ?: return
            else -> return
        }
        // Artist and album IDs are independent namespaces, even when the digits match.
        if (parent?.sheet?.kind == kind && parent.sheet.item.id == card.id) {
            songInfo = song
            return
        }
        open(Sheet(kind, card), linked = parent != null)
    }

    /** Player surfaces already verify the occurrence or playback turn. Recheck the active
     * browser and public credit before opening a child page. A name-only credit begins
     * the same exact-name lookup as a click in song details and may need disambiguation.
     */
    internal fun openPlayerArtist(song: Track, artist: SongArtist, inQueue: Boolean, live: PlaybackState): Boolean {
        if (!current || songInfo != null || prompt != null || lyricLibrary != null || savedLyricsOpen) return false
        if (inQueue) {
            if (song !in live.queue) return false
        } else if (song != live.current) return false
        if (artist !in song.playerArtists()) return false
        if (artist.id.isEmpty()) {
            information = SongDetails(song, artist.name, fromArtist = true)
            return false
        }
        if (!safeId(artist.id)) return false
        open(Sheet(Kind.ARTIST, CollectionInfo(artist.id, artist.name, "")), linked = true)
        return true
    }

    internal suspend fun findArtist(name: String): List<CollectionInfo> {
        check(name.publicMediaLabel() != null && name.length <= 256) { "歌手名称无效" }
        return matchingArtists(name, request { searchArtists(name, 1, 30).items })
    }

    /** A retry uses the visible complete result. Never issue another network request or
     * run the account playlist mutation path from a storage error button.
     */
    internal fun retrySnapshot(page: CatalogPage, data: Results) {
        if (!current || catalogPage !== page || !page.snapshot.canRetry(data) ||
            detail.tracks !== data.tracks || data.loading || isRefreshingSheet) return
        detailJob = viewModelScope.launch {
            if (saveSnapshot(page, data, retry = true)) notify("已保存本机快照")
        }
    }

    /** A local read failure only disables this automatic publication, never the online list. */
    private suspend fun snapshotVersion(key: String) = SnapshotVersion.capture(key, {
        android.util.Log.w("Library", "snapshot initial revision: ${it.javaClass.simpleName}")
    }) { db.savedAt(key) }

    private suspend fun saveSnapshot(
        page: CatalogPage, data: Results, retry: Boolean, initial: SnapshotVersion? = null
    ): Boolean {
        val value = page.sheet
        if (!value.kind.canSaveSnapshot(value.archived)) return false
        val context = currentCoroutineContext()
        fun valid() = context.isActive && current && catalogPage === page &&
            (!value.followsToday || dailyFeed.accepts(value.item.id)) &&
            (!retry || detail.tracks === data.tracks && !detail.loading)
        return page.snapshot.save(data, retry, ::valid, { db.savedAt(value.key) }, initial) { tracks ->
            db.snapshot(value, tracks, data.emptyPlaylistId, ::valid)
        }
    }

    /** Read complete collections sequentially for local filtering, preserving the last complete copy on failure. */
    private fun readTracks(value: Sheet, same: Boolean) {
        val target = catalogPage?.takeIf { it.sheet == value } ?: return
        detailJob?.cancel()
        if (value.kind == Kind.PLAYLIST) target.snapshot.beginPublicRefresh()
        detail = if (same) detail.copy(loading = true, error = null) else Results(loading = true)
        detailJob = viewModelScope.launch {
            val id = value.item.id
            fun valid() = isActive && this@BrowseModel.current && catalogPage === target &&
                (!value.followsToday || dailyFeed.accepts(id))
            var previous = detail
            var current = Results()
            try {
                if (value.kind == Kind.LISTEN) check(signedIn) { "请先登录" }
                var initial = if (!value.followsToday && value.kind.canSaveSnapshot(value.archived)) {
                    snapshotVersion(value.key)
                } else null
                if (!same || previous.count == 0 || value.archived) {
                    val stored = value.key.snapshotKindFor(owner) != null
                    val copy = if (stored) target.snapshot.restore { db.readSheet(value.key) } else SheetRows()
                    ensureActive()
                    checkOwner()
                    if (copy == null && value.archived) {
                        detail = Results(error = "这一天的本机记录暂时无法读取，请重试")
                        return@launch
                    }
                    detail = (copy ?: SheetRows()).toResults(value.kind, loading = !value.archived)
                    // A visit protects this list even when there is no network for a refresh.
                    // Only touch an ordinary list, never the permanent favorites or playback rows.
                    if (!same && stored && copy != null) {
                        try {
                            db.visitSnapshot(owner, value.key)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            ensureActive()
                            android.util.Log.w("Library", "snapshot visit: ${error.javaClass.simpleName}")
                            if (valid()) notify("无法更新最近访问顺序，仍可浏览")
                        }
                    }
                    if (value.archived) return@launch
                    previous = detail
                }
                if (value.kind == Kind.USER) {
                    val tracks = reads.read(VisibleRead.TRACKS) { checkNotNull(playlists) { "请先登录" }.open(id) }
                    ensureActive()
                    checkOwner()
                    target.snapshot.clear()
                    detail = Results(tracks, total = tracks.size)
                    return@launch
                }
                if (value.kind == Kind.PLAYLIST) {
                    current = completePublicTracks(partial = { rows ->
                        if (valid() && !previous.hasRowsOrKnownEmpty) detail = rows.copy(loading = true)
                    }) { page, size ->
                        reads.read(VisibleRead.TRACKS) { request { playlist(id, page, size).songs(page, playlist = id) } }
                    }
                    ensureActive()
                    check(current.count > 0 || current.emptyPlaylistId == id) {
                        "未能确认歌单为空，请刷新重试"
                    }
                } else do {
                    val page = current.page + 1
                    val batch = if (value.followsToday) {
                        check(dailyFeed.date.toString() == id && valid()) { "日期已变化，请重新打开今日推荐" }
                        val result = dailyFeed.load(refresh = same || dailyFeed.data.error != null && !disconnected)
                            .await().getOrThrow()
                        initial = dailySnapshot?.takeIf { it.first === result }?.second
                        result
                    } else if (value.kind == Kind.CLOUD) {
                        val data = reads.read(VisibleRead.TRACKS) { request { cloud(page, 30) } }
                        val uid = profile?.userId ?: throw CancellationException("Signed out")
                        val songs = data.items.map {
                            check(it.ownerId == uid) { "云盘内容与当前账号不一致" }
                            it.track.toSong().copy(
                                id = "cloud:$owner:${it.audioId}:${it.track.hash}:${it.track.fileId}",
                                cloudAudioId = it.audioId, cloudName = it.originalName
                            )
                        }
                        Results(songs, total = data.total, page = page, estimated = data.estimated)
                    } else reads.read(VisibleRead.TRACKS) {
                        request {
                            when (value.kind) {
                                Kind.ALBUM -> album(id, page, 50)
                                Kind.ARTIST -> artist(id, page, 50)
                                Kind.RANK -> if (value.period.isBlank()) rank(id, page, 50)
                                    else rankPeriod(id, value.period, page, 50)
                                Kind.ARCHIVE -> dailyIssue(checkNotNull(value.issue))
                                Kind.FM -> personalFm()
                                Kind.LISTEN -> listeningRank(id == ListeningPeriod.All.id)
                                else -> error("无效的歌曲列表")
                            }
                        }.songs(page)
                    }
                    ensureActive()
                    check(valid()) { "日期已变化，请重新打开今日推荐" }
                    val requested = when (value.kind) {
                        Kind.RANK, Kind.ALBUM, Kind.ARTIST -> 50
                        Kind.CLOUD -> 30
                        else -> null
                    }
                    current = current.plusPage(batch, requested = requested)
                    if (value.kind == Kind.LISTEN) current = current.listeningPage()
                    if (!previous.hasRowsOrKnownEmpty && !value.followsToday) detail = current.copy(loading = true)
                } while (current.more && value.kind !in setOf(Kind.DAILY, Kind.FM, Kind.LISTEN, Kind.CURATED, Kind.ARCHIVE))
                checkOwner()
                saveSnapshot(target, current, retry = false, initial = initial)
                // A parent can be retained as complete only after its snapshot transaction.
                ensureActive()
                checkOwner()
                check(valid()) { "日期已变化，请重新打开今日推荐" }
                detail = current
                if (target.snapshot.canRetry(current)) notify("列表未保存，可在详情顶部重试保存")
            } catch (e: Exception) {
                ensureActive()
                checkOwner()
                detail = (if (previous.hasRowsOrKnownEmpty) previous else detail).failed(e)
            }
        }
    }

    fun notify(text: String) { messages.tryEmit(text) }

    private fun mutate(block: suspend () -> Unit) {
        viewModelScope.launch {
            try { block() } catch (e: Exception) {
                if (e is CancellationException) throw e
                android.util.Log.w("Library", "write: ${e.javaClass.simpleName}")
                notify("保存失败，请检查存储空间或文件访问权限")
            }
        }
    }

    /** Keep edits in click order. A late clear must not remove a subsequent search. */
    private fun editHistory(action: suspend () -> Unit) = mutate {
        historyLock.withLock {
            checkOwner()
            action()
        }
    }
    internal fun clearHistory() = editHistory { db.clearHistory(owner) }
    internal fun forgetSearch(word: String) = editHistory { db.forgetSearch(owner, word) }
    fun usesAccount(song: Track) = signedIn && song.libraryHash != null

    fun isFavorite(song: Track, local: Boolean) =
        if (usesAccount(song)) accountMusic?.contains(song) == true else local

    /** The capsule can show an unconfirmed candidate. A late tap must not favorite either
     * the previous row or a new account's copy. The library rechecks membership before writing.
     */
    internal fun favoriteFromCapsule(song: Track, liked: Boolean) {
        val live = Playback.state.value
        if (!current || prompt != null || song.unavailable || song.recordingId.isBlank() ||
            live.current != song || live.pending != null || live.failed != null ||
            Playback.restoredScope.value?.matches(owner, active.login) != true) return
        favorite(song, liked)
    }

    /** Recheck the action against the current account and Room result after QueuePane has
     * validated the occurrence. Never reinterpret a stale Add as a removal or vice versa.
     */
    internal fun fromQueue(shown: QueueCollection, song: Track, action: QueueLibraryAction) {
        if (!current || prompt != null || song.unavailable) return
        val local = likes.value
        val account = accountMusic
        val latest = if (shown.likes === local && shown.account === account && shown.offline == disconnected)
            shown else QueueCollection(local, account, disconnected)
        val row = latest.membership(song)
        if (!row.allows(action) || latest !== shown && shown.membership(song) != row) {
            notify("收藏或歌单状态已更新，请重新选择")
            return
        }
        when (action) {
            QueueLibraryAction.LikeLocal -> favoriteLocally(song, false)
            QueueLibraryAction.UnlikeLocal -> favoriteLocally(song, true)
            QueueLibraryAction.ReloadLocal -> local.issue?.retry()
            QueueLibraryAction.LikeCloud -> favorite(song, false)
            QueueLibraryAction.UnlikeCloud -> favorite(song, true)
            QueueLibraryAction.ReviewCloud -> prompt = PlaylistPrompt.Favorite
            QueueLibraryAction.AddToPlaylist -> prompt = PlaylistPrompt.Choose(listOf(song))
        }
    }

    /** The heart is account-scoped for ordinary online music. Files and cloud items stay local. */
    fun favorite(song: Track, liked: Boolean) {
        if (!usesAccount(song)) return favoriteLocally(song, liked)
        val account = accountMusic ?: return
        val target = account.favorite
        if (disconnected || !account.editable || !account.verified || target?.editable != true) {
            prompt = PlaylistPrompt.Favorite
            return
        }
        val matches = account.hearts.filter { it.libraryHash == song.libraryHash }
        if (matches.isNotEmpty() != liked) {
            notify("云端收藏已更新，请确认后重试")
            return
        }
        if (matches.isEmpty()) {
            changePlaylist(PlaylistChange.Edit(target, listOf(song), false))
        } else {
            prompt = PlaylistPrompt.Confirm(PlaylistChange.Edit(target, matches, true))
        }
    }

    internal val localFavoriteWrites = LocalFavoriteWrites()

    /** An undo is a new explicit add. Verify both the login and the snapshot before writing
     * so a stale snackbar cannot restore a song into a different library or cloud playlist.
     */
    internal fun restoreFavorite(result: FavoriteResult) {
        if (!current || !result.removed || !result.valid(android.os.SystemClock.elapsedRealtime())) return
        val song = result.song
        val cloud = result.cloud
        if (cloud == null) {
            val local = likes.value
            if (local !== result.local || !local.available || localFavoriteWrites.pending(song.recordingId))
                return notify("本机喜欢已更新，请重新选择")
            favoriteLocally(song, false)
        } else {
            if (!usesAccount(song) || disconnected || accountMusic !== cloud || cloud.contains(song) ||
                !cloud.verified || !cloud.editable) return notify("云端收藏已更新，请重新选择")
            favorite(song, false)
        }
    }

    /** A failed query can leave a stale heart on screen. Never turn that into a local write. */
    fun favoriteLocally(song: Track, liked: Boolean) = mutate {
        checkOwner()
        val id = song.recordingId
        if (song.unavailable || id.isBlank() || localFavoriteWrites.pending(id)) return@mutate
        val latest = likes.value
        if (!latest.available) {
            latest.issue?.retry()
            notify("正在读取本机喜欢，请稍后重试")
            return@mutate
        }
        if (latest.value.orEmpty().any { it.recordingId == id } != liked) {
            notify("本机喜欢已更新，请确认后重试")
            return@mutate
        }
        localFavoriteWrites.run(id, liked, likes) {
            checkOwner()
            if (liked) db.forget("$owner:liked", id)
            else db.save(listOf(Entry("$owner:liked", System.currentTimeMillis(), song.copy(id = id))))
        }
        val confirmed = likes.value
        if (current && confirmed.available && confirmed.value.orEmpty().any { it.recordingId == id } != liked) {
            favoriteResults.emit(FavoriteResult(song, liked, local = confirmed))
        }
    }
    fun forget(song: Track) = mutate { db.forget("local", song.id) }
    fun importMusic(uris: List<Uri>? = null) {
        if (!current || scanning || uris?.isEmpty() == true) return
        scanning = true
        mutate {
            try {
                val app = getApplication<Application>()
                val batch = if (uris == null) LocalImport(app.scanAudio()) else app.importAudio(uris)
                checkOwner()
                notify(app.mergeAudio(db, batch, active))
            } catch (_: SecurityException) {
                notify("未获得读取权限，请重新授权或选择单个文件")
            } finally { scanning = false }
        }
    }
}
