package cn.flc.bk

import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import cn.flc.bk.lyrics.DEFAULT_FLOATING_SIZE
import cn.flc.bk.lyrics.FloatingEffects
import cn.flc.bk.lyrics.FloatingOptions
import cn.flc.bk.lyrics.LyricSettings
import cn.flc.bk.lyrics.LyricSettingsRevision
import cn.flc.bk.lyrics.floatingAlignmentNames
import cn.flc.bk.lyrics.floatingKaraokeNames
import cn.flc.bk.lyrics.floatingOptions
import cn.flc.bk.lyrics.floatingPalettes
import cn.flc.bk.lyrics.floatingSecondNames
import cn.flc.bk.lyrics.lyricFonts
import cn.flc.bk.lyrics.lyricScripts
import cn.flc.bk.lyrics.putStyle
import cn.flc.bk.lyrics.readLyricSettings
import cn.flc.bk.lyrics.supportedLyricScripts
import cn.flc.bk.lyrics.wheelArcs
import cn.flc.bk.lyrics.wheelOpeningLabels
import cn.flc.bk.lyrics.wheelPaceLabels
import cn.flc.bk.lyrics.wheelSpacings
import cn.flc.bk.lyrics.writeFloatingOptions
import cn.flc.bk.player.LyricPosition
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackExit
import cn.flc.bk.player.QueueRestore
import cn.flc.bk.player.playerBackgroundNames
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val BACKUP_FORMAT = "betterkugou-android-preferences"
private const val MAX_BACKUP_BYTES = 8192
private const val MAX_DESKTOP_BYTES = 256 * 1024
internal val qualityNames = mapOf("128" to "标准", "320" to "高品", "flac" to "无损", "high" to "高解析")

