package cn.flc.bk

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import cn.flc.bk.player.Playback
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

private const val INPUT_LIMIT = 4L * 1024 * 1024

/** No disk cache, cookies, automatic redirects or retries. The application and the Coil
 * singleton can never record the source URL through this client.
 */
private val pictures by lazy {
    OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(12, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS).build()
}

internal data class ArtworkPolicy(val expires: Long, val offlineSince: Long)

/** A CDN can return an already stale object. Do not reset its HTTP freshness on receipt.
 * Only allow an offline copy with a positive, explicit max-age and no revalidation requirement.
 */
internal fun Response.artworkPolicy(now: Long): ArtworkPolicy {
    val policy = cacheControl
    val expires = headers.getDate("Expires")?.time
    val age = header("Age")?.let { it.toLongOrNull() ?: -1L } ?: 0L
    val origin = headers.getDate("Date")?.time
    val apparent = if (origin == null || now <= origin) 0L else (now - origin + 999L) / 1000L
    val directives = headers.values("Cache-Control").flatMap { it.split(',', ';') }
        .map { it.substringBefore('=').trim().lowercase() }
    val vary = headers.values("Vary").flatMap { it.split(',') }
        .any { it.trim().lowercase() !in setOf("accept", "accept-encoding") }
    val invalid = age < 0 || header("Expires") != null && expires == null || header("Date") != null && origin == null ||
        headers.values("Age").size > 1 || headers.values("Expires").size > 1 || headers.values("Date").size > 1 ||
        directives.count { it == "max-age" } != (if (policy.maxAgeSeconds >= 0) 1 else 0)
    val revalidate = policy.mustRevalidate || "proxy-revalidate" in directives || "must-understand" in directives
    val forbidden = invalid || policy.noCache || policy.noStore || policy.isPrivate || vary ||
        header("Set-Cookie") != null || header("Set-Cookie2") != null ||
        headers.values("Pragma").any { it.contains("no-cache", ignoreCase = true) }
    val deadline = cacheDeadline(now, forbidden, policy.maxAgeSeconds, expires, maxOf(age, apparent))
    val offline = !forbidden && !revalidate && policy.maxAgeSeconds > 0
    return ArtworkPolicy(deadline ?: 0L, if (offline) now else 0L)
}

private class Incoming(val bytes: ByteArray, val policy: ArtworkPolicy)

/** Read a bounded decoded HTTP body even when Content-Length is absent or compressed.
 * Cancel the actual call when a lazy row leaves composition.
 */
private suspend fun readPicture(url: String): Incoming? = suspendCancellableCoroutine { result ->
    val request = Request.Builder().url(url).header("Accept", "image/jpeg,image/png,image/webp,image/gif").build()
    val call = pictures.newCall(request)
    result.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (result.isActive) result.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val picture = try {
                response.use {
                    val body = it.body ?: return@use null
                    val type = body.contentType()
                    if (!result.isActive || it.code != 200 || type?.type != "image" ||
                        type.subtype !in setOf("jpeg", "png", "webp", "gif") || body.contentLength() > INPUT_LIMIT
                    ) return@use null
                    val policy = it.artworkPolicy(System.currentTimeMillis())
                    Incoming(body.byteStream().readImageBytes(INPUT_LIMIT.toInt()), policy)
                }
            } catch (error: Exception) {
                if (result.isActive) result.resumeWithException(error)
                return
            }
            if (result.isActive) result.resume(picture)
        }
    })
}

/** Only pixels reach Coil, never a request URL. Check compressed length, image dimensions,
 * then render one bounded static frame and discard EXIF and other source metadata.
 */
internal suspend fun Context.sanitizeArtwork(bytes: ByteArray, side: Int): ByteArray? {
    if (bytes.isEmpty() || bytes.size > INPUT_LIMIT || side !in 1..1024) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    checkImageBounds(bounds.outWidth, bounds.outHeight)
    val target = minOf(maxOf(bounds.outWidth, bounds.outHeight), side)
    val request = ImageRequest.Builder(this).data(bytes).size(target).scale(Scale.FIT)
        .allowHardware(false)
        .memoryCachePolicy(CachePolicy.DISABLED)
        .diskCachePolicy(CachePolicy.DISABLED)
        .networkCachePolicy(CachePolicy.DISABLED)
        .build()
    val result = imageLoader.execute(request) as? SuccessResult ?: return null
    val bitmap = (result.drawable as? BitmapDrawable)?.bitmap ?: return null
    if (bitmap.width !in 1..side || bitmap.height !in 1..side) return null
    return bitmap.jpeg(ARTWORK_LIMIT)
}

/** Missing permissions, inaccessible networks, an unvalidated route or an HTTP error do not
 * establish that the device is offline. Treat any uncertainty as a cache miss for stale images.
 */
@Suppress("DEPRECATION")
internal fun Context.definitelyOffline(): Boolean {
    return try {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return false
        manager.activeNetwork == null && manager.allNetworks.all {
            manager.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == false
        }
    } catch (_: RuntimeException) {
        false
    }
}

/** Apply the same background restrictions before metadata discovery and the actual image.
 * The network might change between these operations. Offline reads never reach this check.
 */
internal fun Context.artworkBudget(background: Boolean): Int? {
    val connectivity = getSystemService(ConnectivityManager::class.java) ?: return null
    val network = connectivity.activeNetwork ?: return null
    val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
    if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
    val limited = Playback.state.value.lowPower || getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
    if (background && (limited || connectivity.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)) {
        return null
    }
    return if (limited) 480 else 1024
}

internal suspend fun Context.fetchArtwork(url: String, background: Boolean): StoredArtwork? {
    val limit = artworkBudget(background) ?: return null
    val response = readPicture(url) ?: return null
    currentCoroutineContext().ensureActive()
    val bytes = sanitizeArtwork(response.bytes, limit) ?: return null
    return StoredArtwork(bytes, response.policy.expires, response.policy.offlineSince)
}
