package cn.flc.bk.lyrics

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.ActionSheet
import cn.flc.bk.MenuAction
import cn.flc.bk.MenuGrid
import cn.flc.bk.MenuIcons
import cn.flc.bk.SettingsIcons
import cn.flc.bk.player.Playback

internal enum class LyricCopyAction(val label: String) {
    LINE("复制本句"), ALL("复制全部歌词"), TRANSLATED("复制本句及翻译")
}

// Leave headroom for Android's clipboard transaction, including UTF-16 and metadata.
internal const val LYRIC_CLIP_LIMIT = 65_536

/** Use only display text. Stop before expanding long repeated lyrics into a large IPC
 * payload. Empty timing marks, readings and interval placeholders are not lyrics.
 */
internal fun LyricTimeline.clipText(source: Int, action: LyricCopyAction): String? {
    val line = lines.getOrNull(source) ?: return null
    if (line.text.length > LYRIC_CLIP_LIMIT || line.text.isBlank()) return null
    return when (action) {
        LyricCopyAction.LINE -> line.text
        LyricCopyAction.TRANSLATED -> {
            if (line.translation.length >= LYRIC_CLIP_LIMIT - line.text.length ||
                line.translation.isBlank()) return null
            line.text + "\n" + line.translation
        }
        LyricCopyAction.ALL -> {
            val text = StringBuilder()
            for (row in 0 until rows.size) {
                val next = lines[rows.sourceAt(row, null)].text
                if (next.length > LYRIC_CLIP_LIMIT) return null
                if (next.isBlank()) continue
                if (text.isNotEmpty()) text.append('\n')
                if (next.length > LYRIC_CLIP_LIMIT - text.length) return null
                text.append(next)
            }
            text.toString()
        }
    }
}

internal enum class ClipResult { COPIED, STALE, TOO_LONG, FAILED }

/** A menu invocation has its own identity even when the user opens the same row twice.
 * Closing the view releases the document and validator held by any late click.
 */
internal class LyricCopy(
    private var timeline: LyricTimeline?,
    private var valid: ((Int) -> Boolean)?
) {
    class Request(val source: Int, val translation: Boolean)
    var menu by mutableStateOf<Request?>(null)
        private set

    fun open(source: Int): Boolean {
        if (menu != null || valid?.invoke(source) != true) return false
        val line = timeline?.lines?.getOrNull(source) ?: return false
        if (line.text.isBlank()) return false
        menu = Request(source, line.translation.isNotBlank())
        return true
    }

    fun close(request: Request) {
        if (menu === request) menu = null
    }

    fun dispose() {
        timeline = null
        valid = null
        menu = null
    }

    /** The clipboard is write-only and touched once, on the user's actual menu choice. */
    fun copy(request: Request, action: LyricCopyAction, write: (String) -> Unit): ClipResult {
        if (menu !== request) return ClipResult.STALE
        close(request)
        if (valid?.invoke(request.source) != true ||
            action == LyricCopyAction.TRANSLATED && !request.translation) return ClipResult.STALE
        val text = timeline?.clipText(request.source, action) ?: return ClipResult.TOO_LONG
        return try {
            write(text)
            ClipResult.COPIED
        } catch (_: RuntimeException) {
            // Do not log a platform clipboard exception that may include the copied data.
            ClipResult.FAILED
        }
    }
}

/** Both the observer guard and the current player turn must survive an open popup.
 * The popup itself has focus, so only initial activation requires the host's focus.
 */
@Composable
internal fun rememberLyricCopy(
    loaded: LoadedLyrics, owner: Any, state: LazyListState, enabled: Boolean,
    verified: () -> Boolean
): LyricCopy? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase by lifecycle.currentStateAsState()
    if (!enabled || phase != Lifecycle.State.RESUMED || loaded.timeline.rows.size == 0) return null
    val valid by rememberUpdatedState(verified)
    val turn = remember(owner) { Playback.state.value.playbackTurn }
    val copy = remember(loaded.offsetKey, loaded.timeline.rows, loaded.settingsRevision, owner, lifecycle, state) {
        LyricCopy(loaded.timeline) { source ->
            val info = state.layoutInfo
            lifecycle.currentState == Lifecycle.State.RESUMED && turn == Playback.state.value.playbackTurn &&
                (loaded.display == null || loaded.settingsRevision == LyricSettingsRevision.value) && valid() &&
                info.visibleItemsInfo.any { it.key == source && it.offset < info.viewportEndOffset &&
                    it.offset + it.size > info.viewportStartOffset }
        }
    }
    DisposableEffect(copy) { onDispose { copy.dispose() } }
    return copy
}

internal val LocalLyricClipboard = compositionLocalOf<((String) -> Unit)?> { null }

private fun Context.writeLyrics(text: String) {
    val data = ClipData.newPlainText("歌词", text)
    if (Build.VERSION.SDK_INT >= 33) data.description.extras = PersistableBundle().apply {
        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
    }
    checkNotNull(getSystemService(ClipboardManager::class.java)).setPrimaryClip(data)
}

@Composable
internal fun LyricCopyMenu(copy: LyricCopy, request: LyricCopy.Request) {
    val context = LocalContext.current.applicationContext
    val clipboard = LocalLyricClipboard.current ?: context::writeLyrics
    DisposableEffect(request) { onDispose { copy.close(request) } }
    ActionSheet("复制歌词", { copy.close(request) }) {
        MenuGrid(LyricCopyAction.entries.mapNotNull { action ->
            val icon = when (action) {
                LyricCopyAction.LINE -> MenuIcons.copy
                LyricCopyAction.ALL -> SettingsIcons.lyrics
                LyricCopyAction.TRANSLATED -> if (request.translation) MenuIcons.translate else return@mapNotNull null
            }
            MenuAction(action.label, icon) {
                val message = when (copy.copy(request, action, clipboard)) {
                    ClipResult.COPIED -> if (Build.VERSION.SDK_INT < 33) "歌词已复制" else null
                    ClipResult.TOO_LONG -> "内容过长，未复制"
                    ClipResult.FAILED -> "剪贴板不可用，请重试"
                    ClipResult.STALE -> null
                }
                if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        })
    }
}
