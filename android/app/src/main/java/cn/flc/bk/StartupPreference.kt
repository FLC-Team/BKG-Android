package cn.flc.bk

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class StartupPage(val value: String, val title: String) {
    HOME("home", "推荐首页"),
    FAVORITES("favorites", "我喜欢"),
    LOCAL("local", "本地音乐"),
    LOCAL_LIKES("localLikes", "本机喜欢");

    companion object {
        const val PREFERENCE = "startupPage"
        fun fromValue(value: String?) = entries.firstOrNull { it.value == value }
    }
}

/** A missing or damaged local key falls back to Home. An unreadable file also starts
 * on Home but cannot serve as the baseline for an edit or backup. Never log its contents.
 */
internal fun storedStartupPage(read: () -> String?, report: (String) -> Unit): StartupPage? {
    val value = try {
        read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        report(failure.javaClass.simpleName)
        return if (failure is ClassCastException) StartupPage.HOME else null
    } ?: return StartupPage.HOME
    return StartupPage.fromValue(value) ?: StartupPage.HOME.also { report("invalid page") }
}

/** A setting shared by windows, separate from the navigation destination of any live window. */
internal class StartupPreference(
    private val read: () -> StartupPage?,
    private val write: (StartupPage) -> Boolean
) {
    private val current = MutableStateFlow<StartupPage?>(null)
    val state = current.asStateFlow()

    suspend fun load(): StartupPage = importLock.withLock {
        current.value = read()
        current.value ?: StartupPage.HOME
    }

    /** Check the value shown at the time of the tap under the same lock as import/rollback. */
    suspend fun save(previous: StartupPage, next: StartupPage): RestoreResult? = importLock.withLock {
        val stored = read()
        if (stored != previous) {
            current.value = stored
            return@withLock if (stored == null) RestoreResult.INCOMPLETE else null
        }
        if (current.value != previous) return@withLock null
        commitOrRevert(previous, next, write).also { committed(previous, next, it) }
    }

    /** Publish exactly once at the end of the single-field or two-file transaction. */
    fun committed(previous: StartupPage, next: StartupPage, result: RestoreResult) {
        current.value = when (result) {
            RestoreResult.SAVED -> next
            RestoreResult.REVERTED -> previous
            RestoreResult.INCOMPLETE -> null
        }
    }
}

internal fun startupPageValue() = storedStartupPage(
    read = { Catalog.prefs.getString(StartupPage.PREFERENCE, null) },
    report = { Log.w("Preferences", "startup page read failed: $it") }
)

internal val startupPreference = StartupPreference(::startupPageValue) { page ->
    Catalog.prefs.commitChecked { putString(StartupPage.PREFERENCE, page.value) }
}

/** Read once when resolving a new launch. Preference changes never redirect a running window. */
internal suspend fun readStartupPage(): StartupPage = withContext(Dispatchers.IO) { startupPreference.load() }
