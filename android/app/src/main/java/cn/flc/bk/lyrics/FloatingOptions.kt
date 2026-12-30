package cn.flc.bk.lyrics

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.flc.bk.TextButton
import cn.flc.bk.LocalWindowMotion
import cn.flc.bk.PaneAlertDialog
import cn.flc.bk.SettingsLink
import cn.flc.bk.RestoreResult
import cn.flc.bk.commitChecked
import cn.flc.bk.commitOrRevert
import cn.flc.bk.importLock
import cn.flc.bk.notificationAccents
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Only portable appearance choices belong in settings backups, never window state or grants. */
internal const val DEFAULT_FLOATING_SIZE = 17
internal val floatingSizes = 14..30
internal val floatingSecondNames = linkedMapOf(
    "captions" to "翻译或音译", "auto" to "优先译注，没有时显示下一句", "next" to "下一句", "off" to "关闭"
)
internal val floatingAlignmentNames = linkedMapOf(
    "follow" to "随应用", "start" to "靠前", "center" to "居中", "end" to "靠后"
)
internal val floatingKaraokeNames = linkedMapOf(
    "follow" to "跟随通用", "word" to "逐字", "line" to "整句"
)

/** Preset inks only. The lyric window is transparent over every app. */
internal data class FloatingPalette(val label: String, val active: Int, val secondary: Int)
internal val floatingPalettes = linkedMapOf(
    "classic" to FloatingPalette("经典", 0xffffd55c.toInt(), 0xffc3d7f6.toInt()),
    "mint" to FloatingPalette("薄荷", 0xff75f1c8.toInt(), 0xffbce4da.toInt()),
    "rose" to FloatingPalette("晚霞", 0xffffa9c8.toInt(), 0xffecd1ef.toInt())
)

internal data class FloatingOptions(
    val size: Int = DEFAULT_FLOATING_SIZE, val second: String = "captions",
    val alignment: String = "follow", val palette: String = "classic",
    val hidePaused: Boolean = false, val hideInside: Boolean = false,
    val karaoke: String = "follow", val activeColor: String = "", val textColor: String = "",
    val translationColor: String = "", val effects: FloatingEffects = FloatingEffects(),
    val transitionEnabled: Boolean = true, val transitionBlur: Boolean = true,
    val efficientMode: Boolean = false
) {
    init {
        require(size in floatingSizes && second in floatingSecondNames)
        require(alignment in floatingAlignmentNames && palette in floatingPalettes)
        require(karaoke in floatingKaraokeNames)
        require(validFloatingColor(activeColor) && validFloatingColor(textColor) && validFloatingColor(translationColor))
    }
    val colors get() = floatingPalettes.getValue(palette)
    val ink by lazy { resolveFloatingInk() }
    val animateLines get() = transitionEnabled && !efficientMode

    /** Timed words still require a real timeline and an eligible display. */
    fun highlightWords(defaults: LyricSettings): Boolean =
        karaoke == "word" || karaoke == "follow" && defaults.highlightWords
}

internal fun SharedPreferences.floatingOptions(): FloatingOptions {
    val size = try { getInt("floatingSize", DEFAULT_FLOATING_SIZE) } catch (_: ClassCastException) { DEFAULT_FLOATING_SIZE }
    fun choice(key: String, choices: Map<String, *>, fallback: String) = try {
        getString(key, null)?.takeIf { it in choices } ?: fallback
    } catch (_: ClassCastException) { fallback }
    fun flag(key: String, fallback: Boolean = false) = try {
        getBoolean(key, fallback)
    } catch (_: ClassCastException) { fallback }
    fun color(key: String) = try {
        getString(key, null)?.takeIf(::validFloatingColor).orEmpty()
    } catch (_: ClassCastException) { "" }
    return FloatingOptions(size.takeIf { it in floatingSizes } ?: DEFAULT_FLOATING_SIZE,
        choice("floatingSecond", floatingSecondNames, "captions"),
        choice("floatingAlignment", floatingAlignmentNames, "follow"),
        choice("floatingPalette", floatingPalettes, "classic"),
        flag("floatingHidePaused"), flag("floatingHideInside"),
        choice("floatingKaraoke", floatingKaraokeNames, "follow"),
        color("floatingActiveColor"), color("floatingTextColor"), color("floatingTranslationColor"),
        floatingEffects(), flag("floatingTransitionEnabled", true), flag("floatingTransitionBlur", true),
        flag("floatingEfficientMode"))
}

