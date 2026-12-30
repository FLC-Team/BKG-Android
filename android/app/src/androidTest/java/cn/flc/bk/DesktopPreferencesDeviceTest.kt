package cn.flc.bk

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.flc.bk.lyrics.FloatingEffects
import cn.flc.bk.lyrics.floatingOptions
import java.io.ByteArrayInputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise Android's JsonReader and strict UTF-8 boundary with synthetic v1 PC exports. */
@RunWith(AndroidJUnit4::class)
class DesktopPreferencesDeviceTest {
    private val original = DevicePreferences(size = 29)
    private val source = """
        {
          "schemaVersion":1,
          "software":{"restorePlaylist":true,"restorePlaybackState":false},
          "playback":{"quality":"320","syncPlayHistory":true,"showTranslation":false},
          "desktopLyrics":{"doubleLine":true,"hideTranslation":true},
          "fullscreenLyrics":{"karaokeEnabled":true,"fontSize":48,"backgroundMode":"custom"},
          "download":{"downloadPath":"private-path"},
          "other":[{"quality":"private", "name":"ignored"}]
        }
    """.trimIndent()

    private fun withOverlay(fields: String) =
        source.replace("\"doubleLine\":true,", "\"doubleLine\":true,$fields,")

    private fun withPlayback(fields: String) =
        source.replace("\"quality\":\"320\",", "\"quality\":\"320\",$fields,")

    @Test fun onlyThePlaybackCurveFlagCanCrossFromTheDesktopVolumeSettings() = runBlocking {
        val local = original.copy(volumeCurveEnabled = true)
        suspend fun read(document: String) = document.byteInputStream().loadPreferences(local).values
        val baseline = read(source)
        assertTrue(baseline.volumeCurveEnabled)
        val privateValues = "\"volume\":15,\"isMuted\":true,\"muted\":true"
        val curve = "\"volumeCurveEnabled\":false"
        assertEquals(baseline, read(withPlayback(privateValues)))
        assertEquals(baseline, read(withOverlay(curve)))
        val exported = withPlayback("$curve,$privateValues")
        assertEquals(baseline.copy(volumeCurveEnabled = false), read(exported))
        assertEquals(setOf("playback.volumeCurveEnabled"), readDesktopFields(exported).keys - readDesktopFields(source).keys)
        for (bad in listOf("\"false\"", "0", "null", "false,\"volumeCurveEnabled\":true")) {
            assertTrue(runCatching { read(withPlayback("\"volumeCurveEnabled\":$bad")) }.isFailure)
        }
    }

    @Test fun onlyExplicitPcPlaybackFlagsCanChangeTrailingSilence() = runBlocking {
        val local = original.copy(skipTrailingSilence = false, preload = false, smooth = false)
        suspend fun read(document: String) = document.byteInputStream().loadPreferences(local).values
        val originalPlayback = read(source)
        assertFalse(originalPlayback.skipTrailingSilence)
        val enabled = "\"skipTrailingSilence\":true"
        assertEquals(originalPlayback.copy(skipTrailingSilence = true), read(withPlayback(enabled)))
        assertEquals(originalPlayback, read(withOverlay(enabled)))
        for (bad in listOf("\"true\"", "1", "null", "true,\"skipTrailingSilence\":false")) {
            assertTrue(runCatching { read(withPlayback("\"skipTrailingSilence\":$bad")) }.isFailure)
        }
    }

    @Test fun optionalPcMotionFlagsUseOnlyExplicitBooleansFromDesktopLyrics() = runBlocking {
        val local = original.copy(floatingSecond = "next", floatingTransitionEnabled = false,
            floatingTransitionBlur = false, floatingEfficientMode = true)
        suspend fun overlay(document: String): DevicePreferences {
            val incoming = document.byteInputStream().loadPreferences(local)
            return PreferenceReview(local, incoming, setOf(DesktopGroup.FLOATING)).proposed
        }
        assertEquals(local, overlay(source))
        for ((key, value, expected) in listOf(
            Triple("transitionEnabled", true, local.copy(floatingTransitionEnabled = true)),
            Triple("transitionBlur", true, local.copy(floatingTransitionBlur = true)),
            Triple("efficientMode", false, local.copy(floatingEfficientMode = false))
        )) {
            assertEquals(expected, overlay(withOverlay("\"$key\":$value")))
            assertEquals(local, overlay(withPlayback("\"$key\":$value")))
            for (bad in listOf("\"false\"", "0", "null", "true,\"$key\":false")) {
                val invalid = withOverlay("\"$key\":$bad")
                assertTrue("Accepted $key = $bad", runCatching { overlay(invalid) }.isFailure)
            }
        }
    }

