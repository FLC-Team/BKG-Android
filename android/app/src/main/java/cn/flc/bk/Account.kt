package cn.flc.bk

import android.content.Context
import android.graphics.Bitmap
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import androidx.compose.ui.platform.LocalContext
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.bk_core.BkClient
import uniffi.bk_core.ApiException
import uniffi.bk_core.Profile

/** Separate Android Keystore entries and authenticated purposes. Logout retires only LOGIN. */
internal enum class RecordPurpose(val alias: String) {
    LOGIN("bk.account.v1"), INSTALLATION("bk.installation.v1")
}
private const val KEYSTORE = "AndroidKeyStore"
private const val SESSION_LIMIT = 64 * 1024
private const val IV_LENGTH = 12
private const val TAG_BYTES = 16
internal const val RECORD_OVERHEAD = 1 + IV_LENGTH + TAG_BYTES

/** A single version byte followed by the provider-generated IV and authenticated ciphertext. */
internal fun sealSession(bytes: ByteArray, key: SecretKey, purpose: RecordPurpose = RecordPurpose.LOGIN): ByteArray {
    require(bytes.size in 1..SESSION_LIMIT)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key)
    check(cipher.iv.size == IV_LENGTH)
    cipher.updateAAD(purpose.alias.toByteArray())
    return byteArrayOf(1) + cipher.iv + cipher.doFinal(bytes)
}

internal fun openSession(data: ByteArray, key: SecretKey, purpose: RecordPurpose = RecordPurpose.LOGIN): ByteArray {
    require(data.size in (RECORD_OVERHEAD + 1)..(RECORD_OVERHEAD + SESSION_LIMIT) && data[0] == 1.toByte())
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, data, 1, IV_LENGTH))
    cipher.updateAAD(purpose.alias.toByteArray())
    return cipher.doFinal(data, 1 + IV_LENGTH, data.size - 1 - IV_LENGTH)
}

private fun keyStore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

