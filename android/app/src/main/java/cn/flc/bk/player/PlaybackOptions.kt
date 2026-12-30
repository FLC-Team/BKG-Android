package cn.flc.bk.player

import android.content.SharedPreferences
import cn.flc.bk.importLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Only live playback controls belong here. Queue restore mode is sampled anew on each account switch. */
internal data class PlaybackOptions(
    val preload: PreloadPolicy,
    val smooth: Boolean,
    val gapless: Boolean,
    val restartOnPreviousNearEnd: Boolean,
    val quality: String,
    val skipTrailingSilence: Boolean = true,
    val volumeCurveEnabled: Boolean = false
)

/** Ignore just the damaged key for playback. A fallback must never replace the stored value on startup. */
internal fun SharedPreferences.playbackBoolean(key: String, default: Boolean) = try {
    getBoolean(key, default)
} catch (_: ClassCastException) {
    default
}

internal fun SharedPreferences.playbackQuality(): String = try {
    preferredQualityValue(getString("quality", null))
} catch (_: ClassCastException) {
    preferredQualityValue(null)
}

internal fun SharedPreferences.playbackOptions() = PlaybackOptions(
    preload = PreloadPolicy(
        enabled = playbackBoolean("preload", true),
        unmeteredOnly = playbackBoolean("unmeteredOnly", true),
        saveBattery = playbackBoolean("saveBattery", true)
    ),
    smooth = playbackBoolean("smooth", true),
    volumeCurveEnabled = playbackBoolean("volumeCurveEnabled", false),
    gapless = playbackBoolean("gapless", false),
    skipTrailingSilence = playbackBoolean("skipTrailingSilence", true),
    restartOnPreviousNearEnd = playbackBoolean("restartOnPreviousNearEnd", false),
    quality = playbackQuality()
)

/** The first SharedPreferences getter may wait for disk. Resume on the caller's main looper
 * before releasing the same lock that protects imports, rollbacks and quality changes.
 */
internal suspend fun initializePlaybackOptions(read: () -> PlaybackOptions, apply: (PlaybackOptions) -> Unit) {
    importLock.withLock {
        val options = withContext(Dispatchers.IO) { read() }
        apply(options)
    }
}
