package cn.flc.bk

import android.util.JsonReader
import android.util.JsonToken
import cn.flc.bk.lyrics.validFloatingColor
import cn.flc.bk.player.QueueRestore
import java.io.StringReader
import kotlin.math.roundToInt

internal data class ImportedPreferences(
    val values: DevicePreferences,
    val desktop: Boolean = false,
    val notes: List<String> = emptyList()
)

internal enum class DesktopGroup(val label: String) {
    PLAYBACK("播放与启动"), LYRICS("歌词与播放页"), FLOATING("悬浮歌词")
}

/** Only explicitly portable fields may cross from a PC file into a saved Android preview.
 * Apply checked groups against the reviewed baseline, never against desktop defaults.
 */
internal fun DevicePreferences.withDesktopGroups(
    incoming: DevicePreferences, selected: Set<DesktopGroup>
): DevicePreferences {
    val p = if (DesktopGroup.PLAYBACK in selected) incoming else this
    val l = if (DesktopGroup.LYRICS in selected) incoming else this
    val f = if (DesktopGroup.FLOATING in selected) incoming else this
    return copy(
        quality = p.quality, smooth = p.smooth, preload = p.preload, queueRestore = p.queueRestore,
        skipTrailingSilence = p.skipTrailingSilence, volumeCurveEnabled = p.volumeCurveEnabled,
        enqueueFullPlaylist = p.enqueueFullPlaylist, restartOnPreviousNearEnd = p.restartOnPreviousNearEnd,
        autoLyrics = p.autoLyrics, startupPage = p.startupPage,
        translation = l.translation, reading = l.reading, script = l.script, wheel = l.wheel,
        segmentLyrics = l.segmentLyrics, showProfanity = l.showProfanity,
        highlightWords = l.highlightWords, centered = l.centered, alignEnd = l.alignEnd,
        wheelArcDegrees = l.wheelArcDegrees, wheelSpacingPercent = l.wheelSpacingPercent,
        wheelOpening = l.wheelOpening, wheelPace = l.wheelPace, lyricPosition = l.lyricPosition,
        size = l.size, fitLyricSize = l.fitLyricSize, spacing = l.spacing,
        showControls = l.showControls, playerBackgroundFlow = l.playerBackgroundFlow,
        controlDensity = l.controlDensity, autoHideControls = l.autoHideControls,
        blurEnabled = l.blurEnabled, blurPercent = l.blurPercent,
        playerBackground = l.playerBackground, playerBackgroundMotion = l.playerBackgroundMotion,
        floatingSecond = f.floatingSecond, floatingAlignment = f.floatingAlignment,
        floatingHidePaused = f.floatingHidePaused,
        floatingHideInside = f.floatingHideInside, floatingKaraoke = f.floatingKaraoke,
        floatingTransitionEnabled = f.floatingTransitionEnabled, floatingTransitionBlur = f.floatingTransitionBlur,
        floatingEfficientMode = f.floatingEfficientMode,
        floatingActiveColor = f.floatingActiveColor, floatingTextColor = f.floatingTextColor,
        floatingTranslationColor = f.floatingTranslationColor, floatingEffects = f.floatingEffects
    )
}

private val effectLimits = mapOf(
    "strokeWidth" to 200, "shadowDepth" to 30, "shadowDirection" to 360,
    "shadowOpacity" to 100, "shadowRadius" to 40
)

