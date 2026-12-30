package cn.flc.bk

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser

/** Only the verified subdirectory is mapped. A partial transfer cannot acquire a provider URI. */
class UpdateApkProvider : FileProvider()

// SHA-256 of the single release certificate pinned by sign-apks.ps1.
private const val CERTIFICATE = "06826ba2775e99b929c0b55be51c26159c18a2ff7741fd4fae537ff6b117c57c"
private const val SPEED_WINDOW_MS = 15_000L
private const val MIN_SPEED = 128 * 1024L
private val apkClient by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(30, TimeUnit.MINUTES)
        .build()
}

private class TransferIssue(message: String) : IOException(message)
private class StorageIssue(cause: Exception) : IOException("无法保存或读取更新包，请检查可用空间后重试", cause)

private inline fun <T> storage(block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw StorageIssue(e)
} catch (e: SecurityException) {
    throw StorageIssue(e)
}

internal data class UpdatePackage(
    val name: String, val version: String?, val code: Long, val signer: String?, val debug: Boolean
) {
    fun requireReleaseBuild() {
        if (name != "cn.flc.betterkugou" || debug || signer != CERTIFICATE)
            throw IOException("当前安装的应用与发布版签名不一致，无法覆盖更新。请保留原应用和数据。")
    }

    /** Check the exact current signer, never a former signer in a rotation history. */
    fun requireUpgrade(from: UpdatePackage, expected: String) {
        from.requireReleaseBuild()
        if (name != from.name || version != expected || debug) throw IOException("更新包的应用标识或版本与发布信息不符")
        if (signer != from.signer) throw IOException("更新包签名与当前应用不符，已阻止安装")
        if (code <= from.code) throw IOException("更新包版本号未高于当前应用，已阻止安装")
    }
}

/** Some Android 15 archive queries omit FLAG_DEBUGGABLE even for the installed debug APK.
 * Read the compiled manifest of the exact archive, never this process's own resources.
 */
private fun PackageManager.archiveDebuggable(archive: File, application: ApplicationInfo): Boolean {
    val info = ApplicationInfo(application).apply {
        sourceDir = archive.absolutePath
        publicSourceDir = sourceDir
    }
    val namespace = "http://schemas.android.com/apk/res/android"
    try {
        val resources = getResourcesForApplication(info)
        resources.assets.openXmlResourceParser("AndroidManifest.xml").use { xml ->
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType == XmlPullParser.START_TAG && xml.depth == 2 && xml.name == "application") {
                    val id = xml.getAttributeResourceValue(namespace, "debuggable", 0)
                    return if (id != 0) resources.getBoolean(id)
                    else xml.getAttributeBooleanValue(namespace, "debuggable", false)
                }
            }
        }
    } catch (e: Exception) {
        throw IOException("无法读取更新包的应用清单", e)
    }
    throw IOException("更新包未声明应用信息")
}

@Suppress("DEPRECATION")
@OptIn(ExperimentalStdlibApi::class)
internal fun PackageManager.updatePackage(archive: File? = null): UpdatePackage {
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val info: PackageInfo = try {
        if (archive == null) getPackageInfo("cn.flc.betterkugou", flags)
        else getPackageArchiveInfo(archive.path, flags) ?: throw IOException("无法读取更新包，安装包可能已损坏")
    } catch (e: PackageManager.NameNotFoundException) {
        throw IOException("无法读取当前安装版本", e)
    } catch (e: RuntimeException) {
        throw IOException("无法核验应用签名和版本", e)
    }
    val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
    val signer = signatures?.singleOrNull()?.let { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toHexString() }
    val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    val application = info.applicationInfo ?: throw IOException("无法读取安装包信息")
    return UpdatePackage(info.packageName, info.versionName, code, signer,
        application.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 ||
            archive != null && archiveDebuggable(archive, application))
}

private fun UpdateRelease.checkedAsset(): UpdateAsset {
    val item = asset ?: throw IOException("没有适用的安装包")
    if (item.size !in 1..MAX_UPDATE_APK_BYTES || !item.sha256.orEmpty().matches(Regex("[0-9a-f]{64}")) ||
        !validUpdateTag(tag) ||
        listOf("arm64-v8a", "x86_64", "universal").none { item.name == "BetterKuGou-Android-$version-$it.apk" })
        throw IOException("缺少有效的官方安装包信息")
    return item
}

/** File names depend only on an authenticated digest. Never follow aliases into other app data. */
private fun targetFile(cache: File, asset: UpdateAsset): File = storage {
    val root = File(cache.canonicalFile, "updates/verified")
    val file = File(root, "${asset.sha256}.apk")
    if (file != file.canonicalFile || !root.isDirectory && !root.mkdirs()) throw IOException("无效的更新缓存目录")
    file
}

