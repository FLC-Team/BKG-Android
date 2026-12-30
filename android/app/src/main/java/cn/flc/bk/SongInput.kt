package cn.flc.bk

import android.view.KeyEvent
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.IntSize

internal enum class SongInputAction { Pass, Consume, Open }

/** Pair the shortcut down and up. Long-press repeats never reopen a menu, and releasing Shift
 * before F10 still finishes the original shortcut. Never intercept playback or navigation keys.
 */
internal class SongMenuKeys {
    private var pending: Int? = null
    fun cancel() { pending = null }

    fun handle(
        code: Int, action: Int, shift: Boolean, modified: Boolean, repeat: Int, cancelled: Boolean
    ): SongInputAction {
        if (code != KeyEvent.KEYCODE_MENU && code != KeyEvent.KEYCODE_F10) return SongInputAction.Pass
        if (action == KeyEvent.ACTION_UP && pending == code) {
            cancel()
            return if (cancelled || modified) SongInputAction.Consume else SongInputAction.Open
        }
        if (action != KeyEvent.ACTION_DOWN) return SongInputAction.Pass
        if (repeat > 0) return if (pending == code) SongInputAction.Consume else SongInputAction.Pass
        cancel()
        if (cancelled || modified || shift != (code == KeyEvent.KEYCODE_F10)) return SongInputAction.Pass
        pending = code
        return SongInputAction.Consume
    }
}

internal fun capturesSongMenu(pointer: PointerType, event: PointerEventType, secondary: Boolean) =
    pointer == PointerType.Mouse && event == PointerEventType.Press && secondary

/** A right-button drag, wheel event or cancelled press must never turn into a menu on release. */
internal fun continuesSongMenu(
    event: PointerEventType, start: Offset, position: Offset, bounds: IntSize, slop: Float,
    secondary: Boolean, otherButton: Boolean, consumed: Boolean
): Boolean = !consumed && !otherButton && (event == PointerEventType.Release ||
    secondary && event != PointerEventType.Scroll && event != PointerEventType.Exit) &&
    position.x >= 0 && position.x < bounds.width && position.y >= 0 && position.y < bounds.height &&
    (position - start).getDistanceSquared() <= slop * slop

private val PointerButtons.hasOtherButton get() = isPrimaryPressed || isTertiaryPressed || isBackPressed || isForwardPressed

/** Place this BEFORE combinedClickable. Capture only secondary mouse presses in the initial
 * pass, before the row or its trailing icon can interpret them as playback or multi-selection.
 * The existing trailing button is also the keyboard and mouse menu anchor.
 */
@Composable
internal fun Modifier.songMenuInput(songId: String, onMenu: () -> Unit): Modifier {
    val menu by rememberUpdatedState(onMenu)
    val keys = remember(songId) { SongMenuKeys() }
    return onFocusChanged { if (!it.hasFocus) keys.cancel() }
        .onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            val result = keys.handle(
                key.keyCode, key.action, key.isShiftPressed, key.isAltPressed || key.isCtrlPressed ||
                    key.isMetaPressed || key.isSymPressed || key.isFunctionPressed, key.repeatCount, key.isCanceled
            )
            if (result == SongInputAction.Open) menu()
            result != SongInputAction.Pass
        }
        .pointerInput(songId) {
            awaitEachGesture {
                val down = awaitFirstDown(pass = PointerEventPass.Initial)
                if (!capturesSongMenu(down.type, currentEvent.type, currentEvent.buttons.isSecondaryPressed)) {
                    return@awaitEachGesture
                }
                down.consume()
                if (currentEvent.buttons.hasOtherButton) return@awaitEachGesture
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id || change.type != PointerType.Mouse ||
                        !continuesSongMenu(event.type, down.position, change.position, size, viewConfiguration.touchSlop,
                            event.buttons.isSecondaryPressed, event.buttons.hasOtherButton, change.isConsumed)) break
                    if (event.type == PointerEventType.Release) {
                        if (change.changedToUp()) {
                            change.consume()
                            menu()
                        }
                        break
                    }
                    if (!change.pressed || awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) break
                }
            }
        }
}
