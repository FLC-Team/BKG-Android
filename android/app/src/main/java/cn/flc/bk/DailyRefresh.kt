package cn.flc.bk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import uniffi.bk_core.ApiException

/** A civil day is not always 24 hours. Recompute after a clock or time-zone change. */
internal fun untilNextDay(now: ZonedDateTime): Long = Duration.between(
    now, now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
).toMillis().coerceAtLeast(1)

/** Share one account's in-flight daily read between the visible home card and detail.
 * Only opening the detail persists tracks. A preview must never evict a saved list.
 */
internal class DailyFeed(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val now: () -> LocalDate = { LocalDate.now() },
    private val read: suspend () -> Results
) {
    var date by mutableStateOf(now())
        private set
    var data by mutableStateOf(Results())
        private set
    private var task: Deferred<Result<Results>>? = null

    fun changeDay(): Boolean {
        val next = now()
        if (date == next) return false
        task?.cancel()
        task = null
        data = Results()
        date = next
        return true
    }

    /** Revalidate on the Room transaction thread too. Queries are keyed by the day requested,
     * never by the time a response happens to arrive.
     */
    fun accepts(id: String) = current() && !isArchivedDay(Kind.DAILY, id, now())

    fun retryOnNextVisit() {
        if (data.error != null && task?.isCompleted == true) task = null
    }

    fun load(refresh: Boolean = false): Deferred<Result<Results>> {
        val expected = date.toString()
        val previous = data
        task?.let { if (it.isActive || !refresh) return it }
        data = previous.copy(loading = true, error = null)
        return scope.async {
            try {
                check(accepts(expected)) { "日期已变化，请重新打开今日推荐" }
                val result = read()
                ensureActive()
                if (!current()) throw CancellationException("Account changed")
                check(accepts(expected)) { "日期已变化，请重新打开今日推荐" }
                check(result.count == result.total) { "今日推荐不完整，请重试" }
                data = result
                Result.success(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (current()) data = previous.copy(error = (e as? IllegalStateException)?.message ?: "日推暂时不可用")
                Result.failure(e)
            }
        }.also { task = it }
    }
}

internal enum class VisibleRead {
    CHARTS, DAILY, CURATED, ISSUES, TRACKS, DESCRIPTION, SIMILAR, SINGLES, DISCOVERY, DISCOVERY_TAGS
}

private class OfflineRead : IllegalStateException("当前离线，请联网后重试")

/** Main-thread ledger of interrupted reads. No mutation, credential or request arguments are
 * stored here. A late network error can arrive after validation, so remember the starting edge.
 */
internal class ReconnectReads(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val retry: (VisibleRead) -> Unit
) {
    /** A hidden detail may keep its own failed read across a visit to another artist.
     * The token has no user data or callable and is valid only for this login's ledger.
     */
    class Interrupted internal constructor(
        internal val owner: Any, internal val generation: Long, internal var pendingOnStart: Boolean
    )
    private val owner = Any()
    private val interrupted = mutableMapOf<VisibleRead, Interrupted>()
    private var generation = 0L
    private var active = false
    var offline by mutableStateOf(false)
        private set

    fun stop() { active = false }

    fun observe(online: Boolean) {
        if (!current()) return
        val restored = online && offline
        val waking = !active && online
        offline = !online
        active = true
        if (restored) generation++
        if (restored || waking) {
            interrupted.toList().forEach { (key, token) ->
                if (restored || token.pendingOnStart) resume(key, token)
            }
        }
    }

    fun forget(key: VisibleRead) { interrupted.remove(key) }

    fun ready(token: Interrupted?) = token != null && token.owner === owner && active && !offline &&
        (token.pendingOnStart || token.generation != generation) && current()

    private fun resume(key: VisibleRead, token: Interrupted) {
        // A stop between onCapabilitiesChanged and the queued dispatch must not lose the edge.
        token.pendingOnStart = true
        scope.launch {
            // Let an in-flight reader publish its error and release its busy flag first.
            yield()
            if (current() && active && !offline && interrupted[key] === token) {
                forget(key)
                retry(key)
            }
        }
    }

    suspend fun <T> read(
        key: VisibleRead, onInterrupted: ((Interrupted) -> Unit)? = null, operation: suspend () -> T
    ): T {
        if (!current()) throw CancellationException("Account changed")
        forget(key)
        val before = generation
        try {
            if (active && offline) throw OfflineRead()
            return operation()
        } catch (e: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            if (current() && (e is OfflineRead || e.cause is ApiException.Network || e.cause is ApiException.Timeout)) {
                val token = Interrupted(owner, before, !active)
                interrupted[key] = token
                onInterrupted?.invoke(token)
                if (before != generation) resume(key, token)
            }
            throw e
        }
    }
}
