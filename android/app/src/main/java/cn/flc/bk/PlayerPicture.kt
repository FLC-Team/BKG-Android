package cn.flc.bk

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.CancellationSignal
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.lyrics.LyricSettingsRevision
import cn.flc.bk.player.ControlPreferences
import cn.flc.bk.player.PlayerBackground
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The source selector and its URI are device-local. Legacy custom mode follows the main picture. */
internal data class PlayerPicture(
    val document: String? = null, val independent: Boolean = false, val damaged: Boolean = false
) {
    init {
        if (damaged) require(document == null && independent) else require(!independent || document != null)
        document?.let { BackgroundChoice(it) }
    }
}

internal data class ImageGrant(val document: String? = null, val owned: Boolean = false)
internal fun BackgroundChoice?.grant() = ImageGrant(this?.document, this?.ownsGrant == true)
internal val pictureLock = Mutex()

internal interface ImageAccess {
    suspend fun probe(document: String) {}
    fun held(document: String): Boolean
    fun take(document: String)
    fun verify(document: String)
    fun release(document: String)
}

internal class AndroidImageAccess(private val context: Context) : ImageAccess {
    /** Open using the picker's temporary access. No lock or new persistent grant is held here. */
    override suspend fun probe(document: String) = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine<Unit> { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            continuation.resumeWith(runCatching {
                checkNotNull(context.contentResolver.openAssetFileDescriptor(Uri.parse(document), "r", signal)).close()
            })
        }
    }
    override fun held(document: String) = context.hasReadGrant(Uri.parse(document))
    override fun take(document: String) = context.persistRead(Uri.parse(document))
    override fun release(document: String) = context.releaseBackground(Uri.parse(document))
    override fun verify(document: String) = check(held(document))
}

/** Serialized by pictureLock. A grant borrowed from another feature is never returned here.
 * If a rollback itself fails either version might be on disk, so retain both grants.
 */
internal inline fun updateBackgroundGrant(
    previous: ImageGrant, peer: ImageGrant, document: String?, verify: Boolean,
    access: ImageAccess, transfer: () -> Boolean = { false }, write: (owned: Boolean) -> RestoreResult
): RestoreResult {
    val old = previous.document
    // A borrowed grant can be revoked and reacquired by the other screen. Hand off
    // ownership before its only durable record is removed, even if the next write fails.
    if (previous.owned && old != null && old != document && old == peer.document && !peer.owned &&
        !transfer()) return RestoreResult.REVERTED
    val acquire = document != null && verify && !access.held(document)
    val owned = acquire || previous.document == document && previous.owned || peer.document == document && peer.owned
    if (document != null && acquire) access.take(document)
    val result = try {
        if (document != null && verify) access.verify(document)
        write(owned)
    } catch (e: Exception) {
        if (acquire) access.release(document)
        throw e
    }
    if (result == RestoreResult.REVERTED && acquire) {
        access.release(document)
    }
    if (result == RestoreResult.SAVED && previous.owned && old != null && old != document && old != peer.document) {
        access.release(old)
    }
    return result
}

private const val PICTURE = "playerPicture.v1"
private val pictureRevision = MutableStateFlow(0)
private data class StoredPicture(val choice: PlayerPicture = PlayerPicture(), val owned: Boolean = false) {
    fun encode(): String? = choice.document?.let {
        JSONObject().put("document", it).put("independent", choice.independent).put("owned", owned).toString()
    }
}

private fun SharedPreferences.storedPicture(): StoredPicture = try {
    getString(PICTURE, null)?.let {
        val data = JSONObject(it)
        StoredPicture(PlayerPicture(data.get("document") as String, data.get("independent") as Boolean),
            data.get("owned") as Boolean)
    } ?: StoredPicture()
} catch (e: Exception) {
    Log.w("PlayerPicture", "invalid choice: " + e.javaClass.simpleName)
    StoredPicture(PlayerPicture(independent = true, damaged = true))
}

internal fun SharedPreferences.pictureGrant(): ImageGrant = storedPicture().let { ImageGrant(it.choice.document, it.owned) }

/** Called under pictureLock when the main background is giving up a shared permission. */
internal fun SharedPreferences.adoptPlayerGrant(): Boolean {
    val previous = storedPicture()
    if (previous.choice.document == null) return false
    return commitOrRevert(previous, previous.copy(owned = true)) { value ->
        commitChecked { putString(PICTURE, value.encode()) }
    } == RestoreResult.SAVED
}

// SharedPreferences publishes the attempted edit before commit returns. A second dialog
// must see the previous choice until the writer has either committed or rolled back.
private val pictureSnapshot = Any()
private var pending: Pair<SharedPreferences, PlayerPicture>? = null
internal fun SharedPreferences.confirmedPicture(): PlayerPicture = synchronized(pictureSnapshot) {
    pending?.takeIf { it.first === this }?.second ?: storedPicture().choice
}

private inline fun <T> controlValue(fallback: T, read: () -> T): T = try {
    read()
} catch (e: ClassCastException) {
    Log.w("PlayerPicture", "invalid setting type")
    fallback
}

/** Avoid copying unrelated lyric offsets every time playback controls recompose. */
internal fun SharedPreferences.readControls(): ControlPreferences {
    return ControlPreferences.from(
        controlValue(null) { getString("controlDensity", null) },
        controlValue(false) { getBoolean("autoHideControls", false) }
    ).copy(
        show = controlValue(true) { getBoolean("showControls", true) },
        background = PlayerBackground.from(
            controlValue(null) { getString("playerBackground", null) },
            controlValue(100) { getInt("playerBackgroundStrength", 100) },
            controlValue(true) { getBoolean("playerBackgroundMotion", true) }
        ).copy(flow = controlValue(false) { getBoolean("playerBackgroundFlow", false) })
    )
}

