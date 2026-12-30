package cn.flc.bk.widget

import cn.flc.bk.player.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal class WidgetContent(
    val owner: Any, val track: Track, val playing: Boolean, val coverKey: String?, val revision: Int,
    val interrupted: Boolean = false
) {
    fun sameCover(other: WidgetContent?) = other != null && owner === other.owner &&
        track == other.track && coverKey == other.coverKey && revision == other.revision
}

/** Main-thread state shared by all installed copies. Losing the last copy releases only the
 * widget's picture and controls. The playback service and its other surfaces remain active.
 */
internal class WidgetDisplay<Image : Any>(
    private val scope: CoroutineScope,
    private val installed: () -> IntArray,
    private val current: () -> WidgetContent?,
    private val render: (IntArray, WidgetContent?, Image?, String?) -> Boolean,
    private val read: suspend (Track) -> Image?
) {
    private val controls = WidgetControls()
    private var source: WidgetContent? = null
    private var thumbnail: Image? = null
    private var pending: Job? = null

    fun accepts(id: String?): Boolean {
        val state = current() ?: return false
        return controls.accepts(id, state.owner, state.track, state.playing, state.interrupted)
    }

    /** The system may still include the IDs from the current deletion broadcast. */
    fun deleted(ids: IntArray) {
        if (installed().all { it in ids }) clear()
    }

    fun clear() {
        clearCover()
        controls.bind(null, null, false)
    }

    private fun clearCover() {
        pending?.cancel()
        pending = null
        source = null
        thumbnail = null
    }

    private fun show(ids: IntArray, state: WidgetContent, image: Image?): Boolean {
        val id = controls.bind(state.owner, state.track, state.playing, state.interrupted)
        return render(ids, state, image, id)
    }

    /** A legacy resize belongs to one copy. Reuse a matching picture only, without
     * starting another read or cancelling the one still needed by other copies.
     */
    fun resize(id: Int, draw: (WidgetContent?, Image?, String?) -> Unit) {
        val ids = installed()
        if (ids.isEmpty()) return clear()
        if (id !in ids) return
        val state = current()
        if (state == null) {
            clear()
            draw(null, null, null)
            return
        }
        val key = controls.bind(state.owner, state.track, state.playing, state.interrupted)
        draw(state, if (state.sameCover(source)) thumbnail else null, key)
    }

    /** Never start a read for an empty launcher. Recheck after suspension, including when a
     * provider finishes a cancelled read after the same song has been added to a new widget.
     */
    fun update() {
        val ids = installed()
        if (ids.isEmpty()) return clear()
        val state = current()
        if (state == null) {
            clear()
            render(ids, null, null, null)
            return
        }
        val previous = source
        val sameCover = state.sameCover(previous)
        val focusChanged = sameCover && previous?.interrupted != state.interrupted
        if (!sameCover) clearCover()
        source = state
        if (!show(ids, state, thumbnail)) return clear()
        // A focus interruption or return must not retry a missing online cover.
        if (focusChanged || state.coverKey == null || thumbnail != null || pending?.isActive == true) return
        pending = scope.launch {
            val result = read(state.track) ?: return@launch
            ensureActive()
            val next = current()
            val remaining = installed()
            if (next == null || !state.sameCover(next) || remaining.isEmpty() || !show(remaining, next, result)) {
                clear()
                return@launch
            }
            thumbnail = result
        }
    }
}