/** AppUpdates serializes transfers across windows. On the next request only orphaned
 * temporary files and superseded APKs owned by this cache are eligible for collection.
 */
private fun pruneUpdates(target: File, installing: File?) {
    val verified = checkNotNull(target.parentFile)
    val stale = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
    fun removeOwned(directory: File, pattern: Regex, partial: Boolean) {
        directory.listFiles()?.forEach { file ->
            if (file == target || file == installing || !pattern.matches(file.name) ||
                !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return@forEach
            // Best effort. Android may have reclaimed the entry or the installer may still use it.
            if (partial || file.lastModified() < stale) file.delete()
        }
    }
    removeOwned(checkNotNull(verified.parentFile), Regex("fetch--?[0-9]+[.]apk"), true)
    removeOwned(verified, Regex("[0-9a-f]{64}[.]apk"), false)
}

@OptIn(ExperimentalStdlibApi::class)
private suspend fun File.matchesAsset(asset: UpdateAsset): Boolean {
    if (!isFile || length() != asset.size) return false
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    return storage {
        inputStream().use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > asset.size) return@use false
                digest.update(buffer, 0, count)
            }
            total == asset.size && digest.digest().toHexString() == asset.sha256
        }
    }
}

/** Bound bytes on the stream even for a chunked response. A sluggish official transfer can
 * yield to the mirror, except near completion where restarting would waste more bandwidth.
 */
private suspend fun Response.saveApk(file: File, expected: Long, counter: AtomicLong, progress: (Long) -> Unit) {
    if (code != 200) throw TransferIssue("更新包下载失败，服务器返回 HTTP $code")
    val body = body ?: throw TransferIssue("更新服务器未返回安装包")
    if (headers("Content-Type").any { it.contains("text/html", true) || it.contains("application/json", true) } ||
        headers("Content-Encoding").any { !it.equals("identity", true) } ||
        headers("Content-Length").any { it.toLongOrNull() != expected })
        throw TransferIssue("更新包响应与官方发布信息不符")
    val buffer = ByteArray(64 * 1024)
    val source = body.byteStream()
    var received = 0L
    var lastProgress = System.nanoTime()
    val output = storage { file.outputStream() }
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = source.read(buffer)
            if (count < 0) break
            received += count
            if (received > expected) throw TransferIssue("更新包超出官方发布大小")
            storage { output.write(buffer, 0, count) }
            counter.set(received)
            val now = System.nanoTime()
            if (received < expected && now - lastProgress >= 250_000_000L) {
                progress(received)
                lastProgress = now
            }
        }
    } finally {
        storage { output.close() }
    }
    if (received != expected) throw TransferIssue("更新包下载不完整")
}

/** A mirror is allowed on the first hop only. Redirects may go to the original asset or
 * a GitHub release CDN. The watchdog cancels the socket during both connect and body reads.
 */
private suspend fun transfer(
    calls: Call.Factory, original: String, prefix: String, file: File, expected: Long, fallback: Boolean,
    progress: (Long) -> Unit
) = coroutineScope {
    var url = prefix + original
    val deadline = System.nanoTime() + 15_000_000_000L
    repeat(6) {
        ensureActive()
        val request = Request.Builder().url(url).header("Accept", "application/octet-stream")
            .header("Accept-Encoding", "identity").header("User-Agent", "BetterKuGou-Android-Updater")
            .header("Cache-Control", "no-store").build()
        val call = calls.newCall(request)
        val headers = CompletableDeferred<Unit>()
        val counter = AtomicLong()
        val watchdog = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                val timeout = (deadline - System.nanoTime()) / 1_000_000
                withTimeoutOrNull(timeout) { headers.await() } ?: return@launch
                // Sample independently of read(), which may be blocked on a stalled socket.
                val minimum = MIN_SPEED * SPEED_WINDOW_MS / 1000
                var previous = 0L
                while (fallback && expected - previous > minimum) {
                    delay(SPEED_WINDOW_MS)
                    val received = counter.get()
                    if (expected - received > minimum && received - previous < minimum) return@launch
                    previous = received
                }
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            call.execute().use { response ->
                if (!response.isRedirect) {
                    headers.complete(Unit)
                    response.saveApk(file, expected, counter, progress)
                    return@coroutineScope
                }
                val next = response.header("Location")?.let(request.url::resolve)
                if (next == null || !isUpdateCdn(next) && !(prefix.isNotEmpty() && next.toString() == original))
                    throw TransferIssue("更新包跳转地址不受信任")
                url = next.toString()
            }
        } finally {
            watchdog.cancel()
        }
    }
    throw TransferIssue("更新包下载跳转次数过多")
}

/** Verify cache hits as strictly as new downloads. Only a transport or content failure
 * permits a retry via the mirror. Disk, signature, version and cancellation failures stop here.
 */
