package cn.flc.bk

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException

internal const val DEFAULT_UPDATE_MIRROR = "https://git.tangbai.cc/"

/** Only the canonical HTTPS prefix shown in the confirmation dialog can be saved. */
internal fun normalizeUpdateMirror(value: String): String? {
    val raw = value.trim()
    if (raw.length > 2048 || raw.any { it.isWhitespace() || it.isISOControl() || it in "\\?#@" }) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    val host = url.host.removeSuffix(".")
    if (!url.isHttps || url.port != 443 || !raw.startsWith("https://", ignoreCase = true) ||
        url.username.isNotEmpty() || url.password.isNotEmpty() || host.length > 253 ||
        !host.substringAfterLast('.', "").any { it in 'a'..'z' } ||
        host.split('.').any { it.isEmpty() || it.length > 63 || it.startsWith('-') || it.endsWith('-') ||
            it.any { c -> c !in 'a'..'z' && c !in '0'..'9' && c != '-' } } ||
        host.substringAfterLast('.') in setOf("localhost", "local", "internal", "lan", "home", "test", "invalid", "example") ||
        host in setOf("github.com", "api.github.com") || isUpdateCdn(url.newBuilder().host(host).build())) return null
    return url.newBuilder().host(host).build().toString().let { if (it.endsWith('/')) it else "$it/" }
}

internal data class UpdateOptions(
    val beta: Boolean = false,
    val autoCheck: Boolean = true,
    val autoDownload: Boolean = false,
    val mirror: String = DEFAULT_UPDATE_MIRROR
)

// These keys are local to this installation. A settings import cannot authorize a mirror or downloads.
internal fun SharedPreferences.updateOptions(): UpdateOptions {
    val values = all
    return UpdateOptions(
        beta = values["updateBeta"] == true,
        autoCheck = if ("updateAutoCheck" in values) values["updateAutoCheck"] == true else true,
        autoDownload = values["updateAutoDownload"] == true,
        mirror = (values["updateConfirmedMirror"] as? String)
            ?.takeIf { normalizeUpdateMirror(it) == it } ?: DEFAULT_UPDATE_MIRROR
    )
}

private fun SharedPreferences.saveUpdates(options: UpdateOptions) = commitChecked {
    putBoolean("updateBeta", options.beta)
    putBoolean("updateAutoCheck", options.autoCheck)
    putBoolean("updateAutoDownload", options.autoDownload)
    putString("updateConfirmedMirror", options.mirror)
}

internal enum class UpdateOperation { CHECK, DOWNLOAD, INSTALL }

internal data class UpdateState(
    val options: UpdateOptions? = null,
    val saving: Boolean = false,
    val preferenceError: String? = null,
    val operation: UpdateOperation? = null,
    val taskId: Long = 0,
    val checkedAt: Long? = null,
    val result: ReleaseCheck? = null,
    val received: Long = 0,
    val file: File? = null,
    val message: String? = null,
    val error: String? = null
) {
    val release get() = result?.release
}

/** Use the installed version, including preN, independently of the current music account. */
internal fun createAppUpdates(context: Context, prefs: SharedPreferences, scope: CoroutineScope): AppUpdates {
    val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    val releases by lazy { UpdateReleases(version, Build.SUPPORTED_ABIS.toList()) }
    val apk = UpdateApk(context.applicationContext)
    return AppUpdates(scope, version, prefs::updateOptions, prefs::saveUpdates,
        check = { releases.check(it.beta, it.mirror) },
        download = { release, options, progress ->
            // A mirror may discover a release but must never supply its trust anchor.
            val official = releases.verify(release, options.beta)
            official to apk.download(official, options.mirror, progress)
        },
        validate = apk::validate, open = apk::install)
}

/** All commands and state transitions run on Main, including those from other windows.
 * Only the scheduler and the current task belong to the app. Opening an installer also
 * requires a live caller's scope, so a dismissed page cannot launch it later.
 */
