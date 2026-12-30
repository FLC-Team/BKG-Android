package cn.flc.bk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Only active palette slots and wallpaper metadata survive rotation. Bitmap ownership stays
 * with the visible Activity, which rechecks the document grant on each resume.
 */
internal data class WindowAppearance(val choice: AppearanceChoice, val background: BackgroundChoice?)

private val appearanceRevision = MutableStateFlow(0L)

internal fun refreshWindowAppearance() {
    appearanceRevision.update { it + 1 }
}

/** Read under the same locks and in the same order as a theme + wallpaper reset. */
private suspend fun readWindowAppearance(): WindowAppearance = appearanceWriteLock.withLock {
    val choice = readAppearance()
    WindowAppearance(choice, pictureLock.withLock { savedBackground() })
}

/** Start at window creation, in parallel with account restoration. A retained BrowserHost
 * reuses this snapshot across rotations. Keep the last good frame while a change loads,
 * even if a second window saves again before a non-cancellable JSON parse returns.
 */
internal fun windowAppearance(
    scope: CoroutineScope,
    revisions: StateFlow<Long> = appearanceRevision,
    read: suspend () -> WindowAppearance = ::readWindowAppearance
): StateFlow<WindowAppearance?> {
    val state = MutableStateFlow<WindowAppearance?>(null)
    scope.launch {
        revisions.collectLatest { revision ->
            val snapshot = withContext(Dispatchers.IO) { read() }
            if (revisions.value == revision) state.value = snapshot
        }
    }
    return state.asStateFlow()
}