    @Test fun textFlagsBelongToLyricsEvenWhenThePcExportsThemInsidePlayback() = runBlocking {
        val flags = "\"segmentLyrics\":true,\"showProfanity\":true"
        val incoming = withPlayback(flags).byteInputStream().loadPreferences(original)
        assertTrue(incoming.values.segmentLyrics && incoming.values.showProfanity)
        val other = PreferenceReview(original, incoming, setOf(DesktopGroup.FLOATING, DesktopGroup.PLAYBACK)).proposed
        assertFalse(other.segmentLyrics || other.showProfanity)
        val chosen = PreferenceReview(original, incoming, setOf(DesktopGroup.LYRICS)).proposed
        assertTrue(chosen.segmentLyrics && chosen.showProfanity)
        assertEquals(original.quality, chosen.quality)
        assertEquals(chosen, chosen.encode().byteInputStream().loadPreferences(original).values)
        val ignored = withOverlay(flags).byteInputStream().loadPreferences(original)
        assertFalse(ignored.values.segmentLyrics || ignored.values.showProfanity)
        for (key in listOf("segmentLyrics", "showProfanity")) {
            for (value in listOf("\"true\"", "1", "null", "true,\"$key\":false")) {
                val doc = withPlayback("\"$key\":$value")
                assertTrue(runCatching { doc.byteInputStream().loadPreferences(chosen) }.isFailure)
            }
        }
    }

    @Test fun onlyPortableChangesSurviveBothVersionsAndUnknownSubtrees() = runBlocking {
        val latest = source.replace("private-path", "private-path".repeat(900))
        val before = "\uFEFF$latest".byteInputStream().loadPreferences(original)
        assertTrue(before.desktop)
        assertEquals(48, before.values.size)
        assertEquals("320", before.values.quality)
        assertFalse(before.values.translation)
        assertEquals("next", before.values.floatingSecond)
        assertFalse(before.values.encode().contains("floatingSongOnly"))
        assertEquals(original.playerBackground, before.values.playerBackground)
        assertFalse(before.toString().contains("private"))
        assertFalse(before.values.encode().contains("syncPlayHistory"))
        val roundTrip = before.values.encode().byteInputStream().loadPreferences(original)
        assertFalse(roundTrip.desktop)
        assertEquals(before.values, roundTrip.values)
    }

    @Test fun pcVisibilityAndFlowSurviveAndroidExportWithoutImportingAnImage() = runBlocking {
        val input = source.replace("\"backgroundMode\":\"custom\"",
            "\"showControls\":false,\"backgroundMode\":\"main\",\"backgroundMotion\":\"quicksand\"")
        val incoming = input.byteInputStream().loadPreferences(original)
        val lyrics = PreferenceReview(original, incoming, setOf(DesktopGroup.LYRICS)).proposed
        assertFalse(lyrics.showControls)
        assertEquals("main", lyrics.playerBackground)
        assertTrue(lyrics.playerBackgroundFlow)
        assertEquals(lyrics, lyrics.encode().byteInputStream().loadPreferences(original).values)
        assertTrue(PreferenceReview(original, incoming, setOf(DesktopGroup.PLAYBACK)).proposed.showControls)
    }