internal fun SharedPreferences.Editor.writeFloatingOptions(options: FloatingOptions) {
    putInt("floatingSize", options.size)
    putString("floatingSecond", options.second)
    putString("floatingAlignment", options.alignment)
    putString("floatingPalette", options.palette)
    remove("floatingSongOnly") // Retired. Older builds may still have this key.
    putBoolean("floatingHidePaused", options.hidePaused)
    putBoolean("floatingHideInside", options.hideInside)
    putString("floatingKaraoke", options.karaoke)
    putString("floatingActiveColor", options.activeColor)
    putString("floatingTextColor", options.textColor)
    putString("floatingTranslationColor", options.translationColor)
    writeFloatingEffects(options.effects)
    putBoolean("floatingTransitionEnabled", options.transitionEnabled)
    putBoolean("floatingTransitionBlur", options.transitionBlur)
    putBoolean("floatingEfficientMode", options.efficientMode)
}

internal suspend fun Context.floatingOptions(): FloatingOptions = withContext(Dispatchers.IO) {
    importLock.withLock { getSharedPreferences("lyrics", Context.MODE_PRIVATE).floatingOptions() }
}

internal data class FloatingStyle(val options: FloatingOptions, val defaults: LyricSettings)

/** Read both overlay and in-app preferences as one stable snapshot. */
internal suspend fun Context.floatingStyle() = withContext(Dispatchers.IO) {
    importLock.withLock {
        FloatingStyle(getSharedPreferences("lyrics", Context.MODE_PRIVATE).floatingOptions(),
            readLyricSettings(this@floatingStyle, null, fullScreen = false))
    }
}

/** A later import or a second window wins over a stale editor. An identical retry is safe
 * even if the first write was interrupted before its result reached the old activity.
 */
internal fun commitFloatingOptions(
    previous: FloatingOptions, expected: FloatingOptions?, proposed: FloatingOptions,
    write: (FloatingOptions) -> Boolean
): RestoreResult? {
    if (expected != null && previous != expected && previous != proposed) return null
    return commitOrRevert(previous, proposed, write)
}

/** Read, compare, write and roll back under the backup lock. Inform windows even after rotation. */
internal suspend fun Context.saveFloatingOptions(
    options: FloatingOptions, expected: FloatingOptions? = null
): RestoreResult? =
    withContext(Dispatchers.IO + NonCancellable) {
        importLock.withLock {
            val preferences = getSharedPreferences("lyrics", Context.MODE_PRIVATE)
            val result = commitFloatingOptions(preferences.floatingOptions(), expected, options) { value ->
                preferences.commitChecked { writeFloatingOptions(value) }
            }
            if (result != null && result != RestoreResult.REVERTED) LyricSettingsRevision.update { it + 1 }
            result
        }
    }

@Composable
internal fun FloatingToggle(label: String, checked: Boolean, enabled: Boolean, update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = update),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null, enabled = enabled)
        Text(label, Modifier.padding(start = 10.dp))
    }
}

private data class FloatingReplay(val changeLine: Boolean, val count: Int)

/** The dialog owns a synthetic clock. Line switches and word fills use the actual overlay
 * view, never the player, and stop on disposal or loss of this window's focus.
 */
