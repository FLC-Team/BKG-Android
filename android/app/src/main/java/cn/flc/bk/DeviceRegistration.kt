package cn.flc.bk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uniffi.bk_core.ApiException
import java.util.UUID

/** SharedPreferences exposes failed commits to this process. Cache the outcome, including a
 * failure, so no second lazy initialization can publish an identity that did not reach disk.
 */
internal class InstallationId(private val read: () -> String?, private val save: (String) -> Boolean) {
    private val stored: Result<String> by lazy {
        try {
            val raw = read() ?: UUID.randomUUID().toString().also { check(save(it)) }
            val parsed = UUID.fromString(raw)
            check(parsed != UUID(0, 0) && raw.equals(parsed.toString(), ignoreCase = true))
            Result.success(raw)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("无法读取或保存设备身份", e))
        }
    }

    fun get(): String = stored.getOrThrow()
}

internal enum class RegistrationAction { REQUEST, SAVE, READ }

internal enum class RegistrationStatus(
    val message: String, val action: RegistrationAction? = null, val busy: Boolean = false
) {
    READING("正在读取本机注册信息", busy = true),
    NEW("可选。注册后，酷狗可在本次安装期间识别这台设备。", RegistrationAction.REQUEST),
    REQUESTING("正在向酷狗注册本机…", busy = true),
    SAVING("正在保存本机注册信息…", busy = true),
    READY("本机已注册，应用升级和切换账号后继续使用。"),
    READ_FAILED("无法恢复本机注册信息，请检查设备存储后重新读取。", RegistrationAction.READ),
    LOCAL_FAILURE("无法读取或保存本机标识。请检查设备存储后重启应用，本地音乐仍可使用。"),
    BUSY("上一次登录尚未结束，本次未发送请求。", RegistrationAction.REQUEST),
    SAVE_FAILED("已收到注册结果，但未能保存。可以重试保存，无需再次注册。", RegistrationAction.SAVE),
    VERIFY("酷狗要求进一步验证，请先在官方客户端处理。", RegistrationAction.REQUEST),
    LIMITED("操作频繁，请稍后再试。", RegistrationAction.REQUEST),
    DENIED("酷狗未接受这次注册，可继续以访客身份使用。", RegistrationAction.REQUEST),
    UNKNOWN("未能确认结果，酷狗可能已收到请求。应用不会自动重发。", RegistrationAction.REQUEST),
    UNAVAILABLE("当前版本无法注册设备，本地播放不受影响。")
}

private fun registrationError(error: Exception): RegistrationStatus = when (error) {
    is ApiException.Challenge -> RegistrationStatus.VERIFY
    is ApiException.Denied -> RegistrationStatus.DENIED
    is ApiException.WriteRejected -> RegistrationStatus.BUSY
    is ApiException.InvalidInput -> RegistrationStatus.UNAVAILABLE
    is ApiException.RateLimited -> RegistrationStatus.LIMITED
    is ApiException.Unconfigured -> RegistrationStatus.UNAVAILABLE
    else -> RegistrationStatus.UNKNOWN
}

internal const val DEVICE_RECORD_LIMIT = 512
private const val RETRY_DELAY_MS = 5 * 60_000L
private const val REQUEST_LIMIT = 3

/** One owner per installation. Only REQUEST can contact the service. A failed write retains
 * a single opaque response until it is persisted or the process exits. No identifier enters
 * UI state, a saved instance, a log, the preferences backup, or a QR challenge.
 */