    @Test fun softwareStartupPageImportsIndependentlyOfQueueAndLyricChoices() = runBlocking {
        val local = original.copy(startupPage = StartupPage.LOCAL_LIKES)
        assertEquals(local.startupPage, source.byteInputStream().loadPreferences(local).values.startupPage)
        for (page in listOf(StartupPage.HOME, StartupPage.FAVORITES)) {
            val text = source.replace("\"software\":{", "\"software\":{\"defaultPage\":\"${page.value}\",")
            val imported = text.byteInputStream().loadPreferences(local)
            val playback = PreferenceReview(local, imported, setOf(DesktopGroup.PLAYBACK)).proposed
            assertEquals(page, playback.startupPage)
            assertEquals(page.title, playback.displayValues()["启动页面"])
            assertEquals(local.startupPage, PreferenceReview(local, imported, setOf(DesktopGroup.LYRICS)).proposed.startupPage)
            assertEquals(playback, playback.encode().byteInputStream().loadPreferences(local).values)
        }
    }

    @Test fun fullscreenStyleAndIdlePlaybackSwitchRemainIndependent() = runBlocking {
        for (enabled in listOf(true, false)) {
            val local = original.copy(autoLyrics = !enabled)
            assertEquals(local.autoLyrics, source.byteInputStream().loadPreferences(local).values.autoLyrics)
            val withSwitch = source.replace("\"quality\":", "\"fullscreenLyrics\":$enabled,\"quality\":")
            val imported = withSwitch.byteInputStream().loadPreferences(local)
            val playback = PreferenceReview(local, imported, setOf(DesktopGroup.PLAYBACK)).proposed
            val style = PreferenceReview(local, imported, setOf(DesktopGroup.LYRICS)).proposed
            assertEquals(enabled, playback.autoLyrics)
            assertEquals(local.size, playback.size)
            assertEquals(local.autoLyrics, style.autoLyrics)
            assertEquals(48, style.size)
            assertEquals(playback, playback.encode().byteInputStream().loadPreferences(local).values)
        }
    }

    @Test fun explicitNullFollowsThePaneWhileAbsentAndFixedOpeningsStayDistinct() = runBlocking {
        val current = original.copy(wheelOpening = "left")
        val linked = source.replace("\"fontSize\":48", """
            "fontSize":48,"position":"left","alignment":"right","lineAnimation":"wheel",
            "wheelArcDegrees":144,"wheelSpacingPercent":100,"wheelOpening":null,"wheelPace":"old"
        """.trimIndent())
        val incoming = linked.byteInputStream().loadPreferences(current)
        val applied = PreferenceReview(current, incoming, setOf(DesktopGroup.LYRICS)).proposed
        assertEquals(current.copy(
            size = 48, translation = false, centered = false, alignEnd = true,
            lyricPosition = "left", wheel = true, wheelArcDegrees = 144, wheelSpacingPercent = 100,
            wheelOpening = "auto", wheelPace = "old"
        ), applied)
        assertEquals("跟随布局", applied.displayValues()["轮盘开口"])
        assertEquals("靠右", applied.displayValues()["歌词对齐"])
        assertEquals("经典", applied.displayValues()["换句节奏"])
        assertEquals(applied, applied.encode().byteInputStream().loadPreferences(current).values)
        assertEquals("left", source.byteInputStream().loadPreferences(current).values.wheelOpening)
        val fixed = linked.replace("\"wheelOpening\":null", "\"wheelOpening\":\"right\"")
        assertEquals("right", fixed.byteInputStream().loadPreferences(current).values.wheelOpening)
    }