/** Explicit schema. No free-form strings, per-track offsets, theme, paths or identity fields. */
internal data class DevicePreferences(
    val quality: String = "128",
    val preload: Boolean = true,
    val smooth: Boolean = true,
    val size: Int = 32,
    val fitLyricSize: Boolean = true,
    val spacing: Int = 12,
    val wheel: Boolean = false,
    val centered: Boolean = true,
    val highlightWords: Boolean = true,
    val translation: Boolean = true,
    val reading: Boolean = false,
    val unmeteredOnly: Boolean = true,
    val saveBattery: Boolean = true,
    val font: String = "system",
    val script: String = cn.flc.bk.lyrics.defaultLyricScript(),
    val blurEnabled: Boolean = true,
    val blurPercent: Int = cn.flc.bk.lyrics.defaultLyricBlur(),
    val controlDensity: String = "full",
    val autoHideControls: Boolean = false,
    val playerBackground: String = "frosted",
    val playerBackgroundStrength: Int = 100,
    val playerBackgroundMotion: Boolean = true,
    val queueRestore: QueueRestore = QueueRestore.FULL,
    val gapless: Boolean = false,
    val enqueueFullPlaylist: Boolean = true,
    val restartOnPreviousNearEnd: Boolean = false,
    val floatingSize: Int = DEFAULT_FLOATING_SIZE,
    val floatingSecond: String = "captions",
    val floatingAlignment: String = "follow",
    val floatingPalette: String = "classic",
    val floatingHidePaused: Boolean = false,
    val floatingHideInside: Boolean = false,
    val alignEnd: Boolean = false,
    val wheelArcDegrees: Int = 54,
    val wheelSpacingPercent: Int = 120,
    val wheelOpening: String = "auto",
    val wheelPace: String = "brisk",
    val lyricPosition: String = "right",
    val autoLyrics: Boolean = DEFAULT_AUTO_LYRICS,
    val startupPage: StartupPage = StartupPage.HOME,
    val floatingKaraoke: String = "follow",
    val floatingActiveColor: String = "",
    val floatingTextColor: String = "",
    val floatingTranslationColor: String = "",
    val floatingEffects: FloatingEffects = FloatingEffects(),
    val segmentLyrics: Boolean = false,
    val showProfanity: Boolean = false,
    val floatingTransitionEnabled: Boolean = true,
    val floatingTransitionBlur: Boolean = true,
    val floatingEfficientMode: Boolean = false,
    val skipTrailingSilence: Boolean = true,
    val volumeCurveEnabled: Boolean = false,
    val showControls: Boolean = true,
    val playerBackgroundFlow: Boolean = false
) {
    val floating = FloatingOptions(floatingSize, floatingSecond, floatingAlignment, floatingPalette,
        floatingHidePaused, floatingHideInside, floatingKaraoke,
        floatingActiveColor, floatingTextColor, floatingTranslationColor, floatingEffects,
        transitionEnabled = floatingTransitionEnabled, transitionBlur = floatingTransitionBlur,
        efficientMode = floatingEfficientMode)

    init {
        require(playerBackground in playerBackgroundNames && playerBackgroundStrength in 0..100)
        require(controlDensity == "full" || controlDensity == "compact")
        require(font in lyricFonts && script in lyricScripts && blurPercent in 0..100)
        require(quality in qualityNames && size in 16..64 && spacing in 0..40)
        require(!centered || !alignEnd)
        require(wheelArcDegrees in wheelArcs && wheelSpacingPercent in wheelSpacings)
        require(wheelOpening in wheelOpeningLabels && wheelPace in wheelPaceLabels)
        require(lyricPosition == "left" || lyricPosition == "right")
    }

    fun encode() = JSONObject()
        .put("format", BACKUP_FORMAT).put("schemaVersion", 19)
        .put(StartupPage.PREFERENCE, startupPage.value)
        .put(AUTO_LYRICS, autoLyrics)
        .put("alignEnd", alignEnd).put("lyricPosition", lyricPosition)
        .put("wheelArcDegrees", wheelArcDegrees).put("wheelSpacingPercent", wheelSpacingPercent)
        .put("wheelOpening", wheelOpening).put("wheelPace", wheelPace)
        .put("floatingSize", floatingSize).put("floatingSecond", floatingSecond)
        .put("floatingAlignment", floatingAlignment).put("floatingPalette", floatingPalette)
        .put("floatingHidePaused", floatingHidePaused)
        .put("floatingHideInside", floatingHideInside)
        .put("floatingTransitionEnabled", floatingTransitionEnabled)
        .put("floatingTransitionBlur", floatingTransitionBlur)
        .put("floatingEfficientMode", floatingEfficientMode)
        .put("floatingKaraoke", floatingKaraoke).put("floatingActiveColor", floatingActiveColor)
        .put("floatingTextColor", floatingTextColor).put("floatingTranslationColor", floatingTranslationColor)
        .put("floatingStrokeWidth", floatingEffects.strokeWidth)
        .put("floatingShadowEnabled", floatingEffects.shadowEnabled)
        .put("floatingShadowColorMode", floatingEffects.shadowColorMode)
        .put("floatingShadowColor", floatingEffects.shadowColor)
        .put("floatingShadowDepth", floatingEffects.shadowDepth)
        .put("floatingShadowDirection", floatingEffects.shadowDirection)
        .put("floatingShadowOpacity", floatingEffects.shadowOpacity)
        .put("floatingShadowRadius", floatingEffects.shadowRadius)
        .put("enqueueFullPlaylist", enqueueFullPlaylist)
        .put("restartOnPreviousNearEnd", restartOnPreviousNearEnd)
        .put(QueueRestore.PREFERENCE, queueRestore.key).put("gapless", gapless)
        .put("skipTrailingSilence", skipTrailingSilence)
        .put("volumeCurveEnabled", volumeCurveEnabled)
        .put("playerBackground", playerBackground)
        .put("playerBackgroundStrength", playerBackgroundStrength)
        .put("playerBackgroundMotion", playerBackgroundMotion)
            .put("playerBackgroundFlow", playerBackgroundFlow).put("showControls", showControls)
        .put("controlDensity", controlDensity).put("autoHideControls", autoHideControls)
        .put("font", font).put("script", script).put("blurEnabled", blurEnabled).put("blurPercent", blurPercent)
        .put("unmeteredOnly", unmeteredOnly).put("saveBattery", saveBattery)
        .put("quality", quality).put("preload", preload).put("smooth", smooth)
        .put("fitLyricSize", fitLyricSize).put("size", size).put("spacing", spacing).put("wheel", wheel)
        .put("centered", centered).put("highlightWords", highlightWords)
        .put("translation", translation).put("reading", reading)
        .put("segmentLyrics", segmentLyrics).put("showProfanity", showProfanity)
        .toString(2)

    fun displayValues(): Map<String, String> {
        fun label(enabled: Boolean) = if (enabled) "开" else "关"
        fun color(value: String) = value.ifEmpty { "跟随预设" }
        return linkedMapOf(
            "首选音质" to qualityNames.getValue(quality),
            "预加载" to label(preload),
            "仅在非计费网络预加载" to label(unmeteredOnly),
            "低电量下暂停预加载" to label(saveBattery),
            "平滑切歌" to label(smooth),
            SettingsArea.VolumeCurve.title to label(volumeCurveEnabled),
            "点歌时加入整个歌单" to label(enqueueFullPlaylist),
            "剩余 10 秒内按上一首从头播放" to label(restartOnPreviousNearEnd),
            "自然续播优先无缝衔接" to label(gapless),
            SettingsArea.SkipTrailingSilence.title to label(skipTrailingSilence),
            SettingsArea.AutoLyrics.title to label(autoLyrics),
            SettingsArea.Startup.title to startupPage.title,
            "启动时恢复" to queueRestore.label,
            "显示播放控件" to label(showControls),
            "播放控件" to if (controlDensity == "full") "完整" else "精简",
            "自动隐藏控件" to label(autoHideControls),
            "播放页背景" to playerBackgroundNames.getValue(playerBackground),
            "背景强度" to "$playerBackgroundStrength%",
            "背景动效" to label(playerBackgroundMotion),
            "叠加流沙" to label(playerBackgroundFlow),
            "歌词字体" to lyricFonts.getValue(font),
            "简繁显示" to lyricScripts.getValue(script),
            "歌词分割" to label(segmentLyrics),
            "显示脏词" to label(showProfanity),
            "非当前行模糊" to label(blurEnabled),
            "模糊强度" to "$blurPercent%",
            "歌词字号" to "$size sp",
            "字号随窗口缩放" to label(fitLyricSize),
            "歌词行距" to "$spacing dp",
            "轮盘" to label(wheel),
            "轮盘弧度" to "$wheelArcDegrees°",
            "轮盘间距" to "$wheelSpacingPercent%",
            "轮盘开口" to wheelOpeningLabels.getValue(wheelOpening),
            "换句节奏" to wheelPaceLabels.getValue(wheelPace),
            "歌词对齐" to when { centered -> "居中"; alignEnd -> "靠右"; else -> "靠左" },
            "分栏歌词位置" to if (lyricPosition == "left") "左侧" else "右侧",
            "逐字高亮" to label(highlightWords),
            "翻译" to label(translation),
            "音译" to label(reading),
            "悬浮歌词字号" to "$floatingSize sp",
            "悬浮歌词第二行" to floatingSecondNames.getValue(floatingSecond),
            "悬浮歌词对齐" to floatingAlignmentNames.getValue(floatingAlignment),
            "悬浮配色" to floatingPalettes.getValue(floatingPalette).label,
            "悬浮高亮方式" to floatingKaraokeNames.getValue(floatingKaraoke),
            "悬浮歌词节能模式" to label(floatingEfficientMode),
            "悬浮换句动画" to label(floatingTransitionEnabled),
            "悬浮换句模糊效果" to label(floatingTransitionBlur),
            "悬浮已唱颜色" to color(floatingActiveColor),
            "悬浮未唱颜色" to color(floatingTextColor),
            "悬浮第二行颜色" to color(floatingTranslationColor),
            "悬浮描边宽度" to "${floatingEffects.strokeWidth}%",
            "悬浮歌词阴影" to label(floatingEffects.shadowEnabled),
            "悬浮阴影颜色来源" to if (floatingEffects.shadowColorMode == "cover") "跟随封面" else "自定义",
            "悬浮自定义阴影颜色" to floatingEffects.shadowColor,
            "悬浮阴影深度" to "${floatingEffects.shadowDepth} dp",
            "悬浮阴影方向" to "${floatingEffects.shadowDirection}°",
            "悬浮阴影不透明度" to "${floatingEffects.shadowOpacity}%",
            "悬浮阴影模糊半径" to "${floatingEffects.shadowRadius} dp",
            "暂停时隐藏悬浮窗" to label(floatingHidePaused),
            "查看应用内歌词时隐藏悬浮窗" to label(floatingHideInside)
        )
    }
}

