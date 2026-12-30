package cn.flc.bk

import cn.flc.bk.lyrics.FloatingEffects
import cn.flc.bk.lyrics.LyricSettings
import cn.flc.bk.player.QueueRestore
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BackupTest {
    private val sample = DevicePreferences(
        quality = "flac", preload = false, smooth = true,
        size = 36, fitLyricSize = false, spacing = 2, wheel = true, centered = false,
        highlightWords = false, translation = false, reading = true
    )

    private val effectsKeys = setOf(
        "floatingStrokeWidth", "floatingShadowEnabled", "floatingShadowColorMode", "floatingShadowColor",
        "floatingShadowDepth", "floatingShadowDirection", "floatingShadowOpacity", "floatingShadowRadius"
    )

    private val motionKeys = setOf("floatingTransitionEnabled", "floatingTransitionBlur", "floatingEfficientMode")

    @Test fun roundTripContainsOnlySixtyOneDeviceWidePreferences() {
        val encoded = sample.encode()
        assertEquals(19, JSONObject(encoded).getInt("schemaVersion"))
        assertEquals(sample, parseBackup(encoded))
        val custom = sample.copy(font = "serif", script = "simplified", blurEnabled = false, blurPercent = 87,
            controlDensity = "compact", autoHideControls = true,
            playerBackground = "acrylic", playerBackgroundMotion = false, playerBackgroundStrength = 7)
        assertEquals(custom, parseBackup(custom.encode()))
        assertEquals(DevicePreferences(), parseBackup("\uFEFF" + DevicePreferences().encode()))
        assertEquals(
            setOf(
                "format", "schemaVersion", "quality", "preload", "smooth", "skipTrailingSilence", "size", "spacing",
                "wheel", "centered", "highlightWords", "translation", "reading", "unmeteredOnly", "saveBattery",
                "alignEnd", "wheelArcDegrees", "wheelSpacingPercent", "wheelOpening", "wheelPace", "lyricPosition",
                "font", "script", "blurEnabled", "blurPercent", "fitLyricSize", "showControls", "playerBackgroundFlow", "autoHideControls", "controlDensity",
                "segmentLyrics", "showProfanity", "volumeCurveEnabled",
                "playerBackground", "playerBackgroundMotion", "playerBackgroundStrength", "queueRestore", "gapless",
                "enqueueFullPlaylist", "restartOnPreviousNearEnd", "autoLyrics", "startupPage", "floatingSize", "floatingSecond",
                "floatingAlignment", "floatingPalette", "floatingHidePaused", "floatingHideInside",
                "floatingKaraoke", "floatingActiveColor", "floatingTextColor", "floatingTranslationColor"
            ) + effectsKeys + motionKeys,
            JSONObject(encoded).keys().asSequence().toSet()
        )
        // The two mutually exclusive alignment flags have a single reviewed value.
        assertEquals(60, sample.displayValues().size)
    }

    private val overlayKeys = listOf("floatingKaraoke", "floatingActiveColor", "floatingTextColor", "floatingTranslationColor")

    private fun eighteenthGeneration() = JSONObject(sample.encode()).apply {
        put("schemaVersion", 18)
        remove("blurPercent")
        remove("blurEnabled")
        put("blur", 0)
        remove("fitLyricSize")
        remove("showControls")
        remove("playerBackgroundFlow")
    }

    @Test fun oldBackupsRestoreAbsoluteSpAndRejectNewRanges() {
        val large = sample.copy(size = 64, spacing = 40, fitLyricSize = true)
        assertEquals(large, parseBackup(large.encode()))
        assertEquals(sample, parseBackup(eighteenthGeneration().toString(), large))
        for ((key, value) in listOf("size" to 37, "spacing" to 27, "blur" to 7, "playerBackground" to "main")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseBackup(eighteenthGeneration().put(key, value).toString())
            }
        }
    }

    @Test fun olderBackupsKeepLocalVisibilityAndFlowAndNewBackupsValidateBoth() {
        val hidden = sample.copy(showControls = false, playerBackgroundFlow = true)
        assertEquals(hidden, parseBackup(hidden.encode(), sample))
        assertEquals(sample, parseBackup(sample.encode(), hidden))
        assertEquals(hidden, parseBackup(eighteenthGeneration().toString(), hidden))
        assertEquals(hidden, parseBackup(firstGeneration().toString(), hidden))
        for (key in listOf("showControls", "playerBackgroundFlow", "blurEnabled", "fitLyricSize")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseBackup(JSONObject(sample.encode()).put(key, "true").toString())
            }
            assertThrows(IllegalArgumentException::class.java) {
                parseBackup(JSONObject(sample.encode()).apply { remove(key) }.toString())
            }
        }
    }

    private fun seventeenthGeneration() = eighteenthGeneration().apply {
        put("schemaVersion", 17)
        remove("volumeCurveEnabled")
    }

    @Test fun onlyTheCurveTravelsAndOlderFilesKeepTheCurrentChoice() {
        assertFalse(sample.volumeCurveEnabled)
        val enabled = sample.copy(volumeCurveEnabled = true)
        for (file in listOf(firstGeneration(), secondGeneration(), thirdGeneration(), fourthGeneration(),
            fifthGeneration(), sixthGeneration(), seventhGeneration(), eighthGeneration(), ninthGeneration(),
            tenthGeneration(), eleventhGeneration(), twelfthGeneration(), thirteenthGeneration(),
            fourteenthGeneration(), fifteenthGeneration(), sixteenthGeneration(), seventeenthGeneration())) {
            assertEquals(enabled, parseBackup(file.toString(), enabled))
        }
        for (value in listOf(false, true)) {
            val saved = sample.copy(volumeCurveEnabled = value)
            val restored = parseBackup(saved.encode(), saved.copy(volumeCurveEnabled = !value))
            assertEquals(saved, restored)
            assertEquals(if (value) "开" else "关", restored.displayValues()["音量曲线"])
        }
        val missing = seventeenthGeneration().put("schemaVersion", 18)
        assertThrows(IllegalArgumentException::class.java) { parseBackup(missing.toString()) }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(missing.put("volume", 50).toString()) }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(JSONObject(enabled.encode()).put("schemaVersion", 17).toString())
        }
    }

    private fun sixteenthGeneration() = seventeenthGeneration().apply {
        put("schemaVersion", 16)
        remove("skipTrailingSilence")
    }

    @Test fun trailingSilenceRoundTripsIndependentlyAndOlderBackupsKeepTheLocalChoice() {
        assertTrue(sample.skipTrailingSilence)
        val local = sample.copy(skipTrailingSilence = false)
        for (file in listOf(firstGeneration(), fifteenthGeneration(), sixteenthGeneration())) {
            assertEquals(local, parseBackup(file.toString(), local))
        }
        for (skip in listOf(true, false)) {
            val saved = sample.copy(skipTrailingSilence = skip, preload = !skip, smooth = !skip)
            val restored = parseBackup(saved.encode(), saved.copy(skipTrailingSilence = !skip))
            assertEquals(saved, restored)
            assertEquals(if (skip) "开" else "关", restored.displayValues()["智能跳过歌曲结尾无声"])
        }
        val missing = sixteenthGeneration().put("schemaVersion", 17)
        assertThrows(IllegalArgumentException::class.java) { parseBackup(missing.toString()) }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(missing.put("unrelated", true).toString()) }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(JSONObject(sample.encode()).put("schemaVersion", 16).toString()) }
    }

    private fun fifteenthGeneration() = sixteenthGeneration().apply {
        put("schemaVersion", 15)
        for (key in motionKeys) remove(key)
    }

    @Test fun olderBackupsLeaveAllThreeLocalFloatingMotionChoicesAlone() {
        val local = sample.copy(floatingTransitionEnabled = false, floatingTransitionBlur = false,
            floatingEfficientMode = true)
        for (file in listOf(firstGeneration(), secondGeneration(), thirdGeneration(), fourthGeneration(),
            fifthGeneration(), sixthGeneration(), seventhGeneration(), eighthGeneration(), ninthGeneration(),
            tenthGeneration(), eleventhGeneration(), twelfthGeneration(), thirteenthGeneration(),
            fourteenthGeneration(), fifteenthGeneration())) {
            assertEquals(local, parseBackup(file.toString(), local))
        }
        assertEquals(sample, parseBackup(sample.encode(), local))
        assertTrue(sample.floating.transitionEnabled)
        assertTrue(sample.floating.transitionBlur)
        assertFalse(sample.floating.efficientMode)
    }

    @Test fun floatingMotionRoundTripsIndependentlyEvenWhenSuspended() {
        val switches = listOf(true, false)
        fun label(enabled: Boolean) = if (enabled) "开" else "关"
        for (motion in switches) for (blur in switches) for (saving in switches) {
            val choice = sample.copy(floatingTransitionEnabled = motion, floatingTransitionBlur = blur,
                floatingEfficientMode = saving)
            val restored = parseBackup(choice.encode())
            assertEquals(choice, restored)
            assertEquals(motion, restored.floating.transitionEnabled)
            assertEquals(blur, restored.floating.transitionBlur)
            assertEquals(saving, restored.floating.efficientMode)
            assertEquals(sample.lyricStyle(), restored.lyricStyle())
            val preview = restored.displayValues()
            assertEquals(label(motion), preview["悬浮换句动画"])
            assertEquals(label(blur), preview["悬浮换句模糊效果"])
            assertEquals(label(saving), preview["悬浮歌词节能模式"])
            assertEquals((saving && motion) || (!motion && blur), restored.floatingMotionNotice(sample) != null)
            assertNull(restored.floatingMotionNotice(choice))
        }
    }

    @Test fun motionFlagsAreRequiredAndStrictlyBooleanInVersionSixteen() {
        for (key in motionKeys) {
            val missing = sixteenthGeneration().apply { remove(key) }
            assertThrows(IllegalArgumentException::class.java) { parseBackup(missing.toString()) }
            assertThrows(IllegalArgumentException::class.java) { parseBackup(missing.put("floatingEnabled", true).toString()) }
            for (bad in listOf("true", 1, 0, JSONObject.NULL)) {
                val malformed = sixteenthGeneration().put(key, bad).toString()
                assertThrows(IllegalArgumentException::class.java) { parseBackup(malformed) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(fifteenthGeneration().put("schemaVersion", 16).toString()) }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(JSONObject(sample.encode()).put("schemaVersion", 15).toString()) }
    }

    private fun fourteenthGeneration() = fifteenthGeneration().apply {
        put("schemaVersion", 14)
        put("floatingSongOnly", true)
    }

    @Test fun retiredSongOnlyIsValidatedInOlderBackupsAndCannotResurface() {
        val old = fourteenthGeneration()
        assertEquals(sample, parseBackup(old.toString()))
        assertFalse(parseBackup(old.toString()).encode().contains("floatingSongOnly"))
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(old.put("floatingSongOnly", "true").toString())
        }
    }

    private fun thirteenthGeneration() = fourteenthGeneration().apply {
        put("schemaVersion", 13)
        remove("segmentLyrics")
        remove("showProfanity")
    }

    @Test fun textOptionsAreIndependentAndOldFilesKeepBothLocalChoices() {
        val old = sample.copy(segmentLyrics = true, showProfanity = true)
        for (file in listOf(firstGeneration(), secondGeneration(), thirdGeneration(), fourthGeneration(),
            fifthGeneration(), sixthGeneration(), seventhGeneration(), eighthGeneration(),
            ninthGeneration(), tenthGeneration(), eleventhGeneration(), twelfthGeneration(), thirteenthGeneration())) {
            assertEquals(old, parseBackup(file.toString(), old))
        }
        for (segmented in listOf(true, false)) for (shown in listOf(true, false)) {
            val choice = sample.copy(segmentLyrics = segmented, showProfanity = shown)
            val restored = parseBackup(choice.encode(), old)
            assertEquals(choice, restored)
            assertEquals(segmented, restored.lyricStyle().segmentLyrics)
            assertEquals(shown, restored.lyricStyle().showProfanity)
            assertEquals(if (segmented) "开" else "关", restored.displayValues()["歌词分割"])
            assertEquals(if (shown) "开" else "关", restored.displayValues()["显示脏词"])
        }
    }

    @Test fun bothDisplayChoicesRequireExplicitBooleansInLatestVersion() {
        for (key in listOf("segmentLyrics", "showProfanity")) {
            val bad = JSONObject(sample.encode()).apply { remove(key) }
            assertThrows(IllegalArgumentException::class.java) { parseBackup(bad.toString()) }
            assertThrows(IllegalArgumentException::class.java) { parseBackup(bad.put("private", false).toString()) }
            for (value in listOf("true", 1, 0, JSONObject.NULL)) {
                val text = JSONObject(sample.encode()).put(key, value).toString()
                assertThrows(IllegalArgumentException::class.java) { parseBackup(text) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(thirteenthGeneration().put("schemaVersion", 14).toString()) }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(JSONObject(sample.encode()).put("schemaVersion", 13).toString()) }
    }

    private fun twelfthGeneration() = thirteenthGeneration().apply {
        put("schemaVersion", 12)
        for (key in effectsKeys) remove(key)
    }

    private fun eleventhGeneration() = twelfthGeneration().apply {
        put("schemaVersion", 11)
        for (key in overlayKeys) remove(key)
    }

    @Test fun missingOverlayStyleInEarlierVersionsDiffersFromAnExplicitReset() {
        val current = sample.copy(floatingKaraoke = "line", floatingActiveColor = "#ABCDEF",
            floatingTextColor = "#2f419B", floatingTranslationColor = "#00aa33")
        for (file in listOf(firstGeneration(), secondGeneration(), thirdGeneration(), fourthGeneration(),
            fifthGeneration(), sixthGeneration(), seventhGeneration(), eighthGeneration(),
            ninthGeneration(), tenthGeneration(), eleventhGeneration())) {
            assertEquals(current, parseBackup(file.toString(), current))
        }
        assertEquals(sample, parseBackup(sample.encode(), current))
        assertEquals("跟随预设", sample.displayValues()["悬浮已唱颜色"])
        for (style in listOf("follow", "word", "line")) {
            val value = current.copy(floatingKaraoke = style)
            val result = parseBackup(value.encode(), sample)
            assertEquals(value, result)
            assertEquals(style, result.floating.karaoke)
            assertEquals("#ABCDEF", result.displayValues()["悬浮已唱颜色"])
            assertEquals("#2f419B", result.displayValues()["悬浮未唱颜色"])
            assertEquals("#00aa33", result.displayValues()["悬浮第二行颜色"])
            assertEquals(sample.lyricStyle(), result.lyricStyle())
        }
    }

    @Test fun floatingStyleIsMandatoryAndStrictlyTypedFromVersionTwelve() {
        for (key in overlayKeys) {
            val malformed = if (key == "floatingKaraoke") listOf("", "WORD", "true", "follow ", "auto")
                else listOf("#123", "aabbcc", "#12345678", "#12345g", "#ffffff ", " #000000", "#ＦＦ１２３４", "private-path")
            for (source in listOf(twelfthGeneration().toString(), sample.encode())) {
                val replacement = JSONObject(source).apply { remove(key); put("floatingEnabled", true) }
                assertThrows(IllegalArgumentException::class.java) { parseBackup(replacement.toString()) }
                for (value in malformed + listOf(true, 42, JSONObject.NULL)) {
                    val candidate = JSONObject(source).put(key, value).toString()
                    assertThrows(IllegalArgumentException::class.java) { parseBackup(candidate) }
                }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(eleventhGeneration().put("schemaVersion", 12).toString()) }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(JSONObject(sample.encode()).put("schemaVersion", 11).toString()) }
    }

    @Test fun effectsRoundTripEvenWhenDisabledAndAllEarlierSchemasRetainTheLocalStyle() {
        val effects = FloatingEffects(strokeWidth = 200, shadowEnabled = true, shadowColorMode = "custom",
            shadowColor = "#AaBbCc", shadowDepth = 30, shadowDirection = 360, shadowOpacity = 100, shadowRadius = 40)
        val local = sample.copy(floatingEffects = effects)
        for (file in listOf(firstGeneration(), secondGeneration(), thirdGeneration(), fourthGeneration(),
            fifthGeneration(), sixthGeneration(), seventhGeneration(), eighthGeneration(),
            ninthGeneration(), tenthGeneration(), eleventhGeneration(), twelfthGeneration())) {
            assertEquals(local, parseBackup(file.toString(), local))
        }
        val hidden = effects.copy(strokeWidth = 0, shadowEnabled = false, shadowColorMode = "cover",
            shadowDepth = 0, shadowDirection = 0, shadowOpacity = 0, shadowRadius = 0)
        for (style in listOf(effects, hidden, FloatingEffects())) {
            val backup = sample.copy(floatingEffects = style)
            val restored = parseBackup(backup.encode(), local)
            assertEquals(backup, restored)
            assertEquals(style, restored.floating.effects)
            assertEquals(sample.lyricStyle(), restored.lyricStyle())
        }
        val display = local.displayValues()
        assertEquals("200%", display["悬浮描边宽度"])
        assertEquals("开", display["悬浮歌词阴影"])
        assertEquals("自定义", display["悬浮阴影颜色来源"])
        assertEquals("#AaBbCc", display["悬浮自定义阴影颜色"])
        assertEquals("30 dp", display["悬浮阴影深度"])
        assertEquals("360°", display["悬浮阴影方向"])
        assertEquals("100%", display["悬浮阴影不透明度"])
        assertEquals("40 dp", display["悬浮阴影模糊半径"])
        assertEquals("跟随封面", sample.displayValues()["悬浮阴影颜色来源"])
    }

    @Test fun mobileEffectsRequireEightTypedValuesWithoutDesktopClampingOrColorCoercion() {
        val file = sample.encode()
        val limits = mapOf("floatingStrokeWidth" to 200, "floatingShadowDepth" to 30, "floatingShadowDirection" to 360,
            "floatingShadowOpacity" to 100, "floatingShadowRadius" to 40)
        for (key in effectsKeys) {
            val missing = JSONObject(file).apply { remove(key) }
            assertThrows(IllegalArgumentException::class.java) { parseBackup(missing.toString()) }
            assertThrows(IllegalArgumentException::class.java) { parseBackup(missing.put("floatingLocked", false).toString()) }
            val invalid = when (key) {
                "floatingShadowEnabled" -> listOf("false", 1, 0)
                "floatingShadowColorMode" -> listOf("Cover", "manual", "", "cover ", false, 1)
                "floatingShadowColor" -> listOf("", "#123", "#11223344", "#12gg00", "abcdef", "#123456 ", false, 1)
                else -> listOf("1", false, 1.5, -1, limits.getValue(key) + 1)
            }
            for (value in invalid + listOf(JSONObject.NULL)) {
                val text = JSONObject(file).put(key, value).toString()
                assertThrows(IllegalArgumentException::class.java) { parseBackup(text) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(twelfthGeneration().put("schemaVersion", 13).toString()) }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(JSONObject(file).put("schemaVersion", 12).toString()) }
    }

    private fun tenthGeneration() = eleventhGeneration().apply {
        put("schemaVersion", 10)
        remove("startupPage")
    }

    @Test fun startupPagesUseDistinctPortableKeysAndMissingValuesPreserveTheDevice() {
        val labels = mapOf("home" to "推荐首页", "favorites" to "我喜欢", "local" to "本地音乐", "localLikes" to "本机喜欢")
        assertEquals(StartupPage.HOME, DevicePreferences().startupPage)
        assertEquals(labels, StartupPage.entries.associate { it.value to it.title })
        for (page in StartupPage.entries) {
            val chosen = sample.copy(startupPage = page)
            val text = chosen.encode()
            assertEquals(page.value, JSONObject(text).getString("startupPage"))
            assertEquals(page.title, chosen.displayValues()["启动页面"])
            assertEquals(chosen, parseBackup(text, sample.copy(startupPage = StartupPage.LOCAL_LIKES)))
            assertEquals(chosen, parseBackup(tenthGeneration().toString(), chosen))
            assertEquals(chosen, parseBackup(ninthGeneration().toString(), chosen))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(tenthGeneration().put("schemaVersion", 11).toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(JSONObject(sample.encode()).put("schemaVersion", 10).toString())
        }
    }

    private fun ninthGeneration() = tenthGeneration().apply {
        put("schemaVersion", 9)
        remove("autoLyrics")
    }

    @Test fun autoLyricsDefaultsToOnAndOlderBackupsDoNotClearTheLocalChoice() {
        val active = sample
        val off = sample.copy(autoLyrics = false)
        assertTrue(DevicePreferences().autoLyrics)
        assertEquals("开", active.displayValues()["闲置 60 秒自动展开歌词"])
        assertEquals("关", off.displayValues()["闲置 60 秒自动展开歌词"])
        assertEquals(active, parseBackup(active.encode(), off))
        assertEquals(off, parseBackup(off.encode(), active))
        assertEquals(active, parseBackup(ninthGeneration().toString(), active))
        assertEquals(off, parseBackup(ninthGeneration().toString(), off))
        assertEquals(active, parseBackup(ninthGeneration().toString()))
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(ninthGeneration().put("schemaVersion", 10).toString(), active)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(JSONObject(active.encode()).put("schemaVersion", 9).toString(), sample)
        }
    }

    private fun eighthGeneration() = ninthGeneration().apply {
        put("schemaVersion", 8)
        for (key in listOf("alignEnd", "wheelArcDegrees", "wheelSpacingPercent", "wheelOpening", "wheelPace", "lyricPosition"))
            remove(key)
    }

    private fun seventhGeneration() = eighthGeneration().apply {
        put("schemaVersion", 7)
        for (key in listOf("floatingAlignment", "floatingPalette", "floatingSongOnly", "floatingHidePaused", "floatingHideInside"))
            remove(key)
    }

    @Test fun previousFormatsKeepNewPresentationAndVisibilityChoicesWithoutEnablingTheWindow() {
        val current = sample.copy(floatingAlignment = "end", floatingPalette = "rose", floatingHideInside = true,
            floatingHidePaused = true)
        assertEquals(current, parseBackup(seventhGeneration().toString(), current))
        assertEquals(current, parseBackup(sixthGeneration().toString(), current))
        assertEquals(current, parseBackup(current.encode()))
        assertEquals("晚霞", current.displayValues()["悬浮配色"])
        val auto = current.copy(floatingSecond = "auto")
        assertEquals(auto, parseBackup(auto.encode()))
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(seventhGeneration().put("floatingSecond", "auto").toString())
        }
    }

    private fun sixthGeneration() = seventhGeneration().apply {
        put("schemaVersion", 6)
        remove("floatingSize")
        remove("floatingSecond")
    }

    @Test fun portableOverlayDisplaySettingsDoNotRestoreWindowStateOrPermissions() {
        val current = sample.copy(floatingSize = 30, floatingSecond = "next")
        assertEquals(current, parseBackup(sixthGeneration().toString(), current))
        assertEquals(current, parseBackup(current.encode()))
        assertEquals("下一句", current.displayValues()["悬浮歌词第二行"])
        val small = sample.copy(floatingSize = 14, floatingSecond = "off")
        assertEquals(small, parseBackup(small.encode(), current))
        for (key in listOf("floatingEnabled", "floatingLocked", "overlayPermission", "floatingX")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseBackup(JSONObject(current.encode()).put(key, true).toString())
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(sixthGeneration().put("schemaVersion", 7).toString())
        }
    }

    private fun fifthGeneration() = sixthGeneration().apply {
        put("schemaVersion", 5)
        remove("enqueueFullPlaylist")
        remove("restartOnPreviousNearEnd")
    }

    private fun fourthGeneration() = fifthGeneration().apply {
        put("schemaVersion", 4)
        remove("queueRestore")
        remove("gapless")
    }

    private fun thirdGeneration() = fourthGeneration().apply {
        put("schemaVersion", 3)
        remove("playerBackground")
        remove("playerBackgroundStrength")
        remove("playerBackgroundMotion")
    }

    private fun secondGeneration() = thirdGeneration().apply {
        put("schemaVersion", 2)
        remove("controlDensity")
        remove("autoHideControls")
    }

    private fun firstGeneration() = secondGeneration().apply {
        put("schemaVersion", 1)
        for (key in listOf("unmeteredOnly", "saveBattery", "font", "script", "blur")) remove(key)
    }

    @Test fun wheelAndPanePreviewMatchesTheRoundTripEvenInScrollingMode() {
        val custom = sample.copy(wheel = false, alignEnd = true, wheelArcDegrees = 144,
            wheelSpacingPercent = 150, wheelOpening = "left", wheelPace = "soft", lyricPosition = "left")
        val preview = custom.displayValues()
        assertEquals("靠右", preview["歌词对齐"])
        assertEquals("144°", preview["轮盘弧度"])
        assertEquals("150%", preview["轮盘间距"])
        assertEquals("向左", preview["轮盘开口"])
        assertEquals("柔和", preview["换句节奏"])
        assertEquals("左侧", preview["分栏歌词位置"])
        assertEquals("靠左", sample.displayValues()["歌词对齐"])
        assertEquals("居中", DevicePreferences().displayValues()["歌词对齐"])
        assertEquals(custom, parseBackup(custom.encode()))
        assertEquals(LyricSettings(
            size = 36, fitLyricSize = false, spacing = 2, centered = false, alignEnd = true, highlightWords = false,
            translation = false, reading = true, wheelArcDegrees = 144, wheelSpacingPercent = 150,
            wheelOpening = "left", wheelPace = "soft"
        ), parseBackup(custom.encode()).lyricStyle())
        for (opening in listOf("auto", "left", "right")) for (pace in listOf("old", "soft", "brisk")) {
            val other = custom.copy(wheelArcDegrees = 36, wheelSpacingPercent = 100,
                wheelOpening = opening, wheelPace = pace, lyricPosition = "right")
            assertEquals(other, parseBackup(other.encode(), sample))
        }
    }

    @Test fun olderAlignmentIsAlwaysCenterOrStartAndNewWheelChoicesStayLocal() {
        val current = sample.copy(startupPage = StartupPage.LOCAL, autoLyrics = true,
            alignEnd = true, wheelArcDegrees = 66, wheelSpacingPercent = 135,
            wheelOpening = "right", wheelPace = "old", lyricPosition = "left")
        for (file in listOf(firstGeneration(), secondGeneration(), thirdGeneration(), fourthGeneration(), fifthGeneration(),
            sixthGeneration(), seventhGeneration(), eighthGeneration())) {
            for (centered in listOf(true, false)) {
                val backup = file.put("centered", centered).toString()
                assertEquals(current.copy(centered = centered, alignEnd = false), parseBackup(backup, current))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(eighthGeneration().put("schemaVersion", 9).toString(), current)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(JSONObject(current.encode()).put("schemaVersion", 8).toString())
        }
    }

    @Test fun everyRestoreModeAndTransitionChoiceRoundTripsWithoutSavingAQueue() {
        assertEquals(QueueRestore.FULL, DevicePreferences().queueRestore)
        assertFalse(DevicePreferences().gapless)
        for (mode in QueueRestore.entries) {
            for (gapless in listOf(false, true)) {
                val changed = sample.copy(queueRestore = mode, gapless = gapless)
                val encoded = changed.encode()
                assertEquals(changed, parseBackup(encoded))
                assertFalse(JSONObject(encoded).has("queue"))
                assertEquals(mode.key, JSONObject(encoded).getString("queueRestore"))
                assertEquals(mode.label, changed.displayValues().getValue("启动时恢复"))
                assertEquals(if (gapless) "开" else "关", changed.displayValues().getValue("自然续播优先无缝衔接"))
            }
        }
    }

    @Test fun playlistAndPreviousPreferencesHaveDesktopDefaultsAndPreserveOlderImports() {
        assertEquals(true, sample.enqueueFullPlaylist)
        assertFalse(sample.restartOnPreviousNearEnd)
        val custom = sample.copy(enqueueFullPlaylist = false, restartOnPreviousNearEnd = true)
        assertEquals(custom, parseBackup(custom.encode(), sample))
        assertEquals(sample, parseBackup(sample.encode(), custom))
        assertEquals("关", custom.displayValues()["点歌时加入整个歌单"])
        assertEquals("开", custom.displayValues()["剩余 10 秒内按上一首从头播放"])
        for (old in listOf(thirdGeneration(), fourthGeneration(), fifthGeneration())) {
            assertEquals(custom, parseBackup(old.toString(), custom))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(fifthGeneration().put("schemaVersion", 6).toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(JSONObject(custom.encode()).put("schemaVersion", 5).toString())
        }
    }

    @Test fun earlierBackupsKeepLocalRestoreAndGaplessChoices() {
        val existing = DevicePreferences(queueRestore = QueueRestore.NONE, gapless = true)
        val expected = sample.copy(queueRestore = QueueRestore.NONE, gapless = true)
        for (original in listOf(firstGeneration(), secondGeneration(), thirdGeneration(), fourthGeneration())) {
            assertEquals(expected, parseBackup(original.toString(), existing))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(fourthGeneration().put("schemaVersion", 5).toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(JSONObject(sample.encode()).put("schemaVersion", 4).toString())
        }
    }

    @Test fun legacyImportsLeaveLocalSceneAndMotionIntact() {
        val existing = DevicePreferences(playerBackground = "custom", playerBackgroundMotion = false, playerBackgroundStrength = 71)
        val old = thirdGeneration()
        assertEquals(sample.copy(playerBackground = "custom", playerBackgroundMotion = false, playerBackgroundStrength = 71),
            parseBackup(old.toString(), existing))
        assertThrows(IllegalArgumentException::class.java) { parseBackup(old.put("schemaVersion", 4).toString()) }
    }

    @Test fun sceneBackupAcceptsOnlyKnownStylesAndNeverAnImage() {
        for (type in listOf("glow", "cover", "custom", "main", "acrylic", "frosted", "quicksand")) {
            val prefs = sample.copy(playerBackground = type, playerBackgroundStrength = 0)
            assertEquals(prefs, parseBackup(prefs.encode()))
            assertFalse(prefs.encode().contains("content://"))
        }
    }

    @Test fun secondGenerationBackupsPreserveCurrentPlayerControls() {
        val old = thirdGeneration().apply {
            put("schemaVersion", 2)
            remove("controlDensity")
            remove("autoHideControls")
        }
        val prior = DevicePreferences(controlDensity = "compact", autoHideControls = true)
        assertEquals(sample.copy(controlDensity = "compact", autoHideControls = true), parseBackup(old.toString(), prior))
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(old.put("schemaVersion", 3).toString())
        }
    }

    @Test fun originalBackupsLeaveNewPlaybackAndLyricsChoicesAlone() {
        val original = thirdGeneration().apply {
            put("schemaVersion", 1)
            remove("controlDensity")
            remove("autoHideControls")
            remove("unmeteredOnly")
            remove("saveBattery")
            remove("font")
            remove("script")
            remove("blur")
        }
        val existing = DevicePreferences(unmeteredOnly = false, saveBattery = false, font = "mono", script = "traditional", blurPercent = 50)
        assertEquals(sample.copy(unmeteredOnly = false, saveBattery = false, font = "mono", script = "traditional", blurPercent = 50), parseBackup(original.toString(), existing))
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(original.put("schemaVersion", 2).toString())
        }
    }

    @Test fun rejectsForeignFormatsAndUnsupportedOrPrivateFieldsBeforeWriting() {
        val source = sample.encode()
        for (key in listOf("device", "path", "account", "token", "offset", "theme", "queue", "uri", "uploadPlays",
            "syncPlayHistory", "volume", "muted")) {
            val candidate = JSONObject(source).put(key, "private").toString()
            assertThrows(IllegalArgumentException::class.java) { parseBackup(candidate) }
            assertFalse(source.contains("private"))
        }
        for ((key, value) in listOf(
            "format" to "betterkugou-theme", "schemaVersion" to 20,
            "volumeCurveEnabled" to "false", "volumeCurveEnabled" to 1, "volumeCurveEnabled" to JSONObject.NULL,
            "skipTrailingSilence" to "true", "skipTrailingSilence" to 0, "skipTrailingSilence" to JSONObject.NULL,
            "startupPage" to "favorite", "startupPage" to "localLikes ", "startupPage" to "unknown",
            "startupPage" to true, "startupPage" to 1, "startupPage" to JSONObject.NULL,
            "autoLyrics" to 1, "autoLyrics" to "true", "autoLyrics" to JSONObject.NULL,
            "alignEnd" to "true", "alignEnd" to 1, "alignEnd" to JSONObject.NULL,
            "wheelArcDegrees" to "54", "wheelArcDegrees" to 35, "wheelArcDegrees" to 55, "wheelArcDegrees" to 150,
            "wheelSpacingPercent" to 95, "wheelSpacingPercent" to 109, "wheelSpacingPercent" to 155,
            "wheelOpening" to JSONObject.NULL, "wheelOpening" to "center", "wheelPace" to "medium",
            "lyricPosition" to 1, "lyricPosition" to "auto",
            "floatingHideInside" to 1, "floatingHidePaused" to "false", "floatingSongOnly" to JSONObject.NULL,
            "floatingAlignment" to "unsafe", "floatingPalette" to "content://test/file",
            "floatingSize" to 13, "floatingSize" to 31, "floatingSize" to "17",
            "floatingSecond" to "private", "floatingSecond" to false,
            "enqueueFullPlaylist" to "true", "restartOnPreviousNearEnd" to 1,
            "queueRestore" to "auto", "queueRestore" to 1, "queueRestore" to JSONObject.NULL,
            "gapless" to "true", "gapless" to 1, "gapless" to JSONObject.NULL,
            "playerBackground" to "content://test/image", "playerBackgroundMotion" to 1,
            "playerBackgroundStrength" to 101, "playerBackgroundStrength" to -1,
            "playerBackgroundStrength" to "70",
            "controlDensity" to "other", "autoHideControls" to 1,
            "preload" to "true", "quality" to "arbitrary", "translation" to 1,
            "blurPercent" to 101, "blurPercent" to -1, "blurPercent" to "1", "font" to "local.ttf", "script" to "invalid",
            "size" to "24", "size" to 15, "size" to 65, "spacing" to -1, "spacing" to 41, "wheel" to JSONObject.NULL
        )) {
            val candidate = JSONObject(source).put(key, value).toString()
            assertThrows(IllegalArgumentException::class.java) { parseBackup(candidate) }
        }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(source + " ".repeat(8192)) }
        assertThrows(IllegalArgumentException::class.java) { parseBackup("[$source]") }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(JSONObject(source).put("centered", true).put("alignEnd", true).toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBackup(JSONObject(source).apply { remove("wheelOpening"); put("unknown", "auto") }.toString())
        }
    }

    @Test fun failedRestoreReappliesPreviousValuesAndReportsDoubleFailure() {
        val original = DevicePreferences()
        val writes = mutableListOf<DevicePreferences>()
        val result = restorePreferences(original, sample) {
            writes += it
            it == original
        }
        assertEquals(listOf(sample, original), writes)
        assertEquals(RestoreResult.REVERTED, result)
        assertEquals(RestoreResult.INCOMPLETE, restorePreferences(original, sample) { false })
        assertEquals(RestoreResult.SAVED, restorePreferences(original, sample) { true })
        assertEquals(RestoreResult.SAVED, restorePreferences(original, original) { error("unexpected write") })
    }

    @Test fun failedPlaybackPreferenceCommitsRevertTheVisibleValueAndAllowExplicitRetry() {
        var visible = QueueRestore.NONE
        assertEquals(RestoreResult.REVERTED, commitOrRevert(visible, QueueRestore.QUEUE) {
            visible = it
            it == QueueRestore.NONE
        })
        assertEquals(QueueRestore.NONE, visible)
        assertEquals(RestoreResult.INCOMPLETE, commitOrRevert(false, true) { false })
        val retries = mutableListOf<Boolean>()
        assertEquals(RestoreResult.SAVED, commitOrRevert(false, false) { retries.add(it) })
        assertEquals(listOf(false), retries)
    }

    @Test fun playbackEditsWaitForAStartupOnlyImportAndItsRollbackWithoutBeingOverwritten() = runBlocking {
        val incoming = desktopPreferences(mapOf("software.defaultPage" to "favorites"), sample, emptySet(), true)
        val review = PreferenceReview(sample, incoming, setOf(DesktopGroup.PLAYBACK))
        assertEquals(sample.copy(startupPage = StartupPage.FAVORITES), review.proposed)
        for (rollback in listOf(false, true)) {
            var stored = sample
            val examined = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val applying = async(Dispatchers.IO) {
                saveReview(review, {
                    val snapshot = stored
                    examined.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                    snapshot
                }) { settings ->
                    stored = settings
                    !rollback || settings == sample
                }
            }
            assertTrue(examined.await(5, TimeUnit.SECONDS))
            val smooth = async(start = CoroutineStart.UNDISPATCHED) {
                savePlaybackSetting(sample.smooth, false, { stored.smooth }) {
                    stored = stored.copy(smooth = it)
                    true
                }
            }
            val restore = async(start = CoroutineStart.UNDISPATCHED) {
                savePlaybackSetting(sample.queueRestore, QueueRestore.NONE, { stored.queueRestore }) {
                    stored = stored.copy(queueRestore = it)
                    true
                }
            }
            try {
                assertFalse(smooth.isCompleted)
                assertFalse(restore.isCompleted)
            } finally {
                finish.countDown()
            }
            assertEquals(if (rollback) RestoreResult.REVERTED else RestoreResult.SAVED, applying.await())
            assertEquals(PlaybackSettingResult(false, RestoreResult.SAVED), smooth.await())
            assertEquals(PlaybackSettingResult(QueueRestore.NONE, RestoreResult.SAVED), restore.await())
            val expected = if (rollback) sample else review.proposed
            assertEquals(expected.copy(smooth = false, queueRestore = QueueRestore.NONE), stored)
        }
    }

    @Test fun conflictRefreshesEachControlAndAStaleImportCannotUndoTheNextEdit() = runBlocking {
        val applied = sample.copy(queueRestore = QueueRestore.QUEUE, smooth = false)
        val review = PreferenceReview(sample, ImportedPreferences(applied))
        var stored = sample
        assertEquals(RestoreResult.SAVED, saveReview(review, { stored }) { stored = it; true })
        val toggle = savePlaybackSetting(true, false, { stored.smooth }) { error("stale switch") }
        assertNull(toggle.result)
        assertFalse(toggle.value)
        val restore = savePlaybackSetting(QueueRestore.FULL, QueueRestore.NONE, { stored.queueRestore }) {
            error("stale queue setting")
        }
        assertNull(restore.result)
        assertEquals(QueueRestore.QUEUE, restore.value)
        val older = PreferenceReview(applied, ImportedPreferences(applied.copy(startupPage = StartupPage.LOCAL)))
        val retry = savePlaybackSetting(restore.value, QueueRestore.NONE, { stored.queueRestore }) {
            stored = stored.copy(queueRestore = it)
            true
        }
        assertEquals(RestoreResult.SAVED, retry.result)
        assertNull(saveReview(older, { stored }) { error("stale import") })
        assertEquals(applied.copy(queueRestore = QueueRestore.NONE), stored)
    }
}
