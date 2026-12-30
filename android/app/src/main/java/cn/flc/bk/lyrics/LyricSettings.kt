package cn.flc.bk.lyrics

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.flc.bk.TextButton
import cn.flc.bk.LocalWindowMotion
import cn.flc.bk.PaneAlertDialog
import cn.flc.bk.RestoreResult
import cn.flc.bk.SettingsLink
import cn.flc.bk.commitChecked
import cn.flc.bk.commitOrRevert
import cn.flc.bk.importLock
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal val wheelOpeningLabels = linkedMapOf("auto" to "跟随布局", "left" to "向左", "right" to "向右")
internal val wheelPaceLabels = linkedMapOf("old" to "经典", "soft" to "柔和", "brisk" to "轻快")
internal val wheelArcs = 36..144 step 6
internal val wheelSpacings = 100..150 step 5
private val alignmentLabels = linkedMapOf("start" to "靠左", "center" to "居中", "end" to "靠右")

/** The PC percentage multiplies the directional radius. Old Android choices used
 * a 0–6 dp cap, with 2 dp equivalent to the default intensity.
 */
internal fun defaultLyricBlur(sdk: Int = Build.VERSION.SDK_INT) = if (sdk >= 31) 25 else 0

internal fun legacyBlurPercent(dp: Int): Int = (dp.coerceIn(0, 6) * 12.5f).roundToInt()

/** Follow the desktop default where ICU can provide it. LyricDisplay falls back to the source
 * when a device lacks the requested converter, or a line must keep its original script.
 */
internal fun defaultLyricScript(sdk: Int = Build.VERSION.SDK_INT) = if (sdk >= 29) "simplified" else "original"

internal data class LyricSettings(
    val offset: Int = 0,
    val size: Int = 32,
    val fitLyricSize: Boolean = true,
    val spacing: Int = 12,
    val wheel: Boolean = false,
    val centered: Boolean = true,
    val highlightWords: Boolean = true,
    val translation: Boolean = true,
    val reading: Boolean = false,
    val font: String = "system",
    val script: String = defaultLyricScript(),
    val blurEnabled: Boolean = true,
    val blurPercent: Int = defaultLyricBlur(),
    val alignEnd: Boolean = false,
    val wheelArcDegrees: Int = 54,
    val wheelSpacingPercent: Int = 120,
    val wheelOpening: String = "auto",
    val wheelPace: String = "brisk",
    val segmentLyrics: Boolean = false,
    val showProfanity: Boolean = false,
    val library: LyricPolicy = LyricPolicy()
)

internal val LyricSettings.activeBlur get() = if (blurEnabled) blurPercent else 0

internal val LyricSettings.textAlign: TextAlign
    get() = when {
        centered -> TextAlign.Center
        alignEnd -> TextAlign.End
        else -> TextAlign.Start
    }

internal fun lyricFontFamily(name: String): FontFamily = when (name) {
    "serif" -> FontFamily.Serif
    "mono" -> FontFamily.Monospace
    else -> FontFamily.Default
}