/** Reject malformed or foreign files as a whole before offering a preview or touching settings. */
internal fun parseBackup(source: String, previous: DevicePreferences = DevicePreferences()): DevicePreferences {
    require(source.toByteArray().size <= MAX_BACKUP_BYTES)
    val raw = source.removePrefix("\uFEFF").trim()
    require(raw.startsWith('{') && raw.endsWith('}'))
    // All versions are flat. Reject nested values and duplicate fields before applying anything.
    require(raw.substring(1, raw.lastIndex).none { it in "[]{}" })
    val json = JSONObject(raw)
    val version = requireNotNull(json.opt("schemaVersion") as? Int)
    val fields = when (version) {
        1 -> 12
        2 -> 17
        3 -> 19
        4 -> 22
        5 -> 24
        6 -> 26
        7 -> 28
        8 -> 33
        9 -> 39
        10 -> 40
        11 -> 41
        12 -> 45
        13 -> 53
        14 -> 55
        15 -> 54
        16 -> 57
        17 -> 58
        18 -> 59
        19 -> 63
        else -> throw IllegalArgumentException("Unsupported preferences schema")
    }
    require(json.length() == fields && raw.count { it == ':' } == fields && json.opt("format") == BACKUP_FORMAT)
    fun flag(name: String) = requireNotNull(json.opt(name) as? Boolean)
    if (version < 19) {
        require((json.opt("size") as? Int) in 16..36 && (json.opt("spacing") as? Int) in 2..26)
        require(json.opt("playerBackground") != "main")
    }
    // Validate the retired metadata-only field in old backups, but never display or restore it.
    if (version in 8..14) flag("floatingSongOnly")
    // A v12 empty color explicitly restores the preset. Earlier files carry no color choice.
    fun floatingStyle(name: String, old: String) =
        if (version < 12) old else requireNotNull(json.opt(name) as? String)
    return DevicePreferences(
        quality = requireNotNull(json.opt("quality") as? String),
        preload = flag("preload"),
        unmeteredOnly = if (fields == 12) previous.unmeteredOnly else flag("unmeteredOnly"),
        saveBattery = if (fields == 12) previous.saveBattery else flag("saveBattery"),
        font = if (fields == 12) previous.font else requireNotNull(json.opt("font") as? String),
        script = if (fields == 12) previous.script else requireNotNull(json.opt("script") as? String),
        blurEnabled = when {
            version >= 19 -> flag("blurEnabled")
            fields == 12 -> previous.blurEnabled
            else -> true
        },
        blurPercent = when {
            version >= 19 -> requireNotNull(json.opt("blurPercent") as? Int)
            fields == 12 -> previous.blurPercent
            else -> cn.flc.bk.lyrics.legacyBlurPercent(requireNotNull(json.opt("blur") as? Int).also { require(it in 0..6) })
        },
        controlDensity = if (fields < 19) previous.controlDensity else requireNotNull(json.opt("controlDensity") as? String),
        showControls = if (version < 19) previous.showControls else flag("showControls"),
        playerBackgroundFlow = if (version < 19) previous.playerBackgroundFlow else flag("playerBackgroundFlow"),
        autoHideControls = if (fields < 19) previous.autoHideControls else flag("autoHideControls"),
        playerBackground = if (fields < 22) previous.playerBackground
            else requireNotNull(json.opt("playerBackground") as? String),
        playerBackgroundStrength = if (fields < 22) previous.playerBackgroundStrength
            else requireNotNull(json.opt("playerBackgroundStrength") as? Int),
        playerBackgroundMotion = if (fields < 22) previous.playerBackgroundMotion else flag("playerBackgroundMotion"),
        queueRestore = if (fields < 24) previous.queueRestore
            else requireNotNull(QueueRestore.fromKey(json.opt(QueueRestore.PREFERENCE) as? String)),
        gapless = if (fields < 24) previous.gapless else flag("gapless"),
        skipTrailingSilence = if (version < 17) previous.skipTrailingSilence else flag("skipTrailingSilence"),
        volumeCurveEnabled = if (version < 18) previous.volumeCurveEnabled else flag("volumeCurveEnabled"),
        autoLyrics = if (version < 10) previous.autoLyrics else flag(AUTO_LYRICS),
        startupPage = if (version < 11) previous.startupPage
            else requireNotNull(StartupPage.fromValue(json.opt(StartupPage.PREFERENCE) as? String)),
        enqueueFullPlaylist = if (fields < 26) previous.enqueueFullPlaylist else flag("enqueueFullPlaylist"),
        restartOnPreviousNearEnd = if (fields < 26) previous.restartOnPreviousNearEnd else flag("restartOnPreviousNearEnd"),
        floatingSize = if (fields < 28) previous.floatingSize else requireNotNull(json.opt("floatingSize") as? Int),
        floatingSecond = if (fields < 28) previous.floatingSecond else requireNotNull(json.opt("floatingSecond") as? String)
            .also { require(fields > 28 || it != "auto") },
        floatingAlignment = if (fields < 33) previous.floatingAlignment else requireNotNull(json.opt("floatingAlignment") as? String),
        floatingPalette = if (fields < 33) previous.floatingPalette else requireNotNull(json.opt("floatingPalette") as? String),
        floatingHidePaused = if (fields < 33) previous.floatingHidePaused else flag("floatingHidePaused"),
        floatingHideInside = if (fields < 33) previous.floatingHideInside else flag("floatingHideInside"),
        floatingTransitionEnabled = if (version < 16) previous.floatingTransitionEnabled else flag("floatingTransitionEnabled"),
        floatingTransitionBlur = if (version < 16) previous.floatingTransitionBlur else flag("floatingTransitionBlur"),
        floatingEfficientMode = if (version < 16) previous.floatingEfficientMode else flag("floatingEfficientMode"),
        floatingKaraoke = floatingStyle("floatingKaraoke", previous.floatingKaraoke),
        floatingActiveColor = floatingStyle("floatingActiveColor", previous.floatingActiveColor),
        floatingTextColor = floatingStyle("floatingTextColor", previous.floatingTextColor),
        floatingTranslationColor = floatingStyle("floatingTranslationColor", previous.floatingTranslationColor),
        // Keep dormant shadow controls too. A disabled effect can be enabled after import.
        floatingEffects = if (version < 13) previous.floatingEffects else FloatingEffects(
            strokeWidth = requireNotNull(json.opt("floatingStrokeWidth") as? Int),
            shadowEnabled = flag("floatingShadowEnabled"),
            shadowColorMode = requireNotNull(json.opt("floatingShadowColorMode") as? String),
            shadowColor = requireNotNull(json.opt("floatingShadowColor") as? String),
            shadowDepth = requireNotNull(json.opt("floatingShadowDepth") as? Int),
            shadowDirection = requireNotNull(json.opt("floatingShadowDirection") as? Int),
            shadowOpacity = requireNotNull(json.opt("floatingShadowOpacity") as? Int),
            shadowRadius = requireNotNull(json.opt("floatingShadowRadius") as? Int)
        ),
        smooth = flag("smooth"),
        size = requireNotNull(json.opt("size") as? Int),
        fitLyricSize = version >= 19 && flag("fitLyricSize"),
        spacing = requireNotNull(json.opt("spacing") as? Int),
        wheel = flag("wheel"),
        centered = flag("centered"),
        // Before v9 alignment had exactly two states. A non-centered line always started on the left.
        alignEnd = version >= 9 && flag("alignEnd"),
        wheelArcDegrees = if (version < 9) previous.wheelArcDegrees else requireNotNull(json.opt("wheelArcDegrees") as? Int),
        wheelSpacingPercent = if (version < 9) previous.wheelSpacingPercent
            else requireNotNull(json.opt("wheelSpacingPercent") as? Int),
        wheelOpening = if (version < 9) previous.wheelOpening else requireNotNull(json.opt("wheelOpening") as? String),
        wheelPace = if (version < 9) previous.wheelPace else requireNotNull(json.opt("wheelPace") as? String),
        lyricPosition = if (version < 9) previous.lyricPosition else requireNotNull(json.opt("lyricPosition") as? String),
        highlightWords = flag("highlightWords"),
        translation = flag("translation"),
        reading = flag("reading"),
        segmentLyrics = if (version < 14) previous.segmentLyrics else flag("segmentLyrics"),
        showProfanity = if (version < 14) previous.showProfanity else flag("showProfanity")
    )
}

