package cn.flc.bk.lyrics

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.flc.bk.player.Track
import cn.flc.bk.recordingId
import kotlinx.coroutines.Job

internal class LyricDraft(val base: String, val originalLabel: String) {
    var label by mutableStateOf(originalLabel)
    var text by mutableStateOf(base)
    val changed get() = base != text || originalLabel != label
}

/** Only the current browser owns drafts. Use identity for login, recording ID for playlist occurrences. */
internal class LyricDrafts(private val login: Any, private val lifetime: Job) {
    private val pending = mutableMapOf<String, LyricDraft>()

    init {
        lifetime.invokeOnCompletion { synchronized(pending) { pending.clear() } }
    }

    fun keep(active: Any?, track: Track, draft: LyricDraft): Boolean = synchronized(pending) {
        if (!lifetime.isActive || login !== active || !draft.changed) return@synchronized false
        pending[track.recordingId] = draft
        true
    }

    /** Move a draft to the editor only after the new dialog has loaded the current book successfully. */
    fun resume(active: Any?, track: Track): LyricDraft? = synchronized(pending) {
        if (!lifetime.isActive || login !== active) return@synchronized null
        pending.remove(track.recordingId)
    }
}
