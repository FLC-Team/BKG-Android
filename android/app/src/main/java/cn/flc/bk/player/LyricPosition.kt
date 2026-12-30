package cn.flc.bk.player

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.RestoreResult
import cn.flc.bk.commitChecked
import cn.flc.bk.commitOrRevert
import cn.flc.bk.importLock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val POSITION_KEY = "lyricPosition"

/** The PC setting is a physical side. Row's first slot is on the right in RTL. */
internal enum class LyricPosition(val value: String) {
    LEFT("left"), RIGHT("right");

    fun firstIn(direction: LayoutDirection) =
        if (direction == LayoutDirection.Rtl) this == RIGHT else this == LEFT

    companion object {
        fun from(value: String?) = if (value == LEFT.value) LEFT else RIGHT
        fun read(lyrics: SharedPreferences) = from(lyrics.savedPosition())
    }
}

private fun SharedPreferences.savedPosition(): String? = try {
    getString(POSITION_KEY, null)
} catch (_: ClassCastException) {
    Log.w("Player", "Ignoring invalid lyric position type")
    null
}

/** All open windows observe confirmed sides, independently of lyric content or style revisions. */
internal class LyricPositionStore(
    private val read: () -> String?,
    private val write: (String?) -> Boolean,
    private val lock: Mutex = importLock,
    private val confirmed: MutableStateFlow<LyricPosition?> = MutableStateFlow(null)
) {
    val current = confirmed.asStateFlow()

    suspend fun reload() = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                confirmed.value = LyricPosition.from(read())
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                Log.w("Player", "Cannot read lyric position: " + e.javaClass.simpleName)
                if (confirmed.value == null) confirmed.value = LyricPosition.RIGHT
            }
        }
    }

    /** Two quick taps must invert the latest saved side twice, even across windows.
     * Complete the commit or rollback if the player closes before disk IO returns.
     */
    suspend fun swap(): RestoreResult = withContext(Dispatchers.IO + NonCancellable) {
        lock.withLock {
            val before = try {
                read()
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                Log.w("Player", "Cannot update lyric position: " + e.javaClass.simpleName)
                return@withLock RestoreResult.INCOMPLETE
            }
            val previous = LyricPosition.from(before)
            val next = if (previous == LyricPosition.LEFT) LyricPosition.RIGHT else LyricPosition.LEFT
            val result = commitOrRevert(before, next.value, write)
            confirmed.value = if (result == RestoreResult.SAVED) next else previous
            result
        }
    }

    companion object {
        private val installed = MutableStateFlow<LyricPosition?>(null)

        fun device(context: Context): LyricPositionStore {
            val lyrics by lazy { context.getSharedPreferences("lyrics", Context.MODE_PRIVATE) }
            return LyricPositionStore({ lyrics.savedPosition() }, { side ->
                lyrics.commitChecked { putString(POSITION_KEY, side) }
            }, confirmed = installed)
        }
    }
}

/** A backup import refreshes the side. Manual swaps never invalidate the lyric session. */
@Composable
internal fun rememberLyricPosition(store: LyricPositionStore, revision: Int): LyricPosition? {
    val side by store.current.collectAsStateWithLifecycle()
    LaunchedEffect(store, revision) { store.reload() }
    return side
}

@Composable
internal fun rememberLyricSwap(store: LyricPositionStore): () -> Unit {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    return remember(store, scope, context) {
        {
            if (scope.isActive) scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val message = when (store.swap()) {
                    RestoreResult.SAVED -> return@launch
                    RestoreResult.REVERTED -> "换边未保存，已恢复原位置"
                    RestoreResult.INCOMPLETE -> "无法确认歌词位置，请检查存储空间后重试"
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