private fun SharedPreferences.Editor.putControls(value: ControlPreferences) {
    putString("controlDensity", value.density)
    putBoolean("autoHideControls", value.autoHide)
    putBoolean("showControls", value.show)
    putBoolean("playerBackgroundFlow", value.background.flow)
    putString("playerBackground", value.background.mode)
    putInt("playerBackgroundStrength", value.background.strength)
    putBoolean("playerBackgroundMotion", value.background.motion)
}

private val controlKeys = listOf(PICTURE, "controlDensity", "autoHideControls", "playerBackground",
    "playerBackgroundStrength", "playerBackgroundMotion", "playerBackgroundFlow", "showControls")

/** Capture only the six owned entries. A failed write must restore even an absent setting. */
private fun SharedPreferences.writePlayer(
    choice: PlayerPicture, owned: Boolean, controls: ControlPreferences
): RestoreResult {
    val before = all.filterKeys { it in controlKeys }
    if (commitChecked {
        putControls(controls)
        if (!choice.damaged) putString(PICTURE, StoredPicture(choice, owned).encode())
    }) return RestoreResult.SAVED
    return if (commitChecked {
        for (key in controlKeys) when (val value = before[key]) {
            is String -> putString(key, value)
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is Float -> putFloat(key, value)
            is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> remove(key)
        }
    }) RestoreResult.REVERTED else RestoreResult.INCOMPLETE
}

/** Verify the file away from the preference lock, then recheck both snapshots before one commit.
 * All accepted work, including rollback and grant cleanup, survives closing the dialog.
 */
internal suspend fun Context.commitPlayerPicture(
    expected: PlayerPicture, draft: PlayerPicture, controls: ControlPreferences, expectedControls: ControlPreferences,
    reselected: Boolean = false, access: ImageAccess = AndroidImageAccess(this), onCommitting: () -> Unit = {}
): Boolean = withContext(Dispatchers.Main.immediate) {
    try {
        val verify = reselected || draft.document != expected.document || draft.independent && !expected.independent
        if (verify && draft.document != null) access.probe(draft.document)
        ensureActive()
        onCommitting()
        withContext(Dispatchers.IO + NonCancellable) {
            pictureLock.withLock {
                val prefs = getSharedPreferences("lyrics", Context.MODE_PRIVATE)
                if (prefs.storedPicture().choice != expected || draft.damaged && draft != expected) return@withLock false
                val mainPrefs = getSharedPreferences("preferences", Context.MODE_PRIVATE)
                val main = savedBackground(mainPrefs)
                val result = updateBackgroundGrant(prefs.pictureGrant(), main.grant(), draft.document, verify, access,
                    transfer = { mainPrefs.adoptMainGrant(main) }) { own ->
                    importLock.withLock {
                        if (prefs.readControls() != expectedControls || prefs.storedPicture().choice != expected)
                            RestoreResult.REVERTED
                        else {
                            synchronized(pictureSnapshot) { pending = prefs to expected }
                            try {
                                prefs.writePlayer(draft, own, controls)
                            } finally {
                                synchronized(pictureSnapshot) { pending = null }
                            }
                        }
                    }
                }
                if (result == RestoreResult.INCOMPLETE) Log.w("PlayerPicture", "control rollback incomplete")
                if (result != RestoreResult.REVERTED) {
                    if (draft != expected || reselected) pictureRevision.update { it + 1 }
                    LyricSettingsRevision.update { it + 1 }
                }
                result == RestoreResult.SAVED
            }
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w("PlayerPicture", "save failed: " + e.javaClass.simpleName)
        false
    }
}

@Composable
internal fun rememberPlayerPicture(): PlayerPicture {
    val context = LocalContext.current.applicationContext
    val revision by pictureRevision.collectAsStateWithLifecycle()
    return remember(context, revision) { context.getSharedPreferences("lyrics", Context.MODE_PRIVATE).confirmedPicture() }
}

internal suspend fun Context.previewPlayerPicture(uri: Uri): ImageBitmap = withContext(Dispatchers.IO) {
    BackgroundChoice(uri.toString())
    decodeBackground(uri)
}

internal data class PictureImage(val image: ImageBitmap? = null, val unavailable: Boolean = false)

/** Share a bounded decode between the settings preview and playback in the same window.
 * A picture never outlives its consumers through this cache. Recheck the grant on every resume.
 */
internal class PlayerImages {
    private val gate = Mutex()
    private var key: String? = null
    private var version = -1
    private var cached = WeakReference<ImageBitmap>(null)

    suspend fun read(context: Context, document: String, revision: Int): PictureImage = withContext(Dispatchers.IO) {
        gate.withLock {
            try {
                val access = AndroidImageAccess(context)
                access.verify(document)
                val existing = if (key == document && version == revision) cached.get() else null
                if (existing != null) access.probe(document)
                val decoded = existing ?: context.decodeBackground(Uri.parse(document))
                key = document
                version = revision
                cached = WeakReference(decoded)
                PictureImage(decoded)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                cached.clear()
                Log.w("PlayerPicture", "load failed: " + e.javaClass.simpleName)
                PictureImage(unavailable = true)
            }
        }
    }
}

@Composable
internal fun rememberPictureImage(document: String?): PictureImage {
    if (document == null) return PictureImage()
    val context = LocalContext.current.applicationContext
    val app = LocalAppBackground.current
    val revision by pictureRevision.collectAsStateWithLifecycle()
    var result by remember(context, document, revision) { mutableStateOf(PictureImage()) }
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(document, revision, app) {
        val job = scope.launch { result = app.playerImages.read(context, document, revision) }
        onPauseOrDispose { job.cancel() }
    }
    return result
}