@Composable
private fun FloatingPreview(
    options: FloatingOptions, settings: LyricSettings, replay: FloatingReplay?, cover: Int?, motion: Boolean,
    modifier: Modifier = Modifier
) {
    val source = remember {
        LyricTimeline(listOf(
            LyricLine(0, "云边的书签", translation = "A bookmark in the clouds", reading = "yún biān de shū qiān",
                words = listOf(LyricWord(0, 3, 0, 1320), LyricWord(3, 5, 1320, 2200)), krc = true),
            LyricLine(2200, "下一句示例", translation = "Next sample line", reading = "xià yí jù shì lì",
                words = listOf(LyricWord(0, 3, 2200, 3520), LyricWord(3, 5, 3520, 4400)), krc = true)
        ))
    }
    val sample = remember(source) { LyricDisplay(source) }.preview(settings, source)
    var label by remember { mutableStateOf<FloatingLyricText?>(null) }
    LaunchedEffect(label, cover) { label?.setCoverAccent(cover) }
    // Keep unrelated dialog recompositions (scrolling, cover accent) from resetting a
    // running animation. Only an explicit tap requests a transition between examples.
    LaunchedEffect(label, replay, sample, options, settings, motion) {
        val view = label ?: return@LaunchedEffect
        val index = if (replay?.changeLine == true) replay.count % 2 else 0
        val example = sample.lines[index]
        val canAnimate = motion && view.isShown && view.hasWindowFocus()
        view.showLine(example, settings, options, sample.lines[1 - index].text,
            transition = replay?.changeLine == true && canAnimate && options.animateLines)
        val timed = options.highlightWords(settings) && example.hasKrcTiming
        if (replay == null || replay.changeLine || !canAnimate || !timed) {
            if (timed) view.fill(example.words.first(), .7f)
            else view.fill(null, 1f)
            return@LaunchedEffect
        }
        val start = if (options.efficientMode) SystemClock.uptimeMillis() else withFrameMillis { it }
        var elapsed = 0L
        while (elapsed < 2200 && view.isShown && view.hasWindowFocus()) {
            val word = example.wordAt(elapsed) ?: break
            view.follow(word.from)
            view.fill(word, word.progress(elapsed))
            elapsed = if (options.efficientMode) {
                // Match the normal visible playback progress cadence without a frame loop.
                delay(100L)
                SystemClock.uptimeMillis() - start
            } else withFrameMillis { it - start }
        }
        view.fill(example.words.lastOrNull(), 1f)
    }
    AndroidView(factory = { context ->
        FloatingLyricText(context).apply {
            label = this
            val padding = (12 * resources.displayMetrics.density).roundToInt()
            setPadding(padding, padding / 2, padding, padding / 2)
        }
    }, modifier = modifier.fillMaxWidth())
}

internal val floatingDraftSaver = listSaver<FloatingOptions?, Any>(
    save = { data -> data?.let { listOf(it.size, it.second, it.alignment, it.palette, it.hidePaused,
        it.hideInside, it.karaoke, it.activeColor, it.textColor, it.translationColor, it.effects.strokeWidth,
        it.effects.shadowEnabled, it.effects.shadowColorMode, it.effects.shadowColor, it.effects.shadowDepth,
        it.effects.shadowDirection, it.effects.shadowOpacity, it.effects.shadowRadius,
        it.transitionEnabled, it.transitionBlur, it.efficientMode) } ?: emptyList() },
    restore = { saved ->
        // Pre-0.42 drafts have a retired song-only flag at position four.
        val parts = when (saved.size) {
            19 -> saved.take(4) + saved.drop(5) + listOf(true, true, false)
            18 -> saved + listOf(true, true, false)
            21 -> saved
            else -> return@listSaver null
        }
        FloatingOptions(parts[0] as Int, parts[1] as String, parts[2] as String,
            parts[3] as String, parts[4] as Boolean, parts[5] as Boolean,
            parts[6] as String, parts[7] as String, parts[8] as String, parts[9] as String,
            FloatingEffects(parts[10] as Int, parts[11] as Boolean, parts[12] as String, parts[13] as String,
                parts[14] as Int, parts[15] as Int, parts[16] as Int, parts[17] as Int),
            parts[18] as Boolean, parts[19] as Boolean, parts[20] as Boolean)
    }
)

private enum class FloatingGroup(val label: String) {
    TEXT("文字与显示"), EFFECTS("描边与阴影"), MOTION("换句与节能")
}