private val desktopFields = mapOf(
    "playback" to setOf("quality", "smoothTrackSwitch", "preloadNextTrack", "skipTrailingSilence", "enqueueFullPlaylist",
        "restartOnPreviousNearEnd", "fullscreenLyrics", "showTranslation", "romanization", "preferSimplifiedChinese",
        "segmentLyrics", "showProfanity", "volumeCurveEnabled"),
    "software" to setOf("restorePlaylist", "restorePlaybackState", "defaultPage"),
    "fullscreenLyrics" to setOf("karaokeEnabled", "lineAnimation", "alignment", "fontSize", "lineSpacing",
        "wheelArcDegrees", "wheelSpacingPercent", "wheelOpening", "wheelPace", "position",
        "controlsLayout", "showControls", "autoHideControls", "blurEnabled", "blurPercent", "backgroundMode", "backgroundMotion"),
    "desktopLyrics" to (setOf("doubleLine", "hideTranslation", "autoHidePaused",
        "transitionEnabled", "transitionBlur", "efficientMode",
        "hideOnLyricView", "alignment", "karaokeEnabled", "activeColor", "textColor", "translationColor",
        "shadowEnabled", "shadowColorMode", "shadowColor") + effectLimits.keys)
)

/** A v1 desktop export has no format tag. Require its characteristic sections, reject a live
 * settings file and read only the leaf whitelist. Never retain or open embedded paths.
 */
