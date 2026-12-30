package cn.flc.bk

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import uniffi.bk_core.CatalogDetail
import uniffi.bk_core.CollectionInfo

/** The only state retained after closing a collection. The anchor identifies a file
 * occurrence rather than a recording shared by several rows.
 */
internal data class SongBookmark(
    val filter: String = "", val matchedOnly: Boolean = false,
    val index: Int = 0, val offset: Int = 0, val anchor: String? = null
)

/** One bounded history per browser window and login. No pages, jobs, tracks, selections
 * or restored list contents are retained. A missing identity must never fall back to a name.
 */
internal class SongBookmarks(private val owner: String) {
    private data class Key(val kind: Kind, val id: String)
    private val visits = LinkedHashMap<Key, SongBookmark>(16, .75f, true)

    private fun key(account: String, kind: Kind, id: String): Key? {
        if (account != owner || owner.isBlank()) return null
        return when (kind) {
            Kind.PLAYLIST -> id.takeIf(::publicPlaylistId)
            Kind.USER, Kind.ALBUM -> id.takeIf(::safeId)
            else -> null
        }?.let { Key(kind, it) }
    }

    fun read(account: String, kind: Kind, id: String): SongBookmark? =
        key(account, kind, id)?.let { visits[it] }

    fun save(account: String, kind: Kind, id: String, value: SongBookmark) {
        val key = key(account, kind, id) ?: return
        // An unusually large paste must not retain an unbounded string or an older query.
        if (value.filter.length > 512 || (value.anchor?.length ?: 0) > 512 || value == SongBookmark()) {
            visits.remove(key)
            return
        }
        visits[key] = value
        if (visits.size > 12) visits.remove(visits.keys.first())
    }

    fun dropUserPlaylist(id: String) { visits.remove(Key(Kind.USER, id)) }
    fun clear() { visits.clear() }
}

/** Nested record links retain the parent page. Direct navigation starts a new trail. */
internal class DetailTrail<T>(private val key: (T) -> String) {
    private val parents = ArrayDeque<T>()
    val depth get() = parents.size
    var current by mutableStateOf<T?>(null)
        private set

    fun open(page: T, linked: Boolean) {
        val old = current
        if (old != null && key(old) == key(page)) return
        if (!linked) parents.clear()
        else if (old != null) {
            val ancestor = parents.indexOfFirst { key(it) == key(page) }
            if (ancestor >= 0) {
                while (parents.size > ancestor + 1) parents.removeLast()
                current = parents.removeLast()
                return
            }
            parents.addLast(old)
        }
        current = page
    }

    /** Change the current resource in place without making its previous tab a parent. */
    fun replaceCurrent(expected: T, page: T): Boolean {
        if (current !== expected) return false
        current = page
        return true
    }

    fun back() { current = parents.removeLastOrNull() }
    fun dropParentsIf(predicate: (T) -> Boolean) { parents.removeAll(predicate) }
    fun forEachParent(block: (T) -> Unit) { parents.forEach(block) }
    fun reset() { parents.clear(); current = null }
}

