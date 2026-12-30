package cn.flc.bk

import androidx.compose.runtime.*
import cn.flc.bk.player.Track
import kotlinx.coroutines.*
import uniffi.bk_core.CollectionInfo
import uniffi.bk_core.Comment
import uniffi.bk_core.CommentPage
import java.time.Instant
import java.time.ZoneId

private const val PAGE_SIZE = 30
private const val MAX_PAGE = 10_000
private val commentIdPattern = Regex("[A-Za-z0-9_-]{1,128}")
private val missingIds = setOf("0", "null", "undefined")
private fun validCommentId(value: String) = commentIdPattern.matches(value) && value.lowercase() !in missingIds

internal fun Track.canReadComments() = canOpenCatalogue()

/** Only a public collection can use these endpoints. An account listId is not a public ID. */
internal fun canReadDiscussion(kind: Kind, id: String) = when (kind) {
    Kind.PLAYLIST -> publicPlaylistId(id)
    Kind.ALBUM -> safeId(id)
    else -> false
}

private val hiddenControls = Regex("""[\p{Cc}&&[^\n\t]]|[\u200b\u200e\u200f\u202a-\u202e\u2066-\u2069\ufeff]""")
private val address = Regex(
    """(?i)(?:[a-z][a-z0-9+.-]{0,31}://|//|(?:javascript|data|mailto|tel|intent|file|content):|www\.|""" +
        """[a-z0-9_-]{1,63}\.[a-z]{2,24}(?![a-z])|(?:[0-9]{1,3}\.){3}[0-9]{1,3})[^\s，。！？、；）】]*"""
)

/** Render only bounded, plain text. Neither links nor user-supplied images are interactive. */
internal fun commentText(value: String): String =
    value.take(8192).replace(hiddenControls, "").trim().replace(address, "〔链接已隐藏〕")

private fun commentDate(value: String): String {
    val raw = value.trim()
    val number = raw.toLongOrNull() ?: return commentText(raw).take(40)
    if (number !in 1..253402300799999L) return ""
    val instant = if (number < 1_000_000_000_000L) Instant.ofEpochSecond(number) else Instant.ofEpochMilli(number)
    return instant.atZone(ZoneId.systemDefault()).toLocalDate().toString()
}

internal data class CommentFilter(val category: String = "", val word: String = "")
internal data class ReplyKey(val tid: String, val special: String)
internal data class CommentQuery(
    val kind: String, val id: String, val filter: CommentFilter, val reply: ReplyKey?, val page: Int
)

/** Clean user-generated fields off the UI thread. Filter labels are rendered only when they
 * are safe to send back verbatim. Never synthesize a different upstream search term.
 */
private suspend fun CommentPage.displayCopy(fallback: String, withFilters: Boolean): CommentPage =
    withContext(Dispatchers.Default) {
        val partition = specialId.takeIf(::validCommentId) ?: fallback
        val rows = items.map { row ->
            ensureActive()
            row.copy(author = commentText(row.author).ifBlank { "音乐听众" },
                content = commentText(row.content), time = commentDate(row.time),
                specialId = row.specialId.ifBlank { partition })
        }
        val choices = if (withFilters) categories.filter {
            safeId(it.id) && it.title.isNotBlank() && it.title.length <= 128 && commentText(it.title) == it.title
        }.distinctBy { it.id }.map { CollectionInfo(it.id, it.title, "") } else emptyList()
        val words = if (withFilters) hotWords.asSequence().map { it.trim() }.filter {
            ensureActive()
            it.length in 1..256 && it.none(Char::isISOControl) && commentText(it) == it
        }.distinct().toList() else emptyList()
        copy(items = rows, categories = choices, hotWords = words, specialId = partition)
    }

internal class CommentFeed(val parent: Comment? = null, val thread: ReplyKey? = null) {
    val rows = mutableStateListOf<Comment>()
    private val known = mutableSetOf<ReplyKey>()
    private var received = 0
    // The visible comment list and one open thread may be paginating simultaneously.
    var request: Job? = null
    var index = 0
    var offset = 0
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var page by mutableIntStateOf(0)
        private set
    var total by mutableStateOf<Int?>(null)
        private set
    var more by mutableStateOf(true)
        private set