/** The previous two-group editor saved the selected tab as a boolean. */
private val groupSaver = Saver<FloatingGroup, Any>(
    save = { it.name },
    restore = { saved ->
        if (saved == true) FloatingGroup.EFFECTS
        else FloatingGroup.entries.firstOrNull { it.name == saved } ?: FloatingGroup.TEXT
    }
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FloatingFields(
    value: FloatingOptions, fields: FloatingInkFields, busy: Boolean,
    replay: (() -> Unit)?, edit: (FloatingInkFields) -> Unit, change: (FloatingOptions) -> Unit
) {
    Text("悬浮字号  ${value.size} sp", Modifier.padding(top = 12.dp))
    Slider(value.size.toFloat(), { change(value.copy(size = it.roundToInt())) },
        Modifier.semantics { contentDescription = "悬浮字号" },
        enabled = !busy, valueRange = floatingSizes.first.toFloat()..floatingSizes.last.toFloat(),
        steps = floatingSizes.last - floatingSizes.first - 1)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("高亮方式", Modifier.weight(1f))
        if (replay != null) TextButton(replay, enabled = !busy) { Text("预览逐字") }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        floatingKaraokeNames.forEach { (key, label) ->
            FilterChip(value.karaoke == key, { change(value.copy(karaoke = key)) },
                label = { Text(label) }, enabled = !busy)
        }
    }
    Text("逐字模式按 KRC 原始词时间高亮。LRC 和缺少有效词时间的 KRC 只整句高亮。", style = MaterialTheme.typography.bodySmall)
    Text("悬浮配色", Modifier.padding(top = 8.dp))
    Text("背景透明。浅色画面上可加粗描边，让文字更清楚。", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        floatingPalettes.forEach { (key, colors) ->
            FilterChip(value.palette == key, { change(value.copy(palette = key)) },
                label = { Text(colors.label) }, enabled = !busy)
        }
    }
    FloatingInkEditor(fields, value.ink, busy, edit)
    Text("文字对齐")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        floatingAlignmentNames.forEach { (key, label) ->
            FilterChip(value.alignment == key, { change(value.copy(alignment = key)) },
                label = { Text(label) }, enabled = !busy)
        }
    }
    FloatingToggle("暂停时隐藏", value.hidePaused, !busy) { change(value.copy(hidePaused = it)) }
    FloatingToggle("查看应用内歌词时隐藏", value.hideInside, !busy) { change(value.copy(hideInside = it)) }
    Column(Modifier.selectableGroup()) {
        Text("第二行")
        for ((key, label) in floatingSecondNames) {
            val selected = value.second == key
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .selectable(selected, enabled = !busy, role = Role.RadioButton,
                    onClick = { change(value.copy(second = key)) }),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected, null, enabled = !busy)
                Text(label, Modifier.padding(start = 10.dp))
            }
        }
    }
    Text("翻译和音译跟随应用内开关。",
        style = MaterialTheme.typography.bodySmall)
}

/** Use the live notification thumbnail, even in the preview. Opening this dialog never
 * starts a player, asks for permission or resolves artwork independently.
 */
@Composable
private fun previewAccent(enabled: Boolean): Int? {
    if (!enabled) return null
    val context = LocalContext.current.applicationContext
    return remember(context) { context.notificationAccents() }.collectAsStateWithLifecycle(null).value
}

