package cn.flc.bk.lyrics

import android.content.Context
import android.util.Log
import cn.flc.bk.ActiveScope
import cn.flc.bk.Catalog
import cn.flc.bk.CreditQuery
import cn.flc.bk.Entry
import cn.flc.bk.Library
import cn.flc.bk.LyricCreditRow
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import cn.flc.bk.recordingId
import java.io.File
import kotlinx.coroutines.*

internal data class SavedLyric(val key: String, val song: Track, val count: Int, val automatic: Boolean)

internal data class SavedLyrics(val rows: List<SavedLyric>, val unreadable: Int) {
    fun filter(input: String): List<SavedLyric> {
        if (input.isBlank()) return rows
        val match = CreditQuery(input.trim())
        return rows.filter { match.matches(it.song) }
    }
}

/** Song metadata is a lookup hint, never a playable track. Retain no grant, artwork, audio URL
 * or playlist row ID. An existing local recording ID can itself include its document URI.
 */
internal fun Track.lyricCredit() = Track(recordingId, title, artist, album, artists = artists)

private val LyricBook.versionCount get() = versions.size + if (linked) 1 else 0

internal suspend fun Library.storeLyricCredit(owner: String, track: Track, book: LyricBook, repair: Boolean = false) {
    val shelf = "$owner:lyrics"
    if (book.versionCount == 0) {
        if (!repair) deleteEntry(shelf, track.recordingId)
        return
    }
    val credit = Entry(shelf, System.currentTimeMillis(), track.lyricCredit())
    if (repair) addMissingCredit(credit) else save(listOf(credit))
}

/** The book is already committed. A failed secondary lookup update cannot undo it or cause a
 * duplicate retry. Known recordings from existing shelves still resolve the same private file.
 */
internal suspend fun rememberLyricCredit(
    session: ActiveScope, track: Track, book: LyricBook, repair: Boolean = false
): Boolean {
    if (!session.isCurrentSession()) return false
    return try {
        Catalog.db.storeLyricCredit(session.owner, track, book, repair)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("LyricLibrary", "credit update: ${e.javaClass.simpleName}")
        false
    }
}

/** Resolve only keys derived from this account. Never use the display title for identity.
 * Read at most one book at a time and discard the payload before retaining a row.
 */
internal suspend fun discoverLyrics(
    directory: File, owner: String, linked: Set<String>, queue: List<Track>,
    page: suspend (Long) -> List<LyricCreditRow>
): SavedLyrics {
    val files = LyricStore.keys(directory)
    if (files.isEmpty() && linked.isEmpty()) return SavedLyrics(emptyList(), 0)
    val rows = mutableListOf<SavedLyric>()
    val visited = hashSetOf<String>()
    var unreadable = 0
    val job = currentCoroutineContext()
    fun inspect(track: Track) {
        job.ensureActive()
        if (!LyricTarget.fixed(track).valid(owner, null)) return
        val store = LyricStore(directory, owner, track.recordingId)
        val hasLink = linked.isNotEmpty() && lyricDigest(track.recordingId.toByteArray()) in linked
        if ((!hasLink && store.key !in files) || !visited.add(store.key)) return
        try {
            val book = store.read(hasLink)
            if (book.versionCount > 0) rows += SavedLyric(store.key, track.lyricCredit(),
                book.versionCount, book.selected == AUTOMATIC_LYRIC)
        } catch (_: LyricProblem) {
            unreadable++
        }
    }
    var before = Long.MAX_VALUE
    while (true) {
        job.ensureActive()
        val batch = page(before)
        if (batch.isEmpty()) break
        for (row in batch) {
            val c = row.credit
            inspect(Track(c.id, c.title, c.artist, c.album, artists = c.artists))
        }
        check(batch.last().cursor < before)
        before = batch.last().cursor
    }
    queue.forEach(::inspect)
    return SavedLyrics(rows, unreadable)
}

/** A delayed scan may publish only to its originating login instance. */
internal suspend fun readSavedLyrics(app: Context, session: ActiveScope, db: Library): SavedLyrics =
    withContext(Dispatchers.IO) {
        fun checkOwner() {
            if (!session.isCurrentSession()) throw CancellationException("Lyric owner changed")
            checkLyric(app.lyricPolicy().enabled) { LIBRARY_DISABLED }
        }
        checkOwner()
        val owner = session.owner
        val queue = if (Playback.restoredScope.value?.matches(owner, session.login) == true)
            Playback.state.value.queue else emptyList()
        discoverLyrics(app.noBackupFilesDir, owner, Catalog.linkedLyricDigests(owner), queue) { cursor ->
            checkOwner()
            db.lyricCredits(owner, cursor)
        }.also { checkOwner() }
    }
