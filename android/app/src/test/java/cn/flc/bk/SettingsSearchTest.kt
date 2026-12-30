package cn.flc.bk

import org.junit.Assert.*
import org.junit.Test

class SettingsSearchTest {
    @Test fun everyControlHasOneReachableSubmenuAndRetiredLabelsAreAbsent() {
        val controls = SettingsGroup.entries.flatMap { it.controls.toList() }
        assertEquals(SettingsArea.entries.size, controls.size)
        assertEquals(SettingsArea.entries.toSet(), controls.toSet())
        assertEquals(SettingsGroup.Desktop, SettingsArea.Floating.group)
        assertTrue(settingsMatches("仅显示歌名", false, 35).isEmpty())
    }

    private fun search(text: String, signedIn: Boolean = false, sdk: Int = 35) =
        settingsMatches(text, signedIn, sdk)

    @Test fun backgroundPlaybackIsSearchableDirectlyAfterPreload() {
        val area = SettingsArea.BackgroundPlayback
        assertEquals("后台播放", area.title)
        assertEquals(SettingsGroup.Playback, area.group)
        val rows = area.group.controls
        assertEquals(rows.indexOf(SettingsArea.Preload) + 1, rows.indexOf(area))
        assertEquals(rows.indexOf(area) + 1, rows.indexOf(SettingsArea.Smooth))
        for (term in listOf("后台播放", "蓝牙耳机", "突然暂停", "音频焦点", "后台限制", "播放中断", "电池优化",
            "熄屏 暂停", "锁屏 媒体键", "播放偏好 蓝牙")) {
            assertEquals(term, listOf(area), search(term, sdk = 26))
            assertEquals(term, listOf(area), search(term, signedIn = true))
        }
    }

    @Test fun volumeCurveIsFoundByItsDesktopNameAndThePlaybackSetting() {
        assertEquals(SettingsGroup.Playback, SettingsArea.VolumeCurve.group)
        for (term in listOf("音量曲线", "非线性音量曲线", "低音量调节", "播放偏好 增益")) {
            assertEquals(listOf(SettingsArea.VolumeCurve), search(term, sdk = 26))
            assertEquals(listOf(SettingsArea.VolumeCurve), search(term, signedIn = true))
        }
    }

    @Test fun playbackTileHasItsOwnDesktopAnchorOnBothAddPaths() {
        assertEquals(SettingsGroup.Desktop, SettingsArea.Tile.group)
        for (sdk in listOf(26, 32, 33, 35)) {
            for (term in listOf("快捷设置", "桌面 磁贴", "下拉面板 播放", "控制中心", "添加磁贴", "取消自动恢复")) {
                assertEquals(term, listOf(SettingsArea.Tile), search(term, sdk = sdk))
            }
            assertEquals(listOf(SettingsArea.Widget), search("桌面小组件", sdk = sdk))
            assertEquals(sdk < 33, SettingsArea.Tile.description(false, sdk).contains("手动添加"))
        }
    }

    @Test fun indexingUsesStableSectionsAndOnlySupportedLabels() {
        assertEquals(SettingsArea.entries, search(" \t "))
        for (area in SettingsArea.entries) assertTrue(search(area.title).contains(area))
        assertEquals(listOf(SettingsArea.Lyrics, SettingsArea.Floating), search("歌词  字号"))
        assertEquals(listOf(SettingsArea.Floating), search("暂停 隐藏"))
        assertEquals(listOf(SettingsArea.Floating), search("悬浮 配色"))
        assertEquals(listOf(SettingsArea.Floating), search("悬浮 逐字 高亮"))
        assertEquals(listOf(SettingsArea.Floating), search("悬浮 颜色 未唱"))
        assertEquals(listOf(SettingsArea.Floating), search("描边 阴影"))
        assertEquals(listOf(SettingsArea.Floating), search("悬浮 方向 跟随封面"))
        assertEquals(listOf(SettingsArea.Lyrics), search("行距　歌词  字体"))
        assertEquals(listOf(SettingsArea.Lyrics), search("歌词库 已保存"))
        for (term in listOf("歌词 分割", "中文分词", "显示脏词", "敏感词", "星号 遮盖")) {
            assertEquals(listOf(SettingsArea.Lyrics), search(term, sdk = 26))
        }
        assertEquals(listOf(SettingsArea.About), search("BETTERKUGOU android"))
        assertEquals(listOf(SettingsArea.Backup), search("偏好  导出"))
        assertEquals(listOf(SettingsArea.Restore), search("恢复 进度"))
        assertEquals(listOf(SettingsArea.Startup), search("启动页面 推荐首页"))
        assertEquals(listOf(SettingsArea.Startup), search("默认页面 本地音乐 本机喜欢"))
        assertEquals(listOf(SettingsArea.Startup), search("启动 我喜欢 账号收藏"))
        assertEquals(listOf(SettingsArea.Startup), search("默认打开 我喜欢", signedIn = true))
        assertEquals(listOf(SettingsArea.Artwork), search("封面 缓存"))
        assertEquals(listOf(SettingsArea.Artwork), search("保存新封面 缓存上限 容量"))
        assertEquals(listOf(SettingsArea.Artwork), search("缓存 清理封面 存储"))
        assertEquals(listOf(SettingsArea.AutoLyrics), search("闲置 60 秒 自动展开歌词"))
        assertEquals(listOf(SettingsArea.AutoLyrics), search("前台播放 60秒 全屏歌词"))
        assertEquals(listOf(SettingsArea.Appearance), search("图片不透明度"))
        assertEquals(listOf(SettingsArea.Preload), search("流量 省电"))
        assertEquals(SettingsGroup.Playback, SettingsArea.SkipTrailingSilence.group)
        for (term in listOf("智能跳过歌曲结尾无声", "跳过静音", "尾静音 本机音源")) {
            assertEquals(listOf(SettingsArea.SkipTrailingSilence), search(term, sdk = 26))
        }
        assertTrue(search("https://fixture.invalid").isEmpty())
        assertTrue(search("不存在的设置").isEmpty())
    }

    @Test fun unavailableOptionsDoNotAppearInAnOfflineSearch() {
        // Floating shadow blur uses a software mask, including on Android 8–11.
        assertEquals(listOf(SettingsArea.Floating), search("模糊", sdk = 26))
        assertEquals(listOf(SettingsArea.Floating), search("模糊", sdk = 30))
        assertTrue(search("非当前行模糊", sdk = 30).isEmpty())
        assertTrue(search("背景模糊", sdk = 30).isEmpty())
        assertEquals(listOf(SettingsArea.Lyrics, SettingsArea.Floating, SettingsArea.Appearance), search("模糊", sdk = 31))
        assertTrue(search("退出登录").isEmpty())
        assertEquals(listOf(SettingsArea.History), search("同步听歌记录"))
        assertEquals(listOf(SettingsArea.History), search("听歌 同步", signedIn = true))
        assertEquals(SettingsGroup.Playback, SettingsArea.History.group)
        assertEquals(listOf(SettingsArea.Account), search("登录 退出", signedIn = true))
        assertEquals(listOf(SettingsArea.Account), search("扫码 登录"))
    }
}