/** Preview options without enabling overlays or requesting special access. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FloatingOptionsButton() {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    SettingsLink("悬浮歌词显示设置") { open = true }
    if (!open) return
    var initial by rememberSaveable(stateSaver = floatingDraftSaver) { mutableStateOf<FloatingOptions?>(null) }
    var draft by rememberSaveable(stateSaver = floatingDraftSaver) { mutableStateOf<FloatingOptions?>(null) }
    var fields by rememberSaveable(stateSaver = FloatingInkFields.saver) { mutableStateOf(FloatingInkFields()) }
    var group by rememberSaveable(stateSaver = groupSaver) { mutableStateOf(FloatingGroup.TEXT) }
    var shadow by rememberSaveable { mutableStateOf("") }
    val valid = fields.valid && validFloatingColor(shadow)
    val preview = remember(fields, draft) { draft?.let(fields::preview) }
    val cover = previewAccent(preview?.effects?.needsCover == true)
    var defaults by remember { mutableStateOf(LyricSettings()) }
    var reload by remember { mutableIntStateOf(0) }
    var appliedReload by remember { mutableIntStateOf(0) }
    val revision by LyricSettingsRevision.collectAsStateWithLifecycle()
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var conflict by rememberSaveable { mutableStateOf(false) }
    var failure by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(reload, revision) {
        try {
            val style = context.floatingStyle()
            defaults = style.defaults
            // A general text setting can change while this window holds an unsaved palette.
            if (draft == null || initial == null || reload != appliedReload) {
                appliedReload = reload
                initial = style.options
                draft = style.options
                fields = FloatingInkFields(style.options)
                shadow = style.options.effects.shadowColor
                failure = ""
                conflict = false
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("FloatingLyrics", "read options: " + e.javaClass.simpleName)
            failure = "未能读取显示设置，请稍后重试"
        } finally { loading = false }
    }
    PaneAlertDialog(
        onDismissRequest = { if (!busy) open = false },
        title = { Text("悬浮歌词显示设置") },
        text = {
            BoxWithConstraints {
                val pin = maxHeight >= 290.dp && maxHeight.value.isFinite()
                val previewHeight = maxHeight * .4f
                val scroll = rememberScrollState()
                val motion = LocalWindowMotion.current && LocalWindowInfo.current.isWindowFocused
                var replay by remember(preview, defaults, group, motion) { mutableStateOf<FloatingReplay?>(null) }
                fun demonstrate(changeLine: Boolean) {
                    scope.launch {
                        if (!pin) scroll.scrollTo(0)
                        replay = FloatingReplay(changeLine, (replay?.count ?: 0) + 1)
                    }
                }
                LaunchedEffect(failure, conflict) {
                    if (failure.isNotEmpty() || conflict) scroll.scrollTo(0)
                }
                // A wrap-content dialog can cross the pin threshold twice in one measure
                // pass. Keep one AndroidView alive and move the scroll boundary instead.
                val viewport = Modifier.fillMaxWidth()
                Column(if (pin) viewport else viewport.verticalScroll(scroll)) {
                    if (preview != null) FloatingPreview(preview, defaults, replay, cover, motion,
                        if (pin) Modifier.heightIn(max = previewHeight) else Modifier)
                    Column(if (pin) viewport.verticalScroll(scroll) else viewport) {
                        if (conflict) Text("显示设置已在其他窗口或备份导入时更改。重新读取会舍弃当前草稿。",
                            color = MaterialTheme.colorScheme.error)
                        if (failure.isNotEmpty()) Text(failure, color = MaterialTheme.colorScheme.error)
                        val locked = busy || loading || conflict
                        if (preview != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FloatingGroup.entries.forEach { tab ->
                                FilterChip(group == tab, { group = tab }, enabled = !locked && valid,
                                    label = { Text(tab.label) })
                            }
                        }
                        if (preview != null && group == FloatingGroup.MOTION) {
                            // Two accessibility actions may arrive before the next recomposition.
                            FloatingMotionEditor(preview, locked, motion, preview = { demonstrate(true) }) { change ->
                                draft = draft?.let(change)
                            }
                        } else if (preview != null && group == FloatingGroup.EFFECTS) {
                            FloatingEffectsEditor(preview.effects, shadow, cover, locked, edit = { raw ->
                                shadow = raw
                                val color = raw.takeIf { it.isNotEmpty() && validFloatingColor(it) } ?: "#000000"
                                draft = draft?.let { it.copy(effects = it.effects.copy(shadowColor = color)) }
                            }) { change ->
                                draft = draft?.let { it.copy(effects = change(it.effects)) }
                            }
                        } else if (preview != null) FloatingFields(preview, fields, locked,
                            replay = if (motion && preview.highlightWords(defaults)) ({ demonstrate(false) }) else null,
                            edit = { fields = it }) { draft = it }
                    }
                }
            }
        },
        confirmButton = {
            if (conflict || draft == null) {
                TextButton({ loading = true; reload++ }, enabled = !busy && !loading) { Text("重新读取") }
                return@PaneAlertDialog
            }
            TextButton({
                if (busy || loading || !fields.valid || !validFloatingColor(shadow)) return@TextButton
                val options = fields.preview(draft ?: return@TextButton)
                val expected = initial ?: return@TextButton
                busy = true
                failure = ""
                scope.launch {
                    try {
                        when (context.saveFloatingOptions(options, expected)) {
                            null -> conflict = true
                            RestoreResult.SAVED -> open = false
                            RestoreResult.REVERTED -> failure = "保存失败，已保留原设置，请稍后重试"
                            RestoreResult.INCOMPLETE -> failure = "无法确认保存结果，请检查存储空间"
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.w("FloatingLyrics", "save options: " + e.javaClass.simpleName)
                        failure = "未能保存，请稍后重试"
                    } finally { busy = false }
                }
            }, enabled = !busy && !loading && valid) { Text("保存") }
        },
        dismissButton = { TextButton({ open = false }, enabled = !busy) { Text("取消") } }
    )
}
