package cn.flc.bk.player

import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Register and close on the real main looper. Only the private receiver sees synthetic
 * battery changes. No broadcasts, shell commands, player or network requests are issued.
 */
@RunWith(AndroidJUnit4::class)
class PowerMonitorDeviceTest {
    @Test fun initialSignalIsImmediateAndClosedObserversIgnoreLateBatteryEvents() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val power = checkNotNull(context.getSystemService(PowerManager::class.java))
        runBlocking(Dispatchers.Main) {
            val events = mutableListOf<Boolean>()
            val monitor = PowerMonitor(context) { events.add(it) }
            val low = Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_LEVEL, 2)
                .putExtra(BatteryManager.EXTRA_SCALE, 20)
            val okay = Intent(Intent.ACTION_BATTERY_OKAY)
            try {
                monitor.start()
                monitor.start()
                assertEquals(1, events.size)
                monitor.onReceive(context, okay)
                val saving = power.isPowerSaveMode || power.isDeviceIdleMode
                assertEquals(saving, events.last())
                events.clear()
                monitor.onReceive(context, low)
                monitor.onReceive(context, Intent(Intent.ACTION_BATTERY_LOW))
                monitor.onReceive(context, okay)
                monitor.onReceive(context, Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
                monitor.onReceive(context, Intent(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED))
                assertEquals(if (saving) emptyList() else listOf(true, false), events)
            } finally {
                monitor.close()
            }
            events.clear()
            monitor.close()
            monitor.start()
            monitor.onReceive(context, low)
            assertTrue(events.isEmpty())

            // Closing immediately after start must also remove pending route stabilization.
            val preload = PreloadMonitor(context) { }
            try {
                preload.start()
                preload.start()
                assertEquals(Network.OFFLINE, preload.conditions.network)
            } finally {
                preload.close()
                preload.close()
            }
        }
    }
}