/** A stable key without embedding private file names or the original lyric text. */
internal fun lyricOffsetKey(trackId: String, version: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("${trackId.length}:$trackId$version".toByteArray())
    return "offset." + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

private fun Context.lyricPreferences(): SharedPreferences =
    getSharedPreferences("lyrics", Context.MODE_PRIVATE)

/** A malformed preference must not disable the rest of the lyric controls. */
private inline fun <T> stored(default: T, read: () -> T): T = try {
    read()
} catch (_: ClassCastException) {
    default
}

internal fun Context.lyricPolicy() = with(lyricPreferences()) {
    LyricPolicy(
        enabled = stored(true) { getBoolean("library.enabled", true) },
        autoSave = stored(true) { getBoolean("library.autoSave", true) },
        exactOnly = stored(false) { getBoolean("library.exactOnly", false) },
        autoUpdate = stored(true) { getBoolean("library.autoUpdate", true) }
    )
}

internal const val LIBRARY_DISABLED = "已关闭曲目与歌词管理，可在通用歌词样式中开启"

internal fun readLyricSettings(context: Context, key: String?, fullScreen: Boolean = true): LyricSettings =
    with(context.lyricPreferences()) {
        val centered = stored(true) { getBoolean("centered", true) }
        LyricSettings(
            offset = if (key == null) 0 else stored(0) { getInt(key, 0) }.coerceIn(-500, 500),
            size = stored(32) { getInt("size", 32) }.coerceIn(16, 64),
            // Existing Android choices were absolute sp, even when importing an older backup.
            fitLyricSize = stored(false) { getBoolean("fitLyricSize", !contains("size")) },
            spacing = stored(12) { getInt("spacing", 12) }.coerceIn(0, 40),
            wheel = stored(false) { getBoolean("wheel", false) },
            centered = centered,
            highlightWords = stored(true) { getBoolean("highlightWords", true) },
            translation = stored(true) { getBoolean("translation", true) },
            reading = stored(false) { getBoolean("reading", false) },
            font = stored(null) { getString("font", null) }?.takeIf { it in lyricFonts } ?: "system",
            script = stored(null) { getString("script", null) }?.takeIf { it in lyricScripts }
                ?: if (fullScreen) defaultLyricScript() else "original",
            blurEnabled = stored(true) { getBoolean("blurEnabled", true) },
            blurPercent = stored(defaultLyricBlur()) {
                if (contains("blurPercent")) getInt("blurPercent", defaultLyricBlur())
                else if (contains("blur")) legacyBlurPercent(getInt("blur", 0))
                else defaultLyricBlur()
            }.coerceIn(0, 100),
            alignEnd = !centered && stored(false) { getBoolean("alignEnd", false) },
            wheelArcDegrees = stored(54) { getInt("wheelArcDegrees", 54) }.takeIf { it in wheelArcs } ?: 54,
            wheelSpacingPercent = stored(120) { getInt("wheelSpacingPercent", 120) }
                .takeIf { it in wheelSpacings } ?: 120,
            wheelOpening = stored(null) { getString("wheelOpening", null) }
                ?.takeIf { it in wheelOpeningLabels } ?: "auto",
            wheelPace = stored(null) { getString("wheelPace", null) }?.takeIf { it in wheelPaceLabels } ?: "brisk",
            segmentLyrics = stored(false) { getBoolean("segmentLyrics", false) },
            showProfanity = stored(false) { getBoolean("showProfanity", false) },
            library = context.lyricPolicy()
        )
    }

internal fun SharedPreferences.Editor.putStyle(settings: LyricSettings) {
    putInt("size", settings.size)
    putBoolean("fitLyricSize", settings.fitLyricSize)
    putInt("spacing", settings.spacing)
    putBoolean("wheel", settings.wheel)
    putBoolean("centered", settings.centered)
    putBoolean("highlightWords", settings.highlightWords)
    putBoolean("translation", settings.translation)
    putBoolean("reading", settings.reading)
    putString("font", settings.font)
    putString("script", settings.script)
    putBoolean("blurEnabled", settings.blurEnabled)
    putInt("blurPercent", settings.blurPercent)
    putBoolean("alignEnd", !settings.centered && settings.alignEnd)
    putInt("wheelArcDegrees", settings.wheelArcDegrees)
    putInt("wheelSpacingPercent", settings.wheelSpacingPercent)
    putString("wheelOpening", settings.wheelOpening)
    putString("wheelPace", settings.wheelPace)
    putBoolean("segmentLyrics", settings.segmentLyrics)
    putBoolean("showProfanity", settings.showProfanity)
}

/** Only explicit edits should supersede another window's changes or an imported preference.
 * The two stored alignment flags form one choice and must be merged as a pair.
 */
internal fun LyricSettings.applyEdits(initial: LyricSettings, draft: LyricSettings, timingOnly: Boolean): LyricSettings {
    val timing = if (draft.offset != initial.offset) draft.offset else offset
    if (timingOnly) return copy(offset = timing)
    val alignment = if (draft.textAlign != initial.textAlign) draft else this
    return copy(
        offset = timing,
        size = if (draft.size != initial.size) draft.size else size,
        fitLyricSize = if (draft.fitLyricSize != initial.fitLyricSize) draft.fitLyricSize else fitLyricSize,
        spacing = if (draft.spacing != initial.spacing) draft.spacing else spacing,
        wheel = if (draft.wheel != initial.wheel) draft.wheel else wheel,
        centered = alignment.centered,
        alignEnd = !alignment.centered && alignment.alignEnd,
        highlightWords = if (draft.highlightWords != initial.highlightWords) draft.highlightWords else highlightWords,
        translation = if (draft.translation != initial.translation) draft.translation else translation,
        reading = if (draft.reading != initial.reading) draft.reading else reading,
        font = if (draft.font != initial.font) draft.font else font,
        script = if (draft.script != initial.script) draft.script else script,
        blurEnabled = if (draft.blurEnabled != initial.blurEnabled) draft.blurEnabled else blurEnabled,
        blurPercent = if (draft.blurPercent != initial.blurPercent) draft.blurPercent else blurPercent,
        wheelArcDegrees = if (draft.wheelArcDegrees != initial.wheelArcDegrees) draft.wheelArcDegrees else wheelArcDegrees,
        wheelSpacingPercent = if (draft.wheelSpacingPercent != initial.wheelSpacingPercent)
            draft.wheelSpacingPercent else wheelSpacingPercent,
        wheelOpening = if (draft.wheelOpening != initial.wheelOpening) draft.wheelOpening else wheelOpening,
        wheelPace = if (draft.wheelPace != initial.wheelPace) draft.wheelPace else wheelPace,
        segmentLyrics = if (draft.segmentLyrics != initial.segmentLyrics) draft.segmentLyrics else segmentLyrics,
        showProfanity = if (draft.showProfanity != initial.showProfanity) draft.showProfanity else showProfanity,
        library = LyricPolicy(
            if (draft.library.enabled != initial.library.enabled) draft.library.enabled else library.enabled,
            if (draft.library.autoSave != initial.library.autoSave) draft.library.autoSave else library.autoSave,
            if (draft.library.exactOnly != initial.library.exactOnly) draft.library.exactOnly else library.exactOnly,
            if (draft.library.autoUpdate != initial.library.autoUpdate) draft.library.autoUpdate else library.autoUpdate
        )
    )
}

/** Use the same lock as imports. Standalone edits never access track keys. Quick calibration
 * only touches the selected version, including when a failed commit needs to be rolled back.
 */
internal suspend fun saveLyricDraft(
    context: Context,
    key: String?,
    initial: LyricSettings,
    draft: LyricSettings,
    timingOnly: Boolean
): RestoreResult = withContext(Dispatchers.IO + NonCancellable) {
    importLock.withLock {
        val prefs = context.lyricPreferences()
        val previous = readLyricSettings(context, key)
        val proposed = previous.applyEdits(initial, draft, timingOnly)
        // An unrelated style change must not turn the full player's default into an
        // explicit choice shared with the floating window. Restore absence on rollback.
        val hadScript = prefs.contains("script")
        val result = commitOrRevert(previous, proposed) { value ->
            prefs.commitChecked {
                if (key != null && initial.offset != draft.offset) {
                    if (value.offset == 0) remove(key) else putInt(key, value.offset)
                }
                if (!timingOnly) {
                    putStyle(value)
                    if (!hadScript && value.script == previous.script) remove("script")
                }
                if (previous.library != proposed.library) {
                    putBoolean("library.enabled", value.library.enabled)
                    putBoolean("library.autoSave", value.library.autoSave)
                    putBoolean("library.exactOnly", value.library.exactOnly)
                    putBoolean("library.autoUpdate", value.library.autoUpdate)
                }
            }
        }
        if (result != RestoreResult.REVERTED) LyricSettingsRevision.update { it + 1 }
        if (result != RestoreResult.REVERTED && previous.library != proposed.library) {
            cn.flc.bk.Catalog.owner?.let { cn.flc.bk.Catalog.localLyricsChanged(it) }
        }
        result
    }
}

/** Wait for imports on the caller's UI scope. Recheck the displayed version before accepting
 * a queued tap. From that point on, finish the single preference and its rollback even if the
 * pane goes away. A missing key must remain absent on failure, including a default-on flag.
 */
internal suspend fun saveCaption(
    context: Context, edit: CaptionEdit, verified: () -> Boolean
): CaptionEdit? = importLock.withLock {
    if (!verified()) return@withLock null
    withContext(Dispatchers.IO + NonCancellable) {
        val key = edit.field.key
        val prefs = context.lyricPreferences()
        val previous = if (!prefs.contains(key)) null else stored(null) { prefs.getBoolean(key, false) }
        val result = commitOrRevert(previous, edit.show) { value ->
            prefs.commitChecked { if (value == null) remove(key) else putBoolean(key, value) }
        }
        val revision = if (result == RestoreResult.REVERTED) LyricSettingsRevision.value
            else LyricSettingsRevision.updateAndGet { it + 1 }
        edit.copy(result = result, revision = revision)
    }
}

@Composable
private fun Choice(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, Modifier.weight(1f))
        Checkbox(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}

@Composable
private fun LyricOptions(
    labels: Map<String, String>,
    selected: String,
    enabled: Boolean,
    previewFont: Boolean = false,
    onChange: (String) -> Unit
) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEach { (value, label) ->
            FilterChip(selected = value == selected, enabled = enabled, onClick = { onChange(value) }, label = {
                Text(if (previewFont) "$label Aa" else label,
                    fontFamily = if (previewFont) lyricFontFamily(value) else FontFamily.Default)
            })
        }
    }
}

