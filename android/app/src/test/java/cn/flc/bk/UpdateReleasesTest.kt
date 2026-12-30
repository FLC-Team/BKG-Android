package cn.flc.bk

import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdateReleasesTest {
    private val mirror = "https://mirror.example.org/"
    private val api = "https://api.github.com/repos/FLC-Team/BKG-Android/releases"
    private val first = "$api?per_page=100&page=1"
    private val pkg = "https://github.com/FLC-Team/BKG-Android/releases"
    private val hash = "ab".repeat(32)
    private val client = OkHttpClient()
    private val urls = mutableListOf<String>()

    /** Exercise the real request, response and parser code without outbound traffic. */
    private fun updates(
        current: String = "0.90.1-pre1", abis: List<String> = listOf("arm64-v8a"),
        reply: (String) -> Reply
    ) = UpdateReleases(current, abis, object : Call.Factory {
        override fun newCall(request: Request): Call = object : Call by client.newCall(request) {
            override fun enqueue(responseCallback: Callback) {
                val url = request.url.toString()
                urls.add(url)
                val data = reply(url)
                val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(data.code).message("test").body(data.text.toResponseBody(data.type.toMediaType()))
                data.location?.let { response.header("Location", it) }
                responseCallback.onResponse(this, response.build())
            }
        }
    })

    private data class Reply(
        val text: String, val code: Int = 200, val type: String = "application/json", val location: String? = null
    )

    private fun asset(tag: String, name: String, size: Int = 123) = JSONObject()
        .put("id", 4000000000L).put("name", name).put("size", size).put("state", "uploaded")
        .put("digest", "sha256:$hash").put("browser_download_url", "$pkg/download/$tag/$name")

    private fun release(tag: String, vararg abis: String): JSONObject {
        val files = JSONArray()
        for ((i, abi) in abis.withIndex()) {
            val name = "BetterKuGou-Android-${tag.removePrefix("v")}-$abi.apk"
            files.put(asset(tag, name).put("id", 4000000000L + i))
        }
        return JSONObject().put("id", 2704).put("tag_name", tag).put("assets", files)
            .put("draft", false).put("prerelease", false).put("body", "<b>纯文本</b>")
            .put("published_at", "2026-12-31T00:00:00Z")
    }

    private suspend fun rejected(reason: String = "", block: suspend () -> Unit) {
        try {
            block()
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message, e.message.orEmpty().contains(reason))
        }
    }

    @Test fun channelUsesBothFlagsAndSemanticVersionIncludingAndroidPreNumbers() = runBlocking {
        val list = JSONArray()
            .put(release("v4.0.0", "universal").put("draft", true))
            .put(release("v5.1.01", "universal"))
            .put(release("v1.0.0-rc.01", "universal"))
            .put(release("v0.90.1-pre10", "universal", "arm64-v8a"))
            .put(release("v0.90.1-pre2", "arm64-v8a"))
        val service = updates { Reply(list.toString()) }
        assertEquals(ReleaseCheck(null, false, true), service.check(false, mirror))
        val preview = checkNotNull(service.check(true, mirror).release)
        assertEquals("0.90.1-pre10", preview.version)
        assertTrue(preview.prerelease)
        assertEquals(4000000001L, preview.asset?.id)
        assertEquals("$pkg/tag/v0.90.1-pre10", preview.pageUrl)
        assertEquals("$pkg/download/v0.90.1-pre10/BetterKuGou-Android-0.90.1-pre10-arm64-v8a.apk", preview.apkUrl)
        list.put(release("v0.90.1", "universal"))
        list.put(release("v0.90.2", "universal").put("prerelease", true))
        assertEquals("0.90.1", service.check(false, mirror).release?.version)
        assertEquals("0.90.2", service.check(true, mirror).release?.version)
        assertFalse(service.check(false, mirror).channelEmpty)
        assertTrue(urls.all { it == first })
    }

    @Test fun pagesPickCompatibleBeforeNewerMissingPackageAndRespectSupportedAbis() = runBlocking {
        val page = JSONArray()
        repeat(99) { page.put(release("v0.89.0")) }
        page.put(release("v0.92.0", "x86_64"))
        val service = updates("0.90.1-dev") {
            if (it == first) Reply(page.toString()) else Reply("[${release("v0.91.0", "universal")}]")
        }
        assertEquals("0.91.0", service.check(false, mirror).release?.version)
        assertEquals(listOf(first, "$api?per_page=100&page=2"), urls)
        val only = release("v0.92.0", "x86_64", "universal")
        val unsupported = updates(abis = listOf("armeabi-v7a")) { Reply("[$only]") }.check(true, mirror)
        assertEquals("0.92.0", unsupported.release?.version)
        assertNull(unsupported.release?.asset)
        assertEquals("", unsupported.release?.apkUrl)
        val x86 = updates(abis = listOf("x86_64")) { Reply("[$only]") }.check(true, mirror)
        assertTrue(x86.release!!.apkUrl.endsWith("-x86_64.apk"))
    }

    @Test fun olderReleasesAndBuildMetadataNeverOfferDowngradesOrEqualVersions() = runBlocking {
        val list = JSONArray().put(release("v1.0.0+new")).put(release("v1.0.0-pre9", "arm64-v8a"))
        assertEquals(ReleaseCheck(null, false, false),
            updates("1.0.0+old") { Reply(list.toString()) }.check(true, mirror))
        rejected("当前应用版本") { updates("unrecognized") { Reply("[]") }.check(true, mirror) }
        assertEquals(listOf(first), urls)
    }

    @Test fun mirrorRestartsAtPageOneAndCannotReportUpToDateWhenGithubFailed() = runBlocking {
        val page = JSONArray()
        repeat(100) { page.put(release("v2.0.0", "arm64-v8a")) }
        val service = updates { url -> when (url) {
            first -> Reply(page.toString())
            mirror + first -> Reply("[${release("v1.0.0", "arm64-v8a")}]")
            else -> Reply("", 503)
        } }
        val result = service.check(true, mirror)
        assertTrue(result.mirror)
        assertEquals("1.0.0", result.release?.version)
        assertEquals(listOf(first, "$api?per_page=100&page=2", mirror + first), urls)
        for (fallback in listOf(Reply("[]"), Reply("", 403), Reply("not json"))) {
            rejected("404") {
                updates { if (it == first) Reply("", 404) else fallback }.check(true, mirror)
            }
        }
    }

    @Test fun metadataRejectsRedirectsWrongTypesTruncationAndUnboundedPagination() = runBlocking {
        for (bad in listOf(Reply("[]", 302, location = "https://github.com/"), Reply("[]", type = "text/html"),
            Reply("[] junk"), Reply("[{}]"), Reply("["))) {
            rejected { updates { bad }.check(true, mirror) }
        }
        assertTrue(urls.all { it == first || it == mirror + first })
        val page = JSONArray()
        repeat(100) { page.put(release("v1.0.0")) }
        val full = Reply(page.toString())
        urls.clear()
        rejected("分页") { updates { full }.check(true, mirror) }
        assertEquals(20, urls.size)
    }

    @Test fun verificationIsOfficialOnlyAndBindsReleaseAssetAndDigest() = runBlocking {
        val original = release("v1.0.0", "arm64-v8a")
        val service = updates { url -> when (url) {
            first -> Reply("", 503)
            mirror + first -> Reply("[$original]")
            "$api/tags/v1.0.0" -> Reply(original.toString())
            else -> Reply("", 404)
        } }
        val item = checkNotNull(service.check(false, mirror).release)
        assertEquals(hash, service.verify(item, false).asset?.sha256)
        val apk = checkNotNull(item.asset)
        for (changed in listOf(item.copy(id = 12), item.copy(tag = "v1.1.0"), item.copy(prerelease = true),
            item.copy(asset = apk.copy(id = 12)), item.copy(asset = apk.copy(size = 4)),
            item.copy(asset = apk.copy(name = "other.apk")), item.copy(asset = apk.copy(sha256 = "c".repeat(64))))) {
            rejected { service.verify(changed, false) }
        }
        val file = original.getJSONArray("assets").getJSONObject(0)
        val saved = JSONObject(file.toString())
        for ((key, value) in listOf("browser_download_url" to "https://wrong.example/file.apk",
            "digest" to "invalid", "state" to "new", "size" to MAX_UPDATE_APK_BYTES + 1)) {
            file.put(key, value)
            rejected { service.verify(item, true) }
            file.put(key, saved.get(key))
        }
        assertTrue(urls.drop(2).all { it.startsWith("$api/tags/") })
    }

    @Test fun officialChecksumFileCanSupplyMissingDigestOnlyViaAllowedCdn() = runBlocking {
        val raw = release("v1.0.0", "universal")
        val files = raw.getJSONArray("assets")
        val file = files.getJSONObject(0)
        file.remove("digest")
        val text = "$hash  ${file.getString("name")}\r\n"
        val manifest = asset("v1.0.0", "SHA256SUMS.txt", text.length)
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        manifest.put("digest", "sha256:$digest").put("id", 42)
        var cdn = "https://release-assets.githubusercontent.com/checksums"
        val service = updates { url -> when (url) {
            first -> Reply("[$raw]")
            "$api/tags/v1.0.0" -> Reply(raw.toString())
            "$pkg/download/v1.0.0/SHA256SUMS.txt" -> Reply("", 302, location = cdn)
            else -> Reply(text, type = "text/plain")
        } }
        val candidate = checkNotNull(service.check(false, mirror).release)
        assertNull(candidate.asset?.sha256)
        rejected("SHA-256") { service.verify(candidate, false) }
        files.put(manifest)
        assertEquals(hash, service.verify(candidate, false).asset?.sha256)
        assertEquals(cdn, urls.last())
        manifest.put("digest", "sha256:$hash")
        rejected { service.verify(candidate, false) }
        cdn = "https://github.com/unrelated"
        rejected { service.verify(candidate, false) }
        assertFalse(urls.contains(cdn))
        assertFalse(isUpdateCdn("http://objects.githubusercontent.com/file".toHttpUrl()))
    }

    @Test fun cancellationAbortsIoWithoutStartingFallback() = runBlocking {
        val pending = CompletableDeferred<Call>()
        val service = UpdateReleases("1.0.0", listOf("arm64-v8a"), object : Call.Factory {
            override fun newCall(request: Request): Call = object : Call by client.newCall(request) {
                override fun enqueue(responseCallback: Callback) {
                    urls.add(request.url.toString())
                    pending.complete(this)
                }
            }
        })
        val job = launch { service.check(false, mirror) }
        val call = withTimeout(3000) { pending.await() }
        job.cancelAndJoin()
        assertTrue(call.isCanceled())
        assertEquals(listOf(first), urls)
    }
}
