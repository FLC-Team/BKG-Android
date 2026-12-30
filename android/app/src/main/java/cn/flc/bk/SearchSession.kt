package cn.flc.bk

import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.*

internal val searchKinds = listOf(Kind.SONG, Kind.ARTIST, Kind.ALBUM, Kind.PLAYLIST, Kind.LYRICS)
internal const val SEARCH_SIZE = 50

/** A title lookup can start inside another search's detail stack. Keep the original
 * sessions (including in-flight pagination) separate and only within this login. */
internal class BrowseHistory<T>(private val key: (T) -> String, private val create: () -> SearchSession) {
    private class Origin<T>(val trail: DetailTrail<T>, val search: SearchSession?)
    private val origins = ArrayDeque<Origin<T>>()
    var trail by mutableStateOf(DetailTrail(key))
        private set
    var search by mutableStateOf(create())
        private set

    /** Each parked search and its detail stack precede the next lookup. Back must
     * retrace those layers even if both searches use the same tab and keyword.
     */
    val navigationDepth: Int get() = trail.depth + origins.sumOf {
        1 + it.trail.depth + if (it.trail.current == null) 0 else 1
    }

    /** Only a new committed keyword creates another visit. The field already contains
     * the new draft, so restore the old results before parking that session. */
    fun submit(word: String?, positions: List<SourceLocation>, leaveDetail: () -> Unit): Boolean {
        val previous = search
        if (previous.composing || word == null && !previous.canSubmit) return false
        val text = searchWord(word ?: previous.draft.text.ifBlank { previous.defaultWord }) ?: return false
        val category = previous.kind
        if (previous.submitted.isNotEmpty() && text != previous.submitted) {
            leaveDetail()
            enter(true, positions)
            previous.showCommitted()
        }
        return search.submit(text, category)
    }

    fun enter(fromSearch: Boolean, positions: List<SourceLocation>) {
        if (!fromSearch && trail.current == null) return
        if (origins.size == 12) origins.removeFirst().search?.dispose()
        origins.addLast(Origin(trail, search.takeIf { fromSearch }))
        trail = DetailTrail(key)
        if (fromSearch) {
            search.positions = positions
            search.detach()
            search = create()
        }
    }

    /** Return whether the restored detail sits above search results or above a main tab. */
    fun back(): Boolean {
        val origin = origins.removeLastOrNull() ?: return false
        trail = origin.trail
        origin.search?.let {
            search.dispose()
            search = it
        }
        return origin.search != null
    }

    fun clearOrigins() {
        origins.forEach { it.search?.dispose() }
        origins.clear()
    }

    fun forEachHidden(block: (T) -> Unit) {
        trail.forEachParent(block)
        origins.forEach {
            it.trail.forEachParent(block)
            it.trail.current?.let(block)
        }
    }

    fun removeHidden(matches: (T) -> Boolean) {
        trail.dropParentsIf(matches)
        origins.forEach {
            it.trail.dropParentsIf(matches)
            if (it.trail.current?.let(matches) == true) it.trail.back()
        }
    }
}

/** Match the Rust keyword limit in Unicode code points without cutting a surrogate pair. */
internal fun searchWord(raw: String): String? {
    val text = raw.trim()
    return text.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= 256 }
}

/** Keep the exact order, including repeated recordings. Reject an entire repeated page,
 * but never use visible size as the cursor when Rust filtered an invalid collection ID.
 */
