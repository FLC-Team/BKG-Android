package cn.flc.bk.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cn.flc.bk.SettingsLink

/** A successful request only opens the launcher's own confirmation. No widget is added silently. */
@Composable
internal fun WidgetSettings() {
    val context = LocalContext.current
    val manager = remember(context) { AppWidgetManager.getInstance(context) }
    val provider = remember(context) { ComponentName(context, PlaybackWidget::class.java) }
    var supported by remember { mutableStateOf(false) }
    var added by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        try {
            supported = manager.isRequestPinAppWidgetSupported
            added = manager.getAppWidgetIds(provider).isNotEmpty()
        } catch (e: RuntimeException) {
            Log.w("PlaybackWidget", "launcher check failed: " + e.javaClass.simpleName)
            supported = false
        }
    }
    val manual = "长按桌面空白处，在小组件中选择 BetterKuGou。"
    if (!supported) {
        Column(Modifier.padding(vertical = 10.dp)) {
            Text("桌面小组件", style = MaterialTheme.typography.bodyLarge)
            Text(manual, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    SettingsLink("桌面小组件", value = if (added) "再添加一个" else "添加到桌面",
        detail = if (failed) manual else "查看歌曲、控制播放，长按调整大小") {
        failed = try {
            !manager.requestPinAppWidget(provider, null, null)
        } catch (e: RuntimeException) {
            Log.w("PlaybackWidget", "pin failed: " + e.javaClass.simpleName)
            true
        }
    }
}