    /** Use the server's page boundary, not the number of visible rows after ID deduplication.
     * A missing ID can describe many different comments, including identical anonymous posts.
     */
    fun append(batch: CommentPage) {
        val next = page + 1
        val incoming = mutableSetOf<ReplyKey>()
        val additions = batch.items.filter { row ->
            if (!validCommentId(row.tid)) true else {
                val id = ReplyKey(row.tid, row.specialId)
                id !in known && incoming.add(id)
            }
        }
        val count = received + batch.items.size
        // Rust marks a missing total as estimated, and returns an extra probe for a full page.
        // Keep the last confirmed total across gaps. An explicit continuation flag wins.
        val confirmed = batch.total.takeUnless { batch.estimated || it < 0 } ?: total
        val hasMore = batch.hasMore ?: confirmed?.let { count < it } ?: (batch.items.size >= PAGE_SIZE)
        if (batch.items.isEmpty()) {
            check(!hasMore && (batch.hasMore == false || (total ?: 0) <= received)) {
                "评论页不完整，请重试"
            }
        } else {
            check(additions.isNotEmpty()) { "收到重复的评论页，请重试" }
        }
        known.addAll(incoming)
        rows.addAll(additions)
        received = count
        page = next
        total = confirmed
        more = hasMore && next < MAX_PAGE
    }
}

/** The resource identity is confirmed by the caller before requesting a page. */
internal suspend fun ActiveScope.readComments(query: CommentQuery): CommentPage =
    Catalog.request(login?.client) {
        val ref = query.reply
        if (ref == null) resourceComments(query.kind, query.id, query.filter.category, query.filter.word,
            query.page, PAGE_SIZE)
        else replies(query.id, ref.tid, ref.special, query.page, PAGE_SIZE)
    }

/** Lives in the account's BrowseModel. Dialog recreation, filter changes and a round trip to
 * replies all leave the parent rows, pagination, last error and exact scroll position intact.
 */