/** Mobile exports remain flat and capped at 8 KiB. Only the PC exporter has nested objects. */
internal suspend fun InputStream.loadPreferences(previous: DevicePreferences): ImportedPreferences {
    val buffer = ByteArray(MAX_DESKTOP_BYTES + 1)
    var length = 0
    while (length < buffer.size) {
        val count = read(buffer, length, buffer.size - length)
        if (count < 0) break
        require(count > 0)
        length += count
    }
    require(length <= MAX_DESKTOP_BYTES)
    val text = buffer.decodeToString(endIndex = length, throwOnInvalidSequence = true)
    val raw = text.removePrefix("\uFEFF").trim()
    require(raw.startsWith('{') && raw.endsWith('}'))
    if (raw.indexOf('{', 1) < 0) return ImportedPreferences(parseBackup(text, previous))
    return desktopPreferences(readDesktopFields(raw), previous, supportedLyricScripts(), Build.VERSION.SDK_INT >= 31)
}

internal enum class RestoreResult { SAVED, REVERTED, INCOMPLETE }

/** A failed commit may already have changed the value exposed by SharedPreferences. */
internal fun <T> commitOrRevert(previous: T, proposed: T, write: (T) -> Boolean): RestoreResult = when {
    write(proposed) -> RestoreResult.SAVED
    write(previous) -> RestoreResult.REVERTED
    else -> RestoreResult.INCOMPLETE
}