/** Keep touch, keyboard and accessibility changes on the same grid as desktop exports. */
internal fun IntProgression.snapWheelValue(value: Float): Int =
    first + ((value.coerceIn(first.toFloat(), last.toFloat()) - first) / step).roundToInt() * step

@Composable
private fun WheelSlider(
    label: String, value: Int, suffix: String, range: IntProgression, enabled: Boolean, onChange: (Int) -> Unit
) {
    Text("$label  $value$suffix")
    Slider(
        value.toFloat(), { onChange(range.snapWheelValue(it)) },
        Modifier.semantics {
            contentDescription = label
            stateDescription = if (suffix == "°") "$value 度" else "$value%"
        },
        enabled = enabled, valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = (range.last - range.first) / range.step - 1
    )
}

@Composable
private fun WheelOptions(
    draft: LyricSettings, animated: Boolean, mirrorWheel: Boolean, enabled: Boolean, change: (LyricSettings) -> Unit
) {
    val preview = @Composable {
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            LyricWheelPreview(draft.forCurrentWindow(), animated, mirrorWheel)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Keep the preview visible next to its controls when a short tablet window allows it.
        if (maxWidth >= 480.dp && LocalDensity.current.fontScale <= 1.15f) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(.43f)) { preview() }
                Column(Modifier.weight(.57f)) { WheelControls(draft, animated, enabled, change) }
            }
        } else Column {
            preview()
            WheelControls(draft, animated, enabled, change)
        }
    }
}

