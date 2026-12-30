package cn.flc.bk.player

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.flc.bk.PlayerPicture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One in-memory edit per player dialog. Only its opaque handle survives in saved instance state. */
internal class ControlEditor : ViewModel() {
    private var dialog: ControlDraft? = null

    fun open(id: String, picture: PlayerPicture, controls: ControlPreferences): ControlDraft {
        dialog?.let {
            if (it.id == id) return it
            it.dispose()
        }
        return ControlDraft(id, picture, controls, viewModelScope).also { dialog = it }
    }

    fun release(draft: ControlDraft) {
        draft.dispose()
        if (dialog === draft) dialog = null
    }
}

/** Keep the exact opening values for conflict detection. Selecting a document only decodes it.
 * No URI, grant or bitmap is persisted before the user confirms all display settings together.
 */
internal class ControlDraft(
    val id: String,
    val original: PlayerPicture,
    val initial: ControlPreferences,
    private val scope: CoroutineScope
) {
    var controls by mutableStateOf(initial)
        private set
    var picture by mutableStateOf(original)
        private set
    var preview by mutableStateOf<ImageBitmap?>(null)
        private set
    var backgroundTab by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)
        private set
    var reading by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var committing by mutableStateOf(false)
        private set
    var saved by mutableStateOf(false)
        private set
    private var picking by mutableStateOf(false)
    private var closed = false
    private var job: Job? = null
    val enabled get() = !closed && !picking && !reading && !saving && !saved

    fun change(next: ControlPreferences) {
        if (!enabled) return
        controls = next
        notice = null
    }

    fun chooseIndependent(use: Boolean) {
        if (!enabled || picture.damaged || use && picture.document == null) return
        picture = picture.copy(independent = use)
        notice = null
    }

    fun remove() {
        if (!enabled) return
        picture = PlayerPicture()
        preview = null
        notice = null
    }

    fun pick(launch: () -> Unit) {
        if (!enabled) return
        picking = true
        notice = null
        try {
            launch()
        } catch (_: RuntimeException) {
            picking = false
            notice = "无法打开系统文件选择器，请重试。"
        }
    }

    /** Ignore results delivered to a recreated process or to a dialog that already closed. */
    fun selected(uri: Uri?, decode: suspend (Uri) -> ImageBitmap) {
        if (!picking || closed) return
        picking = false
        if (uri == null) return
        reading = true
        job = scope.launch {
            try {
                val image = withContext(Dispatchers.IO) { decode(uri) }
                ensureActive()
                if (closed) return@launch
                picture = PlayerPicture(uri.toString(), independent = true)
                preview = image
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = "无法读取图片。请选择有读取权限的本机图片。"
            } finally {
                reading = false
            }
        }
    }

    /** Verification may be cancelled. The storage layer signals on Main immediately before
     * taking responsibility for the write, including any rollback and permission cleanup.
     */
    fun save(commit: suspend (PlayerPicture, ControlPreferences, Boolean, () -> Unit) -> Boolean) {
        if (!enabled) return
        saving = true
        notice = null
        val target = picture
        val settings = controls
        val reselected = preview != null
        job = scope.launch {
            try {
                saved = commit(target, settings, reselected) {
                    ensureActive()
                    if (closed) throw CancellationException("Editor dismissed")
                    committing = true
                }
                if (!saved) notice = "未能保存。请检查图片权限和可用空间。若设置已变更，请重新打开。"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notice = "保存失败，请检查图片权限和可用空间后重试。"
            } finally {
                committing = false
                saving = false
            }
        }
    }

    /** Cancel now, not after the next composition. A queued callback may already be on Main. */
    fun cancel(): Boolean {
        if (closed || committing || saved) return false
        dispose()
        return true
    }

    fun dispose() {
        closed = true
        if (!committing) job?.cancel()
        preview = null
    }
}