/** Both files are written synchronously on an IO worker. */
internal fun restorePreferences(
    previous: DevicePreferences,
    proposed: DevicePreferences,
    write: (DevicePreferences) -> Boolean
): RestoreResult {
    if (previous == proposed) return RestoreResult.SAVED
    return commitOrRevert(previous, proposed, write)
}

internal fun SharedPreferences.commitChecked(change: SharedPreferences.Editor.() -> Unit): Boolean = try {
    edit().apply(change).commit()
} catch (e: Exception) {
    Log.w("Preferences", "commit failed: " + e.javaClass.simpleName)
    false
}

/** Restore the same general style the editor persists. Per-version offsets never travel
 * with a backup and are not touched by either this write or its rollback.
 */
internal fun DevicePreferences.lyricStyle() = LyricSettings(
    size = size, fitLyricSize = fitLyricSize, spacing = spacing, wheel = wheel, centered = centered, alignEnd = alignEnd,
    highlightWords = highlightWords, translation = translation, reading = reading,
    segmentLyrics = segmentLyrics, showProfanity = showProfanity,
    font = font, script = script, blurEnabled = blurEnabled, blurPercent = blurPercent,
    wheelArcDegrees = wheelArcDegrees,
    wheelSpacingPercent = wheelSpacingPercent, wheelOpening = wheelOpening, wheelPace = wheelPace
)

private class DamagedPlaybackPreference : IllegalStateException()

