package cn.flc.bk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.bk_core.CommentPage

internal enum class SongTab(val label: String) { COMMENTS("评论"), VERSIONS("其他版本") }

/** One dialog per visit, scoped to a single login. Tabs load only on demand and keep their
 * independent pages. Closing a dialog retires its callbacks even when the same track reopens.
 */
internal class SongPanel(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val resolve: suspend (String) -> Track,
    private val comments: suspend (CommentQuery) -> CommentPage,
    private val query: suspend (String, Int) -> Results
) {
    var session by mutableStateOf<Session?>(null)
        private set

    fun open(song: Track, tab: SongTab) {
        if (!current() || !song.canOpenCatalogue()) return
        val previous = session
        if (previous?.source == song) return previous.select(tab)
        close()
        val next = Session(song)
        session = next
        next.select(tab)
    }

    fun close() {
        val old = session ?: return
        session = null
        old.discussion.close()
        old.versions.close()
    }

    inner class Session(val source: Track) {
        val visible get() = session === this && current()
        var tab by mutableStateOf(SongTab.COMMENTS)
            private set
        val discussion = CommentBrowser(scope, { visible }, ::lookup, comments)
        val versions = SongVersions(scope, ::lookup) { id, page ->
            checkVisit()
            query(id, page).also { checkVisit() }
        }
        private val lookupGate = Mutex()
        private var confirmed: Track? = null

        private fun checkVisit() {
            if (!visible) throw CancellationException("Song detail closed")
        }

        /** Both APIs need the exact catalogue recording. Serialize just the missing-ID
         * lookup. A failed or conflicting response must never poison the next retry.
         */
        private suspend fun lookup(hash: String): Track = lookupGate.withLock {
            checkVisit()
            confirmed?.let { return@withLock it }
            val result = resolve(hash)
            currentCoroutineContext().ensureActive()
            checkVisit()
            check(source.matchesCatalogueDetail(result, hash)) { "无法确认对应的曲库版本" }
            confirmed = result
            result
        }

        fun select(next: SongTab) {
            if (!visible) return
            tab = next
            when (next) {
                SongTab.COMMENTS -> if (!discussion.visible) discussion.open(source)
                SongTab.VERSIONS -> if (versions.source == null) versions.open(source)
            }
        }

        fun back() {
            if (!visible) return
            if (tab == SongTab.COMMENTS && discussion.feed.thread != null) discussion.back()
            else close()
        }

        fun dismiss() {
            if (session === this) close()
        }
    }
}
