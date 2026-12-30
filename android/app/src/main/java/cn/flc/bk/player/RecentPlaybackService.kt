package cn.flc.bk.player

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.MediaDescription
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.media.session.PlaybackState as PlatformState
import android.os.Build
import android.os.Bundle
import android.service.media.MediaBrowserService
import cn.flc.bk.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull

/** The browser permission also admits other privileged clients. Verify the UID and
 * signature here and again on the transport callback, since a token can be passed on.
 */
internal fun Context.isRecentSystemUi(name: String, uid: Int): Boolean {
    if (Build.VERSION.SDK_INT < 30 || uid < 0 || name != "com.android.systemui") return false
    val pm = packageManager
    return pm.getPackagesForUid(uid)?.contains(name) == true &&
        pm.checkSignatures("android", name) == PackageManager.SIGNATURE_MATCH &&
        checkPermission(Manifest.permission.MEDIA_CONTENT_CONTROL, -1, uid) == PackageManager.PERMISSION_GRANTED
}

/** A single recent item for the system resume card. The inactive platform session
 * never owns audio, handles headset buttons or accepts media IDs from the client.
 * The private Media3 service remains the only player.
 */
class RecentPlaybackService : MediaBrowserService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var session: MediaSession
    private var retired = false
    private var query = 0L
    private var offered: RecentPlayback? = null
    private val icon by lazy {
        BitmapFactory.decodeResource(resources, R.drawable.logo, BitmapFactory.Options().apply {
            inScaled = false
            inSampleSize = 16
        })
    }

    override fun onCreate() {
        super.onCreate()
        session = MediaSession(this, "RecentPlayback")
        session.setPlaybackState(PlatformState.Builder()
            .setActions(PlatformState.ACTION_PLAY)
            .setState(PlatformState.STATE_PAUSED, PlatformState.PLAYBACK_POSITION_UNKNOWN, 0f)
            .build())
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent) = true

            override fun onPlay() {
                if (Build.VERSION.SDK_INT < 30 || retired || !scope.isActive) return
                val caller = session.currentControllerInfo
                if (!isRecentSystemUi(caller.packageName, caller.uid)) return
                val shown = offered
                val revision = query
                if (revision != 0L && shown == null) return retireSession()
                scope.launch {
                    try {
                        val restored = awaitRestoration() ?: return@launch
                        if (retired || revision != query || restored !== Playback.restoredScope.value) return@launch
                        // SystemUI can reconnect and press Play without subscribing again.
                        val target = shown ?: Playback.recentPlayback() ?: return@launch
                        Playback.resumeRecent(this@RecentPlaybackService, target)
                    } finally {
                        retireSession()
                    }
                }
            }
        })
        setSessionToken(session.sessionToken)
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? {
        if (retired || !isRecentSystemUi(clientPackageName, clientUid) ||
            rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) != true) return null
        // A stale carousel card can be clicked after STOP. Decline it without
        // publishing a controller, but allow a first audible frame still fading in.
        if (!Playback.hasResumeTarget() && !Playback.state.value.playWhenReady) return null
        return BrowserRoot(ROOT, null)
    }

    private suspend fun awaitRestoration() = withTimeoutOrNull(8_000) {
        Playback.restoredScope.filterNotNull().first()
    }

    /** Wait through the first audible frame, then check both the login and the
     * occurrence again after decoding the small app icon off the main thread.
     */
    override fun onLoadChildren(parentId: String, result: Result<List<MediaBrowser.MediaItem>>) {
        if (Build.VERSION.SDK_INT < 30 || retired || parentId != ROOT) return result.sendResult(emptyList())
        val caller = currentBrowserInfo
        if (!isRecentSystemUi(caller.packageName, caller.uid)) return result.sendResult(emptyList())
        val revision = ++query
        offered = null
        result.detach()
        scope.launch {
            val restored = awaitRestoration() ?: return@launch result.sendResult(emptyList())
            val item = withTimeoutOrNull(1_000) {
                Playback.state.mapNotNull { Playback.recentPlayback() }.first()
            } ?: return@launch result.sendResult(emptyList())
            val bitmap = withContext(Dispatchers.IO) { icon }
            if (retired || revision != query || restored !== Playback.restoredScope.value || Playback.recentPlayback() != item) {
                return@launch result.sendResult(emptyList())
            }
            val description = MediaDescription.Builder()
                .setMediaId("resume")
                .setTitle(item.title)
                .setSubtitle(item.subtitle)
                .setIconBitmap(bitmap)
                .build()
            offered = item
            result.sendResult(listOf(MediaBrowser.MediaItem(description, MediaBrowser.MediaItem.FLAG_PLAYABLE)))
        }
    }

    /** A restart connection can outlive a refused play. Android may route the
     * next headset press to even an inactive session, so retire this one-shot token.
     */
    private fun retireSession() {
        if (retired) return
        retired = true
        offered = null
        session.release()
    }

    override fun onDestroy() {
        scope.cancel()
        retireSession()
        super.onDestroy()
    }

    private companion object {
        const val ROOT = "recent"
    }
}
