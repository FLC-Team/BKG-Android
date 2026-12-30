package cn.flc.bk

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.flc.bk.player.Track
import java.io.FileNotFoundException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

// One serial inspection shares the same bounded provider pool as visible rows.
@OptIn(ExperimentalCoroutinesApi::class)
internal val localFileProbes = Dispatchers.IO.limitedParallelism(2)

internal enum class LocalFileIssue(val label: String, val hint: String) {
    PERMISSION("读取权限不足", "可重新授权扫描音乐，或逐个重新选择文件。"),
    UNAVAILABLE("暂时无法打开", "文件可能已移动，或存储设备暂未连接。"),
    EMPTY("空文件", "文件大小为零，请核对文件是否完整。"),
    UNKNOWN("无法确认", "来源未能提供有效信息，请稍后重试。")
}

/** Open read-only and inspect just the descriptor. Never read samples, request new grants
 * or start the decoder. Providers may still report an unknown length for a readable file.
 */
internal suspend fun Context.localFileLength(raw: String): Long? =
    contentResolver.withLocalAudioFile(Uri.parse(raw)) { it.length }

/** Do not render provider exceptions. They can contain a document URI or private path. */
internal suspend fun localFileIssue(raw: String, open: suspend (String) -> Long?): LocalFileIssue? {
    if (!localContentUri(raw)) return LocalFileIssue.UNKNOWN
    return try {
        when (open(raw)) {
            null -> LocalFileIssue.UNKNOWN
            0L -> LocalFileIssue.EMPTY
            else -> null
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SecurityException) {
        LocalFileIssue.PERMISSION
    } catch (_: FileNotFoundException) {
        LocalFileIssue.UNAVAILABLE
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        LocalFileIssue.UNKNOWN
    }
}

internal enum class FileCheckState { READY, RUNNING, COMPLETE, STOPPED, CHANGED, FAILED }

/** One run owns the immutable Room list visible at confirmation. Remember only row numbers
 * per issue and never attach results to a later list, including a same-URI regrant.
 */
internal class LocalFileCheck(val rows: List<Track>, val revision: Int) {
    val done = MutableStateFlow(0)
    var state by mutableStateOf(FileCheckState.READY)
        private set
    var issues: Map<LocalFileIssue, List<Int>> = emptyMap()
        private set
    private var task: Job? = null

    fun matches(latest: List<Track>, generation: Int) = revision == generation && rows == latest

    /** The last DB comparison catches changes not yet delivered by the Compose collection. */
    fun start(
        scope: CoroutineScope, current: () -> Boolean, latest: suspend () -> List<Track>,
        open: suspend (String) -> Long?
    ) {
        if (state != FileCheckState.READY || rows.isEmpty() || !scope.isActive) return
        state = FileCheckState.RUNNING
        task = scope.launch {
            try {
                val checked = withContext(localFileProbes) {
                    val groups = mutableMapOf<LocalFileIssue, MutableList<Int>>()
                    for ((index, row) in rows.withIndex()) {
                        ensureActive()
                        if (!current()) return@withContext null
                        val issue = if (row.localReference()) localFileIssue(checkNotNull(row.uri), open)
                            else LocalFileIssue.UNKNOWN
                        ensureActive()
                        if (!current()) return@withContext null
                        if (issue != null) groups.getOrPut(issue) { mutableListOf() }.add(index)
                        done.value = index + 1
                    }
                    if (current() && latest() == rows) groups else null
                }
                ensureActive()
                if (checked == null || !current()) state = FileCheckState.CHANGED
                else {
                    issues = checked
                    state = FileCheckState.COMPLETE
                }
            } catch (cancelled: CancellationException) {
                if (state == FileCheckState.RUNNING) state = FileCheckState.STOPPED
                throw cancelled
            } catch (_: Exception) {
                if (state == FileCheckState.RUNNING) state = FileCheckState.FAILED
            }
        }
    }

    /** Retire results before cancelling: a slow provider may finish after the user starts over. */
    fun stop(changed: Boolean = false) {
        state = if (changed) FileCheckState.CHANGED else FileCheckState.STOPPED
        issues = emptyMap()
        task?.cancel()
    }
}