    /** Use the production two-file import path, but never read or write the app's live settings. */
    @Test fun overlayImportKeepsWindowStateLocalAndHonorsConflictsRollbackAndLegacyBackups() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        val playback = app.getSharedPreferences("backup-player-$id", Context.MODE_PRIVATE)
        val style = app.getSharedPreferences("backup-lyrics-$id", Context.MODE_PRIVATE)
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "lyrics" && mode == Context.MODE_PRIVATE)
                return style
            }
        }
        val files = PreferenceFiles(context, playback) {
            storedStartupPage({ playback.getString(StartupPage.PREFERENCE, null) }, { error(it) })
        }
        try {
            val old = original.copy(floatingKaraoke = "word", floatingPalette = "mint",
                floatingActiveColor = "#ABCDEF", floatingTextColor = "#aaBBcc",
                floatingTranslationColor = "#778899",
                floatingEffects = FloatingEffects(strokeWidth = 45, shadowDirection = 270, shadowColor = "#CC2211"))
            assertTrue(files.write(old))
            assertTrue(style.edit().putString("private-offset", "local-only")
                .putBoolean("floatingEnabled", false).putBoolean("floatingLocked", true)
                .putInt("floatingX", 53).commit())
            assertEquals(old, files.read())
            val lyricFile = withPlayback("\"segmentLyrics\":true,\"showProfanity\":true")
            val lyricImport = lyricFile.byteInputStream().loadPreferences(old)
            val lyrics = PreferenceReview(old, lyricImport, setOf(DesktopGroup.LYRICS))
            assertEquals(RestoreResult.SAVED, saveReview(lyrics, { files.read() }, write = files::write))
            assertTrue(style.getBoolean("segmentLyrics", false) && style.getBoolean("showProfanity", false))
            assertEquals(lyrics.proposed, files.read())
            assertEquals("local-only", style.getString("private-offset", null))
            assertTrue(style.edit().putBoolean("showProfanity", false).commit())
            val stale = PreferenceReview(lyrics.proposed, ImportedPreferences(old))
            assertNull(saveReview(stale, { files.read() }) { error("Overwrote a newer lyric preference") })
            val edited = files.read()
            assertEquals(lyrics.proposed.copy(showProfanity = false), edited)
            assertEquals(RestoreResult.REVERTED, saveReview(PreferenceReview(edited, ImportedPreferences(old)),
                { files.read() }) { files.write(it) && it == edited })
            assertEquals(edited, files.read())
            assertTrue(files.write(old))
            assertEquals(old, files.read())
            val document = withOverlay("""
                "karaokeEnabled":false,"activeColor":"#000000","textColor":"",
                "translationColor":"#AAbbCC","locked":false,"enabled":true,
                "transitionEnabled":false,"transitionBlur":false,"efficientMode":true,
                "strokeWidth":192.5,"shadowEnabled":true,"shadowColorMode":"custom",
                "shadowColor":"#aABbCC","shadowDepth":35,"shadowDirection":360,
                "shadowOpacity":-4,"shadowRadius":6.1,
                "bounds":{"x":0},"fontFamily":"private-font","theme":"minimal"
            """.trimIndent())
            val incoming = document.byteInputStream().loadPreferences(old)
            assertTrue(incoming.values.highlightWords)
            assertFalse(incoming.toString().contains("private"))
            assertEquals(old, files.read())
            val review = PreferenceReview(old, incoming, setOf(DesktopGroup.FLOATING))
            val changed = old.copy(floatingSecond = "next", floatingKaraoke = "line",
                floatingActiveColor = "#000000", floatingTextColor = "", floatingTranslationColor = "#aabbcc",
                floatingTransitionEnabled = false, floatingTransitionBlur = false, floatingEfficientMode = true,
                floatingEffects = FloatingEffects(
                    strokeWidth = 193, shadowEnabled = true, shadowColorMode = "custom", shadowColor = "#aabbcc",
                    shadowDepth = 30, shadowDirection = 360, shadowOpacity = 0, shadowRadius = 6
                ))
            assertEquals(changed, review.proposed)
            assertEquals("整句", changed.displayValues()["悬浮高亮方式"])
            assertEquals("193%", changed.displayValues()["悬浮描边宽度"])
            assertEquals("30 dp", changed.displayValues()["悬浮阴影深度"])
            assertEquals("6 dp", changed.displayValues()["悬浮阴影模糊半径"])
            assertTrue("已唱颜色" in changed.floating.ink.adjusted)
            assertEquals(RestoreResult.SAVED, saveReview(review, { files.read() }, write = files::write))
            assertEquals(changed, files.read())
            assertEquals(changed.floating, style.floatingOptions())
            assertFalse(style.getBoolean("floatingTransitionEnabled", true))
            assertFalse(style.getBoolean("floatingTransitionBlur", true))
            assertTrue(style.getBoolean("floatingEfficientMode", false))
            val portable = files.read().encode()
            assertEquals(19, JSONObject(portable).getInt("schemaVersion"))
            assertEquals(63, JSONObject(portable).length())
            assertFalse(portable.contains("private") || portable.contains("local-only"))
            for (key in listOf("floatingEnabled", "floatingLocked", "floatingX", "overlayPermission", "bounds")) {
                assertFalse(JSONObject(portable).has(key))
            }
            assertEquals(changed, portable.byteInputStream().loadPreferences(old).values)
            val fifteen = JSONObject(portable).apply {
                put("schemaVersion", 15)
                remove("fitLyricSize")
                remove("blurEnabled")
                remove("blurPercent")
                put("blur", if (changed.blurPercent == 0) 0 else 2)
                remove("showControls")
                remove("playerBackgroundFlow")
                remove("volumeCurveEnabled")
                remove("skipTrailingSilence")
                remove("floatingTransitionEnabled")
                remove("floatingTransitionBlur")
                remove("floatingEfficientMode")
            }
            val legacy = changed.copy(fitLyricSize = false, floatingTransitionEnabled = old.floatingTransitionEnabled,
                floatingTransitionBlur = old.floatingTransitionBlur, floatingEfficientMode = old.floatingEfficientMode)
            assertEquals(legacy, fifteen.toString().byteInputStream().loadPreferences(old).values)
            assertEquals(changed.copy(fitLyricSize = false), fifteen.toString().byteInputStream().loadPreferences(changed).values)
            val thirteen = fifteen.apply {
                put("schemaVersion", 13)
                put("floatingSongOnly", true)
                remove("segmentLyrics")
                remove("showProfanity")
            }
            val local = old.copy(segmentLyrics = true, showProfanity = true)
            assertEquals(legacy.copy(segmentLyrics = true, showProfanity = true),
                thirteen.toString().byteInputStream().loadPreferences(local).values)
            val twelve = thirteen.apply {
                put("schemaVersion", 12)
                for (key in listOf("floatingStrokeWidth", "floatingShadowEnabled", "floatingShadowColorMode",
                    "floatingShadowColor", "floatingShadowDepth", "floatingShadowDirection",
                    "floatingShadowOpacity", "floatingShadowRadius")) remove(key)
            }
            assertEquals(legacy.copy(floatingEffects = old.floatingEffects),
                twelve.toString().byteInputStream().loadPreferences(old).values)
            val previous = twelve.apply {
                put("schemaVersion", 11)
                for (key in listOf("floatingKaraoke", "floatingActiveColor", "floatingTextColor",
                    "floatingTranslationColor")) remove(key)
            }
            assertEquals(old.copy(fitLyricSize = false, floatingSecond = "next"),
                previous.toString().byteInputStream().loadPreferences(old).values)
            val back = PreferenceReview(changed, ImportedPreferences(old))
            assertEquals(RestoreResult.REVERTED, saveReview(back, { files.read() }) {
                assertTrue(files.write(it))
                it == changed
            })
            assertEquals(changed, files.read())
            assertTrue(style.edit().putBoolean("floatingTransitionBlur", true).commit())
            assertNull(saveReview(back, { files.read() }) { error("Overwrote a suspended blur preference") })
            assertEquals(changed.copy(floatingTransitionBlur = true), files.read())
            assertTrue(files.write(changed))
            assertTrue(style.edit().putInt("floatingShadowDepth", 9).commit())
            assertNull(saveReview(back, { files.read() }) { error("Newer effect overwritten") })
            assertEquals(changed.copy(floatingEffects = changed.floatingEffects.copy(shadowDepth = 9)), files.read())
            assertTrue(files.write(changed))
            assertTrue(style.edit().putString("floatingKaraoke", "follow").commit())
            assertNull(saveReview(back, { files.read() }) { error("Newer local edit overwritten") })
            assertEquals(changed.copy(floatingKaraoke = "follow"), files.read())
            assertFalse(style.getBoolean("floatingEnabled", true))
            assertTrue(style.getBoolean("floatingLocked", false))
            assertEquals(53, style.getInt("floatingX", 0))
            assertEquals("local-only", style.getString("private-offset", null))
        } finally {
            app.deleteSharedPreferences("backup-player-$id")
            app.deleteSharedPreferences("backup-lyrics-$id")
        }
    }

    @Test fun brokenAndNonExportedDocumentsCannotReachConfirmation() = runBlocking {
        val documents = listOf(
            source + "{}", source.dropLast(1),
            source.replace("320", "invalid"),
            source.replace("\"quality\":", "\"quality\":\"128\",\"qual\\u0069ty\":"),
            source.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1"),
            source.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
            source.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
            source.replace("\"software\":{", "\"software\":{\"defaultPage\":\"local\","),
            source.replace("\"software\":{", "\"software\":{\"defaultPage\":\"localLikes\","),
            source.replace("\"software\":{", "\"software\":{\"defaultPage\":false,"),
            source.replace("\"software\":{", "\"software\":{\"defaultPage\":\"home\",\"defaultPage\":\"favorites\","),
            source.replace("\"quality\":", "\"fullscreenLyrics\":{},\"quality\":"),
            source.replace("\"quality\":", "\"fullscreenLyrics\":\"true\",\"quality\":"),
            source.replace("\"quality\":", "\"fullscreenLyrics\":true,\"fullscreenLyrics\":false,\"quality\":"),
            withOverlay("\"karaokeEnabled\":\"false\""),
            withOverlay("\"karaokeEnabled\":null"),
            withOverlay("\"activeColor\":\"#112233\",\"activeCol\\u006fr\":\"\""),
            withOverlay("\"textColor\":\"#ff113355\""),
            withOverlay("\"translationColor\":\"#f00\""),
            withOverlay("\"activeColor\":null"),
            withOverlay("\"activeColor\":{\"path\":\"private\"}"),
            withOverlay("\"shadowColor\":\"private-color\""),
            withOverlay("\"shadowColor\":\"\""),
            withOverlay("\"shadowEnabled\":1"),
            withOverlay("\"shadowColorMode\":\"other\""),
            withOverlay("\"shadowDepth\":1,\"shadowD\\u0065pth\":2"),
            withOverlay("\"shadowRadius\":1e400"),
            withOverlay("\"strokeWidth\":{}"),
            withOverlay("\"shadowOpacity\":\"55\""),
            JSONObject(original.encode()).put("floatingStrokeWidth", 201).toString(),
            JSONObject(original.encode()).put("floatingShadowDepth", 0.5).toString(),
            JSONObject(original.encode()).put("floatingShadowOpacity", "50").toString(),
            source.replace("\"other\"", "\"session\""), source.replace("\"other\"", "\"format\""),
            source.replace("desktopLyrics", "unrelated"), source.replace("false", "null"),
            source.replace("\"320\"", "320"), source.replace("48", "48.5"),
            source.replace("\"fontSize\":48", "\"wheelOpening\":\"auto\""),
            source.replace("\"fontSize\":48", "\"wheelOpening\":null,\"wheelOpening\":\"left\""),
            source.replace("\"fontSize\":48", "\"wheelPace\":null"),
            source.replace("\"fontSize\":48", "\"position\":null"),
            source.replace("\"fontSize\":48", "\"wheelSpacingPercent\":126"),
            source.replace("\"fontSize\":48", "\"wheelArcDegrees\":53.5"),
            source.replace("\"fontSize\":48", "\"wheelArcDegrees\":\"54\""),
            source + " ".repeat(256 * 1024),
            original.encode() + " ".repeat(8192)
        )
        val badUtf8 = source.toByteArray().also { it[source.indexOf("private-path")] = 0xff.toByte() }
        for ((index, bytes) in (documents.map { it.toByteArray() } + listOf(badUtf8)).withIndex()) {
            val result = runCatching { ByteArrayInputStream(bytes).loadPreferences(original) }
            assertTrue("Accepted invalid document #$index", result.isFailure)
        }
    }
}
