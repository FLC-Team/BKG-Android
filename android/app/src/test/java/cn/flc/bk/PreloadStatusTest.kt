package cn.flc.bk

import cn.flc.bk.player.Network
import cn.flc.bk.player.PreloadConditions
import cn.flc.bk.player.PreloadPolicy
import org.junit.Assert.*
import org.junit.Test

class PreloadStatusTest {
    @Test fun optionAndPowerVetoesHavePriorityOverNetworkText() {
        for (route in Network.entries) {
            val low = PreloadConditions(route, lowPower = true)
            assertEquals("预加载已关闭", PreloadPolicy(enabled = false).message(low).title)
            assertEquals("预加载已暂停", PreloadPolicy().message(low).title)
            val manual = PreloadPolicy(saveBattery = false)
            assertEquals(manual.message(low.copy(lowPower = false)), manual.message(low))
        }
    }

    @Test fun meteredOptInAndNoRouteAreDistinctFromPreparingAudio() {
        val limited = PreloadConditions(Network.METERED)
        val policy = PreloadPolicy()
        assertEquals("仅可预加载本地文件", policy.message(limited).title)
        assertTrue(policy.message(limited).detail.contains("计费网络"))
        val mobile = policy.copy(unmeteredOnly = false)
        assertEquals("可预加载本地和在线歌曲", mobile.message(limited).title)
        assertTrue(mobile.message(limited).detail.contains("流量"))
        assertEquals("仅可预加载本地文件", mobile.message(PreloadConditions()).title)
        assertEquals("可预加载本地和在线歌曲", policy.message(PreloadConditions(Network.UNMETERED)).title)
    }
}
