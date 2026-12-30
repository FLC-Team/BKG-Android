package cn.flc.bk

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val AUTO_LYRICS = "autoLyrics"
internal const val DEFAULT_AUTO_LYRICS = true

internal enum class AutoLyricsStatus { LOADING, OFF, ON, UNAVAILABLE }

/** One confirmed value for all windows. Read only at startup, on explicit retry and when
 * validating a tap. An import may have updated SharedPreferences before its second file
 * failed, so never observe intermediate SharedPreferences change notifications.
 */
internal class AutoLyricsPreference(
    private val read: () -> Boolean?,
    private val write: (Boolean) -> Boolean
) {
    private val current = MutableStateFlow(AutoLyricsStatus.LOADING)
    val state = current.asStateFlow()

    private fun publish(value: Boolean?) {
        current.value = when (value) {
            true -> AutoLyricsStatus.ON
            false -> AutoLyricsStatus.OFF
            null -> AutoLyricsStatus.UNAVAILABLE
        }
    }

    suspend fun load(retry: Boolean = false) = importLock.withLock {
        if (current.value == AutoLyricsStatus.LOADING || retry && current.value == AutoLyricsStatus.UNAVAILABLE) {
            publish(read())
        }
    }

    /** A delayed tap must not overwrite an import or roll it back on failure. */
    suspend fun save(previous: Boolean, next: Boolean): RestoreResult? = importLock.withLock {
        val expected = if (previous) AutoLyricsStatus.ON else AutoLyricsStatus.OFF
        if (current.value != expected) return@withLock null
        val stored = read()
        if (stored != previous) {
            publish(stored)
            return@withLock if (stored == null) RestoreResult.INCOMPLETE else null
        }
        commitOrRevert(previous, next, write).also { committed(previous, next, it) }
    }

    /** Called before releasing importLock, including after a two-file rollback. */
    fun committed(previous: Boolean, next: Boolean, result: RestoreResult) {
        publish(when (result) {
            RestoreResult.SAVED -> next
            RestoreResult.REVERTED -> previous
            RestoreResult.INCOMPLETE -> null
        })
    }
}

internal val autoLyricsPreference = AutoLyricsPreference(
    read = {
        try {
            Catalog.prefs.getBoolean(AUTO_LYRICS, DEFAULT_AUTO_LYRICS)
        } catch (failure: RuntimeException) {
            Log.w("Preferences", "auto lyrics read failed: " + failure.javaClass.simpleName)
            null
        }
    },
    write = { choice -> Catalog.prefs.commitChecked { putBoolean(AUTO_LYRICS, choice) } }
)

@Composable
internal fun rememberAutoLyricsStatus(): AutoLyricsStatus {
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { autoLyricsPreference.load() } }
    return autoLyricsPreference.state.collectAsStateWithLifecycle().value
}

@Composable
internal fun rememberAutoLyricsEnabled(): Boolean = rememberAutoLyricsStatus() == AutoLyricsStatus.ON
