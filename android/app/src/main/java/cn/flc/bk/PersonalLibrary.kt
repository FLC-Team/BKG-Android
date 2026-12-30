package cn.flc.bk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.flc.bk.player.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** The recommendation endpoint takes up to ten numeric catalogue IDs from confirmed favorites. */
internal fun recommendationIds(songs: List<Track>) = songs.asSequence().take(10)
    .filter { it.uri == null && !it.isCloud }
    .mapNotNull { it.audioId.takeIf { id -> id.all { c -> c in '0'..'9' } }?.toLongOrNull() }
    .filter { it in 1..9_007_199_254_740_991L }.distinct().map { it.toString() }.toList()

/** Identity changes on every successful page, even if the server returned the exact same
 * objects. An append shares the first page's identity so its selected occurrences survive.
 */
internal class PersonalWindow<T>(
    val rows: List<T> = emptyList(), val page: Int = 0, val firstPage: Any = Any()
)

/** Opaque continuation tokens are scoped to this ViewModel. Refreshes retain the last complete
 * page set on error. Identical recordings at different times are separate play events.
 */
internal class PersonalPages<T>(
    private val scope: CoroutineScope,
    private val read: suspend (String) -> Pair<List<T>, String>
) {
    var window by mutableStateOf(PersonalWindow<T>())
        private set
    val rows get() = window.rows
    val loaded get() = window.page > 0
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var cursor by mutableStateOf("")
    private var retryAppend = false
    private var generation = 0L
    private var task: kotlinx.coroutines.Job? = null
    private val visited = mutableSetOf<String>()
    val more get() = cursor.isNotEmpty()

    /** A changed follow list invalidates its continuation, including a page already in flight. */
    fun invalidate() {
        generation++
        task?.cancel()
        window = PersonalWindow()
        cursor = ""
        visited.clear()
        retryAppend = false
        error = null
        loading = false
    }

    fun retry() = load(retryAppend)
    fun load(append: Boolean = false) {
        if (loading || append && !more) return
        val after = if (append) cursor else ""
        loading = true
        retryAppend = append
        error = null
        val request = ++generation
        task = scope.launch {
            try {
                val (batch, next) = read(after)
                ensureActive()
                check(next.isEmpty() || batch.isNotEmpty() && next != after && (!append || next !in visited)) {
                    "云端翻页未前进，请刷新"
                }
                val all = if (append) rows + batch else batch
                check(all.size <= 100000) { "列表过长，请刷新" }
                if (!append) visited.clear()
                visited.add(after)
                window = if (append) PersonalWindow(all, window.page + 1, window.firstPage)
                    else PersonalWindow(all, 1)
                cursor = next
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (request == generation) error = (e as? IllegalStateException)?.message ?: "读取失败，请稍后重试"
            } finally {
                if (request == generation) loading = false
            }
        }
    }
}