internal class PreferenceFiles(
    private val context: Context,
    private val playback: SharedPreferences = Catalog.prefs,
    private val startup: () -> StartupPage? = ::startupPageValue
) {
    private val lyrics = context.getSharedPreferences("lyrics", Context.MODE_PRIVATE)

    /** A fallback used to start playback is not a rollback snapshot. Refuse the transaction
     * before either file can be overwritten if a stored playback option cannot round-trip.
     */
    fun read(
        overlay: FloatingOptions = lyrics.floatingOptions(),
        style: LyricSettings = readLyricSettings(context, null)
    ) = DevicePreferences(
        quality = (playback.getString("quality", null) ?: "128").takeIf { it in qualityNames }
            ?: throw DamagedPlaybackPreference(),
        preload = playback.getBoolean("preload", true),
        unmeteredOnly = playback.getBoolean("unmeteredOnly", true),
        saveBattery = playback.getBoolean("saveBattery", true),
        smooth = playback.getBoolean("smooth", true),
        volumeCurveEnabled = playback.getBoolean("volumeCurveEnabled", false),
        queueRestore = playback.getString(QueueRestore.PREFERENCE, null)?.let {
            QueueRestore.fromKey(it) ?: throw DamagedPlaybackPreference()
        } ?: QueueRestore.FULL,
        gapless = playback.getBoolean("gapless", false),
        skipTrailingSilence = playback.getBoolean("skipTrailingSilence", true),
        autoLyrics = playback.getBoolean(AUTO_LYRICS, DEFAULT_AUTO_LYRICS),
        startupPage = checkNotNull(startup()),
        enqueueFullPlaylist = playback.getBoolean("enqueueFullPlaylist", true),
        restartOnPreviousNearEnd = playback.getBoolean("restartOnPreviousNearEnd", false),
        font = style.font,
        script = style.script,
        segmentLyrics = style.segmentLyrics,
        showProfanity = style.showProfanity,
        blurEnabled = style.blurEnabled,
        blurPercent = style.blurPercent,
        controlDensity = if (lyrics.getString("controlDensity", null) == "compact") "compact" else "full",
        autoHideControls = lyrics.getBoolean("autoHideControls", false),
        playerBackground = lyrics.getString("playerBackground", null)?.takeIf { it in playerBackgroundNames } ?: "frosted",
        showControls = lyrics.getBoolean("showControls", true),
        playerBackgroundFlow = lyrics.getBoolean("playerBackgroundFlow", false),
        playerBackgroundStrength = lyrics.getInt("playerBackgroundStrength", 100).coerceIn(0, 100),
        playerBackgroundMotion = lyrics.getBoolean("playerBackgroundMotion", true),
        size = style.size,
        floatingSize = overlay.size,
        floatingSecond = overlay.second,
        floatingAlignment = overlay.alignment,
        floatingPalette = overlay.palette,
        floatingHidePaused = overlay.hidePaused,
        floatingHideInside = overlay.hideInside,
        floatingTransitionEnabled = overlay.transitionEnabled,
        floatingTransitionBlur = overlay.transitionBlur,
        floatingEfficientMode = overlay.efficientMode,
        floatingKaraoke = overlay.karaoke,
        floatingActiveColor = overlay.activeColor,
        floatingTextColor = overlay.textColor,
        floatingTranslationColor = overlay.translationColor,
        floatingEffects = overlay.effects,
        fitLyricSize = style.fitLyricSize,
        spacing = style.spacing,
        wheel = style.wheel,
        centered = style.centered,
        alignEnd = style.alignEnd,
        wheelArcDegrees = style.wheelArcDegrees,
        wheelSpacingPercent = style.wheelSpacingPercent,
        wheelOpening = style.wheelOpening,
        wheelPace = style.wheelPace,
        lyricPosition = LyricPosition.read(lyrics).value,
        highlightWords = style.highlightWords,
        translation = style.translation,
        reading = style.reading
    )

    fun write(value: DevicePreferences): Boolean {
        val playerOk = playback.commitChecked {
            putString("quality", value.quality)
            putBoolean("preload", value.preload)
            putBoolean("unmeteredOnly", value.unmeteredOnly)
            putBoolean("saveBattery", value.saveBattery)
            putBoolean("smooth", value.smooth)
            putBoolean("volumeCurveEnabled", value.volumeCurveEnabled)
            putString(QueueRestore.PREFERENCE, value.queueRestore.key)
            putBoolean("gapless", value.gapless)
            putBoolean("skipTrailingSilence", value.skipTrailingSilence)
            putBoolean(AUTO_LYRICS, value.autoLyrics)
            putString(StartupPage.PREFERENCE, value.startupPage.value)
            putBoolean("enqueueFullPlaylist", value.enqueueFullPlaylist)
            putBoolean("restartOnPreviousNearEnd", value.restartOnPreviousNearEnd)
        }
        val lyricsOk = lyrics.commitChecked {
            putStyle(value.lyricStyle())
            writeFloatingOptions(value.floating)
            putString("lyricPosition", value.lyricPosition)
            putString("controlDensity", value.controlDensity)
            putBoolean("autoHideControls", value.autoHideControls)
            putBoolean("showControls", value.showControls)
            putBoolean("playerBackgroundFlow", value.playerBackgroundFlow)
            putString("playerBackground", value.playerBackground)
            putInt("playerBackgroundStrength", value.playerBackgroundStrength)
            putBoolean("playerBackgroundMotion", value.playerBackgroundMotion)
        }
        return playerOk && lyricsOk
    }
}

