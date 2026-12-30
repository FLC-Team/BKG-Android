package cn.flc.bk.player

import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** Touch exploration can start without recreating the activity. Never take away a TalkBack target. */
@Composable
internal fun rememberTouchExploration(): Boolean {
    val manager = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    var enabled by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        enabled = manager?.isTouchExplorationEnabled == true
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

/** Only changes in visibility and interaction locks recompose the player, never each mouse move. */
@Stable
internal class ControlVisibility {
    var quality by mutableStateOf(false)
    var browsing by mutableStateOf(false)
    var focused by mutableStateOf(false)
    var pressed by mutableStateOf(false)
    var hovered by mutableStateOf(false)
    var hidden by mutableStateOf(false)
        private set

    private val clock = ControlClock()
    fun wake() {
        clock.restart(SystemClock.uptimeMillis())
        hidden = false
    }

    /** Delay while visible. Once hidden, sleep until an input event or effect cancellation. */
    suspend fun runTimer(timeout: Long) {
        while (true) {
            val wait = clock.remaining(SystemClock.uptimeMillis(), timeout)
            if (wait > 0) delay(wait)
            else {
                hidden = true
                snapshotFlow { hidden }.first { !it }
            }
        }
    }
}

/** Observe the initial pass without consuming it. A lyric double tap or a cover swipe remains intact. */
internal fun Modifier.observePlayerInput(controls: ControlVisibility) =
    onFocusChanged { controls.focused = it.hasFocus }.focusGroup()
        .onPreviewKeyEvent { controls.wake(); false }
        .pointerInput(controls) {
            try {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressed = event.changes.any { it.pressed }
                        if (pressed != controls.pressed || !pressed && (
                                event.type == PointerEventType.Move || event.type == PointerEventType.Scroll
                            )) controls.wake()
                        controls.pressed = pressed
                    }
                }
            } finally {
                controls.pressed = false
            }
        }

/** Changing song, layout, app focus or any interaction lock gives controls their full idle period. */
@Composable
internal fun ControlVisibility.shouldHide(
    state: PlaybackState,
    prefs: ControlPreferences,
    reading: Boolean,
    blocked: Boolean,
    dual: Boolean,
    lyrics: Boolean
): Boolean {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycle == Lifecycle.State.RESUMED && LocalWindowInfo.current.isWindowFocused
    val eligible = state.allowControlTimeout(
        prefs, foreground, reading,
        busy = blocked || quality || browsing || focused || pressed || hovered
    )
    val manager = LocalAccessibilityManager.current
    val timeout = remember(manager, foreground, reading) {
        manager?.calculateRecommendedTimeoutMillis(
            CONTROLS_IDLE_MS, containsIcons = true, containsText = true, containsControls = true
        )?.coerceAtLeast(CONTROLS_IDLE_MS) ?: CONTROLS_IDLE_MS
    }
    LaunchedEffect(eligible, prefs, timeout, state.current?.id, state.currentIndex, dual, lyrics) {
        wake()
        if (eligible && timeout < Long.MAX_VALUE) runTimer(timeout)
    }
    return eligible && hidden
}
