package cn.flc.bk.lyrics

import android.util.Log
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.flc.bk.FilledTonalIconToggleButton
import cn.flc.bk.TextButton
import cn.flc.bk.RestoreResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class CaptionField(val key: String, val label: String, val short: String) {
    TRANSLATION("translation", "翻译", "译"),
    READING("reading", "音译", "音");

    fun present(rows: LyricRows) = if (this == TRANSLATION) rows.hasTranslation else rows.hasReading
    fun shown(settings: LyricSettings) = if (this == TRANSLATION) settings.translation else settings.reading
}

/** Only the edited flag is provisional. Keep rendering it until the confirmed view catches
 * up, without masking a later import or changing the source document or timing.
 */
internal data class CaptionEdit(
    val field: CaptionField,
    val show: Boolean,
    val result: RestoreResult? = null,
    val revision: Int = 0
) {
    val failed get() = result == RestoreResult.REVERTED || result == RestoreResult.INCOMPLETE
    fun confirmed(loaded: LoadedLyrics) = result == RestoreResult.SAVED && loaded.settingsRevision >= revision
    fun preview(settings: LyricSettings) = when (field) {
        CaptionField.TRANSLATION -> settings.copy(translation = show)
        CaptionField.READING -> settings.copy(reading = show)
    }
}

/** An accepted write owns its rollback. Waiting taps are local to this verified pane and
 * never resume on another track. Failure is an explicit retry of a value, not another flip.
 */
@Composable
internal fun CaptionControls(
    rows: LyricRows,
    settings: LyricSettings,
    draft: MutableState<CaptionEdit?>,
    enabled: Boolean,
    verified: () -> Boolean
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val window = LocalWindowInfo.current
    val ready = enabled && state == Lifecycle.State.RESUMED && window.isWindowFocused && verified()
    val allowed by rememberUpdatedState(ready)
    val latest by rememberUpdatedState(verified)
    val edit = draft.value
    if ((!rows.hasTranslation && !rows.hasReading) || (edit != null && !edit.field.present(rows))) return
    fun current() = scope.isActive && allowed && window.isWindowFocused &&
        lifecycle.currentState == Lifecycle.State.RESUMED && verified === latest && verified()
    fun submit(next: CaptionEdit) {
        if (draft.value !== edit || !current() || !next.field.present(rows)) return
        draft.value = next
        scope.launch {
            val response = try {
                saveCaption(context, next) { draft.value === next && current() }
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                Log.w("LyricSettings", "caption save failed: " + e.javaClass.simpleName)
                next.copy(result = RestoreResult.INCOMPLETE)
            }
            // If a recheck interrupted a queued retry, its original failed draft remains
            // available when this version returns. A first tap has no earlier draft.
            if (draft.value === next) draft.value = response ?: edit
        }
    }

    if (edit != null && edit.failed) {
        val problem = if (edit.result == RestoreResult.INCOMPLETE) "保存状态待确认" else "未保存"
        Text(edit.field.label + problem, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall)
        TextButton({ submit(CaptionEdit(edit.field, edit.show)) }, enabled = ready) { Text("重试") }
        TextButton({ if (draft.value === edit && current()) draft.value = null }, enabled = ready) { Text("取消") }
        return
    }
    for (field in CaptionField.entries) {
        if (!field.present(rows)) continue
        FilledTonalIconToggleButton(
            checked = field.shown(settings),
            enabled = ready && edit == null,
            onCheckedChange = { if (edit == null) submit(CaptionEdit(field, it)) },
            modifier = Modifier.size(48.dp).semantics { contentDescription = "显示" + field.label }
        ) { Text(field.short, Modifier.clearAndSetSemantics {}) }
    }
}