internal data class SearchWindow(
    val data: Results = Results(),
    private val seen: Set<List<String>> = emptySet(),
    val refreshRequest: Boolean = false
) {
    fun append(kind: Kind, batch: Results): SearchWindow {
        val songs = kind == Kind.SONG || kind == Kind.LYRICS
        check(kind in searchKinds && batch.page == data.page + 1 && batch.total >= 0 &&
            (batch.searchCaptions.isEmpty() || batch.searchCaptions.size == batch.count) &&
            batch.received >= batch.count && (if (songs) batch.cards.isEmpty() else batch.tracks.isEmpty())) {
            "搜索结果分页异常，请重试"
        }
        val confirmed = when {
            !batch.estimated -> batch.total
            data.page > 0 && !data.estimated -> data.total
            else -> null
        }
        if (batch.count == 0) {
            check(batch.received == 0 && (confirmed ?: 0) <= data.received &&
                (data.estimated || data.total <= data.received)) { "没有收到完整搜索结果，请重试" }
            return copy(data = data.copy(page = batch.page, loading = false, error = null, total = data.received))
        }
        val ids = if (songs) batch.tracks.map { it.id } else batch.cards.map { it.id }
        check(ids !in seen) { "搜索结果重复，请重试" }
        val count = data.received + batch.received
        val total = confirmed ?: (count + if (batch.received >= SEARCH_SIZE) 1 else 0)
        // Older or sparse pages may omit the vector. Pad by visible occurrences, never by cursor.
        val captions = if (data.searchCaptions.isEmpty() && batch.searchCaptions.isEmpty()) emptyList()
            else data.searchCaptions.ifEmpty { List(data.count) { "" } } +
                batch.searchCaptions.ifEmpty { List(batch.count) { "" } }.map { it.publicMediaLabel().orEmpty() }
        return SearchWindow(Results(
            tracks = data.tracks + batch.tracks, cards = data.cards + batch.cards, page = batch.page,
            received = count, total = total, estimated = confirmed == null, searchCaptions = captions
        ), seen + setOf(ids))
    }
}

/** One independent channel per hint type. The default word may fail or be slow without
 * blocking trending results. A successful lookup survives rotation and a trip to details.
 */