internal class AppUpdates(
    private val scope: CoroutineScope,
    val version: String,
    private val read: () -> UpdateOptions,
    private val write: (UpdateOptions) -> Boolean,
    private val check: suspend (UpdateOptions) -> ReleaseCheck,
    private val download: suspend (UpdateRelease, UpdateOptions, (Long) -> Unit) -> Pair<UpdateRelease, File>,
    private val validate: suspend (File, UpdateRelease) -> Unit,
    private val open: (Activity, File) -> String?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val wait: suspend (Long) -> Unit = { delay(it) }
) {
    private val current = MutableStateFlow(UpdateState())
    val state = current.asStateFlow()
    val label = state.map {
        when {
            it.file != null -> "待安装"
            it.release != null -> "有新版本"
            else -> null
        }
    }.distinctUntilChanged()
    private var view by current::value
    private var timer: Job? = null
    private var task: Job? = null
    private var nextTask = 0L
    private var automatic = false
    private val cancelled = mutableSetOf<String>()
    private val worker = Mutex()

    fun start() {
        if (view.options != null || view.saving) return
        view = view.copy(saving = true, preferenceError = null)
        scope.launch {
            try {
                val options = withContext(io) { read() }
                view = view.copy(options = options, saving = false)
                schedule()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                view = view.copy(saving = false, preferenceError = "无法读取更新设置，请重试")
            }
        }
    }

    /** Roll back the in-memory SharedPreferences value as well as the disk value on failure. */
    fun save(previous: UpdateOptions, next: UpdateOptions) {
        if (view.saving || previous != view.options || next == previous) return
        if (normalizeUpdateMirror(next.mirror) != next.mirror) return
        view = view.copy(saving = true, preferenceError = null)
        scope.launch {
            val saved = withContext(io) { commitOrRevert(previous, next, write) }
            if (saved != RestoreResult.SAVED) {
                val message = if (saved == RestoreResult.REVERTED) "保存更新设置失败，已恢复原设置，请重试"
                    else "保存失败，无法确认磁盘状态，请检查存储空间后重试"
                view = view.copy(saving = false, preferenceError = message)
                return@launch
            }
            view = view.copy(saving = false, options = next)
            val channelChanged = previous.beta != next.beta
            if (channelChanged || previous.mirror != next.mirror) {
                stopTask()
                view = UpdateState(options = next)
                if (channelChanged || next.autoCheck) checkNow()
                schedule(DAY)
            } else {
                if (previous.autoCheck != next.autoCheck) {
                    if (!next.autoCheck && automatic && view.operation == UpdateOperation.CHECK) stopTask()
                    schedule()
                }
                if (previous.autoDownload != next.autoDownload) {
                    if (!next.autoDownload && automatic && view.operation == UpdateOperation.DOWNLOAD) stopTask()
                    if (next.autoDownload) tryAutoDownload()
                }
            }
        }
    }

    private fun schedule(first: Long = 10_000L) {
        timer?.cancel()
        if (view.options?.autoCheck != true) return
        timer = scope.launch {
            wait(first)
            while (isActive) {
                checkNow(auto = true)
                wait(DAY)
            }
        }
    }

    fun checkNow(auto: Boolean = false) {
        val options = view.options ?: return
        if (auto && !options.autoCheck) return
        runTask(UpdateOperation.CHECK, auto) {
            val result = withContext(io) { check(options) }
            currentCoroutineContext().ensureActive()
            val release = result.release
            val previous = view.release
            val keep = release?.asset != null && previous != null && previous.id == release.id &&
                previous.tag == release.tag && previous.asset?.id == release.asset.id &&
                previous.asset.size == release.asset.size && previous.asset.name == release.asset.name &&
                (release.asset.sha256 == null || release.asset.sha256 == previous.asset.sha256) && view.file != null
            view = view.copy(
                result = if (keep) result.copy(release = previous) else result,
                checkedAt = System.currentTimeMillis(),
                file = view.file.takeIf { keep }
            )
        }
    }

    private fun tryAutoDownload() {
        val release = view.release ?: return
        if (view.options?.autoDownload == true && release.version !in cancelled) downloadNow(release, auto = true)
    }

    fun downloadNow(release: UpdateRelease, auto: Boolean = false) {
        val options = view.options ?: return
        if (release != view.release || release.asset == null || view.file != null) return
        runTask(UpdateOperation.DOWNLOAD, auto) {
            val job = currentCoroutineContext().job
            val (official, file) = withContext(io) {
                download(release, options) { bytes ->
                    scope.launch {
                        if (task === job) view = view.copy(received = bytes)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            view = view.copy(result = view.result?.copy(release = official), file = file)
        }
    }

    /** Confirm the exact version shown by this window, not a newer result from another task. */
    fun install(release: UpdateRelease, activity: Activity, caller: CoroutineScope) {
        val file = view.file ?: return
        if (release != view.release || view.saving) return
        runTask(UpdateOperation.INSTALL, auto = false, caller) {
            withContext(io) { validate(file, release) }
            currentCoroutineContext().ensureActive()
            // The just-dismissed confirmation dialog can still own focus for a frame.
            val resumed = (activity as? LifecycleOwner)?.lifecycle?.currentState == Lifecycle.State.RESUMED
            if (activity.isFinishing || activity.isDestroyed || !resumed) {
                view = view.copy(message = "请回到前台，重新确认安装")
            } else view = view.copy(message = open(activity, file))
        }
    }

    /** Cancelling a download opts this version out of unattended retries for this process. */
    fun cancel(expected: Long = view.taskId) {
        if (task == null || view.taskId != expected) return
        if (view.operation == UpdateOperation.DOWNLOAD) view.release?.let { cancelled.add(it.version) }
        stopTask()
        view = view.copy(message = "已取消，可稍后重试")
    }

    private fun stopTask() {
        task?.cancel()
        task = null
        view = view.copy(operation = null, received = 0)
    }

    /** Invalidate old callbacks immediately. Wait for cancelled file/network work to drain
     * before handing the private download directory to another operation.
     */
    private fun runTask(
        operation: UpdateOperation, auto: Boolean, owner: CoroutineScope = scope,
        action: suspend () -> Unit
    ) {
        if (task != null || !owner.isActive) return
        automatic = auto
        view = view.copy(operation = operation, taskId = ++nextTask, received = 0, message = null, error = null)
        var success = false
        val job = owner.launch(start = CoroutineStart.LAZY) {
            try {
                worker.withLock { action() }
                success = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (task === currentCoroutineContext().job) {
                    val reason = (e as? IOException)?.message?.takeIf { it.any { c -> c in '一'..'龥' } }
                    view = view.copy(error = reason ?: "更新操作失败，请检查网络和存储空间后重试",
                        file = if (operation == UpdateOperation.INSTALL) null else view.file)
                }
            }
        }
        task = job
        // The calling window may be destroyed even before the first dispatch.
        job.invokeOnCompletion { cause ->
            scope.launch {
                if (task === job) {
                    task = null
                    view = view.copy(operation = null, received = 0)
                    if (cause == null && success && operation == UpdateOperation.CHECK) tryAutoDownload()
                }
            }
        }
        job.start()
    }

    private companion object {
        const val DAY = 24 * 60 * 60 * 1000L
    }
}
