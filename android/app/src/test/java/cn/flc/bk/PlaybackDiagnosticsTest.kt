package cn.flc.bk

import cn.flc.bk.player.PlaybackEvent
import cn.flc.bk.player.PlaybackReason
import cn.flc.bk.player.PreviousPlaybackExit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PlaybackDiagnosticsTest {
    @Test fun previousExitDoesNotCreateAnEventOrRevealProcessDetails() {
        val previous = PreviousPlaybackExit("已暂停", "收到终止信号")
        val document = JSONObject(playbackDiagnostics(69L, 35, false, false, true, false, emptyList(), previous))
        assertEquals(0, document.getJSONArray("playbackEvents").length())
        val exit = document.getJSONObject("previousPlaybackExit")
        assertEquals(setOf("lastReportedPhase", "systemReason"), exit.keys().asSequence().toSet())
        assertEquals(previous.phase, exit.getString("lastReportedPhase"))
        assertEquals(previous.reason, exit.getString("systemReason"))
    }

    @Test fun batteryOptimizationAloneDoesNotImplyAnAppRestriction() {
        assertEquals("系统未报告后台限制 · 省电模式关闭 · 参与电池优化",
            BackgroundStatus(false, false, true, null).summary())
        assertEquals("后台活动受限", BackgroundStatus(true, null, null, null).summary())
        assertEquals("无法读取系统限制", BackgroundStatus(null, null, null, null).summary())
    }

    private fun report(events: List<PlaybackEvent>) = playbackDiagnostics(
        appVersionCode = 4_294_967_299L, androidApi = 26, readMedia = false, overlayAllowed = true,
        animations = true, powerSave = false, events = events
    )

    @Test fun emptySessionPreservesTheOriginalFieldsWithoutInventingAnInterruption() {
        val source = report(emptyList())
        val json = JSONObject(source)
        assertEquals(setOf("format", "schemaVersion", "appVersionCode", "androidApi", "readMedia",
            "overlayAllowed", "animations", "powerSave", "playbackEvents"), json.keys().asSequence().toSet())
        assertEquals("betterkugou-android-diagnostics", json.getString("format"))
        assertEquals(2, json.getInt("schemaVersion"))
        assertEquals(4_294_967_299L, json.getLong("appVersionCode"))
        assertEquals(26, json.getInt("androidApi"))
        assertEquals(false, json.get("readMedia"))
        assertEquals(true, json.get("overlayAllowed"))
        assertEquals(true, json.get("animations"))
        assertEquals(false, json.get("powerSave"))
        assertEquals(0, json.getJSONArray("playbackEvents").length())
        assertThrows(IllegalArgumentException::class.java) { parseBackup(source) }
    }

    @Test fun eachCauseHasAnExplicitLabelAndOnlyTwoBooleanContextFields() {
        val labels = mapOf(
            PlaybackReason.APP_PAUSE to "应用内暂停",
            PlaybackReason.MEDIA_PAUSE to "收到系统媒体暂停指令",
            PlaybackReason.HEADSET_PAUSE to "耳机按键暂停",
            PlaybackReason.OUTPUT_DISCONNECTED to "音频输出设备断开",
            PlaybackReason.FOCUS_TRANSIENT to "暂时失去音频焦点",
            PlaybackReason.FOCUS_LOST to "失去音频焦点",
            PlaybackReason.FOCUS_RETURNED to "重新获得音频焦点",
            PlaybackReason.FOCUS_DENIED to "未能获得音频焦点",
            PlaybackReason.STREAM_FAILED to "当前音源播放失败",
            PlaybackReason.BUFFER_TIMEOUT to "音频缓冲超时，等待手动重试",
            PlaybackReason.HANDOFF_FAILED to "自动续播失败",
            PlaybackReason.NETWORK_WAIT to "等待网络恢复",
            PlaybackReason.RECOVERED to "播放已自动恢复",
            PlaybackReason.LOCAL_RECOVERED to "已用本机文件恢复播放",
            PlaybackReason.USER_RESUMED to "手动恢复播放"
        )
        assertEquals(PlaybackReason.entries.toSet(), labels.keys)
        val events = labels.keys.mapIndexed { index, reason ->
            PlaybackEvent(reason = reason, background = index % 2 == 0, lowPower = index % 3 == 0)
        }
        for (batch in listOf(events.take(8), events)) {
            val rows = JSONObject(report(batch)).getJSONArray("playbackEvents")
            assertEquals(8, rows.length())
            batch.takeLast(8).forEachIndexed { index, event ->
                val row = rows.getJSONObject(index)
                assertEquals(setOf("reason", "lowPower", "background"), row.keys().asSequence().toSet())
                assertEquals(labels.getValue(event.reason), row.getString("reason"))
                assertEquals(event.lowPower, row.get("lowPower"))
                assertEquals(event.background, row.get("background"))
            }
        }
    }
}
