package cn.flc.bk

import cn.flc.bk.player.PlaybackEvent
import cn.flc.bk.player.PlaybackReason
import cn.flc.bk.player.PreviousPlaybackExit
import org.json.JSONArray
import org.json.JSONObject

/** Use only observed causes. A focus or output change cannot identify the other app or device. */
internal fun PlaybackReason.description() = when (this) {
    PlaybackReason.APP_PAUSE -> "应用内暂停"
    PlaybackReason.MEDIA_PAUSE -> "收到系统媒体暂停指令"
    PlaybackReason.HEADSET_PAUSE -> "耳机按键暂停"
    PlaybackReason.OUTPUT_DISCONNECTED -> "音频输出设备断开"
    PlaybackReason.FOCUS_TRANSIENT -> "暂时失去音频焦点"
    PlaybackReason.FOCUS_LOST -> "失去音频焦点"
    PlaybackReason.FOCUS_RETURNED -> "重新获得音频焦点"
    PlaybackReason.FOCUS_DENIED -> "未能获得音频焦点"
    PlaybackReason.STREAM_FAILED -> "当前音源播放失败"
    PlaybackReason.BUFFER_TIMEOUT -> "音频缓冲超时，等待手动重试"
    PlaybackReason.HANDOFF_FAILED -> "自动续播失败"
    PlaybackReason.NETWORK_WAIT -> "等待网络恢复"
    PlaybackReason.RECOVERED -> "播放已自动恢复"
    PlaybackReason.LOCAL_RECOVERED -> "已用本机文件恢复播放"
    PlaybackReason.USER_RESUMED -> "手动恢复播放"
}

/** Keep the last eight events in chronological order. Explicit fields prevent future player
 * state, exception text, identifiers or timestamps from entering the portable document.
 */
internal fun playbackDiagnostics(
    appVersionCode: Long, androidApi: Int, readMedia: Boolean, overlayAllowed: Boolean,
    animations: Boolean, powerSave: Boolean, events: List<PlaybackEvent>, previous: PreviousPlaybackExit? = null
): String {
    val recent = JSONArray()
    for (event in events.takeLast(8)) {
        recent.put(JSONObject()
            .put("reason", event.reason.description())
            .put("lowPower", event.lowPower)
            .put("background", event.background))
    }
    return JSONObject()
        .put("format", "betterkugou-android-diagnostics")
        .put("schemaVersion", 2)
        .put("appVersionCode", appVersionCode)
        .put("androidApi", androidApi)
        .put("readMedia", readMedia)
        .put("overlayAllowed", overlayAllowed)
        .put("animations", animations)
        .put("powerSave", powerSave)
        .put("playbackEvents", recent)
        .put("previousPlaybackExit", previous?.let {
            JSONObject().put("lastReportedPhase", it.phase).put("systemReason", it.reason)
        })
        .toString(2)
}