internal class SearchHints(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val delayMs: Long,
    private val fetch: suspend (String) -> List<String>
) {
    private var epoch = 0L
    private var task: Job? = null
    private var requested: String? = null
    private var loaded by mutableStateOf<String?>(null)
    var options by mutableStateOf(emptyList<String>())
        private set
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    fun matches(term: String) = if (term == loaded) options else emptyList()

    fun cancel() {
        epoch++
        task?.cancel()
        task = null
        requested = null
        loading = false
    }

    fun show(term: String, retry: Boolean = false) {
        if (current() && loading && requested == term) return
        cancel()
        if (!current() || !retry && loaded == term) return
        val token = epoch
        requested = term
        loaded = null
        options = emptyList()
        loading = true
        failed = false
        task = scope.launch {
            try {
                delay(delayMs)
                if (!current() || token != epoch) return@launch
                val response = fetch(term)
                ensureActive()
                if (current() && token == epoch) {
                    options = response.asSequence().mapNotNull(::searchWord).distinct().take(20).toList()
                    loaded = term
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Suggestions are optional. Never surface upstream response text as an error.
                if (current() && token == epoch) failed = true
            } finally {
                if (token == epoch) loading = false
            }
        }
    }
}

/** Owned by a single login's BrowseModel. Editing a draft does not replace committed result
 * pages. Only explicit submissions enter history, including a reselected or default keyword.
 */
internal class SearchSession(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val record: (String) -> Unit,
    private val read: suspend (String, Kind, Int) -> Results,
    hot: suspend () -> List<String>,
    default: suspend () -> String,
    suggestions: suspend (String) -> List<String>,
    debounceMs: Long = 180
) {
    val trending = SearchHints(scope, current, 0L) { hot() }
    val fallback = SearchHints(scope, current, 0L) { listOf(default()) }
    val hints = SearchHints(scope, current, debounceMs, suggestions)
    private val pages = mutableStateMapOf<Kind, SearchWindow>()
    private val requests = mutableMapOf<Kind, Job>()
    private val pendingTop = mutableStateMapOf<Kind, Long>()
    private var refreshId = 0L
    private var epoch = 0L
    private var attached = false
    var positions: List<SourceLocation> = emptyList()
    var draft by mutableStateOf(TextFieldValue())
        private set
    var pendingComposition by mutableStateOf(false)
        private set
    var submitted by mutableStateOf("")
        private set
    var kind by mutableStateOf(Kind.SONG)
        private set
    private var lastResultsKind = Kind.SONG
    val result get() = pages[kind]?.data ?: Results()
    val refreshRequest get() = pages[kind]?.refreshRequest == true
    val scrollRequest get() = pendingTop[kind]
    val composing get() = draft.composition != null
    val tooLong get() = !composing && draft.text.isNotBlank() && searchWord(draft.text) == null
    val showingResults get() = !composing && !pendingComposition && submitted.isNotEmpty() && draft.text == submitted
    val displayedHints get() = if (!composing && !pendingComposition && !showingResults)
        hints.matches(draft.text.trim()) else emptyList()
    val defaultWord get() = fallback.options.firstOrNull().orEmpty()
    val canSubmit get() = !composing && !tooLong && (draft.text.isNotBlank() || defaultWord.isNotEmpty())

    fun attach() {
        attached = true
        updateHints()
    }

    fun detach() {
        attached = false
        // The old input connection can no longer finish its composition after recreation.
        // Restore text and selection without uploading the incomplete candidate as a hint.
        if (composing) {
            pendingComposition = true
            draft = draft.copy(composition = null)
        }
        hints.cancel()
        trending.cancel()
        fallback.cancel()
    }

    fun dispose() {
        detach()
        epoch++
        requests.values.forEach { it.cancel() }
        requests.clear()
    }

    fun updateHints(retry: Boolean = false) {
        if (!attached) return
        val term = draft.text.trim()
        when {
            showingResults || composing || pendingComposition || tooLong -> {
                hints.cancel()
                trending.cancel()
                fallback.cancel()
            }
            term.isEmpty() -> {
                hints.cancel()
                trending.show("", retry && trending.failed)
                if (!retry) fallback.show("")
            }
            else -> {
                trending.cancel()
                fallback.cancel()
                hints.show(term, retry)
            }
        }
    }

    /** A default-word retry must not interrupt a pending hot list or an IME candidate. */
    fun retryDefault() {
        if (attached && !composing && !pendingComposition && draft.text.isBlank() && fallback.failed) {
            fallback.show("", retry = true)
        }
    }

    fun edit(value: TextFieldValue) {
        val old = draft
        draft = value
        if (old.text == value.text && old.composition == value.composition) return
        pendingComposition = false
        updateHints()
        if (showingResults) {
            lastResultsKind = kind
            if (pages[kind] == null) load()
        }
    }

    fun select(type: Kind) {
        if (type !in searchKinds || !current()) return
        kind = type
        if (showingResults) {
            lastResultsKind = type
            if (pages[type] == null) load()
        }
    }

    fun showCommitted() {
        pendingComposition = false
        kind = lastResultsKind
        draft = TextFieldValue(submitted, TextRange(submitted.length))
    }

    fun confirm(): Boolean {
        if (!canSubmit) return false
        return submit(draft.text.ifBlank { defaultWord })
    }

    fun submit(input: String, type: Kind = kind): Boolean {
        if (!current() || type !in searchKinds) return false
        val text = searchWord(input) ?: return false
        if (text != submitted) {
            epoch++
            requests.values.forEach { it.cancel() }
            requests.clear()
            pages.clear()
            pendingTop.clear()
            positions = emptyList()
            submitted = text
        }
        kind = type
        lastResultsKind = type
        showCommitted()
        updateHints()
        record(text)
        if (pages[type] == null || result.error != null) load()
        return true
    }

    /** Refresh only the selected category. Keep the old pages until a replacement first page
     * is valid, and remember whether a failed operation was a refresh or an append.
     */
    fun refresh() = requestPage(refresh = true)

    fun load() = requestPage(refresh = refreshRequest)

    /** A background tab can finish refreshing while its list is absent or being recreated. */
    fun consumedScroll(type: Kind, id: Long) {
        if (pendingTop[type] == id) pendingTop.remove(type)
    }

    private fun requestPage(refresh: Boolean) {
        val type = kind
        val base = pages[type] ?: SearchWindow()
        val previous = base.data
        if (!showingResults || !current() || previous.loading || !refresh && previous.page > 0 && !previous.more) return
        val cursor = if (refresh) SearchWindow() else base
        val token = epoch
        val text = submitted
        val attempt = base.copy(data = previous.copy(loading = true, error = null), refreshRequest = refresh)
        pages[type] = attempt
        requests[type] = scope.launch {
            try {
                if (!current() || token != epoch) return@launch
                val batch = read(text, type, cursor.data.page + 1)
                ensureActive()
                if (current() && token == epoch) {
                    pages[type] = cursor.append(type, batch)
                    if (refresh) pendingTop[type] = ++refreshId
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (current() && token == epoch) {
                    val error = (e as? IllegalStateException)?.message ?: "搜索暂时不可用，请重试"
                    pages[type] = attempt.copy(data = previous.copy(loading = false, error = error))
                }
            }
        }
    }
}
