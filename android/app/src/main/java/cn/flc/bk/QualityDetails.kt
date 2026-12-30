package cn.flc.bk

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.flc.bk.player.Track
import cn.flc.bk.player.qualityOptions
import java.util.Locale
import kotlinx.coroutines.*
import uniffi.bk_core.QualityInfo
import uniffi.bk_core.QualityState

/** Match the desktop's binary size scale and single decimal, retaining exact sub-KiB sizes. */
internal fun qualitySize(bytes: Long): String? {
    if (bytes <= 0) return null
    if (bytes < 1024) return String.format(Locale.ROOT, "%,d B", bytes)
    val (scale, unit) = when {
        bytes < 1_048_576 -> 1024.0 to "KiB"
        bytes < 1_073_741_824 -> 1_048_576.0 to "MiB"
        else -> 1_073_741_824.0 to "GiB"
    }
    return String.format(Locale.ROOT, "%,.1f %s", bytes / scale, unit)
}

private val audioFormats = setOf("mp3", "flac", "wav", "ape", "alac", "aac", "m4a", "ogg", "opus", "wma")

internal data class QualityLine(val state: QualityState, val caption: String, val size: String?, val format: String?) {
    val short get() = listOfNotNull(caption, size).joinToString(" · ")
    val full get() = listOfNotNull(caption, size, format).joinToString(" · ")
}

/** This is resource metadata, independent of user membership, playback grants and the decoder.
 * Never render an arbitrary upstream field or turn a nonzero privilege into a specific VIP tier.
 */
internal fun qualityLine(row: QualityInfo): QualityLine {
    val blocked = row.status == 0 || row.failProcess > 0
    val paid = row.privilege > 0
    val state = if (row.state == QualityState.OFFERED && (row.status != 1 || row.privilege != 0 || blocked))
        QualityState.UNKNOWN else row.state
    val caption = when (state) {
        QualityState.MISSING -> return QualityLine(state, "曲库未提供", null, null)
        QualityState.UNKNOWN -> "状态待确认"
        QualityState.OFFERED -> "曲库已提供"
        QualityState.RESTRICTED -> when {
            blocked && paid -> "暂不可用 · 需权益"
            blocked -> "暂不可用"
            paid -> "需额外权益"
            else -> "存在限制"
        }
    }
    val format = row.format.takeIf { it in audioFormats }?.uppercase(Locale.ROOT)
    val rate = row.bitrate.takeIf { it in 1..99_999 }?.let { String.format(Locale.ROOT, "%,d kbps", it) }
    val description = listOfNotNull(format, rate).joinToString(" · ").ifEmpty { null }
    return QualityLine(state, caption, qualitySize(row.sizeBytes), description)
}

internal sealed interface QualityResult {
    data object Loading : QualityResult
    data object Failed : QualityResult
    data class Ready(val rows: Map<String, QualityLine>) : QualityResult
}

/** Each open surface has its own lease. Closing one surface never cancels another's request. */
internal class QualityHandle(
    private val read: () -> QualityResult?,
    private val refresh: () -> Unit,
    private val release: () -> Unit
) : AutoCloseable {
    private var closed = false
    val result get() = if (closed) null else read()
    fun retry() { if (result == QualityResult.Failed) refresh() }
    override fun close() {
        if (closed) return
        closed = true
        release()
    }
}

/** Main-thread owner in a single BrowseModel. Only visible consumers start a request;
 * the last close cancels it. Successful display lines are briefly reusable in this login.
 */
internal class QualityDetails(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val fetch: suspend (Track) -> List<QualityInfo>
) {
    private class Entry {
        var observers = 0
        var job: Job? = null
        var state by mutableStateOf<QualityResult>(QualityResult.Loading)
    }
    private data class Cached(val time: Long, val result: QualityResult.Ready)
    private val open = mutableMapOf<String, Entry>()
    private val recent = LinkedHashMap<String, Cached>(16, 0.75f, true)

    /** Keyed by the canonical recording, never by title, entry number or a list index. */
    fun observe(track: Track): QualityHandle? {
        if (!scope.isActive || !current()) return null
        val request = track.catalogueRequest() ?: return null
        val id = request.id
        val entry = open.getOrPut(id) { Entry() }
        fun live() = open[id] === entry && current() && scope.isActive
        fun load() {
            if (!live() || entry.job?.isActive == true) return
            entry.state = QualityResult.Loading
            entry.job = scope.launch {
                if (!live()) return@launch
                try {
                    val items = fetch(request)
                    ensureActive()
                    if (!live()) return@launch
                    check(items.size == qualityOptions.size)
                    val rows = items.associate { it.quality to qualityLine(it) }
                    check(rows.keys == qualityOptions.keys)
                    val ready = QualityResult.Ready(rows)
                    recent[id] = Cached(now(), ready)
                    if (recent.size > 12) recent.remove(recent.keys.first())
                    entry.state = ready
                } catch (e: CancellationException) {
                    if (isActive && live()) entry.state = QualityResult.Failed
                    throw e
                } catch (_: Exception) {
                    ensureActive()
                    // Failure is optional and retryable. Never show a provider's exception text.
                    if (live()) entry.state = QualityResult.Failed
                }
            }
        }
        if (entry.observers++ == 0) {
            val saved = recent[id]?.takeIf { now() - it.time in 0L until 60_000L }
            if (saved == null) {
                recent.remove(id)
                load()
            } else entry.state = saved.result
        }
        return QualityHandle({ if (live()) entry.state else null }, ::load) {
            if (--entry.observers == 0) {
                open.remove(id)
                entry.job?.cancel()
            }
        }
    }
}