internal fun readDesktopFields(source: String): Map<String, Any?> {
    val result = mutableMapOf<String, Any?>()
    val seen = mutableSetOf<String>()
    JsonReader(StringReader(source)).use { reader ->
        reader.beginObject()
        while (reader.hasNext()) {
            val section = reader.nextName()
            require(seen.add(section))
            when (section) {
                "format", "session" -> throw IllegalArgumentException("Expected an exported PC backup")
                "schemaVersion" -> require(reader.peek() == JsonToken.NUMBER && reader.nextString() == "1")
                in desktopFields -> {
                    val fields = desktopFields.getValue(section)
                    val names = mutableSetOf<String>()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        require(names.add(key))
                        if (key !in fields) {
                            reader.skipValue()
                            continue
                        }
                        result["$section.$key"] = when (reader.peek()) {
                            JsonToken.BOOLEAN -> reader.nextBoolean()
                            JsonToken.STRING -> reader.nextString().also { require(it.length <= 32) }
                            JsonToken.NUMBER -> if (section == "desktopLyrics" && key in effectLimits)
                                reader.nextString().toDouble() else reader.nextString().toInt()
                            JsonToken.NULL -> {
                                require(section == "fullscreenLyrics" && key == "wheelOpening")
                                reader.nextNull()
                                null
                            }
                            else -> throw IllegalArgumentException("Invalid PC preference")
                        }
                    }
                    reader.endObject()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        require(reader.peek() == JsonToken.END_DOCUMENT && "schemaVersion" in seen &&
            seen.containsAll(desktopFields.keys) && "playback.quality" in result &&
            "fullscreenLyrics.karaokeEnabled" in result && "desktopLyrics.doubleLine" in result &&
            "software.restorePlaylist" in result)
    }
    return result
}

/** Map electron/settingsStore.js v1. A missing optional value keeps its Android counterpart.
 * The PC's platform output, consent flags, paths, queue and overlay enablement are never mapped.
 */
internal fun desktopPreferences(
    fields: Map<String, Any?>, old: DevicePreferences, scripts: Set<String>, supportsBlur: Boolean
): ImportedPreferences {
    val notes = mutableListOf<String>()
    fun optional(key: String) = fields[key].also { require(it != null || key !in fields) }
    fun flag(key: String) = optional(key)?.let { require(it is Boolean); it }
    fun choice(key: String, vararg choices: String) = optional(key)?.let {
        require(it is String && it in choices)
        it
    }
    fun number(key: String, range: IntRange) = optional(key)?.let { require(it is Int && it in range); it }
    fun full(key: String) = "fullscreenLyrics.$key"
    // Only text colors permit the empty preset. The shadow always stores a usable
    // fallback color, including when the current source is the cover.
    // A case-only difference should not create a change or rewrite a local backup.
    fun overlayColor(key: String, previous: String): String {
        val value = optional("desktopLyrics.$key") ?: return previous
        require(value is String && validFloatingColor(value) && (key != "shadowColor" || value.isNotEmpty()))
        return if (value.equals(previous, ignoreCase = true)) previous else value.lowercase()
    }
    // The desktop store clamps finite effect numbers before rounding. Other PC fields
    // and the mobile backup continue to require integers of their declared ranges.
    fun effect(key: String, previous: Int): Int {
        val value = optional("desktopLyrics.$key") ?: return previous
        require(value is Number && value.toDouble().isFinite())
        return value.toDouble().coerceIn(0.0, effectLimits.getValue(key).toDouble()).roundToInt()
    }
    val restoreTracks = flag("software.restorePlaylist")
    // The PC queue switch includes position. Validate the separate transport flag without
    // importing autoplay: Android always opens the saved session paused.
    flag("software.restorePlaybackState")
    // PC has two conversion directions. Original text is a separate Android-only choice.
    val script = flag("playback.preferSimplifiedChinese")?.let { simplified ->
        val requested = if (simplified) "simplified" else "traditional"
        if (requested in scripts) requested else {
            val label = if (simplified) "简体" else "繁体"
            notes += "本机缺少${label}转换，保留原有文字偏好。"
            old.script
        }
    } ?: old.script
    val align = choice(full("alignment"), "left", "center", "right")
    // A missing PC field keeps the phone's choice. An explicit null follows the pane
    // even when the user moves the lyrics to the other side after importing.
    val openingKey = full("wheelOpening")
    val opening = when {
        openingKey !in fields -> old.wheelOpening
        fields[openingKey] == null -> "auto"
        else -> requireNotNull(choice(openingKey, "left", "right"))
    }
    val size = number(full("fontSize"), 16..64)
    val spacing = number(full("lineSpacing"), 0..40)
    if (size != null) notes += "保留电脑端基础字号，按窗口缩放后最小 16 sp，另随系统字体大小调整。"
    val blur = flag(full("blurEnabled"))
    val percent = number(full("blurPercent"), 0..100)
    val mode = choice(full("backgroundMode"), "cover", "frosted", "acrylic", "custom", "main")
    val motion = choice(full("backgroundMotion"), "static", "beat", "quicksand")
    val backdrop = if (mode == "custom") {
        notes += "电脑自选图片不随设置迁移，保留本机底图。"
        old.playerBackground
    } else mode ?: old.playerBackground
    if (motion == "beat") notes += "本机未启用音频鼓点，使用静态底图。"
    val flow = when (motion) {
        "quicksand" -> true
        "static", "beat" -> false
        else -> old.playerBackgroundFlow
    }
    val double = flag("desktopLyrics.doubleLine")
    val hide = flag("desktopLyrics.hideTranslation")
    val proposed = old.copy(
        quality = choice("playback.quality", "128", "320", "flac", "high") ?: old.quality,
        preload = flag("playback.preloadNextTrack") ?: old.preload,
        smooth = flag("playback.smoothTrackSwitch") ?: old.smooth,
        volumeCurveEnabled = flag("playback.volumeCurveEnabled") ?: old.volumeCurveEnabled,
        skipTrailingSilence = flag("playback.skipTrailingSilence") ?: old.skipTrailingSilence,
        enqueueFullPlaylist = flag("playback.enqueueFullPlaylist") ?: old.enqueueFullPlaylist,
        restartOnPreviousNearEnd = flag("playback.restartOnPreviousNearEnd") ?: old.restartOnPreviousNearEnd,
        // The root fullscreenLyrics section contains presentation settings, not this switch.
        autoLyrics = flag("playback.fullscreenLyrics") ?: old.autoLyrics,
        startupPage = StartupPage.fromValue(choice("software.defaultPage", "home", "favorites")) ?: old.startupPage,
        queueRestore = when (restoreTracks) {
            true -> QueueRestore.FULL
            false -> QueueRestore.NONE
            null -> old.queueRestore
        },
        translation = flag("playback.showTranslation") ?: old.translation,
        reading = choice("playback.romanization", "on", "off")?.let { it == "on" } ?: old.reading,
        script = script,
        segmentLyrics = flag("playback.segmentLyrics") ?: old.segmentLyrics,
        showProfanity = flag("playback.showProfanity") ?: old.showProfanity,
        blurEnabled = if (supportsBlur && blur != null) blur else old.blurEnabled,
        blurPercent = if (supportsBlur && percent != null) percent else old.blurPercent,
        highlightWords = flag(full("karaokeEnabled")) ?: old.highlightWords,
        wheel = choice(full("lineAnimation"), "wheel", "scroll")?.let { it == "wheel" } ?: old.wheel,
        centered = align?.let { it == "center" } ?: old.centered,
        alignEnd = align?.let { it == "right" } ?: old.alignEnd,
        wheelArcDegrees = number(full("wheelArcDegrees"), 36..144) ?: old.wheelArcDegrees,
        wheelSpacingPercent = number(full("wheelSpacingPercent"), 100..150) ?: old.wheelSpacingPercent,
        wheelOpening = opening,
        wheelPace = choice(full("wheelPace"), "old", "soft", "brisk") ?: old.wheelPace,
        lyricPosition = choice(full("position"), "left", "right") ?: old.lyricPosition,
        size = size ?: old.size,
        fitLyricSize = size != null || old.fitLyricSize,
        spacing = spacing ?: old.spacing,
        controlDensity = choice(full("controlsLayout"), "full", "compact") ?: old.controlDensity,
        showControls = flag(full("showControls")) ?: old.showControls,
        autoHideControls = flag(full("autoHideControls")) ?: old.autoHideControls,
        playerBackground = backdrop,
        playerBackgroundFlow = flow,
        playerBackgroundMotion = motion?.let { it == "quicksand" } ?: old.playerBackgroundMotion,
        floatingSecond = when {
            double == false -> "off"
            double != true || hide == null -> old.floatingSecond
            hide -> "next"
            else -> "auto"
        },
        floatingAlignment = when (choice("desktopLyrics.alignment", "left", "center", "right")) {
            "left" -> "start"
            "right" -> "end"
            "center" -> "center"
            else -> old.floatingAlignment
        },
        floatingHidePaused = flag("desktopLyrics.autoHidePaused") ?: old.floatingHidePaused,
        floatingHideInside = flag("desktopLyrics.hideOnLyricView") ?: old.floatingHideInside,
        // Store the user's choices independently, even when power saving suspends animation.
        floatingTransitionEnabled = flag("desktopLyrics.transitionEnabled") ?: old.floatingTransitionEnabled,
        floatingTransitionBlur = flag("desktopLyrics.transitionBlur") ?: old.floatingTransitionBlur,
        floatingEfficientMode = flag("desktopLyrics.efficientMode") ?: old.floatingEfficientMode,
        floatingKaraoke = when (flag("desktopLyrics.karaokeEnabled")) {
            true -> "word"
            false -> "line"
            null -> old.floatingKaraoke
        },
        floatingActiveColor = overlayColor("activeColor", old.floatingActiveColor),
        floatingTextColor = overlayColor("textColor", old.floatingTextColor),
        floatingTranslationColor = overlayColor("translationColor", old.floatingTranslationColor),
        floatingEffects = with(old.floatingEffects) {
            copy(
                strokeWidth = effect("strokeWidth", strokeWidth),
                shadowEnabled = flag("desktopLyrics.shadowEnabled") ?: shadowEnabled,
                shadowColorMode = choice("desktopLyrics.shadowColorMode", "cover", "custom") ?: shadowColorMode,
                shadowColor = overlayColor("shadowColor", shadowColor),
                shadowDepth = effect("shadowDepth", shadowDepth),
                shadowDirection = effect("shadowDirection", shadowDirection),
                shadowOpacity = effect("shadowOpacity", shadowOpacity),
                shadowRadius = effect("shadowRadius", shadowRadius)
            )
        }
    )
    return ImportedPreferences(proposed, desktop = true, notes)
}
