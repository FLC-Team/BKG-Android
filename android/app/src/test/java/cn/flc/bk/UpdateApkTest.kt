package cn.flc.bk

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** No network or credentials. The temporary directory stands in for Context.cacheDir. */
@OptIn(ExperimentalStdlibApi::class)
class UpdateApkTest {
    @get:Rule val temp = TemporaryFolder()
    private val bytes = ByteArray(170_000) { it.toByte() }
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private val asset = UpdateAsset(12, "BetterKuGou-Android-1.2.3-pre2-universal.apk", bytes.size.toLong(), hash)
    private val release = UpdateRelease(1, "v1.2.3-pre2", "", "", true, asset)
    private val mirror = "https://mirror.example.org/"
    private val client = OkHttpClient()
    private val urls = mutableListOf<String>()
    private val progress = mutableListOf<Long>()

    @After fun restoreWritableForWindows() {
        temp.root.walk().filter { it.isFile }.forEach { it.setWritable(true) }
    }

    private fun calls(reply: Response.Builder.(String) -> Unit): Call.Factory = object : Call.Factory {
        override fun newCall(request: Request): Call = object : Call by client.newCall(request) {
            override fun execute(): Response {
                val url = request.url.toString()
                urls.add(url)
                assertEquals("identity", request.header("Accept-Encoding"))
                return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(bytes.toResponseBody()).apply { reply(url) }.build()
            }
        }
    }

    private fun fetch(
        calls: Call.Factory, version: UpdateRelease = release, installing: File? = null,
        verify: (File) -> Unit = { assertArrayEquals(bytes, it.readBytes()) }
    ) = runBlocking { prepareUpdateApk(temp.root, version, mirror, { progress.add(it) }, calls, installing, verify) }

    @Test fun officialRedirectCacheAndLocalReverificationUseTheSameDigest() {
        val cdn = "https://release-assets.githubusercontent.com/example"
        val file = fetch(calls { if (it == release.apkUrl) code(302).header("Location", cdn) })
        assertEquals(listOf(release.apkUrl, cdn), urls)
        assertEquals(0L, progress.first())
        assertEquals(asset.size, progress.last())
        assertEquals(File(temp.root, "updates/verified/$hash.apk").canonicalFile, file)
        val cached = fetch(calls { fail("unexpected cache miss") }, release.copy(tag = release.version))
        assertEquals(file, cached)
        assertTrue(file.setWritable(true))
        file.writeBytes(bytes.reversedArray())
        assertEquals(file, fetch(calls {}))
        assertEquals(3, urls.size)
        assertThrows(IOException::class.java) { fetch(calls { fail("unexpected cache miss") }) { throw IOException() } }
    }

    @Test fun untrustedRedirectWrongSizeAndCorruptionRetryOnlyAtTheConfiguredMirror() {
        val failures: List<Response.Builder.() -> Unit> = listOf(
            { code(302).header("Location", "https://release-assets.githubusercontent.com.evil.org/test") },
            { code(307).header("Location", "http://objects.githubusercontent.com/download") },
            { code(302).header("Location", mirror) },
            { code(500) }, { header("Content-Type", "text/html") },
            { header("Content-Encoding", "gzip") }, { header("Content-Length", "999") },
            { body(bytes.copyOf(bytes.size - 1).toResponseBody()) },
            { body(bytes.copyOf(bytes.size + 1).toResponseBody()) },
            { body(bytes.reversedArray().toResponseBody()) }
        )
        for (bad in failures) {
            urls.clear()
            val file = fetch(calls { if (it == release.apkUrl) bad() })
            assertEquals(listOf(release.apkUrl, mirror + release.apkUrl), urls)
            assertTrue(file.setWritable(true))
            assertTrue(file.delete())
        }
    }

    @Test fun failedIntegrityOrPackageVerificationLeavesNoPublishedOrPartialFile() {
        assertThrows(IOException::class.java) { fetch(calls { body(bytes.reversedArray().toResponseBody()) }) }
        assertEquals(2, urls.size)
        assertThrows(IOException::class.java) { fetch(calls {}) { throw IOException("错误签名") } }
        assertEquals(3, urls.size)
        for (record in listOf(asset.copy(sha256 = null), asset.copy(size = 0), asset.copy(name = "../outside.apk"))) {
            assertThrows(IOException::class.java) { fetch(calls {}, release.copy(asset = record)) }
        }
        assertEquals(3, urls.size)
        assertTrue(temp.root.walk().none { it.isFile })
    }

    @Test fun cancellingAnOpenRequestClosesTheCallWithoutMirrorRetryOrLeftovers() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        var requests = 0
        val pending = object : Call.Factory {
            override fun newCall(request: Request): Call = object : Call by client.newCall(request) {
                override fun execute(): Response {
                    requests++
                    started.complete(Unit)
                    check(closed.await(5, TimeUnit.SECONDS))
                    throw IOException("cancelled")
                }
                override fun cancel() = closed.countDown()
            }
        }
        val download = launch { prepareUpdateApk(temp.root, release, mirror, {}, pending) { fail("unverified") } }
        withTimeout(4_000) {
            started.await()
            download.cancelAndJoin()
        }
        assertEquals(1, requests)
        assertTrue(temp.root.walk().none { it.isFile })
    }

    @Test fun cacheCollectionPreservesCurrentHandoffAndUnrelatedFiles() {
        val current = fetch(calls {})
        val dir = checkNotNull(current.parentFile)
        fun old(name: String) = File(dir, name).apply { writeText("old"); assertTrue(setLastModified(1_000_000)) }
        val handoff = old("${"a".repeat(64)}.apk")
        val obsolete = old("${"b".repeat(64)}.apk")
        val unrelated = old("another.apk")
        val partial = File(dir.parentFile, "fetch-12345.apk").apply { writeText("unfinished") }
        assertEquals(current, fetch(calls { fail("unexpected cache miss") }, installing = handoff))
        assertTrue(handoff.exists() && unrelated.exists())
        assertFalse(obsolete.exists() || partial.exists())
    }

    @Test fun packageMustBeANewerExactReleaseWithThePinnedCurrentSigner() {
        val installed = UpdatePackage("cn.flc.betterkugou", "1.2.2", 101,
            "06826ba2775e99b929c0b55be51c26159c18a2ff7741fd4fae537ff6b117c57c", false)
        val next = installed.copy(version = release.version, code = 102)
        next.requireUpgrade(installed, release.version)
        for (wrong in listOf(next.copy(name = "other"), next.copy(debug = true), next.copy(version = "1.2.4"),
                next.copy(code = 101), next.copy(code = 100), next.copy(signer = hash), next.copy(signer = null))) {
            assertThrows(IOException::class.java) { wrong.requireUpgrade(installed, release.version) }
        }
        assertThrows(IOException::class.java) { next.requireUpgrade(installed.copy(debug = true), release.version) }
        assertThrows(IOException::class.java) {
            next.copy(signer = hash).requireUpgrade(installed.copy(signer = hash), release.version)
        }
    }
}
