package cn.flc.bk

import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

/** Null means no successful read. A confirmed empty list is an ordinary value. */
internal data class LibraryRead<T : Any>(val value: T? = null, val issue: LibraryIssue? = null) {
    val loading get() = value == null && issue == null
    val available get() = value != null && issue == null
}

/** Every failure owns a single retry signal. An old button cannot restart a newer query. */
internal class LibraryIssue(
    val section: String, val retained: Boolean,
    private val signal: CompletableDeferred<Unit>? = null
) {
    val retrying get() = signal == null
    val message get() = when {
        retrying -> "正在重新读取$section…"
        retained -> "“$section”更新失败，仍显示上次读取的内容"
        else -> "“$section”读取失败，请检查存储空间后重试"
    }

    fun retry() { signal?.complete(Unit) }
}

/** Share a Room subscription only while visible. Failed opens and mid-stream reads wait for
 * explicit retry. Keep large lists only while observed, and the six home cards for this login.
 */
internal fun <T : Any> observeLibrary(
    scope: CoroutineScope,
    section: String,
    current: () -> Boolean,
    keepPreview: Boolean = false,
    report: (Exception) -> Unit = { Log.w("Library", "read $section: " + it.javaClass.simpleName) },
    query: () -> Flow<T>
): StateFlow<LibraryRead<T>> {
    var preview: T? = null
    val reads = flow {
        var last = preview
        if (last != null && current()) emit(LibraryRead(last))
        while (current()) {
            var retry: CompletableDeferred<Unit>? = null
            flow { emitAll(query()) }
                .map { rows -> LibraryRead(rows) }
                .catch { error ->
                    if (error is CancellationException || error !is Exception) throw error
                    if (!current()) return@catch
                    report(error)
                    val signal = CompletableDeferred<Unit>()
                    retry = signal
                    emit(LibraryRead(last, LibraryIssue(section, last != null, signal)))
                }.collect { next ->
                    if (!current()) throw CancellationException("Library session changed")
                    if (next.issue == null) {
                        last = next.value
                        if (keepPreview) preview = last
                    }
                    emit(next)
                }
            val signal = retry ?: break
            signal.await()
            if (!current()) break
            emit(LibraryRead(last, LibraryIssue(section, last != null)))
        }
    }
    val expiry = if (keepPreview) Long.MAX_VALUE else 0L
    return reads.stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = expiry), LibraryRead())
}

@Composable
internal fun LibraryReadNotice(issue: LibraryIssue, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically) {
        Text(issue.message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = if (issue.retrying) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
        if (!issue.retrying) TextButton(issue::retry) { Text("重试") }
    }
}
