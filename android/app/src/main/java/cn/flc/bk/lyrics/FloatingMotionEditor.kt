package cn.flc.bk.lyrics

import android.os.Build
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.flc.bk.TextButton

/** Temporary display limits never overwrite the saved animation, blur or karaoke choices. */
@Composable
internal fun FloatingMotionEditor(
    value: FloatingOptions, busy: Boolean, motion: Boolean,
    preview: () -> Unit, change: ((FloatingOptions) -> FloatingOptions) -> Unit
) {
    val blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val caption = MaterialTheme.typography.bodySmall
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    FloatingToggle("节能模式", value.efficientMode, !busy) { checked ->
        change { it.copy(efficientMode = checked) }
    }
    Text("逐字高亮按常规播放进度刷新，暂停逐帧采样和换句动画。", style = caption, color = muted)
    FloatingToggle("换句动画", value.transitionEnabled, !busy && !value.efficientMode) { checked ->
        change { if (it.efficientMode) it else it.copy(transitionEnabled = checked) }
    }
    FloatingToggle("换句模糊效果", value.transitionBlur, !busy && value.animateLines && blurSupported) { checked ->
        change { if (it.animateLines && blurSupported) it.copy(transitionBlur = checked) else it }
    }
    if (!blurSupported) {
        Text("换句模糊需 Android 12 或更高版本，已保留设置。", style = caption, color = muted)
    }
    Text(when {
        value.efficientMode -> "节能模式下直接换句，关闭后恢复动画设置。"
        !value.transitionEnabled -> "当前直接换句，开启动画后可使用模糊效果。"
        !motion -> "当前已减少动态，预览直接换句。"
        else -> "点按预览，下一句会平滑移入当前行。"
    }, Modifier.padding(top = 8.dp), style = caption, color = muted)
    TextButton(preview, enabled = !busy) { Text("预览换句") }
}