@Composable
private fun WheelControls(draft: LyricSettings, animated: Boolean, enabled: Boolean, change: (LyricSettings) -> Unit) {
    Text(if (animated) "小窗口会自动收窄弧度。" else "已减少动态，播放时按直列显示。轮盘设置会保留。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 8.dp))
    WheelSlider("轮盘弧度", draft.wheelArcDegrees, "°", wheelArcs, enabled) { change(draft.copy(wheelArcDegrees = it)) }
    WheelSlider("轮盘间距", draft.wheelSpacingPercent, "%", wheelSpacings, enabled) {
        change(draft.copy(wheelSpacingPercent = it))
    }
    Text("轮盘开口")
    LyricOptions(wheelOpeningLabels, draft.wheelOpening, enabled) { change(draft.copy(wheelOpening = it)) }
    Text("换句节奏")
    LyricOptions(wheelPaceLabels, draft.wheelPace, enabled) { change(draft.copy(wheelPace = it)) }
    TextButton(enabled = enabled, onClick = {
        val defaults = LyricSettings()
        change(draft.copy(wheelArcDegrees = defaults.wheelArcDegrees, wheelSpacingPercent = defaults.wheelSpacingPercent,
            wheelOpening = defaults.wheelOpening, wheelPace = defaults.wheelPace))
    }) { Text("恢复默认轮盘") }
}

/** Keep a single standalone edit and its in-flight save across Activity recreation.
 * Neither this state nor the ViewModel stores a track, a URI, lyric content or an Activity.
 */
internal class LyricStyleEditor : ViewModel() {
    var session by mutableStateOf<StyleDraft?>(null)
}

internal class StyleDraft(initial: LyricSettings) {
    var initial = initial
        private set
    val value = mutableStateOf(initial)
    val saving = mutableStateOf(false)
    val failed = mutableStateOf(false)

    /** A stricter imported policy also applies to a still-open player preview. Rebase
     * just that flag so an explicit later opt-in is distinguishable from an untouched one.
     */
    fun maskPreview() {
        initial = initial.copy(showProfanity = false)
        value.value = value.value.copy(showProfanity = false)
    }
}

@Composable
internal fun LyricStyleButton() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val editor = viewModel<LyricStyleEditor>()
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    SettingsLink("通用歌词样式", enabled = !loading,
        detail = "预览字体、轮盘与译注，单曲校准在播放页") {
        if (loading || editor.session != null) return@SettingsLink
        loading = true
        failed = false
        scope.launch {
            try {
                val initial = withContext(Dispatchers.IO) { importLock.withLock { readLyricSettings(context, null) } }
                editor.session = StyleDraft(initial)
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                Log.w("LyricSettings", "read style: " + e.javaClass.simpleName)
                failed = true
            } finally { loading = false }
        }
    }
    if (failed) Text("读取歌词设置失败，请重试", color = MaterialTheme.colorScheme.error)
    editor.session?.let { session ->
        SettingsEditor(session, null, 0L, LocalWindowMotion.current, timingOnly = false,
            mirrorWheel = false, editor = editor,
            onSaved = { editor.session = null }, onDismiss = { editor.session = null })
    }
}

