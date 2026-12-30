package cn.flc.bk

import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal const val MAX_UPDATE_APK_BYTES = 512L * 1024 * 1024
internal const val UPDATE_REPOSITORY = "FLC-Team/BKG-Android"
private const val API = "https://api.github.com/repos/$UPDATE_REPOSITORY/releases"
private const val RELEASES = "https://github.com/$UPDATE_REPOSITORY/releases"
private const val PAGE_LIMIT = 8L * 1024 * 1024
private const val SUMS_LIMIT = 64L * 1024
private const val SUMS = "SHA256SUMS.txt"
private val digestPattern = Regex("sha256:([a-fA-F0-9]{64})")
private val releaseClient by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
}

internal data class UpdateAsset(val id: Long, val name: String, val size: Long, val sha256: String?)

internal data class UpdateRelease(
    val id: Long, val tag: String, val notes: String, val publishedAt: String,
    val prerelease: Boolean, val asset: UpdateAsset?
) {
    val version get() = tag.removePrefix("v")
    val pageUrl get() = "$RELEASES/tag/$tag"
    val apkUrl get() = asset?.let { "$RELEASES/download/$tag/${it.name}" }.orEmpty()
}

internal data class ReleaseCheck(val release: UpdateRelease?, val mirror: Boolean, val channelEmpty: Boolean)

/** Metadata never redirects. Only fixed GitHub release files may move to these HTTPS hosts. */
internal fun isUpdateCdn(url: HttpUrl): Boolean =
    url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
        url.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com",
            "github-releases.githubusercontent.com")

private val versionPattern = Regex(
    """v?(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?"""
)
private val preNumber = Regex("pre([1-9][0-9]*)")

/** SemVer excludes build metadata. Android publishes pre1, pre2, …, pre10 as a numeric sequence. */
private class ReleaseVersion(val core: List<String>, val pre: List<String>) : Comparable<ReleaseVersion> {
    override fun compareTo(other: ReleaseVersion): Int {
        for (i in core.indices) {
            val byNumber = compareValuesBy(core[i], other.core[i], String::length, { it })
            if (byNumber != 0) return byNumber
        }
        if (pre.isEmpty() || other.pre.isEmpty()) return pre.isEmpty().compareTo(other.pre.isEmpty())
        for (i in 0 until minOf(pre.size, other.pre.size)) {
            val a = pre[i]
            val b = other.pre[i]
            if (a == b) continue
            val numericA = a.all(Char::isDigit)
            val numericB = b.all(Char::isDigit)
            if (numericA != numericB) return if (numericA) -1 else 1
            return if (numericA) compareValuesBy(a, b, String::length, { it }) else a.compareTo(b)
        }
        return pre.size.compareTo(other.pre.size)
    }
}

private fun version(tag: String): ReleaseVersion? {
    if (tag.length > 200) return null
    val parts = versionPattern.matchEntire(tag)?.groupValues ?: return null
    val suffix = parts[4]
    val sequence = preNumber.matchEntire(suffix)?.groupValues?.get(1)
    val pre = when {
        suffix.isEmpty() -> emptyList()
        sequence != null -> listOf("pre", sequence)
        else -> suffix.split('.')
    }
    if (pre.any { it.length > 1 && it.startsWith('0') && it.all(Char::isDigit) }) return null
    return ReleaseVersion(parts.subList(1, 4), pre)
}

internal fun validUpdateTag(tag: String) = version(tag) != null

private fun JSONObject.number(key: String): Long? = when (val value = opt(key)) {
    is Long -> value
    is Int -> value.toLong()
    else -> null
}?.takeIf { it > 0 }

private fun invalid(): Nothing = throw IOException("更新服务器返回的版本信息无效")
private fun mismatch(): Nothing = throw IOException("安装包与 GitHub 官方发布不一致，请重新检查更新")

private fun parseJson(bytes: ByteArray): Any = try {
    val reader = JSONTokener(bytes.toString(Charsets.UTF_8))
    val value = reader.nextValue()
    if (reader.nextClean() != '\u0000') invalid()
    value ?: invalid()
} catch (e: JSONException) {
    throw IOException("无法解析更新版本信息", e)
} catch (e: StackOverflowError) {
    throw IOException("更新版本信息嵌套过深", e)
}

private class ReleaseResponse(val data: ByteArray, val redirect: HttpUrl? = null)

/** Bound the decoded body even when there is no Content-Length. Keep cancellation attached
 * to the call until its response has been consumed and closed on the OkHttp thread.
 */
