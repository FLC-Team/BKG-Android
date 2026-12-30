package cn.flc.bk

import cn.flc.bk.lyrics.FloatingEffects
import cn.flc.bk.lyrics.activeBlur
import cn.flc.bk.player.QueueRestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class DesktopPreferencesTest {
    private val base = DevicePreferences(quality = "flac", script = "traditional", blurPercent = 50,
        unmeteredOnly = false, gapless = true, autoHideControls = true, floatingPalette = "mint")
    private val settings = mapOf<String, Any>(
        "playback.quality" to "high", "playback.preloadNextTrack" to false,
        "playback.smoothTrackSwitch" to false, "playback.enqueueFullPlaylist" to false,
        "playback.restartOnPreviousNearEnd" to true, "playback.showTranslation" to false,
        "playback.romanization" to "on", "playback.preferSimplifiedChinese" to true,
        "software.restorePlaylist" to true, "software.restorePlaybackState" to false,
        "fullscreenLyrics.karaokeEnabled" to false, "fullscreenLyrics.lineAnimation" to "wheel",
        "fullscreenLyrics.alignment" to "left", "fullscreenLyrics.fontSize" to 64,
        "fullscreenLyrics.wheelOpening" to "right", "fullscreenLyrics.position" to "left",
        "fullscreenLyrics.wheelArcDegrees" to 84, "fullscreenLyrics.wheelSpacingPercent" to 125,
        "fullscreenLyrics.wheelPace" to "soft",
        "fullscreenLyrics.lineSpacing" to 0, "fullscreenLyrics.controlsLayout" to "compact",
        "fullscreenLyrics.autoHideControls" to false, "fullscreenLyrics.blurEnabled" to true,
        "fullscreenLyrics.blurPercent" to 25, "fullscreenLyrics.backgroundMode" to "cover",
        "fullscreenLyrics.backgroundMotion" to "quicksand", "desktopLyrics.doubleLine" to true,
        "desktopLyrics.hideTranslation" to false, "desktopLyrics.alignment" to "right",
        "desktopLyrics.songInfoOnly" to true, "desktopLyrics.autoHidePaused" to true,
        "desktopLyrics.hideOnLyricView" to true
    )
    private fun convert(changes: Map<String, Any>) =
        desktopPreferences(settings + changes, base, setOf("simplified"), true).values

    @Test fun previewAndSelectedGroupsDoNotExpandTheMobileWhitelist() {
        val next = convert(emptyMap())
        val playback = base.copy(quality = "high", preload = false, smooth = false,
            enqueueFullPlaylist = false, restartOnPreviousNearEnd = true, queueRestore = QueueRestore.FULL)
        val lyrics = base.copy(translation = false, reading = true, script = "simplified", highlightWords = false,
            wheel = true, centered = false, size = 64, spacing = 0, controlDensity = "compact",
            wheelOpening = "right", lyricPosition = "left", wheelArcDegrees = 84, wheelSpacingPercent = 125,
            wheelPace = "soft",
            autoHideControls = false, blurPercent = 25, playerBackground = "cover", playerBackgroundFlow = true)
        val floating = base.copy(floatingSecond = "auto", floatingAlignment = "end",
            floatingHidePaused = true, floatingHideInside = true)
        assertEquals(playback, base.withDesktopGroups(next, setOf(DesktopGroup.PLAYBACK)))
        assertEquals(lyrics, base.withDesktopGroups(next, setOf(DesktopGroup.LYRICS)))
        assertEquals(floating, base.withDesktopGroups(next, setOf(DesktopGroup.FLOATING)))
        assertEquals(base, base.withDesktopGroups(next, emptySet()))
        assertEquals(next, base.withDesktopGroups(next, DesktopGroup.entries.toSet()))
        assertEquals(next, parseBackup(next.encode()))
        val harmful = next.copy(gapless = false, unmeteredOnly = true, floatingPalette = "rose", font = "mono")
        assertEquals(next, base.withDesktopGroups(harmful, DesktopGroup.entries.toSet()))
    }

    @Test fun playbackCurveImportsIndependentlyOfVolumeAndMute() {
        val key = "playback.volumeCurveEnabled"
        val deviceOnly = mapOf("playback.volume" to 25, "playback.isMuted" to true, "playback.muted" to true)
        for (enabled in listOf(false, true)) {
            val local = base.copy(volumeCurveEnabled = !enabled)
            fun preview(fields: Map<String, Any?>) = desktopPreferences(fields, local, emptySet(), true)
            assertEquals(local, preview(deviceOnly).values)
            val incoming = preview(deviceOnly + (key to enabled))
            assertEquals(local.copy(volumeCurveEnabled = enabled),
                PreferenceReview(local, incoming, setOf(DesktopGroup.PLAYBACK)).proposed)
            assertEquals(local, PreferenceReview(local, incoming, setOf(DesktopGroup.LYRICS, DesktopGroup.FLOATING)).proposed)
            for (bad in listOf("true", 1, null)) {
                assertThrows(IllegalArgumentException::class.java) { preview(mapOf(key to bad)) }
            }
        }
    }

    @Test fun trailingSilenceBelongsOnlyToPlaybackAndMissingValuesKeepTheLocalChoice() {
        val key = "playback.skipTrailingSilence"
        for (enabled in listOf(false, true)) {
            val local = base.copy(skipTrailingSilence = !enabled, preload = false, smooth = false)
            fun preview(fields: Map<String, Any?>) = desktopPreferences(fields, local, emptySet(), true)
            assertEquals(local, preview(emptyMap()).values)
            val incoming = preview(mapOf(key to enabled))
            assertEquals(local.copy(skipTrailingSilence = enabled),
                PreferenceReview(local, incoming, setOf(DesktopGroup.PLAYBACK)).proposed)
            assertEquals(local, PreferenceReview(local, incoming, setOf(DesktopGroup.LYRICS, DesktopGroup.FLOATING)).proposed)
            for (bad in listOf("false", 0, null)) {
                assertThrows(IllegalArgumentException::class.java) { preview(mapOf(key to bad)) }
            }
        }
    }

    @Test fun startupPageAcceptsOnlyTheTwoDesktopDestinationsThroughPlayback() {
        val local = base.copy(startupPage = StartupPage.LOCAL_LIKES)
        fun preview(fields: Map<String, Any?>) = desktopPreferences(fields, local, emptySet(), true)
        assertEquals(local, preview(emptyMap()).values)
        for (choice in listOf(StartupPage.HOME, StartupPage.FAVORITES)) {
            val imported = preview(mapOf("software.defaultPage" to choice.value))
            val playback = PreferenceReview(local, imported, setOf(DesktopGroup.PLAYBACK)).proposed
            assertEquals(local.copy(startupPage = choice), playback)
            assertEquals(local, PreferenceReview(local, imported, setOf(DesktopGroup.LYRICS, DesktopGroup.FLOATING)).proposed)
        }
        for (bad in listOf("favorite", "HOME", "local", "localLikes", "favorites ", "", 1, true, null)) {
            assertThrows(IllegalArgumentException::class.java) { preview(mapOf("software.defaultPage" to bad)) }
        }
    }

    @Test fun automaticLyricsUsesOnlyAnExplicitBooleanInThePlaybackGroup() {
        for (enabled in listOf(false, true)) {
            val local = base.copy(autoLyrics = !enabled)
            val style = mapOf("fullscreenLyrics.karaokeEnabled" to false)
            val absent = desktopPreferences(style, local, emptySet(), true)
            assertEquals(local.autoLyrics, absent.values.autoLyrics)
            val incoming = desktopPreferences(style + ("playback.fullscreenLyrics" to enabled), local, emptySet(), true)
            assertEquals(local.copy(autoLyrics = enabled),
                PreferenceReview(local, incoming, setOf(DesktopGroup.PLAYBACK)).proposed)
            assertEquals(local.copy(highlightWords = false),
                PreferenceReview(local, incoming, setOf(DesktopGroup.LYRICS)).proposed)
        }
        for (bad in listOf(null, 1, "true", mapOf("karaokeEnabled" to true))) {
            assertThrows(IllegalArgumentException::class.java) {
                desktopPreferences(mapOf("playback.fullscreenLyrics" to bad), base, emptySet(), true)
            }
        }
    }

    @Test fun mainAndCustomKeepLocalResourcesWhileControlVisibilityAndFlowAreIndependent() {
        val imported = convert(mapOf("fullscreenLyrics.showControls" to false,
            "fullscreenLyrics.backgroundMode" to "main"))
        assertFalse(imported.showControls)
        assertEquals("compact", imported.controlDensity)
        assertEquals("main", imported.playerBackground)
        assertTrue(imported.playerBackgroundFlow)
        val old = base.copy(showControls = false, playerBackgroundFlow = true)
        val static = desktopPreferences(mapOf("fullscreenLyrics.backgroundMotion" to "static"), old,
            emptySet(), true).values
        assertEquals(old.copy(playerBackgroundFlow = false, playerBackgroundMotion = false), static)
        val beat = desktopPreferences(mapOf("fullscreenLyrics.backgroundMotion" to "beat"), old,
            emptySet(), true)
        assertEquals(static, beat.values)
        assertTrue(beat.notes.any { "鼓点" in it })
        assertEquals(old, desktopPreferences(emptyMap(), old, emptySet(), true).values)
        assertThrows(IllegalArgumentException::class.java) { convert(mapOf("fullscreenLyrics.showControls" to 1)) }
    }

    @Test fun unmappableOrMissingSettingsPreserveThePhoneAndNeverReferToDesktopFiles() {
        val result = desktopPreferences(settings + mapOf(
            "fullscreenLyrics.alignment" to "right", "fullscreenLyrics.backgroundMode" to "custom",
            "fullscreenLyrics.backgroundImage" to "private", "playback.syncPlayHistory" to true
        ), base, emptySet(), false)
        assertEquals(base.blurPercent, result.values.blurPercent)
        assertEquals(base.script, result.values.script)
        assertFalse(result.values.centered)
        assertTrue(result.values.alignEnd)
        assertEquals(base.playerBackground, result.values.playerBackground)
        assertFalse(result.values.encode().contains("private"))
        assertFalse(result.notes.any { it.contains("private") })
        assertEquals(base, desktopPreferences(emptyMap(), base, emptySet(), true).values)
    }

    @Test fun alignmentPaneAndOpeningRemainIndependentAcrossSelections() {
        val local = base.copy(centered = false, alignEnd = true, wheelOpening = "right",
            wheelArcDegrees = 144, wheelSpacingPercent = 150, wheelPace = "old")
        fun preview(changes: Map<String, Any?>) = desktopPreferences(changes, local, emptySet(), true)
        assertEquals(local, preview(emptyMap()).values)
        val follow = preview(mapOf("fullscreenLyrics.wheelOpening" to null, "fullscreenLyrics.position" to "left"))
        assertEquals(local.copy(wheelOpening = "auto", lyricPosition = "left"), follow.values)
        assertEquals(local, PreferenceReview(local, follow, setOf(DesktopGroup.FLOATING)).proposed)
        assertEquals(follow.values, PreferenceReview(local, follow, setOf(DesktopGroup.LYRICS)).proposed)
        val left = preview(mapOf("fullscreenLyrics.alignment" to "left")).values
        assertEquals(local.copy(alignEnd = false), left)
        val center = preview(mapOf("fullscreenLyrics.alignment" to "center")).values
        assertEquals(local.copy(centered = true, alignEnd = false), center)
        val fixed = preview(mapOf("fullscreenLyrics.wheelOpening" to "left")).values
        assertEquals(local.copy(wheelOpening = "left"), fixed)
        assertThrows(IllegalArgumentException::class.java) { preview(mapOf("fullscreenLyrics.position" to null)) }
    }

    @Test fun pcQueueAndPositionAreIndependentOfRestoringThePlayingState() {
        val local = base.copy(queueRestore = QueueRestore.QUEUE)
        fun restore(fields: Map<String, Any?>) = desktopPreferences(fields, local, emptySet(), true).values.queueRestore
        for (transport in listOf(true, false, null)) {
            val fields = transport?.let { mapOf("software.restorePlaybackState" to it) }.orEmpty()
            assertEquals(QueueRestore.QUEUE, restore(fields))
            assertEquals(QueueRestore.FULL, restore(fields + ("software.restorePlaylist" to true)))
            assertEquals(QueueRestore.NONE, restore(fields + ("software.restorePlaylist" to false)))
        }
        assertThrows(IllegalArgumentException::class.java) { restore(mapOf("software.restorePlaybackState" to "false")) }
    }

    @Test fun secondLineHonorsTranslationAndRowCount() {
        assertEquals("off", convert(mapOf("desktopLyrics.doubleLine" to false)).floatingSecond)
        assertEquals("next", convert(mapOf("desktopLyrics.hideTranslation" to true)).floatingSecond)
        val disabled = convert(mapOf("fullscreenLyrics.blurEnabled" to false, "fullscreenLyrics.blurPercent" to 17))
        assertFalse(disabled.blurEnabled)
        assertEquals(17, disabled.blurPercent)
        assertEquals(0, disabled.lyricStyle().activeBlur)
    }

    @Test fun desktopConversionChoosesTheRequestedDirectionOrKeepsLocalScript() {
        val key = "playback.preferSimplifiedChinese"
        for ((flag, requested) in listOf(true to "simplified", false to "traditional")) {
            val other = if (flag) "traditional" else "simplified"
            val local = base.copy(script = other)
            val fields = mapOf(key to flag)
            val available = desktopPreferences(fields, local, setOf("traditional", "simplified"), true)
            assertEquals(local.copy(script = requested), available.values)
            assertTrue(available.notes.isEmpty())
            val unavailable = desktopPreferences(fields, local, setOf(other), true)
            assertEquals(local, unavailable.values)
            assertTrue(unavailable.notes.single().contains(if (flag) "简体" else "繁体"))
            val unchanged = base.copy(script = "original")
            assertEquals(unchanged, desktopPreferences(fields, unchanged, emptySet(), true).values)
        }
    }

    @Test fun playbackTextOptionsTravelOnlyWithTheLyricsGroup() {
        val local = base.copy(segmentLyrics = true, showProfanity = true)
        fun read(fields: Map<String, Any?>) = desktopPreferences(fields, local, emptySet(), false)
        assertEquals(local, read(emptyMap()).values)
        assertEquals(local, read(mapOf("fullscreenLyrics.segmentLyrics" to false, "desktopLyrics.showProfanity" to false)).values)
        for (key in listOf("segmentLyrics", "showProfanity")) {
            val incoming = read(mapOf("playback.$key" to false))
            val expected = if (key == "segmentLyrics") local.copy(segmentLyrics = false) else local.copy(showProfanity = false)
            assertEquals(expected, PreferenceReview(local, incoming, setOf(DesktopGroup.LYRICS)).proposed)
            assertEquals(local, PreferenceReview(local, incoming, setOf(DesktopGroup.PLAYBACK, DesktopGroup.FLOATING)).proposed)
            for (value in listOf(null, 1, 0, "false", "true")) {
                assertThrows(IllegalArgumentException::class.java) { read(mapOf("playback.$key" to value)) }
            }
        }
    }

    @Test fun desktopColorsAndKaraokeAreOptionalIndependentAndConfinedToTheFloatingGroup() {
        val local = base.copy(floatingKaraoke = "word", floatingActiveColor = "#FFAA88",
            floatingTextColor = "#567890", floatingTranslationColor = "#EACEDD")
        fun read(fields: Map<String, Any?>) = desktopPreferences(fields, local, emptySet(), true)
        val style = mapOf("fullscreenLyrics.karaokeEnabled" to false)
        assertEquals(local.copy(highlightWords = false), read(style).values)
        assertEquals(local, read(mapOf("desktopLyrics.activeColor" to "#ffaa88")).values)
        val fields = mapOf("desktopLyrics.activeColor" to "#AABBcc", "desktopLyrics.textColor" to "",
            "desktopLyrics.translationColor" to "#000000", "desktopLyrics.karaokeEnabled" to false,
            "desktopLyrics.fontFamily" to "private-value", "desktopLyrics.theme" to "minimal")
        val incoming = read(style + fields)
        val changed = local.copy(floatingKaraoke = "line", floatingActiveColor = "#aabbcc",
            floatingTextColor = "", floatingTranslationColor = "#000000")
        assertEquals(changed, PreferenceReview(local, incoming, setOf(DesktopGroup.FLOATING)).proposed)
        assertEquals(local, PreferenceReview(local, incoming, setOf(DesktopGroup.PLAYBACK)).proposed)
        assertEquals(local.copy(highlightWords = false),
            PreferenceReview(local, incoming, setOf(DesktopGroup.LYRICS)).proposed)
        assertEquals(changed.copy(highlightWords = false), incoming.values)
        assertFalse(incoming.toString().contains("private-value"))
        val enabled = desktopPreferences(mapOf("desktopLyrics.karaokeEnabled" to true), base, emptySet(), true)
        assertEquals(base.copy(floatingKaraoke = "word"), enabled.values)
        for (key in listOf("karaokeEnabled", "activeColor", "textColor", "translationColor")) {
            val invalid = if (key == "karaokeEnabled") listOf("word", "true", "", 1, null)
                else listOf("#123", "#11223344", "#aa00ff ", "abc123", "private", true, 123456, null)
            for (value in invalid) assertThrows(IllegalArgumentException::class.java) {
                read(mapOf("desktopLyrics.$key" to value))
            }
        }
    }

    @Test fun pcFloatingMotionIsIndependentOfFullscreenBlurAndOnlyAppliesToTheSelectedGroup() = runBlocking {
        val local = base.copy(floatingTransitionEnabled = false, floatingTransitionBlur = false,
            floatingEfficientMode = true)
        fun read(fields: Map<String, Any?>) = desktopPreferences(fields, local, emptySet(), supportsBlur = false)
        assertEquals(local, read(emptyMap()).values)
        for ((key, value, expected) in listOf(
            Triple("transitionEnabled", true, local.copy(floatingTransitionEnabled = true)),
            Triple("transitionBlur", true, local.copy(floatingTransitionBlur = true)),
            Triple("efficientMode", false, local.copy(floatingEfficientMode = false))
        )) {
            val incoming = read(mapOf("desktopLyrics.$key" to value))
            val selected = PreferenceReview(local, incoming, setOf(DesktopGroup.FLOATING))
            assertEquals(expected, incoming.values)
            assertEquals(expected, selected.proposed)
            assertEquals(local, selected.copy(selected = setOf(DesktopGroup.LYRICS, DesktopGroup.PLAYBACK)).proposed)
            assertEquals(local, read(mapOf("fullscreenLyrics.$key" to value, "playback.$key" to value)).values)
            assertNull(saveReview(selected, { expected }) { error("Overwrote a newer floating motion preference") })
            for (invalid in listOf("false", "true", 0, 1, null)) {
                assertThrows(IllegalArgumentException::class.java) { read(mapOf("desktopLyrics.$key" to invalid)) }
            }
        }
        val suspended = read(mapOf("desktopLyrics.transitionEnabled" to true,
            "desktopLyrics.transitionBlur" to true, "desktopLyrics.efficientMode" to true))
        assertEquals(base.copy(floatingEfficientMode = true), suspended.values)
        assertEquals(suspended.values, parseBackup(suspended.values.encode(), local))
        assertTrue(suspended.values.floatingMotionNotice(local).orEmpty().contains("节能模式"))
    }

    @Test fun desktopEffectsPreserveOmittedFieldsAndNormalizeOnlyExplicitNumbersInTheFloatingGroup() {
        val local = base.copy(floatingEffects = FloatingEffects(strokeWidth = 125, shadowEnabled = true,
            shadowColorMode = "custom", shadowColor = "#ABCDEF", shadowDepth = 15, shadowDirection = 90,
            shadowOpacity = 23, shadowRadius = 4))
        fun read(fields: Map<String, Any?>) = desktopPreferences(fields, local, emptySet(), true)
        val desktop = mapOf(
            "desktopLyrics.strokeWidth" to 199.51, "desktopLyrics.shadowEnabled" to false,
            "desktopLyrics.shadowColorMode" to "cover", "desktopLyrics.shadowColor" to "#EFFeAa",
            "desktopLyrics.shadowDepth" to -0.8, "desktopLyrics.shadowDirection" to 1000,
            "desktopLyrics.shadowOpacity" to 0.5, "desktopLyrics.shadowRadius" to 400
        )
        val imported = read(desktop)
        val normalized = FloatingEffects(strokeWidth = 200, shadowEnabled = false, shadowColorMode = "cover",
            shadowColor = "#effeaa", shadowDepth = 0, shadowDirection = 360, shadowOpacity = 1, shadowRadius = 40)
        assertEquals(local.copy(floatingEffects = normalized), imported.values)
        assertEquals(normalized, imported.values.floating.effects)
        assertEquals(imported.values, PreferenceReview(local, imported, setOf(DesktopGroup.FLOATING)).proposed)
        assertEquals(local, PreferenceReview(local, imported, setOf(DesktopGroup.LYRICS, DesktopGroup.PLAYBACK)).proposed)
        assertEquals(local, read(mapOf("desktopLyrics.shadowColor" to "#abcdef")).values)
        assertEquals(local, read(mapOf("fullscreenLyrics.shadowDepth" to 12, "desktopLyrics.locked" to false)).values)
        assertEquals(local.copy(floatingEffects = local.floatingEffects.copy(shadowOpacity = 2)),
            read(mapOf("desktopLyrics.shadowOpacity" to 2.49)).values)
        for ((key, value) in listOf(
            "shadowColor" to "", "shadowColor" to "#abcd", "shadowColor" to "private-value",
            "shadowColor" to "#12345678", "shadowColorMode" to "cover ", "shadowColorMode" to false,
            "shadowEnabled" to 1, "strokeWidth" to "100", "shadowOpacity" to false,
            "shadowDepth" to Double.POSITIVE_INFINITY, "shadowDirection" to Double.NaN, "shadowRadius" to null
        )) assertThrows(IllegalArgumentException::class.java) { read(mapOf("desktopLyrics.$key" to value)) }
    }

    @Test fun changingAnyStoredEffectInvalidatesTheWholePreviewAndAllFieldsRollbackTogether() = runBlocking {
        val effects = base.floatingEffects
        val imported = desktopPreferences(mapOf("desktopLyrics.shadowEnabled" to true,
            "desktopLyrics.strokeWidth" to 190, "desktopLyrics.shadowDepth" to 17,
            "desktopLyrics.shadowColor" to "#ABCDEF"), base, emptySet(), true)
        val review = PreferenceReview(base, imported, setOf(DesktopGroup.FLOATING))
        val changed = listOf(effects.copy(strokeWidth = 101), effects.copy(shadowEnabled = true),
            effects.copy(shadowColorMode = "custom"), effects.copy(shadowColor = "#AABBCC"),
            effects.copy(shadowDepth = 15), effects.copy(shadowDirection = 100),
            effects.copy(shadowOpacity = 20), effects.copy(shadowRadius = 12))
        for (next in changed) {
            assertNull(saveReview(review, { base.copy(floatingEffects = next) }) { error("Stale import") })
        }
        val writes = mutableListOf<DevicePreferences>()
        val result = saveReview(review, { base }) {
            writes += it
            it == base
        }
        assertEquals(RestoreResult.REVERTED, result)
        assertEquals(listOf(imported.values, base), writes)
    }

    @Test fun eachOverlayFieldInvalidatesAnOlderPreviewAndRollsBackWithTheOtherPreferences() = runBlocking {
        val imported = desktopPreferences(mapOf("desktopLyrics.karaokeEnabled" to true,
            "desktopLyrics.activeColor" to "#123456", "desktopLyrics.textColor" to "#ffffff",
            "desktopLyrics.translationColor" to "#abcdef"), base, emptySet(), true)
        val review = PreferenceReview(base, imported, setOf(DesktopGroup.FLOATING))
        for (newer in listOf(base.copy(floatingKaraoke = "line"), base.copy(floatingActiveColor = "#789abc"),
            base.copy(floatingTextColor = "#abc123"), base.copy(floatingTranslationColor = "#cba321"))) {
            assertNull(saveReview(review, { newer }) { error("A newer overlay setting was overwritten") })
        }
        val attempted = mutableListOf<DevicePreferences>()
        val result = saveReview(review, { base }) {
            attempted += it
            it == base
        }
        assertEquals(RestoreResult.REVERTED, result)
        assertEquals(listOf(review.proposed, base), attempted)
    }

    @Test fun invalidMappedFieldsDoNotCoerceToDifferentTypesOrSilentDefaults() {
        for ((key, value) in listOf("playback.quality" to 128, "playback.smoothTrackSwitch" to "true",
            "software.restorePlaylist" to 1, "fullscreenLyrics.lineAnimation" to "other",
            "fullscreenLyrics.alignment" to "end", "fullscreenLyrics.position" to "auto",
            "fullscreenLyrics.wheelPace" to "fast", "fullscreenLyrics.wheelOpening" to "auto",
            "fullscreenLyrics.wheelArcDegrees" to 54.5, "fullscreenLyrics.wheelArcDegrees" to "42",
            "fullscreenLyrics.wheelArcDegrees" to 55, "fullscreenLyrics.wheelArcDegrees" to 150,
            "fullscreenLyrics.wheelSpacingPercent" to 111, "fullscreenLyrics.wheelSpacingPercent" to 95,
            "fullscreenLyrics.lineSpacing" to 41, "fullscreenLyrics.fontSize" to -1,
            "desktopLyrics.hideOnLyricView" to "yes", "fullscreenLyrics.blurPercent" to 101,
            "fullscreenLyrics.backgroundMode" to "file", "playback.romanization" to false)) {
            assertThrows(IllegalArgumentException::class.java) { convert(mapOf(key to value)) }
        }
    }

    @Test fun anotherWindowCannotRestoreAnOldBaselineDuringCommitOrRollback() = runBlocking {
        val first = PreferenceReview(base, ImportedPreferences(base.copy(smooth = false)))
        val stale = PreferenceReview(base, ImportedPreferences(base.copy(preload = false)))
        var stored = base
        val writing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val apply = async(Dispatchers.IO) {
            saveReview(first, { stored }) {
                writing.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                stored = it
                true
            }
        }
        assertTrue(writing.await(5, TimeUnit.SECONDS))
        val retry = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            saveReview(stale, { stored }) { error("Concurrent import overwrote the first window") }
        }
        try {
            assertFalse(retry.isCompleted)
        } finally {
            finish.countDown()
        }
        assertEquals(RestoreResult.SAVED, apply.await())
        assertNull(retry.await())
        assertEquals(first.proposed, stored)

        val restored = PreferenceReview(stored, ImportedPreferences(base))
        assertEquals(RestoreResult.REVERTED, saveReview(restored, { stored }) {
            stored = it
            it == first.proposed
        })
        assertEquals(first.proposed, stored)
    }
}