internal class CommentBrowser(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val resolve: suspend (String) -> Track,
    private val read: suspend (CommentQuery) -> CommentPage
) {
    constructor(scope: CoroutineScope, active: ActiveScope) : this(
        scope, { Catalog.active.value === active && Account.client === active.login?.client },
        { hash -> Catalog.request(active.login?.client) { audio(hash).toSong() } },
        active::readComments
    )

    private var song: Track? = null
    private var resourceId = ""
    private var partition = ""
    private val filters = mutableMapOf<CommentFilter, CommentFeed>()
    // Bound the retained thread list to this dialog. Both IDs are needed to distinguish
    // partitions, and a replacement parent must not inherit an old quoted comment.
    private val threads = LinkedHashMap<ReplyKey, CommentFeed>(8, .75f, true)
    var kind by mutableStateOf<Kind?>(null)
        private set
    var title by mutableStateOf("")
        private set
    var categories by mutableStateOf(emptyList<CollectionInfo>())
        private set
    var words by mutableStateOf(emptyList<String>())
        private set
    var filter by mutableStateOf(CommentFilter())
        private set
    var feed by mutableStateOf(CommentFeed())
        private set
    val listing get() = if (feed.thread == null) feed else filters.getValue(filter)
    val total get() = filters[CommentFilter()]?.total
    val visible get() = kind != null && current()

    fun open(track: Track) {
        if (!track.canReadComments() || !current()) return
        start(Kind.SONG, track.title, "", track)
    }

    fun open(type: Kind, item: CollectionInfo) {
        if (!canReadDiscussion(type, item.id) || !current()) return
        start(type, item.title, item.id, null)
    }

    private fun start(type: Kind, name: String, id: String, track: Track?) {
        close()
        kind = type
        title = commentText(name.take(256))
        song = track
        resourceId = id
        filters[filter] = feed
        load()
    }

    private fun cancel(page: CommentFeed) {
        page.request?.cancel()
        page.request = null
        page.loading = false
    }

    private fun cancelVisit() {
        if (feed.thread != null) cancel(feed)
        cancel(listing)
    }

    fun close() {
        cancelVisit()
        kind = null
        title = ""
        song = null
        resourceId = ""
        partition = ""
        categories = emptyList()
        words = emptyList()
        filters.clear()
        threads.clear()
        filter = CommentFilter()
        feed = CommentFeed()
    }

    fun back() {
        if (feed.thread == null) return close()
        cancel(feed)
        feed = listing
    }

    /** Never turn an arbitrary string into a new remote query. Only options just supplied by
     * this song's unfiltered page may be selected, and the two filter types are exclusive.
     */
    fun select(choice: CommentFilter, from: CommentFeed = feed) {
        if (!visible || kind != Kind.SONG || from !== listing || choice == filter) return
        if (choice.category.isNotEmpty() && (choice.word.isNotEmpty() || categories.none { it.id == choice.category })) return
        if (choice.word.isNotEmpty() && choice.word !in words) return
        cancelVisit()
        filter = choice
        feed = filters.getOrPut(choice) { CommentFeed() }
        if (feed.page == 0 && feed.error == null) load()
    }

    fun replyKey(row: Comment, from: CommentFeed = feed): ReplyKey? {
        if (kind != Kind.SONG || from !== listing || !validCommentId(row.tid)) return null
        val special = row.specialId.ifBlank { partition }
        return if (validCommentId(special)) ReplyKey(row.tid, special) else null
    }

    /** A tap in the left pane can collapse or replace the right pane without losing
     * the parent cursor. Never accept a reply as a top-level comment.
     */
    fun replies(row: Comment, from: CommentFeed = feed) {
        val ref = replyKey(row, from) ?: return
        if (!visible || from.rows.none { it === row }) return
        if (feed.thread == ref && feed.parent == row) return back()
        if (feed.thread != null) cancel(feed)
        val previous = threads[ref]
        feed = previous?.takeIf { it.parent == row } ?: CommentFeed(row, ref).also {
            threads[ref] = it
            if (threads.size > 8) threads.remove(threads.keys.first())
        }
        if (feed.page == 0 && feed.error == null) load()
    }

    /** A failed attempt does not advance the cursor. A late response may neither append to
     * another filter nor reset a newer job's loading state, even on the same recording.
     */
    fun load(page: CommentFeed = feed) {
        val type = kind ?: return
        if ((page !== feed && page !== listing) || !current() || !scope.isActive || page.loading || !page.more) return
        val selection = if (page.thread == null) filter else CommentFilter()
        val track = song
        page.loading = true
        page.error = null
        // Register before launch, including when an in-memory result completes synchronously.
        val request = scope.launch(start = CoroutineStart.LAZY) {
            val attempt = coroutineContext.job
            fun valid() = isActive && page.request === attempt && current() && (feed === page || listing === page)
            try {
                if (!valid()) return@launch
                if (track != null && resourceId.isEmpty()) {
                    val id = track.catalogueAudioId(resolve)
                    if (!valid()) return@launch
                    check(safeId(id)) { "未找到这首歌曲的评论信息" }
                    resourceId = id
                }
                val query = CommentQuery(type.name.lowercase(), resourceId, selection, page.thread, page.page + 1)
                val result = read(query)
                if (!valid()) return@launch
                val withFilters = type == Kind.SONG && selection == CommentFilter() && page.thread == null && page.page == 0
                val clean = result.displayCopy(partition, withFilters)
                if (!valid()) return@launch
                page.append(clean)
                if (withFilters) {
                    partition = clean.specialId
                    categories = clean.categories
                    words = clean.hotWords
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (valid()) {
                    page.error = (e as? IllegalStateException)?.message?.takeIf {
                        it.isNotBlank() && it.length <= 96 && commentText(it) == it
                    } ?: "暂时无法读取，请稍后重试"
                }
            } finally {
                if (page.request === attempt) {
                    page.request = null
                    page.loading = false
                }
            }
        }
        page.request = request
        request.start()
    }
}