private suspend fun Call.read(limit: Long, json: Boolean): ReleaseResponse = suspendCancellableCoroutine { result ->
    result.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (result.isActive) result.resumeWithException(IOException("无法连接更新服务器，请稍后重试", e))
        }

        override fun onResponse(call: Call, response: Response) {
            val data = try {
                response.use {
                    if (!json && it.isRedirect) {
                        val next = it.header("Location")?.let(it.request.url::resolve)
                        if (next == null || !isUpdateCdn(next)) mismatch()
                        return@use ReleaseResponse(ByteArray(0), next)
                    }
                    if (it.code == 404 && it.request.url.toString().startsWith("$API?")) {
                        throw IOException("GitHub 暂未开放此仓库的发布列表（404），无法确认更新")
                    }
                    if (it.code != 200) throw IOException("更新服务器返回 HTTP ${it.code}")
                    val body = it.body ?: invalid()
                    val type = body.contentType()
                    if (json && (type?.type != "application" || type.subtype != "json" && !type.subtype.endsWith("+json"))) invalid()
                    if (body.contentLength() > limit) throw IOException("更新版本信息过大")
                    try {
                        val source = body.source()
                        if (source.request(limit + 1)) invalid()
                        ReleaseResponse(source.readByteArray())
                    } catch (e: IOException) {
                        throw IOException("更新数据过大或传输中断", e)
                    }
                }
            } catch (e: IOException) {
                if (result.isActive) result.resumeWithException(e)
                return
            }
            if (result.isActive) result.resume(data)
        }
    })
}

