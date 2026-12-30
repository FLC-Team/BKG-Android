package cn.flc.bk.player

import android.view.KeyEvent
import android.view.ViewTreeObserver
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView

/** Own plain Escape at the window level, even if resizing moved focus to another pane. */
internal class QueueEscapeKeys {
    private var pressedBy: Int? = null

    fun reset() {
        pressedBy = null
    }

    fun handle(
        code: Int, action: Int, device: Int, modified: Boolean, repeat: Int, cancelled: Boolean, focused: Boolean
    ): PlayerKey {
        val escape = code == KeyEvent.KEYCODE_ESCAPE
        val paired = pressedBy == device
        if (!escape || modified || cancelled || !focused) {
            if (action == KeyEvent.ACTION_DOWN || modified || cancelled || !focused) reset()
            return if (escape && (!modified || paired)) PlayerKey.Consume else PlayerKey.Pass
        }
        when (action) {
            KeyEvent.ACTION_DOWN -> if (repeat == 0) pressedBy = device
            KeyEvent.ACTION_UP -> {
                reset()
                if (paired) return PlayerKey.Close
            }
        }
        // Unpaired releases and repeats must not fall through to a child's PlayerKeys.
        return PlayerKey.Consume
    }
}

/** Dispatch once through the existing search/queue back handlers. Losing the window cancels
 * the press synchronously, including when a popup opens and closes between frames.
 */
@Composable
internal fun Modifier.queueEscape(enabled: Boolean): Modifier {
    if (!enabled) return this
    val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher ?: return this
    val view = LocalView.current
    val keys = remember(view, dispatcher) { QueueEscapeKeys() }
    DisposableEffect(keys) {
        val observer = view.viewTreeObserver
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused -> if (!focused) keys.reset() }
        observer.addOnWindowFocusChangeListener(listener)
        onDispose {
            keys.reset()
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
        }
    }
    return onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        val result = keys.handle(
            key.keyCode, key.action, key.deviceId,
            key.isCtrlPressed || key.isAltPressed || key.isShiftPressed || key.isMetaPressed ||
                key.isSymPressed || key.isFunctionPressed,
            key.repeatCount, key.isCanceled, view.hasWindowFocus()
        )
        if (result == PlayerKey.Close) dispatcher.onBackPressed()
        result != PlayerKey.Pass
    }
}
