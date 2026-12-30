package cn.flc.bk.player

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal enum class LyricEditor(val label: String) {
    TIMING("校准"), SETTINGS("歌词设置")
}

internal val LocalPlayerLyricTools = compositionLocalOf<PlayerLyricTools?> { null }

/** One full-screen player and playback turn. The pane owns its document, clock and draft.
 * Only a click from the single-pane cover can wait for the first verified document.
 */
internal class PlayerLyricTools(private val current: () -> Boolean) {
    class Pane(val busy: Boolean, val open: ((LyricEditor) -> Boolean)?)

    var pane by mutableStateOf<Pane?>(null)
        private set
    private var waiting: LyricEditor? = null

    /** A disappearing page must not detach its replacement during a layout transition. */
    fun attach(target: Pane): () -> Unit {
        pane = target
        val edit = waiting
        if (edit != null && target.open != null) {
            waiting = null
            if (!target.busy && current()) target.open(edit)
        }
        return { if (pane === target) pane = null }
    }

    fun cancel() { waiting = null }

    fun versions(target: Pane?, pick: () -> Unit) {
        if (pane !== target || target?.busy == true || !current()) return
        cancel()
        pick()
    }

    fun edit(mode: LyricEditor, target: Pane?, cover: Boolean, reveal: () -> Unit) {
        if (pane !== target || target?.busy == true || !current()) return
        if (cover) {
            waiting = mode
            reveal()
        } else target?.open?.invoke(mode)
    }
}
