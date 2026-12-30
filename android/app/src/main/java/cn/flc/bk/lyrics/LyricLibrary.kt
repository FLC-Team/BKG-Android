package cn.flc.bk.lyrics

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import cn.flc.bk.ActiveScope
import cn.flc.bk.Catalog
import cn.flc.bk.importLock
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import cn.flc.bk.recordingId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Validate the login instance as well as the storage owner. Re-login invalidates an open picker. */
internal class LyricLibrary(
    private val app: Context,
    private val session: ActiveScope,
    val target: LyricTarget,
    private val visit: () -> LyricTarget? = { target }
) {
    /** Catalog's automatic selection reader always belongs to the current recording. */
    constructor(app: Context, session: ActiveScope, track: Track) :
        this(app, session, LyricTarget.playing(track))

    private companion object { val writes = Mutex() }
    val track get() = target.track
    private val store by lazy { LyricStore(app.noBackupFilesDir, session.owner, track.recordingId) }
    private fun linked() = Catalog.linkedLyric(session.owner, track)

    fun sameLogin() = session.isCurrentSession()

    fun current() = target.active(session.owner, Playback.state.value.current, visit(), sameLogin())

    private fun checkTarget() {
        if (!current()) throw CancellationException("Lyric target changed")
    }

    suspend fun read(): LyricBook = withContext(Dispatchers.IO) {
        checkTarget()
        checkLyric(app.lyricPolicy().enabled) { LIBRARY_DISABLED }
        store.read(linked() != null).also { checkTarget() }
    }

    var creditMissing = false
        private set

    /** Only an explicit editor visit repairs a missing directory entry. Serialize the read
     * and repair with edits so another window cannot remove the last version in between.
     */
    suspend fun readForEditor(): LyricBook = withContext(Dispatchers.IO) {
        writes.withLock {
            val book = read()
            creditMissing = !rememberLyricCredit(session, track, book, repair = true)
            checkTarget()
            book
        }
    }

    /** Serve the last verified version first. The shared reader owns at most one update;
     * cancellation, an edit or a changed policy invalidates publication. */
    suspend fun online(
        book: LyricBook?, policy: LyricPolicy, fetch: suspend () -> uniffi.bk_core.Lyrics
    ): LyricInput {
        checkTarget()
        val saved = book?.latestOnline
        val fresh = if (saved == null) fetch() else null
        val text = saved?.text() ?: checkNotNull(fresh).lrc
        val key = saved?.offsetVersion ?: checkNotNull(fresh).id
        if (book == null || !policy.enabled || (saved == null && !policy.autoSave) ||
            (saved != null && !policy.autoUpdate)) return LyricInput(key, text, online = true)
        return LyricInput(key, text, online = true, refresh = refresh@{
            checkTarget()
            if (app.lyricPolicy() != policy) return@refresh null
            val value = fresh ?: fetch()
            currentCoroutineContext().ensureActive()
            checkTarget()
            val next = book.online(value.id, value.lrc, value.exactMatch, policy)
            if (next === book) return@refresh null
            val updated = importLock.withLock { commit(book, next, policy) }
            val item = checkNotNull(updated.latestOnline)
            if (key == item.offsetVersion) null else LyricInput(item.offsetVersion, item.text(), online = true)
        })
    }

    suspend fun source(book: LyricBook, id: String): LyricInput = withContext(Dispatchers.IO) {
        checkTarget()
        checkLyric(app.lyricPolicy().enabled) { LIBRARY_DISABLED }
        val value = if (id == LINKED_LYRIC && book.linked) {
            val uri = linked() ?: throw LyricProblem("原歌词关联已失效，请重新导入")
            val (key, text) = Catalog.readLyricDocument(Uri.parse(uri))
            LyricInput(key, text)
        } else {
            val item = book.version(id) ?: throw LyricProblem("未找到此歌词版本")
            // Only a committed private version is immutable until the library publishes a revision.
            LyricInput(item.offsetVersion, item.text(), privateCopy = true)
        }
        checkTarget()
        value
    }

    private fun displayName(uri: Uri, fallback: String): String = try {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: fallback
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        // A document provider can allow a read without supplying a display name.
        fallback
    }

    suspend fun prepareImport(book: LyricBook, files: List<Uri>): LyricBook = withContext(Dispatchers.IO) {
        book.prepareCopies(files, ::checkTarget, { Catalog.readLyricDocument(it).second }, ::displayName)
    }

    suspend fun commitImport(book: LyricBook, next: LyricBook): LyricBook =
        withContext(Dispatchers.IO) { commit(book, next) }

    suspend fun edit(book: LyricBook, label: String, base: String, text: String): LyricBook =
        withContext(Dispatchers.IO) {
            checkTarget()
            val (content, reset) = editedLyric(base, text)
            commit(book, book.add(label, content, editing = true, reset = reset))
        }

    /** Read only the selected source. Bind the same recording as the player, leaving the
     * offset and the style to one consistent preference read when the preview is shown.
     */
    suspend fun preview(book: LyricBook, id: String): LyricVersionPreview = withContext(Dispatchers.IO) {
        val input = source(book, id)
        val scopedId = "${session.owner}:${track.recordingId}"
        LyricVersionPreview.saved(book, id, input, scopedId = scopedId).also { checkTarget() }
    }

    /** The optional provider read finishes before entering the serialized local commit. */
    suspend fun use(book: LyricBook, preview: LyricVersionPreview, linkedVersion: String?): LyricBook =
        withContext(Dispatchers.IO) {
            checkTarget()
            commit(book, book.select(preview.confirm(book, linkedVersion)))
        }

    suspend fun automatic(book: LyricBook): LyricBook =
        withContext(Dispatchers.IO) { commit(book, book.select(AUTOMATIC_LYRIC)) }

    suspend fun remove(book: LyricBook, id: String): LyricBook =
        withContext(Dispatchers.IO) { commit(book, book.remove(id)) }

    /** Publication is the commit point. Do not let a late picker overwrite a newer selection. */
    private suspend fun commit(
        before: LyricBook, after: LyricBook, expected: LyricPolicy? = null
    ): LyricBook = writes.withLock {
        val context = currentCoroutineContext()
        fun verify() {
            context.ensureActive()
            checkTarget()
            val policy = app.lyricPolicy()
            checkLyric(policy.enabled) { LIBRARY_DISABLED }
            if (expected != null && policy != expected) throw CancellationException("Lyric policy changed")
        }
        verify()
        val latest = store.read(linked() != null)
        val resolved = latest.resolveWrite(before, after)
        if (before == after) return@withLock before
        val result = store.write(resolved, ::verify)
        // The file has already been published. Closing the editor can no longer undo it.
        withContext(NonCancellable) {
            if (before.linked && !result.linked) Catalog.unlinkLyric(session.owner, track)
            // The active shared reader publishes an automatic update directly. Invalidating
            // it would cancel its own work and start a second request.
            if (expected == null) withContext(Dispatchers.Main.immediate) {
                forgetLyricSource(session, track)
                if (sameLogin() && target.matches(Playback.state.value.current)) {
                    Catalog.localLyricsChanged(session.owner)
                }
            }
            creditMissing = !rememberLyricCredit(session, track, result)
        }
        result
    }
}

/** Validate every file before publishing any of them. Both provider calls may ignore
 * cancellation, so verify the visit before making the next call or parsing a late result.
 */
internal suspend fun <T> LyricBook.prepareCopies(
    files: List<T>, checkTarget: () -> Unit, read: (T) -> String, name: (T, String) -> String
): LyricBook {
    checkLyric(files.size in 1..MAX_LYRIC_VERSIONS) { "一次可导入 1 至 100 个文件" }
    val context = currentCoroutineContext()
    fun verify() {
        context.ensureActive()
        checkTarget()
    }
    var next = this
    var first: String? = null
    for ((index, file) in files.distinct().withIndex()) {
        verify()
        val text = read(file)
        verify()
        val label = name(file, "导入文本 ${index + 1}")
        verify()
        next = next.add(label, text)
        if (first == null) first = next.selected
    }
    return next.select(checkNotNull(first))
}
