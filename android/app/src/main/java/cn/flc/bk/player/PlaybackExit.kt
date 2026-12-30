package cn.flc.bk.player

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** The last reported phase and the system's exit reason are independent observations. */
internal data class PreviousPlaybackExit(val phase: String, val reason: String)

/** Android retains this marker with the exit record. No account, track, time or
 * command is stored here. A silent queue restore has never earned a playback marker.
 */
internal enum class ExitPhase(val code: Byte, val label: String) {
    IDLE(0, ""), PLAYING(1, "播放中"), PAUSED(2, "已暂停"), FOCUS(3, "等待音频焦点"),
    NETWORK(4, "等待网络"), BUFFERING(5, "音频缓冲中"), PREPARING(6, "准备续播");

    fun next(state: PlaybackState): ExitPhase = when {
        !state.sessionActive -> IDLE
        state.playing && state.playWhenReady && state.current != null -> PLAYING
        this == IDLE -> IDLE
        !state.playWhenReady -> PAUSED
        state.interrupted || state.loadStage == PlaybackLoadStage.WAITING_FOR_FOCUS -> FOCUS
        state.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK -> NETWORK
        state.rebuffering || state.loadStage == PlaybackLoadStage.BUFFERING -> BUFFERING
        else -> PREPARING
    }

    fun summary() = byteArrayOf(0x42, 0x4b, 0x50, 1, code)
}

/** The system can rate-limit summaries or deny access to its exit history.
 * Diagnostics are optional and cannot fail a playback command or its parent scope.
 */
private inline fun <T> optionalExitInfo(read: () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: RuntimeException) {
    null
}

/** Conflate only phases, never retain a queued track. A burst that returns to the
 * last reported phase needs no second binder call. IDLE invalidates the old marker.
 */
internal suspend fun reportExitChanges(
    state: Flow<PlaybackState>, cooldown: suspend () -> Unit = { delay(1_000L) }, write: (ByteArray) -> Unit
) {
    var observed = ExitPhase.IDLE
    var sent = ExitPhase.IDLE
    state.map {
        observed = observed.next(it)
        observed
    }.distinctUntilChanged().conflate().collect { phase ->
        if (phase == sent) return@collect
        optionalExitInfo { write(phase.summary()) }
        sent = phase
        cooldown()
    }
}

/** Newer reason constants are inlined integers. A signal alone does not prove low memory. */
@SuppressLint("InlinedApi")
private fun exitReason(reason: Int) = when (reason) {
    ApplicationExitInfo.REASON_LOW_MEMORY -> "系统内存不足"
    ApplicationExitInfo.REASON_ANR -> "应用无响应"
    ApplicationExitInfo.REASON_CRASH -> "应用崩溃"
    ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生代码崩溃"
    ApplicationExitInfo.REASON_USER_REQUESTED -> "用户请求结束"
    ApplicationExitInfo.REASON_USER_STOPPED -> "系统用户已停止"
    ApplicationExitInfo.REASON_EXIT_SELF -> "应用自行退出"
    ApplicationExitInfo.REASON_SIGNALED -> "收到终止信号"
    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依赖进程终止"
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "资源占用过高"
    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变更"
    ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "应用状态变更"
    ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "应用更新"
    ApplicationExitInfo.REASON_FREEZER -> "系统冻结异常"
    else -> "原因未知"
}

/** Compare the whole fixed-size marker, including its magic, version and phase. */
internal fun decodePlaybackExit(
    packageName: String, uid: Int, processName: String?, packageUid: Int, realUid: Int,
    summary: ByteArray?, reason: Int
): PreviousPlaybackExit? {
    if (processName != packageName || packageUid != uid || realUid != uid || summary == null) return null
    val phase = ExitPhase.entries.firstOrNull { it != ExitPhase.IDLE && summary.contentEquals(it.summary()) }
        ?: return null
    return PreviousPlaybackExit(phase.label, exitReason(reason))
}

internal object PlaybackExit {
    private var observer: Job? = null

    private fun mainProcessManager(app: Context): ActivityManager? {
        if (Build.VERSION.SDK_INT < 30 || Application.getProcessName() != app.packageName) return null
        return app.getSystemService(ActivityManager::class.java)
    }

    /** Resolver replacement can call initialize again in the same application. */
    @Synchronized fun observe(app: Application, scope: CoroutineScope, state: StateFlow<PlaybackState>) {
        if (Build.VERSION.SDK_INT < 30 || observer?.isActive == true) return
        observer = scope.launch(Dispatchers.IO) {
            val manager = optionalExitInfo { mainProcessManager(app) } ?: return@launch
            reportExitChanges(state) { manager.setProcessStateSummary(it) }
        }
    }

    /** Read diagnostics on IO. Never search past a newer unmarked exit. */
    fun previous(app: Context): PreviousPlaybackExit? {
        if (Build.VERSION.SDK_INT < 30) return null
        return optionalExitInfo {
            val manager = mainProcessManager(app) ?: return@optionalExitInfo null
            val name = app.packageName
            val last = manager.getHistoricalProcessExitReasons(name, 0, 1).firstOrNull()
                ?: return@optionalExitInfo null
            decodePlaybackExit(name, Process.myUid(), last.processName, last.packageUid, last.realUid,
                last.processStateSummary, last.reason)
        }
    }
}