/** Read the last OS exit separately from this session's in-memory events, on IO. */
private fun diagnostics(context: Context): String {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    return playbackDiagnostics(
        appVersionCode = PackageInfoCompat.getLongVersionCode(info),
        androidApi = Build.VERSION.SDK_INT,
        readMedia = ContextCompat.checkSelfPermission(context, audioPermission) == PackageManager.PERMISSION_GRANTED,
        overlayAllowed = Settings.canDrawOverlays(context),
        animations = ValueAnimator.areAnimatorsEnabled(),
        powerSave = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true,
        events = Playback.events.snapshot(),
        previous = PlaybackExit.previous(context)
    )
}

/** Retain only sanitized preferences in the screen model. Confirmation is tied to one
 * visible selection. Recreating a window cannot unlock or replay a pending write.
 */
internal data class PreferenceReview(
    val previous: DevicePreferences,
    val incoming: ImportedPreferences,
    val selected: Set<DesktopGroup> = DesktopGroup.entries.toSet()
) {
    val proposed = if (incoming.desktop) previous.withDesktopGroups(incoming.values, selected) else incoming.values
}

/** Serialize preference edits and imports across windows, including rollback.
 * Perform disk access on IO. The main thread may await this lock to apply confirmed playback options.
 */
internal val importLock = Mutex()

internal data class PlaybackSettingResult<T>(val value: T, val result: RestoreResult?)

/** Compare only the setting being edited. An unrelated import can finish first, while a
 * conflicting import must refresh the stale control without writing its old value back.
 */
internal suspend fun <T> savePlaybackSetting(
    previous: T, proposed: T, read: () -> T, write: (T) -> Boolean
): PlaybackSettingResult<T> = importLock.withLock {
    val stored = read()
    if (stored != previous) return@withLock PlaybackSettingResult(stored, null)
    val result = commitOrRevert(stored, proposed, write)
    PlaybackSettingResult(if (result == RestoreResult.SAVED) proposed else stored, result)
}

/** Keep the main-thread player out of another window's intermediate two-file write. */
internal suspend fun applyConfirmedPlaybackOptions() = importLock.withLock { Catalog.applyPlaybackOptions() }

/** All windows must revalidate their original snapshot inside the same write boundary. */
internal suspend fun saveReview(
    review: PreferenceReview, read: () -> DevicePreferences,
    autoLyrics: AutoLyricsPreference? = null, startup: StartupPreference? = null, write: (DevicePreferences) -> Boolean
): RestoreResult? = importLock.withLock {
    if (read() != review.previous) null
    else restorePreferences(review.previous, review.proposed, write).also { result ->
        autoLyrics?.committed(review.previous.autoLyrics, review.proposed.autoLyrics, result)
        startup?.committed(review.previous.startupPage, review.proposed.startupPage, result)
    }
}

internal class PreferenceTransfer(private val scope: CoroutineScope, private val notify: (String) -> Unit) {
    var busy by mutableStateOf(false)
        private set
    var review by mutableStateOf<PreferenceReview?>(null)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var revision by mutableIntStateOf(0)
        private set

    fun dismiss(value: PreferenceReview) {
        if (!busy && review === value) review = null
    }

    fun select(value: PreferenceReview, groups: Set<DesktopGroup>) {
        if (!busy && review === value && value.incoming.desktop) review = value.copy(selected = groups)
    }