internal suspend fun prepareUpdateApk(
    cache: File, release: UpdateRelease, mirror: String, progress: (Long) -> Unit,
    calls: Call.Factory = apkClient, installing: File? = null, verify: (File) -> Unit
): File = withContext(Dispatchers.IO) {
    val asset = release.checkedAsset()
    val target = targetFile(cache, asset)
    pruneUpdates(target, installing)
    if (target.matchesAsset(asset)) {
        verify(target)
        ensureActive()
        progress(asset.size)
        return@withContext target
    }
    val temp = storage {
        if (target.exists() && (!target.isFile || !target.delete())) throw IOException("损坏的更新包无法替换")
        File.createTempFile("fetch-", ".apk", target.parentFile!!.parentFile)
    }
    try {
        val prefix = normalizeUpdateMirror(mirror).orEmpty()
        for (source in listOf("", prefix).distinct()) {
            ensureActive()
            progress(0L)
            try {
                transfer(calls, release.apkUrl, source, temp, asset.size, source.isEmpty() && prefix.isNotEmpty(), progress)
                if (!temp.matchesAsset(asset)) throw TransferIssue("更新包 SHA-256 校验失败，请重新下载")
                break
            } catch (e: IOException) {
                ensureActive()
                if (e is StorageIssue) throw e
                if (source.isNotEmpty() || prefix.isEmpty()) {
                    if (e is TransferIssue) throw e
                    throw IOException("更新包下载中断，请检查网络后重试", e)
                }
            }
        }
        ensureActive()
        verify(temp)
        ensureActive()
        storage {
            if (!temp.setReadOnly() || !temp.renameTo(target)) throw IOException("无法保存已核验的更新包")
        }
        progress(asset.size)
        target
    } finally {
        if (temp.exists() && !temp.delete()) throw IOException("无法清理临时更新包")
    }
}

private fun File.attributes(): BasicFileAttributes =
    Files.readAttributes(toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

/** Bind a single explicit installation to the file rechecked after confirmation. */
private class VerifiedApk(val file: File) {
    private val attributes = file.attributes()
    fun unchanged(candidate: File): Boolean {
        if (candidate != file || file.canonicalFile != file) return false
        val current = file.attributes()
        return current.isRegularFile && attributes.fileKey() == current.fileKey() &&
            attributes.size() == current.size() && attributes.lastModifiedTime() == current.lastModifiedTime()
    }
}

internal class UpdateApk(context: Context) {
    private val app = context.applicationContext
    private val prepared = AtomicReference<VerifiedApk?>(null)
    @Volatile private var installing: File? = null

    /** Reject development installs before spending bandwidth on an incompatible APK. */
    suspend fun download(release: UpdateRelease, mirror: String, progress: (Long) -> Unit): File =
        withContext(Dispatchers.IO) {
            prepared.set(null)
            val installed = app.packageManager.updatePackage()
            installed.requireReleaseBuild()
            prepareUpdateApk(app.cacheDir, release, mirror, progress, installing = installing) {
                app.packageManager.updatePackage(it).requireUpgrade(installed, release.version)
            }
        }

    /** Recheck the disk contents, package and installed version after the user's confirmation. */
    suspend fun validate(file: File, release: UpdateRelease) = withContext(Dispatchers.IO) {
        prepared.set(null)
        val asset = release.checkedAsset()
        if (file != targetFile(app.cacheDir, asset)) throw IOException("更新包位置已变化，请重新下载")
        val record = storage { VerifiedApk(file) }
        if (!file.matchesAsset(asset)) throw IOException("更新包校验失败，请重新下载")
        val pm = app.packageManager
        pm.updatePackage(file).requireUpgrade(pm.updatePackage(), release.version)
        ensureActive()
        if (!storage { record.unchanged(file) }) throw IOException("更新包已变化，请重新下载")
        prepared.set(record)
    }

    /** Returning from unknown-source settings never starts an install. The user must tap
     * again, which requires another validation and a new temporary read-only grant.
     */
    fun install(activity: Activity, file: File): String? {
        val approved = prepared.getAndSet(null) ?: return "请先重新核验安装包"
        if (activity.isFinishing || activity.isDestroyed) return "请在应用内重新点击安装"
        return try {
            if (!approved.unchanged(file)) throw IOException("更新包已变化，请重新下载")
            if (!activity.packageManager.canRequestPackageInstalls()) {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
                return "允许此来源安装应用后，请返回并再次点击安装"
            }
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            installing = file
            null
        } catch (_: ActivityNotFoundException) {
            "系统未提供应用安装或授权界面"
        } catch (_: SecurityException) {
            "系统不允许从此应用安装更新"
        } catch (e: IOException) {
            throw IOException("更新包已失效，请重新下载", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("无法向系统提供更新包，请重新下载", e)
        }
    }
}
