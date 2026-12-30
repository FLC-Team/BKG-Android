package cn.flc.bk.player

import android.view.KeyEvent
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.semantics.clearAndSetSemantics
import cn.flc.bk.MainActivity

internal enum class PlayerArea { Capsule, Full, Queue }

internal enum class PlayerKey {
    Pass, Consume, Toggle, Previous, Next, Expand, Lyrics, Close, Search
}

/** Match a single local shortcut on release. Never treat a key-up from a previous layer as a new action. */
internal class PlayerKeys(private val area: PlayerArea) {
    private var pressed = -1
    private var command = PlayerKey.Pass
    private var pressedTurn: Long? = null

    fun reset() {
        pressed = -1
        command = PlayerKey.Pass
        pressedTurn = null
    }

    fun handle(
        code: Int, action: Int, ctrl: Boolean, modified: Boolean,
        repeat: Int, cancelled: Boolean, searching: Boolean, expandTurn: Long?
    ): PlayerKey {
        if (action == KeyEvent.ACTION_UP && pressed == code) {
            val selected = command
            val stale = selected == PlayerKey.Expand && pressedTurn != expandTurn
            reset()
            if (stale || modified || cancelled || ctrl && selected !in ctrlKeys ||
                searching && selected != PlayerKey.Close && selected != PlayerKey.Search) return PlayerKey.Consume
            return selected
        }
        if (action != KeyEvent.ACTION_DOWN) return PlayerKey.Pass
        if (repeat > 0) return if (code == pressed) PlayerKey.Consume else PlayerKey.Pass
        reset()
        if (modified || cancelled) return PlayerKey.Pass
        command = when {
            !ctrl && code == KeyEvent.KEYCODE_ESCAPE && area != PlayerArea.Capsule -> PlayerKey.Close
            ctrl && code == KeyEvent.KEYCODE_F && area == PlayerArea.Queue -> PlayerKey.Search
            searching -> PlayerKey.Pass
            ctrl && code == KeyEvent.KEYCODE_DPAD_LEFT -> PlayerKey.Previous
            ctrl && code == KeyEvent.KEYCODE_DPAD_RIGHT -> PlayerKey.Next
            ctrl || area == PlayerArea.Queue -> PlayerKey.Pass
            code == KeyEvent.KEYCODE_SPACE -> PlayerKey.Toggle
            code == KeyEvent.KEYCODE_F && area == PlayerArea.Full -> PlayerKey.Close
            code == KeyEvent.KEYCODE_F && expandTurn != null -> PlayerKey.Expand
            code == KeyEvent.KEYCODE_L && area == PlayerArea.Full -> PlayerKey.Lyrics
            else -> PlayerKey.Pass
        }
        if (command == PlayerKey.Pass) return command
        pressed = code
        pressedTurn = expandTurn
        return PlayerKey.Consume
    }

    private companion object {
        val ctrlKeys = setOf(PlayerKey.Previous, PlayerKey.Next, PlayerKey.Search)
    }
}

/** Bubble after children so the focused lyric, text field or button keeps its own activation keys. */
@Composable
internal fun Modifier.playerInput(
    area: PlayerArea,
    searching: Boolean = false,
    expandTurn: Long? = null,
    action: (PlayerKey) -> Unit
): Modifier {
    val keys = remember(area) { PlayerKeys(area) }
    val owner = if (area == PlayerArea.Full) LocalOnBackPressedDispatcherOwner.current as? MainActivity else null
    return onFocusChanged { if (!it.hasFocus) keys.reset() }
        .onKeyEvent { event ->
            val key = event.nativeKeyEvent
            // An editor on the other pane keeps its own Escape. Inside the player, share
            // one press with the Activity fallback if focus moves before key-up.
            val escape = owner?.playerEscape
            if (key.keyCode == KeyEvent.KEYCODE_ESCAPE && escape != null) {
                keys.reset()
                return@onKeyEvent escape(key)
            }
            val command = keys.handle(
                key.keyCode, key.action, key.isCtrlPressed,
                key.isAltPressed || key.isShiftPressed || key.isMetaPressed || key.isSymPressed || key.isFunctionPressed,
                key.repeatCount, key.isCanceled, searching, expandTurn
            )
            when (command) {
                PlayerKey.Pass -> return@onKeyEvent false
                PlayerKey.Consume -> Unit
                PlayerKey.Toggle -> Playback.toggle()
                PlayerKey.Next -> Playback.next()
                PlayerKey.Previous -> Playback.previous()
                else -> action(command)
            }
            true
        }.focusGroup()
}

/** Keep the measured source layout for cover animation while excluding it from keyboard and TalkBack navigation. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.behindPlayer(covered: Boolean): Modifier = if (!covered) this else
    clearAndSetSemantics { }.focusProperties {
        canFocus = false
        enter = { FocusRequester.Cancel }
    }