/** Re-render only on text changes, not for each tick or slider step. For private text the
 * fallback must be blank or already processed with the exact requested display settings.
 */
@Composable
internal fun LyricDisplay.preview(settings: LyricSettings, fallback: LyricTimeline): LyricTimeline {
    var shown by remember(this, settings.script, settings.segmentLyrics, settings.showProfanity) {
        mutableStateOf(fallback)
    }
    LaunchedEffect(this, settings.script, settings.segmentLyrics, settings.showProfanity) {
        shown = render(settings)
    }
    return shown
}

/** A live illustration stays next to the controls after scrolling past the large sample.
 * Never show the unfiltered example while the display copy is being prepared.
 */
@Composable
private fun TextProcessing(
    draft: LyricSettings, enabled: Boolean, change: ((LyricSettings) -> LyricSettings) -> Unit
) {
    val sample = remember { LyricDisplay(LyricTimeline(listOf(LyricLine(0, "北京大学图书馆 · damn")))) }
    val blank = remember { LyricTimeline(emptyList()) }
    val text = sample.preview(draft, blank).lines.firstOrNull()?.text
    val colors = MaterialTheme.colorScheme
    Choice("歌词分割", draft.segmentLyrics, enabled) { value -> change { it.copy(segmentLyrics = value) } }
    Text("在中文词语之间加空格，保留原有时间标记。",
        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    Choice("显示脏词", draft.showProfanity, enabled) { value -> change { it.copy(showProfanity = value) } }
    Text("关闭时，歌词和翻译中识别到的中英文脏词会显示为星号。编辑时保留原文。",
        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    Surface(Modifier.fillMaxWidth().padding(vertical = 10.dp), shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainerHighest) {
        Text(text ?: "正在生成示例", Modifier.padding(12.dp), fontFamily = lyricFontFamily(draft.font),
            textAlign = draft.textAlign, style = MaterialTheme.typography.bodyLarge)
    }
}

/** A fixed sample uses the installed script converter and caption rules. It has no player,
 * clock, lyric request, seek gesture or access to any user-supplied content.
 */
@Composable
private fun StyleSample(settings: LyricSettings, animated: Boolean) {
    val source = remember { LyricTimeline(listOf(
        LyricLine(0, "云边的书签", words = listOf(LyricWord(0, 2, 0, 500)), krc = true,
            reading = "yún biān de shū qiān", translation = "A bookmark in the clouds"),
        LyricLine(1000, "图形示例")
    )) }
    val display = remember(source) { LyricDisplay(source, fullScreen = true) }
    val example = display.preview(settings, source)
    val line = example.lines.first()
    val colors = MaterialTheme.colorScheme
    val ink = LocalLyricInk.current
    val align = settings.textAlign
    val family = lyricFontFamily(settings.font)
    val accent = ink?.accent ?: colors.primary
    val current = buildAnnotatedString {
        append(line.text)
        if (animated && settings.highlightWords) line.wordAt(500)?.let { word ->
            addStyle(SpanStyle(color = ink?.pending ?: colors.onSurfaceVariant), word.until, length)
        }
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = ink?.background ?: colors.surfaceContainerHighest) {
        Column(Modifier.padding(12.dp)) {
            Text(current, Modifier.fillMaxWidth(), color = accent, textAlign = align, fontFamily = family,
                fontSize = settings.lyricSize, lineHeight = settings.lyricHeight, fontWeight = lyricWeight(true))
            val reading = captionStage(settings, CaptionField.READING, example.rows, 1, animated)
            val translation = captionStage(settings, CaptionField.TRANSLATION, example.rows, 2, animated)
            val caption = ink?.translation ?: colors.onSurface
            LyricCaption(line.reading, reading, settings, caption, reading = true)
            LyricCaption(line.translation, translation, settings, caption, reading = false)
            val depth = lyricDepthLayer(settings, 1, animated, false, false, if (settings.wheel) 2 else null)
            val layout = remember { mutableStateOf<TextLayoutResult?>(null) }
            val color = ink?.line ?: colors.onSurfaceVariant
            val neighbour = Modifier.fillMaxWidth().padding(top = settings.lyricGap).then(depth.transform)
            Text(example.lines.last().text, neighbour.lyricGlyphs(depth.softness, layout, color),
                color = color, textAlign = align, fontFamily = family, onTextLayout = { layout.value = it },
                fontSize = settings.lyricSize, lineHeight = settings.lyricHeight, fontWeight = lyricWeight(false))
        }
    }
    Text("全屏和悬浮歌词仅按 KRC 原始词时间逐字高亮，LRC 整句高亮。轮盘在空间充足且开启动效时显示。",
        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 8.dp))
}

@Composable
internal fun LyricSettingsDialog(
    loaded: LoadedLyrics,
    positionMs: Long,
    animated: Boolean,
    timingOnly: Boolean,
    mirrorWheel: Boolean,
    onSaved: () -> Unit,
    onDismiss: () -> Unit
) {
    val session = remember(loaded.offsetKey, timingOnly) { StyleDraft(loaded.settings) }
    SettingsEditor(session, loaded, positionMs, animated, timingOnly, mirrorWheel, null, onSaved, onDismiss)
}

/** Reuse the player controls. Only a real document is ever allowed to read or save an offset. */
@Composable
private fun SettingsEditor(
    session: StyleDraft,
    loaded: LoadedLyrics?,
    positionMs: Long,
    animated: Boolean,
    timingOnly: Boolean,
    mirrorWheel: Boolean,
    editor: LyricStyleEditor?,
    onSaved: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val scope = editor?.viewModelScope ?: rememberCoroutineScope()
    var draft by session.value
    var saving by session.saving
    var failed by session.failed
    val unmasked = loaded?.settings?.showProfanity == true
    var previous by remember(session) { mutableStateOf(unmasked) }
    val protect = previous && !unmasked
    if (previous != unmasked) SideEffect {
        if (protect) session.maskPreview()
        previous = unmasked
    }
    var supported by remember { mutableStateOf<Set<String>?>(null) }
    if (!timingOnly) LaunchedEffect(Unit) { supported = supportedLyricScripts() }
    PaneAlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(when { loaded == null -> "通用歌词样式"; timingOnly -> "歌词校准"; else -> "歌词设置" }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val textDraft = if (protect) draft.copy(showProfanity = false) else draft
                val fitted = draft.forCurrentWindow()
                if (loaded == null) StyleSample(fitted, animated)
                else {
                    val original = loaded.settings
                    val display = loaded.display
                    val timeline = if (display == null || timingOnly || (textDraft.script == original.script &&
                        textDraft.segmentLyrics == original.segmentLyrics && textDraft.showProfanity == original.showProfanity))
                        loaded.timeline else display.preview(textDraft, remember { LyricTimeline(emptyList()) })
                    LyricTimingControl(timeline, positionMs, draft, animated, !saving) { update ->
                        if (!saving) draft = draft.copy(offset = update(draft.offset))
                    }
                }
                if (timingOnly) return@Column
                Text("歌词字体")
                LyricOptions(lyricFonts, draft.font, !saving, previewFont = true) { draft = draft.copy(font = it) }
                supported?.let { scripts ->
                    if (scripts.isEmpty()) {
                        Text("系统未提供简繁转换，保留原文", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("简繁显示")
                        val choices = lyricScripts.filterKeys { it == "original" || it in scripts }
                        LyricOptions(choices, draft.script.takeIf { it in choices } ?: "original", !saving) {
                            draft = draft.copy(script = it)
                        }
                    }
                }
                TextProcessing(textDraft, !saving) { update -> if (!saving) draft = update(draft) }
                Choice("字号随窗口缩放", draft.fitLyricSize, !saving) { draft = draft.copy(fitLyricSize = it) }
                Text("字号  ${draft.size} sp" + if (fitted.size != draft.size) " · 当前 ${fitted.size} sp" else "")
                Slider(
                    draft.size.toFloat(), { draft = draft.copy(size = it.roundToInt()) },
                    Modifier.semantics { contentDescription = "字号" },
                    enabled = !saving, valueRange = 16f..64f, steps = 47
                )
                Text("行距  " + draft.spacing + " dp")
                if (!draft.wheel) Text("直排歌词在基础留白上增加行距，当前句放大显示。", style = MaterialTheme.typography.bodySmall)
                Slider(
                    draft.spacing.toFloat(), { draft = draft.copy(spacing = it.roundToInt()) },
                    Modifier.semantics { contentDescription = "行距" },
                    enabled = !saving, valueRange = 0f..40f, steps = 39
                )
                if (Build.VERSION.SDK_INT >= 31) {
                    Choice("非当前行模糊", draft.blurEnabled, !saving) { draft = draft.copy(blurEnabled = it) }
                    Text("模糊强度  ${draft.blurPercent}%")
                    Slider(draft.blurPercent.toFloat(), { draft = draft.copy(blurPercent = it.roundToInt()) },
                        Modifier.semantics { contentDescription = "非当前行模糊强度，${draft.blurPercent}%" },
                        enabled = !saving && draft.blurEnabled, valueRange = 0f..100f, steps = 99)
                }
                if (!draft.wheel) {
                    Text("文字对齐")
                    val alignment = when { draft.centered -> "center"; draft.alignEnd -> "end"; else -> "start" }
                    LyricOptions(alignmentLabels, alignment, !saving) {
                        draft = draft.copy(centered = it == "center", alignEnd = it == "end")
                    }
                } else Text("轮盘向左开口时文字靠右，向右开口时文字靠左。直排对齐设置保留。",
                    style = MaterialTheme.typography.bodySmall)
                Choice("逐字高亮", draft.highlightWords, !saving) { draft = draft.copy(highlightWords = it) }
                Text("按 KRC 原始词时间高亮。关闭后或没有有效 KRC 词时间时，整句高亮。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Choice("显示翻译", draft.translation, !saving) { draft = draft.copy(translation = it) }
                Choice("显示音译", draft.reading, !saving) { draft = draft.copy(reading = it) }
                Choice("轮盘模式", draft.wheel, !saving) { draft = draft.copy(wheel = it) }
                if (draft.wheel) WheelOptions(draft, animated, mirrorWheel, !saving) { draft = it }
                Choice("曲目与歌词管理", draft.library.enabled, !saving) {
                    draft = draft.copy(library = draft.library.copy(enabled = it))
                }
                if (draft.library.enabled) {
                    Choice("自动保存在线歌词", draft.library.autoSave, !saving) {
                        draft = draft.copy(library = draft.library.copy(autoSave = it))
                    }
                    Choice("后台更新在线歌词", draft.library.autoUpdate, !saving) {
                        draft = draft.copy(library = draft.library.copy(autoUpdate = it))
                    }
                    Text("自动保存最低匹配")
                    LyricOptions(linkedMapOf("high" to "歌名和歌手", "exact" to "精确标识"),
                        if (draft.library.exactOnly) "exact" else "high",
                        !saving && draft.library.autoSave) {
                        draft = draft.copy(library = draft.library.copy(exactOnly = it == "exact"))
                    }
                    Text("自动匹配时只更新同一来源的歌词，保留手选版本和编辑副本。", style = MaterialTheme.typography.bodySmall)
                } else Text("暂停读取和写入歌词库，保留已保存的版本。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = submit@{
                    if (saving) return@submit
                    saving = true
                    val submitted = draft
                    val initial = session.initial
                    scope.launch {
                        try {
                            val saved = saveLyricDraft(context, loaded?.offsetKey, initial, submitted, timingOnly)
                            if (saved == RestoreResult.SAVED) onSaved() else failed = true
                        } catch (e: RuntimeException) {
                            if (e is CancellationException) throw e
                            Log.w("LyricSettings", "save failed: " + e.javaClass.simpleName)
                            failed = true
                        } finally {
                            saving = false
                        }
                    }
                }
            ) { Text(if (failed) "保存失败，重试" else "保存", color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) }
        },
        dismissButton = { TextButton({ if (!saving) onDismiss() }, enabled = !saving) { Text("取消") } }
    )
}
