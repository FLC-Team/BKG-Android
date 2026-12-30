package cn.flc.bk

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import uniffi.bk_core.ApiException

internal enum class MobileStep { EDIT, SENDING, CHECKING, SAVING }

// No generated toString. Neither input belongs in a saved state bundle, diagnostics or a backup.
internal class MobilePrompt(
    val phone: String = "", val code: String = "", val step: MobileStep = MobileStep.EDIT,
    val message: String = ""
) {
    val editable get() = step == MobileStep.EDIT
    val validPhone get() = phone.length == 11 && phone[0] == '1' && phone[1] in '3'..'9' &&
        phone.all { it in '0'..'9' }
    val canSignIn get() = editable && validPhone && code.length in 1..6 && code.all { it in '0'..'9' }
}

private const val SEND_INTERVAL = 60_000L
private const val CONFIRMATION_LIMIT = 60_000L

/** One secure window per browser and one request per button press. Reopening a window cannot
 * resend a previous SMS. A transient transport failure does not prove the message wasn't sent.
 */
internal class MobileLogin(
    private val scope: CoroutineScope,
    private val send: suspend (String) -> Unit,
    private val verify: suspend (String, String) -> ByteArray,
    private val accept: suspend (ByteArray) -> Unit,
    private val now: () -> Long,
    private val current: () -> Boolean,
    private val registration: DeviceRegistration? = null,
    private val prepare: suspend () -> Unit = {}
) {
    private val prompt = MutableStateFlow<MobilePrompt?>(null)
    val state = prompt.asStateFlow()
    private val visible = MutableStateFlow(false)
    private var task: Job? = null
    private var preparing: MobilePrompt? = null
    var cooldownStart: Long? = null
        private set
    private var disposed = false

    fun start() {
        if (disposed || !scope.isActive || !current() || prompt.value != null) return
        if (registration?.openLogin(this) == false) return
        prompt.value = MobilePrompt()
    }

    /** A pause retires an unsent action, even if the window comes back before client creation
     * finishes. A request already handed to the service keeps its normal reply and cooldown.
     */
    fun visible(value: Boolean) {
        visible.value = value
        if (value) return
        val waiting = preparing ?: return
        preparing = null
        task?.cancel()
        task = null
        if (prompt.value !== waiting) return
        if (!current()) release()
        else prompt.value = MobilePrompt(waiting.phone, message = "窗口已暂停，未发出请求，请重试")
    }

    fun dismiss() {
        if (prompt.value?.step != MobileStep.SAVING) release()
    }

    fun dispose() {
        disposed = true
        release()
    }

    private fun release() {
        preparing = null
        task?.cancel()
        task = null
        visible.value = false
        prompt.value = null
        registration?.closeLogin(this)
    }

    fun editPhone(input: String) {
        val form = prompt.value ?: return
        if (!form.editable || input == form.phone || input.length > 11 || !input.all { it in '0'..'9' }) return
        prompt.value = MobilePrompt(phone = input)
    }

    fun editCode(input: String) {
        val form = prompt.value ?: return
        if (!form.editable || input.length > 6 || !input.all { it in '0'..'9' }) return
        prompt.value = MobilePrompt(form.phone, input)
    }

    fun remainingSeconds(): Int {
        val at = cooldownStart ?: return 0
        return ((SEND_INTERVAL - (now() - at)).coerceIn(0L, SEND_INTERVAL) + 999L).toInt() / 1000
    }

    /** The lazy native client may take time to load. Revalidate on the UI dispatcher immediately
     * before sending any input. A local initialization failure never consumes an SMS cooldown.
     */
    private suspend fun ready(waiting: MobilePrompt): Boolean {
        val loaded = try {
            prepare()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        } finally {
            if (preparing === waiting) preparing = null
        }
        currentCoroutineContext().ensureActive()
        if (prompt.value !== waiting) return false
        if (!available()) {
            release()
            return false
        }
        if (!loaded) prompt.value = MobilePrompt(waiting.phone, message = "无法加载在线服务，未发出请求，请重试")
        return loaded
    }

    fun sendCode() {
        val form = prompt.value ?: return
        if (!form.editable || !form.validPhone || remainingSeconds() > 0 || !available()) return
        val waiting = MobilePrompt(form.phone, step = MobileStep.SENDING, message = "正在发送验证码…")
        preparing = waiting
        prompt.value = waiting
        task = scope.launch {
            try {
                if (!ready(waiting)) return@launch
                cooldownStart = now()
                send(form.phone)
                ensureActive()
                if (prompt.value !== waiting) return@launch
                if (!current()) { release(); return@launch }
                cooldownStart = now()
                prompt.value = MobilePrompt(form.phone, message = "验证码已发送，请查看手机")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (prompt.value !== waiting) return@launch
                if (!current()) { release(); return@launch }
                // Keep the cooldown for an uncertain outcome, even if the user closes the window.
                if (e is ApiException.Denied || e is ApiException.InvalidInput ||
                    e is ApiException.Challenge || e is ApiException.Unconfigured) cooldownStart = null
                prompt.value = MobilePrompt(form.phone, message = mobileError(e, MobileStep.SENDING))
            } catch (_: LinkageError) {
                ensureActive()
                prompt.value = MobilePrompt(message = "当前设备无法加载在线服务")
            }
        }
    }

    private fun available() = !disposed && visible.value && current() && scope.isActive

    /** Once submitted, remove the code from the editable UI. Wait briefly for a paused dialog
     * before saving, and erase the opaque reply on success, failure, cancellation or timeout.
     */
    fun signIn() {
        val form = prompt.value ?: return
        if (!form.canSignIn || !available()) return
        val phone = form.phone
        val waiting = MobilePrompt(phone, step = MobileStep.CHECKING, message = "正在核对验证码…")
        preparing = waiting
        prompt.value = waiting
        task = scope.launch {
            var progress = waiting
            try {
                if (!ready(waiting)) return@launch
                val session = verify(phone, form.code)
                try {
                    ensureActive()
                    if (session.isEmpty()) throw ApiException.InvalidResponse()
                    // Main-dispatcher delays can pause in deep sleep. Recheck elapsedRealtime
                    // from receipt of the reply before allowing a resumed window to save it.
                    val received = now()
                    val resumed = withTimeoutOrNull(CONFIRMATION_LIMIT) { visible.first { it } }
                    ensureActive()
                    if (prompt.value !== waiting) return@launch
                    if (resumed != true || now() - received !in 0L until CONFIRMATION_LIMIT) {
                        if (current()) prompt.value = MobilePrompt(message = "登录确认超时，请重新登录")
                        else release()
                        return@launch
                    }
                    if (!available()) {
                        release()
                        return@launch
                    }
                    progress = MobilePrompt(step = MobileStep.SAVING, message = "正在安全保存登录信息…")
                    prompt.value = progress
                    accept(session)
                    registration?.closeLogin(this@MobileLogin)
                    prompt.value = null
                    visible.value = false
                } finally {
                    session.fill(0)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (prompt.value === progress) {
                    prompt.value = MobilePrompt(phone, message = mobileError(e, progress.step))
                }
            } catch (_: LinkageError) {
                ensureActive()
                prompt.value = MobilePrompt(message = "当前设备无法加载在线服务")
            }
        }
    }
}

/** Never show a raw exception, response message, login field or request address. */
internal fun mobileError(error: Exception, step: MobileStep): String {
    if (step == MobileStep.SAVING) return "无法安全保存登录信息，未切换账号"
    return when (error) {
        is ApiException.CodeInvalid -> "验证码不正确或已失效，请重新输入"
        is ApiException.CodeExpired -> "验证码已过期，请重新获取"
        is ApiException.MultipleAccounts -> "此号码关联多个账号，请改用扫码登录"
        is ApiException.Challenge -> "请先在酷狗官方客户端完成设备验证"
        is ApiException.RateLimited -> "操作次数受限，请稍后再试"
        is ApiException.Unconfigured -> "此版本未配置在线接口"
        is ApiException.Denied -> if (step == MobileStep.SENDING) "酷狗未接受验证码请求" else "登录未通过，请核对手机号和验证码"
        is ApiException.InvalidInput -> "请检查手机号和验证码"
        else -> when {
            step == MobileStep.SENDING -> "未确认发送结果，请先查看短信。不会自动重发。"
            error is ApiException.Timeout -> "登录请求超时，请稍后再试"
            error is ApiException.Network -> "无法连接酷狗，请检查网络"
            else -> "登录结果未确认，请稍后重试或使用扫码登录"
        }
    }
}
