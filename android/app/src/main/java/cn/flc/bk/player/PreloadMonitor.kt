package cn.flc.bk.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network as AndroidNetwork
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat

/** One owner per visible screen or service. Publish the initial state even when it is false. */
internal class PowerMonitor(
    private val context: Context, private val onChange: (Boolean) -> Unit
) : BroadcastReceiver(), AutoCloseable {
    private val power = context.getSystemService(PowerManager::class.java)
    private var registered = false
    private var closed = false
    private var low = false
    private var last: Boolean? = null

    private fun publish() {
        val limited = low || power?.isPowerSaveMode == true || power?.isDeviceIdleMode == true
        if (!closed && limited != last) {
            last = limited
            onChange(limited)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (closed) return
        when (intent.action) {
            Intent.ACTION_BATTERY_CHANGED -> {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 0)
                val flag = if (Build.VERSION.SDK_INT >= 28 && intent.hasExtra(BatteryManager.EXTRA_BATTERY_LOW)) {
                    intent.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false)
                } else null
                low = batteryLow(flag, level, scale)
            }
            Intent.ACTION_BATTERY_LOW -> low = true
            Intent.ACTION_BATTERY_OKAY -> low = false
        }
        publish()
    }

    fun start() {
        if (registered || closed) return
        val status = ContextCompat.registerReceiver(context, this, IntentFilter().apply {
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
        if (status != null) onReceive(context, status) else publish()
    }

    override fun close() {
        if (closed) return
        closed = true
        if (registered) context.unregisterReceiver(this)
    }
}

/** Only observe the default route. A missing callback or permission disables speculative
 * network reads while leaving local preloading and user-directed playback alone.
 */
internal class PreloadMonitor(
    private val context: Context,
    private val onChange: () -> Unit
) : AutoCloseable {
    private val network = context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val route = PreloadRoute<AndroidNetwork>(reportsBlocked = Build.VERSION.SDK_INT >= 29)
    private var started = false
    private var registered = false
    private var closed = false
    var conditions = PreloadConditions()
        private set
    /** Only speculative traffic waits for the route to settle. A confirmed stream or an
     * actual handoff may use the new default as soon as validation and access agree.
     */
    val playbackRoute: PreloadRoute<*>? get() = route.takeIf { registered && !closed }
    private val power = PowerMonitor(context) { publish(conditions.copy(lowPower = it)) }

    private fun publish(next: PreloadConditions) {
        if (!closed && conditions != next) {
            conditions = next
            onChange()
        }
    }

    private var target = Network.OFFLINE
    private val settled = Runnable { publish(conditions.copy(network = target)) }

    /** Revoke immediately. Wait for one stable second before granting more speculative
     * traffic, so validation flapping does not repeatedly start and tear down a decoder.
     */
    private fun routeChanged() {
        val next = route.usable
        if (closed || target == next) return
        target = next
        handler.removeCallbacks(settled)
        if (next == Network.OFFLINE || next == Network.METERED && conditions.network == Network.UNMETERED) {
            publish(conditions.copy(network = next))
        } else if (conditions.network != next) {
            handler.postDelayed(settled, 1_000L)
        }
    }

    private val connectivity = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: AndroidNetwork) {
            route.available(network)
            routeChanged()
        }

        override fun onCapabilitiesChanged(network: AndroidNetwork, caps: NetworkCapabilities) {
            route.capabilities(network,
                online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                suspended = Build.VERSION.SDK_INT >= 28 &&
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
                congested = Build.VERSION.SDK_INT >= 28 &&
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED))
            routeChanged()
        }

        override fun onBlockedStatusChanged(network: AndroidNetwork, blocked: Boolean) {
            route.access(network, blocked)
            routeChanged()
        }

        override fun onLost(network: AndroidNetwork) {
            route.lost(network)
            routeChanged()
        }
    }

    fun start() {
        if (started || closed) return
        started = true
        power.start()
        if (closed) return
        try {
            network?.registerDefaultNetworkCallback(connectivity, handler)
            registered = network != null
        } catch (e: RuntimeException) {
            Log.w("Preload", "network callback unavailable: ${e.javaClass.simpleName}")
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(settled)
        power.close()
        if (registered) network?.unregisterNetworkCallback(connectivity)
    }
}