/** Create a key only during explicit enrollment or login. Never replace a missing restore key. */
internal fun recordKey(purpose: RecordPurpose, create: Boolean): SecretKey {
    val key = keyStore().getKey(purpose.alias, null) as? SecretKey
    if (key != null) return key
    check(create)
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
    generator.init(
        KeyGenParameterSpec.Builder(purpose.alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
    )
    return generator.generateKey()
}

private fun Context.sessionFile() = AtomicFile(File(noBackupFilesDir, "account.v1"))

/** Bound allocations even if a truncated or oversized file survived an interrupted update. */
private fun java.io.FileInputStream.readSession(): ByteArray = use { input ->
    val size = input.channel.size()
    require(size in (RECORD_OVERHEAD + 1L)..(SESSION_LIMIT + RECORD_OVERHEAD).toLong())
    val bytes = ByteArray(size.toInt())
    java.io.DataInputStream(input).readFully(bytes)
    check(input.read() == -1)
    bytes
}

/** Verify the encrypted record before replacing the active login. AtomicFile.finishWrite
 * has no status, and a read failure after it returns can leave a different user on disk.
 * The account lock serializes this with restore and logout, including legacy .bak recovery.
 */
internal fun storeSession(file: File, data: ByteArray) {
    check(Files.notExists(File(file.parentFile, file.name + ".bak").toPath()))
    val staging = File(file.parentFile, file.name + ".new")
    try {
        staging.outputStream().use { output ->
            output.write(data)
            output.fd.sync()
        }
        if (!staging.inputStream().readSession().contentEquals(data)) {
            throw java.io.IOException("Account write incomplete")
        }
        Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (failure: Exception) {
        try {
            Files.deleteIfExists(staging.toPath())
        } catch (cleanup: Exception) {
            failure.addSuppressed(cleanup)
        }
        throw failure
    }
}

/** Neither a stale encrypted file nor a leftover key alone can restore the login. Attempt
 * both removals before switching the UI. An expired session must never remain active.
 */
internal fun retireLogin(
    expired: Boolean, clearFile: () -> Unit, clearKey: () -> Unit,
    failed: (Exception) -> Unit, publishGuest: () -> Unit
): String? {
    fun clear(action: () -> Unit) = try {
        action()
        true
    } catch (e: Exception) {
        failed(e)
        false
    }
    val fileGone = clear(clearFile)
    val keyGone = clear(clearKey)
    if (fileGone || keyGone || expired) publishGuest()
    return when {
        !fileGone && !keyGone && expired -> "登录已失效，但本机凭证清理失败，重启后可能再次尝试恢复"
        !fileGone && !keyGone -> "未能清除本机凭证，请检查设备存储后重新退出"
        !fileGone || !keyGone -> "已退出当前会话，但本机登录信息清理未完成"
        expired -> "登录已失效，请重新登录"
        else -> null
    }
}

/** Publish both fields together, including a replacement login for the same user. */
internal class Login(val client: BkClient, val profile: Profile)

object Account {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val mutableLogin = MutableStateFlow<Login?>(null)
    private val feedback = MutableStateFlow<String?>(null)
    private var waitingForReceipt = false
    private var app: android.app.Application? = null
    internal val login: StateFlow<Login?> = mutableLogin.asStateFlow()
    val client get() = login.value?.client
    internal val message = feedback.asStateFlow()

    private fun publish(next: Login?) {
        val old = client
        waitingForReceipt = false
        mutableLogin.value = next
        feedback.value = null
        old?.close()
    }

    /** Read and authenticate the local session before loading the native client. A guest with
     * no session can already open the local library while online capabilities initialize.
     */
    fun restore(context: android.app.Application, recovering: Boolean = false, guest: () -> BkClient): Boolean {
        synchronized(lock) {
            app = context
            if (client != null || recovering && !waitingForReceipt) return false
            try {
                val data = context.sessionFile().openRead().readSession()
                val bytes = openSession(data, recordKey(RecordPurpose.LOGIN, create = false))
                try {
                    activate(guest(), bytes)
                } finally {
                    bytes.fill(0)
                }
            } catch (_: ApiException.SessionUnconfirmed) {
                waitingForReceipt = true
                feedback.value = "未能核对登录时的设备身份，已保留凭证并暂停恢复账号。重新登录成功后会替换原登录。"
            } catch (_: FileNotFoundException) {
                // First run and explicit logout both intentionally have no session file.
            } catch (e: Exception) {
                Log.w("Account", "restore failed: " + e.javaClass.simpleName)
                feedback.value = "无法恢复本机登录信息，可重新登录"
            }
            return waitingForReceipt
        }
    }

    private inline fun activate(guest: BkClient, bytes: ByteArray, beforePublish: () -> Unit = {}) {
        val next = guest.withSession(bytes)
        try {
            val profile = next.profile()
            check(profile.userId.isNotBlank())
            beforePublish()
            publish(Login(next, profile))
        } catch (e: Exception) {
            next.close()
            throw e
        }
    }

    /** Reject a stale login result if another login or logout has already changed the active client. */
    internal suspend fun accept(context: Context, expected: BkClient?, guest: BkClient, bytes: ByteArray) =
        withContext(Dispatchers.IO) {
            val request = currentCoroutineContext()
            synchronized(lock) {
                request.ensureActive()
                check(client === expected)
                activate(guest, bytes) {
                    val data = sealSession(bytes, recordKey(RecordPurpose.LOGIN, create = true))
                    request.ensureActive()
                    storeSession(context.sessionFile().baseFile, data)
                }
            }
        }

    /** Only the independently confirmed SessionExpired result may trigger this callback. */
    fun expired(client: BkClient) = remove(client, expired = true)

    internal fun remove(expected: BkClient, expired: Boolean = false) {
        scope.launch {
            synchronized(lock) {
                if (client !== expected) return@synchronized
                val context = checkNotNull(app)
                feedback.value = retireLogin(
                    expired,
                    clearFile = {
                        context.sessionFile().delete()
                        Files.deleteIfExists(File(context.noBackupFilesDir, "account.v1.new").toPath())
                        for (name in listOf("account.v1", "account.v1.bak")) {
                            check(java.nio.file.Files.notExists(File(context.noBackupFilesDir, name).toPath()))
                        }
                    },
                    clearKey = {
                        val store = keyStore()
                        store.deleteEntry(RecordPurpose.LOGIN.alias)
                        check(!store.containsAlias(RecordPurpose.LOGIN.alias))
                    },
                    failed = { Log.w("Account", "clear failed: " + it.javaClass.simpleName) },
                    publishGuest = { publish(null) }
                )
            }
        }
    }
}

private fun qrBitmap(url: String): Bitmap {
    val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 480, 480)
    val pixels = IntArray(matrix.width * matrix.height) { i ->
        if (matrix[i % matrix.width, i / matrix.width]) 0xff101828.toInt() else 0xffffffff.toInt()
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

/** The challenge belongs to the current account's browser. Only this resumed secure
 * window may advance it. No bitmap, key or login result enters saved instance state.
 */
@Composable
internal fun ScanLogin(scan: LoginScan) {
    val state by scan.state.collectAsStateWithLifecycle()
    val prompt = state ?: return
    val context = LocalContext.current
    LifecycleResumeEffect(scan) {
        scan.visible(true)
        onPauseOrDispose { scan.visible(false) }
    }
    val url = prompt.url
    var image by remember(url) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url) {
        if (url != null) {
            try {
                image = withContext(Dispatchers.Default) { qrBitmap(url) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Account", "QR display failed: " + e.javaClass.simpleName)
                scan.renderFailed(url)
            }
        }
    }
    PaneLoginDialog(
        onDismissRequest = scan::dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("酷狗音乐登录") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                val bitmap = image
                if (bitmap != null) {
                    Image(bitmap.asImageBitmap(), "酷狗登录二维码", Modifier.widthIn(max = 244.dp).fillMaxWidth().aspectRatio(1f))
                } else if (!prompt.retry) CircularProgressIndicator()
                Text(prompt.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        },
        confirmButton = {
            val challenge = prompt.challenge
            if (challenge != null) {
                Button(onClick = { scan.openKugou(challenge, context::openKugouLogin) }) {
                    Text("打开酷狗音乐")
                }
            } else if (prompt.retry) TextButton(scan::start) { Text("刷新二维码") }
        },
        dismissButton = { TextButton(scan::dismiss, enabled = !prompt.saving) { Text("取消") } }
    )
}

/** Keep the avatar scoped to this login and use the bundled artwork for guests or a failed load. */
@Composable
internal fun AccountAvatar(model: BrowseModel, modifier: Modifier) {
    val avatar = model.profile?.avatar.orEmpty()
    val context = LocalContext.current
    val request = remember(context, avatar, model.session) {
        ImageRequest.Builder(context).data(if (avatar.startsWith("https://")) avatar else R.drawable.logo)
            .diskCachePolicy(CachePolicy.DISABLED).memoryCachePolicy(CachePolicy.DISABLED)
            .error(R.drawable.logo).build()
    }
    AsyncImage(request, null, modifier.clip(CircleShape))
}

/** Keep the menu tied to its original login. The shared editor and logout prompt
 * replace the sheet, so backing out cannot activate another account action.
 */
@Composable
internal fun RailAccountMenu(
    model: BrowseModel, dismiss: () -> Unit, profile: () -> Unit, settings: () -> Unit
) {
    val target = remember { model.session }
    val login by Account.login.collectAsStateWithLifecycle()
    if (target == null || model.session !== target || login?.client !== target) {
        LaunchedEffect(Unit) { dismiss() }
        return
    }
    var logout by remember { mutableStateOf(false) }
    if (logout) {
        LogoutDialog(target, dismiss)
        return
    }
    fun current() = Account.client === target && Catalog.active.value?.login?.client === target
    fun open(action: () -> Unit) {
        dismiss()
        if (current()) action()
    }
    val actions = model.actions
    ActionSheet("账号", dismiss) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AccountAvatar(model, Modifier.size(44.dp))
            Text((actions?.profile?.nickname ?: model.profile?.nickname).orEmpty().ifBlank { "已登录" },
                style = MaterialTheme.typography.titleMedium, maxLines = 2)
        }
        MenuGrid(buildList {
            if (actions != null && !model.disconnected) {
                val label = if (actions.pendingProfile == null) "编辑资料" else "核对上次资料修改"
                add(MenuAction(label, MenuIcons.edit, enabled = !actions.busy && !actions.editing) {
                    open {
                        if (actions.busy || actions.editing || model.disconnected) return@open
                        actions.editing = true
                        model.accountAction { loadProfile() }
                    }
                })
            }
            add(MenuAction(SettingsGroup.Profile.title, SettingsGroup.Profile.icon) { open(profile) })
            add(MenuAction("设置", Icons.Default.Settings) { open(settings) })
        })
        MenuRow(MenuAction("退出登录", Icons.AutoMirrored.Filled.ExitToApp, destructive = true) {
            if (current()) logout = true else dismiss()
        })
    }
}

@Composable
fun AccountSection(model: BrowseModel) {
    val profile = model.profile
    val registration by Catalog.registration.state.collectAsStateWithLifecycle()
    val signingIn by Catalog.registration.loginOpen.collectAsStateWithLifecycle()
    val message by Account.message.collectAsState()
    var logout by remember { mutableStateOf<BkClient?>(null) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (profile?.avatar?.startsWith("https://") == true) AccountAvatar(model, Modifier.size(44.dp))
            Text(
                (model.actions?.profile?.nickname ?: profile?.nickname)?.ifBlank { "已登录" } ?: "访客",
                Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 2
            )
            if (registration != RegistrationStatus.LOCAL_FAILURE) {
                LoginButtons(profile != null, !registration.busy && !signingIn,
                    model.loginScan::start, model.mobileLogin::start)
            }
            if (profile != null) TextButton({ logout = model.session }) { Text("退出") }
        }
        if (profile == null && !model.historyPreference.saving && model.historyPreference.enabled) {
            Text("登录后将同步新听的在线歌曲，可在“播放偏好”中关闭。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (profile == null || registration != RegistrationStatus.NEW) {
            RegistrationRow(registration, guest = profile == null, signingIn, model::registerInstallation)
        }
        AccountOptions(model)
    }
    logout?.let { target -> LogoutDialog(target) { logout = null } }
}

/** Account.remove rechecks this exact client under the account lock. */
@Composable
private fun LogoutDialog(target: BkClient, dismiss: () -> Unit) {
    PaneAlertDialog(
        onDismissRequest = dismiss,
        scrollBody = true, warning = true,
        title = { Text("退出酷狗账号？") },
        text = { Text("清除本机登录凭证，保留本地音乐和外观。") },
        confirmButton = { TextButton({ Account.remove(target); dismiss() }) { Text("退出登录") } },
        dismissButton = { TextButton(dismiss) { Text("取消") } }
    )
}