/** Supplementary information can fail independently of the track list and its offline copy. */
internal class CatalogPage(
    val sheet: Sheet, bookmark: SongBookmark? = null, val listening: ListeningRanks<ActiveScope>? = null
) {
    val snapshot = SnapshotRecovery { operation, error ->
        android.util.Log.w("Library", "snapshot $operation: ${error.javaClass.simpleName}")
    }
    var info by mutableStateOf<CatalogDetail?>(null)
    var infoError by mutableStateOf<String?>(null)
    var fetching by mutableStateOf(false)
    var albums by mutableStateOf(Results())
    var artistSection by mutableStateOf(ArtistSection.HOT)
        private set
    val showAlbums get() = artistSection == ArtistSection.ALBUMS
    val showSingles get() = artistSection == ArtistSection.SINGLES
    val singles = ArtistSingles()
    var hot by mutableStateOf(false)
    private var retryAppend = false
    val nextAppend get() = if (albums.error != null) retryAppend else albums.more
    var savedTracks: Results? = null
    var albumIndex = 0
    var albumOffset = 0
    var songIndex = bookmark?.index ?: 0
    var songOffset = bookmark?.offset ?: 0
    var songAnchor = bookmark?.anchor
    var filter = bookmark?.filter.orEmpty()
    var filterMatchedOnly = bookmark?.matchedOnly ?: false
    var captureSongs: (() -> Unit)? = null
    fun bookmark() = SongBookmark(filter, filterMatchedOnly, songIndex, songOffset, songAnchor)
    var filterRevision by mutableIntStateOf(0)
        private set

    /** Each section retains its own list and scroll position while it is hidden. */
    fun selectArtistSection(section: ArtistSection) {
        if (sheet.kind != Kind.ARTIST || section == artistSection) return
        if (showSingles) singles.cancel()
        if (showAlbums) {
            albumTask?.cancel()
            if (albums.loading) albums = albums.copy(loading = false)
        }
        artistSection = section
    }

    /** Re-selecting this same list from a second pane should replace the previous filter too. */
    fun focusMatches(query: String, matchedOnly: Boolean = false) {
        selectArtistSection(ArtistSection.HOT)
        songIndex = 0
        songOffset = 0
        songAnchor = null
        filter = query
        filterMatchedOnly = matchedOnly
        filterRevision++
    }
    var similar by mutableStateOf<List<CollectionInfo>?>(null)
        private set
    var relatedError by mutableStateOf(false)
        private set
    var findingSimilar by mutableStateOf(false)
        private set
    var showSimilar by mutableStateOf(false)
    var similarIndex = 0
    var similarOffset = 0

    private var similarTask: Job? = null
    private var infoTask: Job? = null
    private var albumTask: Job? = null

    fun leave() {
        // Navigation runs before Compose disposes the old list. Detach the callback now
        // so a same-frame reopen sees the final position and parents never retain a View.
        captureSongs?.invoke()
        captureSongs = null
        singles.cancel()
        similarTask?.cancel()
        findingSimilar = false
        infoTask?.cancel()
        albumTask?.cancel()
        fetching = false
        if (albums.loading) albums = albums.copy(loading = false)
    }

    /** Supplemental recommendations never take an account listId. A successful empty page
     * is retained on back navigation, while a failed refresh preserves earlier cards.
     */
    fun recommend(scope: CoroutineScope, read: suspend (String) -> List<CollectionInfo>) {
        val id = sheet.item.id
        if (sheet.kind != Kind.PLAYLIST || !publicPlaylistId(id)) return
        similarTask?.cancel()
        relatedError = false
        findingSimilar = true
        similarTask = scope.launch {
            try {
                val cards = read(id)
                ensureActive()
                similar = cards.filter {
                    it.id != id && it.title.isNotBlank() && publicPlaylistId(it.id)
                }.distinctBy { it.id }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                relatedError = true
            } finally {
                if (isActive) findingSimilar = false
            }
        }
    }

    fun describe(scope: CoroutineScope, read: suspend () -> CatalogDetail) {
        infoTask?.cancel()
        fetching = true
        infoError = null
        infoTask = scope.launch {
            try {
                val detail = read()
                ensureActive()
                check(detail.id == sheet.item.id) { "资料与当前页面不匹配" }
                info = detail
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                infoError = (e as? IllegalStateException)?.message ?: "暂时无法获取简介"
            } finally {
                if (isActive) fetching = false
            }
        }
    }

    fun listAlbums(scope: CoroutineScope, append: Boolean, popular: Boolean, read: suspend (Int) -> Results) {
        if (sheet.kind != Kind.ARTIST) return
        if (append && (albums.loading || !albums.more || popular != hot)) return
        albumTask?.cancel()
        if (popular != hot) {
            albums = Results()
            albumIndex = 0
            albumOffset = 0
            hot = popular
        }
        val previous = albums
        retryAppend = append
        val base = if (append) previous else Results()
        albums = previous.copy(loading = true, error = null)
        albumTask = scope.launch {
            try {
                val data = read(base.page + 1)
                ensureActive()
                albums = base.plusPage(data, browse = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                albums = previous.copy(loading = false, error = (e as? IllegalStateException)?.message ?: "专辑列表读取失败")
            }
        }
    }
}

/** Split common collaboration credits. A slash inside an unspaced band name remains intact. */
internal fun artistCredits(raw: String): List<String> {
    val label = raw.trim()
    if (label.isEmpty()) return emptyList()
    val parts = label.split(Regex("""\s*(?:、|&|＆|,|，|;|；|／|(?<=\s)/(?=\s)|\b(?:feat|ft|and)\b\.?)\s*""",
        RegexOption.IGNORE_CASE)).map(String::trim).filter(String::isNotEmpty).distinct()
    return if (parts.size > 1) parts else listOf(label)
}

/** Never infer a singer from the first fuzzy hit or from an unrelated user ID. */
internal fun matchingArtists(name: String, cards: List<CollectionInfo>): List<CollectionInfo> {
    fun exact(text: String) = java.text.Normalizer.normalize(text.trim(), java.text.Normalizer.Form.NFKC)
        .lowercase().replace(Regex("\\s+"), " ")
    val target = exact(name)
    if (target.isBlank()) return emptyList()
    return cards.filter { safeId(it.id) && exact(it.title) == target }.distinctBy { it.id }
}