/** Discovery may use the configured accelerator. Package authentication never does. */
internal class UpdateReleases(
    val currentVersion: String, val abis: List<String>, private val calls: Call.Factory = releaseClient
) {
    private val supported = abis.filter { it == "arm64-v8a" || it == "x86_64" }.distinct()
    private val variants = if (supported.isEmpty()) emptyList() else supported + "universal"

    private suspend fun get(url: String, limit: Long, json: Boolean = true): ReleaseResponse {
        currentCoroutineContext().ensureActive()
        val request = Request.Builder().url(url).header("User-Agent", "BetterKuGou-Android-Updater")
            .header("Accept", if (json) "application/vnd.github+json" else "application/octet-stream")
            .header("Cache-Control", "no-store").build()
        return calls.newCall(request).read(limit, json)
    }

    /** Match only the names produced by sign-apks.ps1, including the version without its v. */
    private fun asset(raw: JSONObject, tag: String): UpdateAsset? {
        val name = raw.opt("name") as? String ?: return null
        val size = raw.number("size") ?: return null
        if (size > MAX_UPDATE_APK_BYTES || raw.opt("state") != "uploaded" ||
            raw.opt("browser_download_url") != "$RELEASES/download/$tag/$name") return null
        val hash = if (raw.isNull("digest")) null else
            digestPattern.matchEntire(raw.opt("digest") as? String ?: return null)?.groupValues?.get(1)?.lowercase()
                ?: return null
        return UpdateAsset(raw.number("id") ?: return null, name, size, hash)
    }

    private fun parseRelease(raw: JSONObject, beta: Boolean): Pair<ReleaseVersion, UpdateRelease>? {
        val id = raw.number("id") ?: invalid()
        val tag = raw.opt("tag_name") as? String ?: invalid()
        val files = raw.optJSONArray("assets") ?: invalid()
        val draft = raw.opt("draft") as? Boolean ?: invalid()
        val flagged = raw.opt("prerelease") as? Boolean ?: invalid()
        val parsed = version(tag) ?: return null
        val preview = flagged || parsed.pre.isNotEmpty()
        if (draft || !beta && preview) return null
        val prefix = "BetterKuGou-Android-${tag.removePrefix("v")}-"
        val names = variants.map { "$prefix$it.apk" }
        val packages = (0 until files.length()).mapNotNull {
            val file = files.optJSONObject(it) ?: return@mapNotNull null
            if ((file.opt("name") as? String) !in names) return@mapNotNull null
            asset(file, tag)
        }
        val chosen = packages.minByOrNull { names.indexOf(it.name) }
        return parsed to UpdateRelease(id, tag, (raw.opt("body") as? String).orEmpty().take(50_000),
            (raw.opt("published_at") as? String).orEmpty().take(64), preview, chosen)
    }

    private fun installed() = version(currentVersion) ?: throw IOException("无法识别当前应用版本")

    /** Do not mix partial results across sources. A newer release without a suitable APK
     * must not mask the newest version that this device can actually install.
     */
    private suspend fun pages(installed: ReleaseVersion, beta: Boolean, prefix: String): ReleaseCheck {
        var remaining = PAGE_LIMIT * 2
        var empty = true
        var best: Pair<ReleaseVersion, UpdateRelease>? = null
        var compatible: Pair<ReleaseVersion, UpdateRelease>? = null
        for (page in 1..10) {
            val bytes = get("$prefix$API?per_page=100&page=$page", minOf(PAGE_LIMIT, remaining)).data
            remaining -= bytes.size
            val rows = parseJson(bytes) as? JSONArray ?: invalid()
            if (rows.length() > 100) invalid()
            for (index in 0 until rows.length()) {
                currentCoroutineContext().ensureActive()
                val candidate = parseRelease(rows.optJSONObject(index) ?: invalid(), beta) ?: continue
                empty = false
                if (candidate.first <= installed) continue
                if (best == null || candidate.first > best.first) best = candidate
                if (candidate.second.asset != null && (compatible == null || candidate.first > compatible.first)) {
                    compatible = candidate
                }
            }
            if (rows.length() < 100) return ReleaseCheck((compatible ?: best)?.second, prefix.isNotEmpty(), empty)
        }
        throw IOException("更新版本分页超过限制")
    }

    /** An empty or stale fallback directory cannot establish that the app is up to date. */
    suspend fun check(beta: Boolean, mirror: String): ReleaseCheck = withContext(Dispatchers.Default) {
        val installed = installed()
        try {
            pages(installed, beta, "")
        } catch (official: IOException) {
            currentCoroutineContext().ensureActive()
            val fallback = try {
                pages(installed, beta, mirror)
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                throw IOException("${official.message}，加速源也未能取得发布列表", official).apply { addSuppressed(failure) }
            }
            if (fallback.release == null) throw IOException("${official.message}，加速源结果不足以确认是否为最新版", official)
            fallback
        }
    }

    /** Older releases may only publish SHA256SUMS.txt. Require that exact official file,
     * validate its size and optional GitHub digest, then match one unambiguous APK row.
     */
    private suspend fun checksum(raw: JSONObject, tag: String, name: String): String {
        val files = raw.optJSONArray("assets") ?: mismatch()
        val description = (0 until files.length()).mapNotNull { files.optJSONObject(it) }
            .singleOrNull { it.opt("name") == SUMS }
        val manifest = description?.let { asset(it, tag) }?.takeIf { it.size <= SUMS_LIMIT }
            ?: throw IOException("GitHub 官方发布未提供可用的 SHA-256 校验值")
        var url = "$RELEASES/download/$tag/$SUMS"
        for (step in 0..5) {
            val result = get(url, manifest.size, json = false)
            if (result.redirect != null) {
                url = result.redirect.toString()
                continue
            }
            if (result.data.size.toLong() != manifest.size) mismatch()
            if (manifest.sha256 != null) {
                val hash = MessageDigest.getInstance("SHA-256").digest(result.data).joinToString("") { "%02x".format(it) }
                if (hash != manifest.sha256) mismatch()
            }
            val pattern = Regex("""([0-9a-fA-F]{64}) [ *](.+)""")
            return result.data.toString(Charsets.UTF_8).lineSequence().mapNotNull { pattern.matchEntire(it) }
                .singleOrNull { it.groupValues[2] == name }?.groupValues?.get(1)?.lowercase()
                ?: throw IOException("GitHub 官方校验清单未能唯一匹配安装包")
        }
        throw IOException("GitHub 官方校验清单跳转次数过多")
    }

    /** Obtain the trust anchor directly from GitHub, including before cache reuse. */
    suspend fun verify(release: UpdateRelease, beta: Boolean): UpdateRelease = withContext(Dispatchers.Default) {
        val expected = release.asset ?: mismatch()
        val parsed = version(release.tag) ?: mismatch()
        if (parsed <= installed() || !beta && (release.prerelease || parsed.pre.isNotEmpty())) mismatch()
        val raw = try {
            parseJson(get("$API/tags/${release.tag}", PAGE_LIMIT).data) as? JSONObject ?: invalid()
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw IOException("无法向 GitHub 核验安装包发布信息，${e.message}", e)
        }
        val official = parseRelease(raw, beta)?.second ?: mismatch()
        val found = official.asset ?: mismatch()
        if (official.tag != release.tag || official.id != release.id || official.prerelease != release.prerelease ||
            expected.name != found.name || expected.id != found.id || expected.size != found.size) mismatch()
        val digest = found.sha256 ?: checksum(raw, official.tag, found.name)
        if (expected.sha256 != null && expected.sha256 != digest) mismatch()
        official.copy(asset = found.copy(sha256 = digest))
    }
}
