package cn.flc.bk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.bk_core.ApiException
import uniffi.bk_core.QrCode
import uniffi.bk_core.QrResult

private const val POLL_LIMIT = 150
private const val POLL_INTERVAL = 2_000L
private const val CODE_LIFETIME = POLL_LIMIT * POLL_INTERVAL

// Shared across polls for this QR only. A new code always needs a new user gesture.
internal class ScanChallenge(val code: QrCode, val startedAt: Long) {
    var lastTap: Long? = null
    var hint = "在本机打开酷狗音乐确认，或用另一台设备扫码。"
}

// Deliberately omit generated toString and equality methods for the transient QR address.
internal class ScanPrompt(
    val message: String,
    val challenge: ScanChallenge? = null,
    val retry: Boolean = false,
    val saving: Boolean = false
) {
    val url get() = challenge?.code?.url
}

internal fun loginError(error: Exception): String = when (error) {
    is ApiException.Network -> "无法连接酷狗，请检查网络"
    is ApiException.Timeout -> "登录请求超时，请重试"
    is ApiException.RateLimited -> "操作过于频繁，请稍后再试"
    is ApiException.Challenge -> "需要先在酷狗完成设备验证"
    is ApiException.Unconfigured -> "此版本未配置在线接口"
    is ApiException.Denied -> "扫码授权未通过"
    is ApiException -> "登录结果未确认，请重新扫码"
    is java.io.IOException, is java.security.GeneralSecurityException -> "无法安全保存登录信息"
    else -> "登录暂时不可用，请重试"
}

/** One scan per browser instance. Calls and state transitions share the main dispatcher.
 * Activity recreation detaches the secure dialog but retains the challenge only in memory.
 */
internal class LoginScan(
    private val scope: CoroutineScope,
    private val request: suspend () -> QrCode,
    private val checkCode: suspend (String) -> QrResult,
    private val accept: suspend (ByteArray) -> Unit,
    private val now: () -> Long,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val registration: DeviceRegistration? = null
) {
    private val resumed = MutableStateFlow(false)
    private val prompt = MutableStateFlow<ScanPrompt?>(null)
    val state = prompt.asStateFlow()
    private var task: Job? = null
    private var disposed = false

    fun visible(value: Boolean) { resumed.value = value }

    /** Dispatch only from the currently visible code. Resuming, polling and rotating
     * never reopen the other app or create another login request.
     */
    fun openKugou(challenge: ScanChallenge, launch: (QrCode) -> KugouLaunch) {
        if (!resumed.value || task?.isActive != true || prompt.value?.challenge !== challenge) return
        val time = now()
        if (time - challenge.startedAt !in 0L until CODE_LIFETIME) return
        if (challenge.lastTap?.let { time - it < 1_000L } == true) return
        challenge.lastTap = time
        challenge.hint = launch(challenge.code).hint
        if (prompt.value?.challenge === challenge) prompt.value = ScanPrompt(challenge.hint, challenge)
    }

    fun dismiss() {
        if (prompt.value?.saving == true) return
        release()
    }

    /** A discarded browser cannot hold the installation lock, even while closing a login. */
    fun dispose() {
        disposed = true
        release()
    }

    private fun release() {
        task?.cancel()
        task = null
        resumed.value = false
        prompt.value = null
        registration?.closeLogin(this)
    }

    fun renderFailed(url: String) {
        if (prompt.value?.url != url) return
        task?.cancel()
        prompt.value = ScanPrompt("无法显示二维码，请刷新", retry = true)
    }

    /** A user action allows one silent replacement. Repeated expiry requires a new action. */
    fun start() {
        if (disposed || !scope.isActive || prompt.value?.retry == false) return
        if (registration?.openLogin(this) == false) return
        task?.cancel()
        prompt.value = ScanPrompt("正在获取二维码…")
        task = scope.launch {
            try {
                repeat(2) { round ->
                    resumed.first { it }
                    prompt.value = ScanPrompt("正在获取二维码…")
                    val start = now()
                    val code = request()
                    currentCoroutineContext().ensureActive()
                    if (poll(code, start)) {
                        prompt.value = null
                        registration?.closeLogin(this@LoginScan)
                        return@launch
                    }
                    currentCoroutineContext().ensureActive()
                    if (round == 0) {
                        prompt.value = ScanPrompt("二维码已过期，正在刷新…")
                        wait(1_000L)
                    }
                }
                prompt.value = ScanPrompt("二维码已过期", retry = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                prompt.value = ScanPrompt(loginError(e), retry = true)
            } catch (e: LinkageError) {
                currentCoroutineContext().ensureActive()
                prompt.value = ScanPrompt("当前设备无法加载在线服务", retry = true)
            }
        }
    }

    /** Never apply a late confirmation after dismissal, expiry or while the dialog is hidden. */
    private suspend fun inTime(start: Long): Boolean {
        currentCoroutineContext().ensureActive()
        val remaining = CODE_LIFETIME - (now() - start)
        if (remaining <= 0) return false
        if (!resumed.value && withTimeoutOrNull(remaining) { resumed.first { it } } != true) return false
        currentCoroutineContext().ensureActive()
        return now() - start < CODE_LIFETIME
    }

    /** Poll serially. Only transient connection failures may retry the same challenge. */
    private suspend fun poll(code: QrCode, start: Long): Boolean {
        if (!inTime(start)) return false
        val challenge = ScanChallenge(code, start)
        prompt.value = ScanPrompt(challenge.hint, challenge)
        var failures = 0
        var scanned = false
        repeat(POLL_LIMIT) {
            wait(POLL_INTERVAL)
            if (!inTime(start)) return false
            val result = try {
                checkCode(code.key)
            } catch (e: ApiException) {
                currentCoroutineContext().ensureActive()
                if (e !is ApiException.Network && e !is ApiException.Timeout) throw e
                if (!inTime(start)) return false
                if (++failures >= 3) throw e
                prompt.value = ScanPrompt("连接中断，正在重试…", challenge.takeUnless { scanned })
                return@repeat
            }
            try {
                if (!inTime(start)) return false
                failures = 0
                when (result.status) {
                    0 -> return false
                    1 -> {
                        scanned = false
                        prompt.value = ScanPrompt(challenge.hint, challenge)
                    }
                    2 -> {
                        scanned = true
                        prompt.value = ScanPrompt("请在酷狗音乐中确认登录，然后返回这里")
                    }
                    4 -> {
                        if (result.session.isEmpty()) throw ApiException.InvalidResponse()
                        prompt.value = ScanPrompt("正在安全保存登录信息…", saving = true)
                        accept(result.session)
                        return true
                    }
                    else -> throw ApiException.InvalidResponse()
                }
            } finally {
                result.session.fill(0)
            }
        }
        return false
    }
}
