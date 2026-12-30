package cn.flc.bk.lyrics

import android.app.AppOpsManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

internal fun Context.overlayAllowed() = try {
    Settings.canDrawOverlays(this)
} catch (error: RuntimeException) {
    Log.w("FloatingLyrics", "overlay check: " + error.javaClass.simpleName)
    false
}

/** The grant can disappear between the user's action and installation of the watcher.
 * Recheck immediately, then ignore callbacks queued before a previous window was closed.
 */
internal class FloatingAccess(private val allowed: () -> Boolean, private val revoked: () -> Unit) : AutoCloseable {
    private var registration: AutoCloseable? = null

    fun start(register: (() -> Unit) -> AutoCloseable?): Boolean {
        registration = register {
            if (registration != null && !allowed()) {
                close()
                revoked()
            }
        } ?: return false
        if (allowed()) return true
        close()
        return false
    }

    override fun close() {
        val previous = registration
        registration = null
        previous?.close()
    }
}

/** Watch only this app while explicitly enabled, even when paused or without timed text. */
internal fun Context.observeOverlayAccess(change: () -> Unit): AutoCloseable? {
    val ops = getSystemService(AppOpsManager::class.java) ?: return null
    val main = Handler(Looper.getMainLooper())
    val listener = AppOpsManager.OnOpChangedListener { _, _ -> main.post { change() } }
    val registration = AutoCloseable {
        try {
            ops.stopWatchingMode(listener)
        } catch (error: RuntimeException) {
            Log.w("FloatingLyrics", "overlay observer stopped: " + error.javaClass.simpleName)
        }
    }
    return try {
        ops.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, listener)
        registration
    } catch (error: RuntimeException) {
        Log.w("FloatingLyrics", "overlay observer: " + error.javaClass.simpleName)
        registration.close()
        null
    }
}