    private fun runTask(problem: String, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        failure = null
        scope.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Preferences", "document operation failed: " + e.javaClass.simpleName)
                val message = if (e is ClassCastException || e is DamagedPlaybackPreference)
                    "本机偏好含有无法读取的设置，请先核对后重试" else problem
                if (review == null) notify(message) else failure = message
            } finally {
                busy = false
            }
        }
    }

    fun export(context: Context, uri: Uri, report: Boolean) {
        if (review != null) return
        runTask("导出失败，请检查目标文件和剩余空间") {
            withContext(Dispatchers.IO) {
                require(uri.scheme == "content")
                val text = if (report) diagnostics(context) else importLock.withLock { PreferenceFiles(context).read().encode() }
                context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) }
                    ?: error("No writable stream")
            }
            notify(if (report) "诊断信息已导出" else "偏好已备份")
        }
    }

    fun open(context: Context, uri: Uri) {
        if (review != null) return
        runTask("无法读取，请选择 BetterKuGou 导出的 Android 偏好或 PC 设置文件") {
            review = withContext(Dispatchers.IO) {
                require(uri.scheme == "content")
                val current = importLock.withLock { PreferenceFiles(context).read() }
                val proposed = context.contentResolver.openInputStream(uri)?.use { it.loadPreferences(current) }
                    ?: error("No readable stream")
                PreferenceReview(current, proposed)
            }
        }
    }

    /** Finish the two writes or rollback even when leaving this page. Pending previews
     * with missing fields must be rebuilt after a concurrent change, never simply retried.
     */
    fun apply(context: Context, value: PreferenceReview) {
        if (review !== value) return
        runTask("无法恢复偏好，请检查存储空间") {
            withContext(NonCancellable) {
                val result = withContext(Dispatchers.IO) {
                    val files = PreferenceFiles(context)
                    saveReview(value, { files.read() }, autoLyricsPreference, startupPreference, files::write)
                }
                if (result == RestoreResult.SAVED || result == RestoreResult.INCOMPLETE) {
                    applyConfirmedPlaybackOptions()
                    LyricSettingsRevision.update { it + 1 }
                    revision++
                }
                when (result) {
                    null -> {
                        review = null
                        notify("当前设置已变化，请重新选择备份文件")
                    }
                    RestoreResult.SAVED -> {
                        review = null
                        notify("偏好已恢复")
                    }
                    RestoreResult.REVERTED -> failure = "保存失败，已恢复原设置，可重试"
                    RestoreResult.INCOMPLETE -> {
                        review = null
                        notify("部分设置未能恢复，请检查存储空间和当前设置")
                    }
                }
            }
        }
    }
}

/** Only system-selected documents are opened. Import is read-only until explicit confirmation. */
@Composable
internal fun BackupSection(transfer: PreferenceTransfer) {
    val context = LocalContext.current.applicationContext
    val busy = transfer.busy
    var report by rememberSaveable { mutableStateOf(false) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) transfer.export(context, uri, report)
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) transfer.open(context, uri)
    }

    SettingsLink("导出偏好", enabled = !busy,
        detail = "备份播放偏好、播放页背景样式、通用和悬浮歌词设置。自选图片仅在本机使用，主题需单独导出。") {
        report = false
        create.launch("BetterKuGou.preferences.json")
    }
    SettingsDivider()
    SettingsLink("导入偏好", enabled = !busy,
        detail = "从手机备份或 PC 端“更新与备份 → 导出设置”生成的 JSON 中选择要迁移的偏好。") {
        open.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
    }
    SettingsDivider()
    SettingsLink("导出诊断", enabled = !busy,
        detail = "包含应用版本号、Android API、媒体读取和悬浮权限、动画与省电状态。" +
            "最多导出本次运行最近 8 条播放中断与恢复记录及当时的后台和低功耗状态。" +
            "系统有记录时，还会包含上次进程退出原因和最后上报的播放状态。不含账号、曲目或日志。") {
        report = true
        create.launch("BetterKuGou.diagnostics.json")
    }

    transfer.review?.let { review ->
        val desktop = review.incoming.desktop
        val proposed = review.proposed
        val previous = review.previous
        PaneAlertDialog(
            onDismissRequest = { transfer.dismiss(review) },
            title = { Text(if (desktop) "从 PC 迁移设置" else "预览偏好变更") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (desktop) {
                        DesktopChanges(previous, review.incoming.values, review.selected, !busy, review.incoming.notes) {
                            transfer.select(review, it)
                        }
                    } else {
                        val current = previous.displayValues()
                        for ((name, value) in proposed.displayValues()) {
                            val before = current.getValue(name)
                            Text(if (before == value) "$name  $value" else "$name  $before → $value")
                        }
                        Text("不会授予悬浮权限或主动开启悬浮窗。已开启的悬浮窗会按新偏好更新。", style = MaterialTheme.typography.bodySmall)
                    }
                    if (!desktop || previous.floating != proposed.floating) {
                        proposed.floatingMotionNotice(previous)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                        val adjusted = proposed.floating.ink.adjusted
                        if (adjusted.isNotEmpty()) {
                            Text("为保证可读性，悬浮歌词的${adjusted.joinToString("、")}会使用保护色，仍保存原色值。",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (!desktop && proposed.playerBackground == "custom") {
                        Text("自选图沿用本机的播放页图源。跟随主界面或独立选图的设置、图片和地址均不随备份迁移。", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("不会更改账号、应用主题或当前播放进度。队列恢复设置在下次启动或切换账号时生效。已有在线音源可能按新音质重新加载。", style = MaterialTheme.typography.bodySmall)
                    transfer.failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && (!desktop || proposed != previous),
                    onClick = { transfer.apply(context, review) }) { Text(if (busy) "保存中…" else "应用偏好") }
            },
            dismissButton = { TextButton({ transfer.dismiss(review) }, enabled = !busy) { Text("取消") } }
        )
    }
}
