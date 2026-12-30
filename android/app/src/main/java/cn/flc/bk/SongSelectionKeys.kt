package cn.flc.bk

import android.view.KeyEvent
import android.view.ViewTreeObserver
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Exactly one row can own Space. A button or text field inside the list retains its own keys. */
internal class SongSelectionKeys(private val afterHold: (() -> Unit) -> Job) {
    private var target: State<() -> Unit>? = null
    private var device: Int? = null
    private var code: Int? = null
    private var timer: Job? = null

    fun focused(row: State<() -> Unit>, focused: Boolean) {
        if (focused) {
            if (target !== row) cancel()
            target = row
        } else if (target === row) {
            target = null
            cancel()
        }
    }

    fun cancel() {
        timer?.cancel()
        timer = null
        device = null
        code = null
    }

    /** Starting selection requires a deliberate hold. Once selecting, a tap toggles on release.
     * Never apply a release to a new row or let auto-repeat undo the original hold.
     */
    fun handle(
        key: Int, action: Int, source: Int, repeat: Int, modified: Boolean, cancelled: Boolean,
        selecting: Boolean, clear: () -> Unit
    ): Boolean {
        val paired = key == code && source == device
        if (modified || cancelled) {
            cancel()
            return paired
        }
        if (action == KeyEvent.ACTION_UP) {
            if (!paired) return false
            cancel()
            if (key == KeyEvent.KEYCODE_ESCAPE) clear()
            else if (selecting) target?.value?.invoke()
            return true
        }
        if (action != KeyEvent.ACTION_DOWN) return false
        if (repeat > 0) return paired
        cancel()
        when (key) {
            KeyEvent.KEYCODE_SPACE -> {
                val toggle = target?.value ?: return false
                if (!selecting) timer = afterHold {
                    cancel()
                    toggle()
                }
            }
            KeyEvent.KEYCODE_ESCAPE -> if (!selecting) return false
            else -> return false
        }
        device = source
        code = key
        return true
    }
}

internal val LocalSongSelectionKeys = staticCompositionLocalOf<SongSelectionKeys?> { null }

@Composable
internal fun Modifier.songSelectionTarget(toggle: (() -> Unit)?): Modifier {
    val keys = LocalSongSelectionKeys.current ?: return this
    if (toggle == null) return this
    val row = rememberUpdatedState(toggle)
    DisposableEffect(keys, row) { onDispose { keys.focused(row, false) } }
    return onFocusChanged { keys.focused(row, it.isFocused) }
}

/** One timer and cancellation boundary per pane, independent of the number of visible rows. */
@Composable
internal fun rememberSongSelectionKeys(selection: SongSelection): SongSelectionKeys {
    val scope = rememberCoroutineScope()
    val keys = remember(scope) { SongSelectionKeys { hold -> scope.launch { delay(500); hold() } } }
    val view = LocalView.current
    val active = LocalSelectionBackEnabled.current
    DisposableEffect(keys, view) {
        val observer = view.viewTreeObserver
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { if (!it) keys.cancel() }
        observer.addOnWindowFocusChangeListener(listener)
        onDispose {
            keys.cancel()
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
        }
    }
    DisposableEffect(keys, selection, active) { onDispose { keys.cancel() } }
    return keys
}

@Composable
internal fun Modifier.songSelectionInput(
    keys: SongSelectionKeys, selection: SongSelection, cancel: () -> Unit = selection::clear
): Modifier {
    val active = LocalSelectionBackEnabled.current
    val view = LocalView.current
    return onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        active && view.hasWindowFocus() && selection.current && keys.handle(
            key.keyCode, key.action, key.deviceId, key.repeatCount, !key.hasNoModifiers(), key.isCanceled,
            selection.ids.isNotEmpty(), cancel
        )
    }.pointerInput(keys) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press || event.type == PointerEventType.Scroll) keys.cancel()
            }
        }
    }
}
