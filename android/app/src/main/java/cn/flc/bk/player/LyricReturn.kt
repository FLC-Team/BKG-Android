package cn.flc.bk.player

import android.view.KeyEvent
import android.view.ViewTreeObserver
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.flc.bk.MainActivity

/** One registration per visible manual browse. A gesture or key-down reserves that exact
 * registration, including across a timeout, a document replacement or a rapid pane switch.
 */
internal class LyricReturn {
    private class Entry(val valid: () -> Boolean, val follow: () -> Unit)
    private var current: Entry? = null
    val browsing get() = current != null

    fun register(valid: () -> Boolean, follow: () -> Unit): () -> Unit {
        val entry = Entry(valid, follow)
        current = entry
        return { if (current === entry) current = null }
    }

    fun reserve(): (() -> Unit)? {
        val entry = current ?: return null
        return {
            if (current === entry && entry.valid()) {
                current = null
                entry.follow()
            }
        }
    }
}

internal val LocalLyricReturn = staticCompositionLocalOf<LyricReturn?> { null }

/** Route Escape through the same browse reservation as system Back. Activity dispatch covers
 * a touch-only window without keyboard focus. F and all child activation keys remain local.
 */
@Composable
internal fun PlayerReturnHandler(enabled: Boolean, panel: PanelMotion?, close: () -> Unit) {
    val lyrics = LocalLyricReturn.current
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val owner = LocalOnBackPressedDispatcherOwner.current as? MainActivity
    val active by rememberUpdatedState(enabled)
    val dismiss by rememberUpdatedState(close)
    fun ready() = active && view.hasWindowFocus() && lifecycle.currentState == Lifecycle.State.RESUMED
    fun closePlayer() {
        if (ready() && lyrics?.browsing != true) dismiss()
    }
    fun reserve(): (() -> Unit)? {
        val follow = lyrics?.reserve() ?: return null
        return { if (ready()) follow() }
    }
    PanelBackHandler(enabled, panel, ::reserve, ::closePlayer)
    if (!enabled || owner == null) return
    DisposableEffect(owner, view, lifecycle, lyrics) {
        val keys = QueueEscapeKeys()
        var pending: (() -> Unit)? = null
        fun reset() {
            keys.reset()
            pending = null
        }
        val handle: (KeyEvent) -> Boolean = handle@{ event ->
            if (!ready()) {
                reset()
                return@handle false
            }
            val result = keys.handle(
                event.keyCode, event.action, event.deviceId, !event.hasNoModifiers(),
                event.repeatCount, event.isCanceled, focused = true
            )
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                pending = if (result == PlayerKey.Consume) reserve() else null
            }
            if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_UP) {
                val reserved = pending
                pending = null
                if (result == PlayerKey.Close) (reserved ?: ::closePlayer)()
            }
            result != PlayerKey.Pass
        }
        val observer = view.viewTreeObserver
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { if (!it) reset() }
        observer.addOnWindowFocusChangeListener(listener)
        owner.playerEscape = handle
        onDispose {
            reset()
            if (owner.playerEscape === handle) owner.playerEscape = null
            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
        }
    }
}
