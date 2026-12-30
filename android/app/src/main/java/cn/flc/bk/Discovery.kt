package cn.flc.bk

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import uniffi.bk_core.CollectionInfo

internal const val DISCOVERY_PAGE_SIZE = 30

/** The new-album response has four independent arrays. Never treat a playlist tag as a region. */
internal enum class AlbumRegion(val code: String, val label: String) {
    CHINESE("chn", "华语"), WESTERN("eur", "欧美"), JAPANESE("jpn", "日本"), KOREAN("kor", "韩国")
}

/** The album API's estimate includes its explicit continuation flag, even on a short page.
 * Its offset uses the requested page size. Rebase it onto actual rows received before deduplication.
 * A confirmed total from an earlier page still takes precedence.
 */
private fun Results.appendDiscovery(kind: Kind, batch: Results): Results {
    val next = plusPage(batch, browse = true)
    if (kind != Kind.ALBUM || !next.estimated) return next
    val endpoint = (batch.page - 1L) * DISCOVERY_PAGE_SIZE + batch.received
    val more = batch.total > endpoint
    return next.copy(total = next.received + if (more) 1 else 0)
}

/** Keep positions in item units. A grid with a different column count can restore the same item. */
internal class DiscoveryPage(
    val kind: Kind,
    val tag: String,
    private val scope: CoroutineScope,
    private val reads: ReconnectReads? = null,
    private val read: suspend (Kind, String, Int) -> Results
) {
    var data by mutableStateOf(Results())
        private set
    var index = 0
    var offset = 0
    var headerVisible = true
    private var appendFailed = false
    private var task: Job? = null
    private var interrupted: ReconnectReads.Interrupted? = null
    private var previous: Results? = null

    fun moreOrRetry() = load(if (data.error != null) appendFailed else data.more)

    /** Each tag and region remembers its own failed operation, including an interrupted
     * append. An unrelated reconnect, refresh rejection or successful empty page is inert.
     */
    fun retryInterrupted() {
        if (data.error != null && !data.loading && reads?.ready(interrupted) == true) moreOrRetry()
    }

    /** Refresh does not destroy the last working page. Retrying an interrupted refresh
     * must request the first page again even when an older result has several pages.
     */
    fun load(append: Boolean = false) {
        if (!scope.isActive || data.loading || append && !data.more) return
        val old = data
        val base = if (append) old.copy(error = null) else Results()
        previous = old
        val pending = old.copy(loading = true, error = null)
        data = pending
        task = scope.launch {
            var failure: ReconnectReads.Interrupted? = null
            try {
                val batch = if (reads == null) read(kind, tag, base.page + 1) else {
                    reads.read(VisibleRead.DISCOVERY, { failure = it }) { read(kind, tag, base.page + 1) }
                }
                ensureActive()
                data = base.appendDiscovery(kind, batch)
                interrupted = null
                appendFailed = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                appendFailed = append
                interrupted = failure
                data = old.copy(error = (e as? IllegalStateException)?.message ?: "无法获取此分类，请重试")
            } finally {
                if (data === pending) data = old
                if (isActive) previous = null
            }
        }
    }

    fun leave() {
        task?.cancel()
        previous?.let { data = it }
        previous = null
    }
}

/** The home chart and the discovery chart use the same request. Each album region and
 * the twelve most recently opened playlist categories retain independent pages and scroll positions.
 */
internal class Discovery(
    private val scope: CoroutineScope,
    private val listTags: suspend () -> List<CollectionInfo>,
    private val reads: ReconnectReads? = null,
    private val read: suspend (Kind, String, Int) -> Results
) {
    val charts = DiscoveryPage(Kind.RANK, "", scope, read = read)
    private val songs = DiscoveryPage(Kind.SONG, "", scope, reads, read)
    private val albums = AlbumRegion.entries.associate { it.code to DiscoveryPage(Kind.ALBUM, it.code, scope, reads, read) }
    private val playlists = LinkedHashMap<String, DiscoveryPage>(16, .75f, true)
    var current by mutableStateOf(charts)
        private set
    private var lastTag = "0"
    private var lastRegion = AlbumRegion.CHINESE.code
    private val all = CollectionInfo("0", "推荐", "")
    var tags by mutableStateOf(listOf(all))
        private set
    var tagError by mutableStateOf(false)
        private set
    private var tagsJob: Job? = null
    private var loaded = false
    private var chartsVisible = false
    private var pendingChartRetry = false
    private var visible: DiscoveryPage? = null
    private var interruptedTags: ReconnectReads.Interrupted? = null

    /** A category can stay mounted under an overlay. Only a visible page consumes
     * its retry after reconnection, even if several cached pages were offline.
     */
    fun pageVisibility(page: DiscoveryPage?) {
        visible = page
        retryInterrupted()
    }

    fun retryInterrupted() {
        if (visible !== current || current === charts) return
        if (current.kind == Kind.PLAYLIST && tagError && reads?.ready(interruptedTags) == true) loadTags()
        if (visible === current) current.retryInterrupted()
    }

    /** Home and Discovery occupy the same browser pane. Re-entering it can consume one
     * validated reconnect, but scrolling past a failed chart never loops the request.
     */
    fun chartVisibility(visible: Boolean) {
        chartsVisible = visible
        if (!visible) return
        val data = charts.data
        val load = if (data.error != null) pendingChartRetry else data.page == 0
        pendingChartRetry = false
        if (load) charts.load()
    }

    fun reconnectCharts() {
        if (charts.data.error == null) return
        if (chartsVisible) charts.load() else pendingChartRetry = true
    }

    fun select(kind: Kind, tag: String = if (kind == Kind.ALBUM) lastRegion else lastTag) {
        val next = when (kind) {
            Kind.RANK -> charts
            Kind.SONG -> songs
            Kind.ALBUM -> albums[tag]?.also { lastRegion = tag } ?: return
            Kind.PLAYLIST -> {
                if (tags.none { it.id == tag }) return
                if (!loaded) loadTags()
                lastTag = tag
                playlists.getOrPut(tag) { DiscoveryPage(kind, tag, scope, reads, read) }.also {
                    if (playlists.size > 12) playlists.remove(playlists.keys.first())?.leave()
                }
            }
            else -> return
        }
        if (current !== next && current !== charts) current.leave()
        current = next
        if (next.data.page == 0 && next.data.error == null) next.load()
    }

    fun refresh() {
        if (current.kind == Kind.PLAYLIST) loadTags()
        current.load()
    }

    /** A failed tag lookup leaves the current list and every working category accessible. */
    fun loadTags() {
        if (tagsJob?.isActive == true) return
        tagError = false
        interruptedTags = null
        tagsJob = scope.launch {
            try {
                val remote = if (reads == null) listTags() else {
                    reads.read(VisibleRead.DISCOVERY_TAGS, { interruptedTags = it }) { listTags() }
                }
                ensureActive()
                val choices = (listOf(all) + remote.filter { safeId(it.id) && it.title.isNotBlank() }).distinctBy { it.id }
                check(choices.size > 1)
                tags = choices
                loaded = true
                if (choices.none { it.id == lastTag }) {
                    lastTag = all.id
                    if (current.kind == Kind.PLAYLIST) select(Kind.PLAYLIST)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                tagError = true
            }
        }
    }
}