internal class DeviceRegistration(
    private val scope: CoroutineScope,
    private val read: () -> ByteArray?,
    private val save: (ByteArray) -> Unit,
    private val applyRecord: (ByteArray) -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onRecovered: () -> Unit = {},
    private val request: suspend () -> ByteArray
) {
    private val status = MutableStateFlow(RegistrationStatus.READING)
    val state = status.asStateFlow()
    private val signingIn = MutableStateFlow(false)
    val loginOpen = signingIn.asStateFlow()
    private var loginOwner: Any? = null
    private var unsaved: ByteArray? = null
    private var requests = 0
    private var lastFailure: Long? = null

    /** Match the desktop's per-process budget. Only a network submission can consume it.
     * A negative value means no more attempts this run. A delay never submits a request.
     */
    @Synchronized fun waitMillis(): Long {
        if (requests >= REQUEST_LIMIT) return -1
        val failedAt = lastFailure ?: return 0
        return (RETRY_DELAY_MS - (now() - failedAt)).coerceIn(0, RETRY_DELAY_MS)
    }

    /** Hold the sign-in window's identity constant, including between polls, across rotations and
     * during local session publication. A stale Activity cannot release a newer window.
     */
    @Synchronized fun openLogin(owner: Any): Boolean {
        if (status.value.busy || loginOwner != null && loginOwner !== owner) return false
        loginOwner = owner
        signingIn.value = true
        return true
    }

    @Synchronized fun closeLogin(owner: Any) {
        if (loginOwner === owner) {
            loginOwner = null
            signingIn.value = false
        }
    }

    /** Called on a worker before restoring the account. Missing, damaged and unavailable
     * records are distinct. Never silently register again if the old data cannot be read.
     */
    fun restore(identityAvailable: Boolean = true) {
        if (status.value != RegistrationStatus.READING) return
        status.value = if (identityAvailable) loadRecord() else RegistrationStatus.LOCAL_FAILURE
    }

    /** An authenticated login proves this installation already received a registration.
     * A temporarily absent receipt must not be presented as permission to register again.
     */
    fun expectReceipt() {
        status.compareAndSet(RegistrationStatus.NEW, RegistrationStatus.READ_FAILED)
    }

    private fun loadRecord(): RegistrationStatus = try {
        val record = read()
        if (record == null) RegistrationStatus.NEW else {
            try {
                require(record.size in 1..DEVICE_RECORD_LIMIT)
                applyRecord(record)
                RegistrationStatus.READY
            } finally { record.fill(0) }
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        RegistrationStatus.READ_FAILED
    } catch (_: LinkageError) {
        RegistrationStatus.UNAVAILABLE
    }

    /** Accept only the action the person saw, not a later action that happens to use the
     * same button. Reserve it synchronously so simultaneous taps and QR starts cannot race.
     */
    @Synchronized fun submit(expected: RegistrationStatus, guest: () -> Boolean) {
        val action = expected.action ?: return
        if (!scope.isActive || status.value != expected || loginOwner != null || !guest()) return
        if (action == RegistrationAction.REQUEST && waitMillis() != 0L) return
        status.value = when (action) {
            RegistrationAction.READ -> RegistrationStatus.READING
            RegistrationAction.SAVE -> RegistrationStatus.SAVING
            RegistrationAction.REQUEST -> RegistrationStatus.REQUESTING
        }
        scope.launch {
            var result = expected
            var submitted = false
            try {
                if (!guest()) return@launch
                if (action == RegistrationAction.READ) {
                    result = loadRecord().let { if (it == RegistrationStatus.NEW) RegistrationStatus.READ_FAILED else it }
                    // A suspended registered login may resume only after the receipt is active.
                    if (result == RegistrationStatus.READY && guest()) onRecovered()
                    return@launch
                }
                if (action == RegistrationAction.REQUEST) {
                    result = RegistrationStatus.UNKNOWN
                    submitted = true
                    val bytes = request()
                    try {
                        currentCoroutineContext().ensureActive()
                        if (!guest() || bytes.size !in 1..DEVICE_RECORD_LIMIT) return@launch
                        unsaved = bytes.copyOf()
                    } finally { bytes.fill(0) }
                }
                val record = checkNotNull(unsaved)
                result = RegistrationStatus.SAVE_FAILED
                status.value = RegistrationStatus.SAVING
                currentCoroutineContext().ensureActive()
                if (!guest()) return@launch
                save(record)
                // From here on the file is authoritative. Only retry local recovery, not the
                // registration request, if activation fails after the atomic replacement.
                result = RegistrationStatus.READ_FAILED
                unsaved = null
                try {
                    if (!guest()) return@launch
                    applyRecord(record)
                    result = RegistrationStatus.READY
                } finally { record.fill(0) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (result == RegistrationStatus.UNKNOWN) result = registrationError(e)
            } catch (_: LinkageError) {
                result = RegistrationStatus.UNAVAILABLE
            } finally {
                synchronized(this@DeviceRegistration) {
                    if (submitted && result.action == RegistrationAction.REQUEST && result != RegistrationStatus.BUSY) {
                        requests++
                        lastFailure = now()
                    }
                    status.value = result
                }
            }
        }
    }
}
