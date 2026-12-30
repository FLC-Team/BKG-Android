package cn.flc.bk

import android.content.Context
import android.animation.ValueAnimator
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val BACKGROUND = "background.v1"
private const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
private const val MAX_IMAGE_PIXELS = 48_000_000L
private const val MAX_DECODED_SIDE = 1440
private const val MIN_PANEL_OPACITY = 60
private const val DEFAULT_IMAGE_OPACITY = 42
private val backgroundRevision = MutableStateFlow(0)

internal fun Palette.defaultImageAlpha() = wallpaperOpacity ?: (DEFAULT_IMAGE_OPACITY / 100.0)

internal fun Double.opacityLabel(): String = NumberFormat.getPercentInstance(Locale.SIMPLIFIED_CHINESE).apply {
    maximumFractionDigits = 2
}.format(this)

/** Kept outside the theme manifest and the portable preference format. No paths are accepted. */
internal data class BackgroundChoice(
    val document: String,
    val imageOpacity: Int = DEFAULT_IMAGE_OPACITY,
    val componentOpacity: Int = 100,
    val blur: Int = 0,
    val ownsGrant: Boolean = false,
    val manualOpacity: Boolean = false
) {
    init {
        require(document.length in 1..8192)
        val uri = URI.create(document)
        require(uri.scheme == "content" && !uri.rawAuthority.isNullOrBlank() && !uri.rawPath.isNullOrBlank())
        require(imageOpacity in 0..100 && componentOpacity in MIN_PANEL_OPACITY..100 && blur in 0..40)
    }

    /** A deliberate override of 42% differs from following today's default of 42%. */
    val overridesTheme get() = manualOpacity || imageOpacity != DEFAULT_IMAGE_OPACITY
    fun imageAlpha(colors: Palette) = if (overridesTheme) imageOpacity / 100.0 else colors.defaultImageAlpha()
    fun withOpacity(value: Int) = copy(imageOpacity = value, manualOpacity = true)
    fun followTheme() = copy(imageOpacity = DEFAULT_IMAGE_OPACITY, manualOpacity = false)

    fun encode(): String = JSONObject()
        .put("document", document)
        .put("imageOpacity", imageOpacity)
        .put("componentOpacity", componentOpacity)
        .put("blur", blur)
        .put("ownsGrant", ownsGrant)
        .put("manualOpacity", manualOpacity)
        .toString()

    companion object {
        fun decode(raw: String): BackgroundChoice {
            val json = JSONObject(raw)
            return BackgroundChoice(
                json.getString("document"), json.getInt("imageOpacity"),
                json.getInt("componentOpacity"), json.getInt("blur"), json.getBoolean("ownsGrant"),
                // Old versions did not record whether 42% was selected explicitly. Keep it.
                manualOpacity = !json.has("manualOpacity") || json.getBoolean("manualOpacity")
            )
        }
    }
}

internal data class BackgroundPreview(val choice: BackgroundChoice, val image: ImageBitmap)

/** Bound even a provider that reports no length. The decoder sees the exact bytes checked below. */
internal fun InputStream.readImageBytes(limit: Int = MAX_IMAGE_BYTES): ByteArray {
    val output = ByteArrayOutputStream()
    val block = ByteArray(16 * 1024)
    while (true) {
        val size = read(block)
        if (size < 0) break
        require(size > 0 && size <= limit - output.size())
        output.write(block, 0, size)
    }
    require(output.size() > 0)
    return output.toByteArray()
}

internal fun checkImageBounds(width: Int, height: Int) {
    require(width in 1..16384 && height in 1..16384 && width.toLong() * height <= MAX_IMAGE_PIXELS)
}

/** Decode a static frame on a worker. Byte data never enters a network or persistent image cache. */
internal suspend fun Context.decodeBackground(uri: Uri): ImageBitmap {
    require(uri.scheme == "content")
    val data = contentResolver.openAssetFileDescriptor(uri, "r")?.use { file ->
        require(file.length <= MAX_IMAGE_BYTES)
        file.createInputStream().use { it.readImageBytes() }
    } ?: error("Missing image")
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
    checkImageBounds(bounds.outWidth, bounds.outHeight)
    val request = ImageRequest.Builder(this).data(data).size(MAX_DECODED_SIDE)
        .scale(Scale.FIT).allowHardware(false)
        .memoryCachePolicy(CachePolicy.DISABLED)
        .diskCachePolicy(CachePolicy.DISABLED)
        .networkCachePolicy(CachePolicy.DISABLED)
        .build()
    val result = imageLoader.execute(request)
    check(result is SuccessResult)
    return result.drawable.toBitmap().asImageBitmap()
}

internal fun Context.hasReadGrant(uri: Uri) =
    contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }

internal fun Context.releaseBackground(uri: Uri) {
    try {
        contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (e: RuntimeException) {
        // The permission can have already been revoked in system settings.
        Log.w("Background", "release failed: " + e.javaClass.simpleName)
    }
}

/** Only the permission owner changes. The rendering choice and any open editor remain valid. */
internal fun SharedPreferences.adoptMainGrant(previous: BackgroundChoice?): Boolean {
    if (previous == null) return false
    return commitOrRevert(previous, previous.copy(ownsGrant = true)) { value ->
        commitChecked { putString(BACKGROUND, value.encode()) }
    } == RestoreResult.SAVED
}

/** Both screens can refer to the same document. Keep its grant until the last reference is gone. */
internal fun Context.saveBackground(
    previous: BackgroundChoice?,
    proposed: BackgroundChoice?,
    resetTheme: AppearanceChoice?,
    access: ImageAccess = AndroidImageAccess(this)
): BackgroundChoice? {
    val prefs = getSharedPreferences("preferences", Context.MODE_PRIVATE)
    val current = savedBackground(prefs)
    check(current?.copy(ownsGrant = false) == previous?.copy(ownsGrant = false)) { "背景已变更，请重新选择" }
    val player = getSharedPreferences("lyrics", Context.MODE_PRIVATE)
    val oldTheme = if (resetTheme != null) prefs.getString(APPEARANCE, null) else null
    val oldImage = prefs.getString(BACKGROUND, null)
    var next: BackgroundChoice? = null
    val result = updateBackgroundGrant(current.grant(), player.pictureGrant(), proposed?.document, true, access,
        transfer = { player.adoptPlayerGrant() }) { own ->
        next = proposed?.copy(ownsGrant = own)
        val applied = prefs.commitChecked {
            putString(BACKGROUND, next?.encode())
            if (resetTheme != null) putString(APPEARANCE, resetTheme.takeUnless { it == AppearanceChoice() }?.encode())
        }
        if (applied) RestoreResult.SAVED
        else if (prefs.commitChecked {
            putString(BACKGROUND, oldImage)
            if (resetTheme != null) putString(APPEARANCE, oldTheme)
        }) RestoreResult.REVERTED else RestoreResult.INCOMPLETE
    }
    check(result == RestoreResult.SAVED) { "保存背景失败" }
    return next
}

internal fun savedBackground(prefs: SharedPreferences = Catalog.prefs): BackgroundChoice? = try {
    prefs.getString(BACKGROUND, null)?.let { BackgroundChoice.decode(it) }
} catch (e: Exception) {
    Log.w("Background", "invalid preference: " + e.javaClass.simpleName)
    null
}

/** Own exactly one decoded image per activity. Recheck file access on resume without decoding it again. */
internal class BackgroundState(initial: BackgroundChoice?) {
    internal val playerImages = PlayerImages()
    var selected by mutableStateOf(initial)
        private set
    var image by mutableStateOf<ImageBitmap?>(null)
        private set
    var unavailable by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
    val panelAlpha: Float get() = if (image == null) 1f else (selected?.componentOpacity ?: 100) / 100f

    suspend fun refresh(context: Context) {
        val initial = selected
        val latest = withContext(Dispatchers.IO) { pictureLock.withLock { savedBackground() } }
        if (initial !== selected) return
        if (latest != selected) {
            selected = latest
            image = null
            unavailable = false
        }
        val saved = selected ?: return
        val cached = image
        val picture = try {
            withContext(Dispatchers.IO) {
                val uri = Uri.parse(saved.document)
                check(context.hasReadGrant(uri))
                if (cached == null) context.decodeBackground(uri) else {
                    checkNotNull(context.contentResolver.openAssetFileDescriptor(uri, "r")).close()
                    cached
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Background", "restore failed: " + e.javaClass.simpleName)
            null
        }
        if (selected !== saved || image !== cached) return
        image = picture
        unavailable = picture == null
    }

    /** Commit the URI and its effects together. A failed import keeps the prior image and the draft. */
    suspend fun apply(context: Context, preview: BackgroundPreview?, resetTheme: AppearanceChoice? = null) {
        val previous = selected
        if (preview != null) AndroidImageAccess(context).probe(preview.choice.document)
        withContext(NonCancellable) {
            val saved = withContext(Dispatchers.IO) {
                pictureLock.withLock { context.saveBackground(previous, preview?.choice, resetTheme) }
            }
            selected = saved
            image = preview?.image
            unavailable = false
            backgroundRevision.update { it + 1 }
        }
    }
}

internal val LocalAppBackground = staticCompositionLocalOf<BackgroundState> { error("BKTheme required") }

/** A desktop transition controls only the image and preview. Never animate player timing or touch targets. */
@Composable
internal fun Modifier.themeFade(palette: Palette, image: ImageBitmap? = null): Modifier {
    val duration = palette.style.transitionMs ?: return this
    if (duration == 0 || !LocalWindowMotion.current || !ValueAnimator.areAnimatorsEnabled()) return this
    val alpha = remember(palette, image) { Animatable(0f) }
    LaunchedEffect(alpha) { alpha.animateTo(1f, tween(duration)) }
    return graphicsLayer { this.alpha = alpha.value }
}

@Composable
internal fun rememberAppBackground(initial: BackgroundChoice?): BackgroundState {
    val context = LocalContext.current.applicationContext
    val state = remember { BackgroundState(initial) }
    val scope = rememberCoroutineScope()
    val revision by backgroundRevision.collectAsStateWithLifecycle()
    LifecycleResumeEffect(state, revision) {
        val job = scope.launch { state.refresh(context) }
        onPauseOrDispose { job.cancel() }
    }
    return state
}

/** The image and the contrast veil are below all interactive content, including system bar insets. */
@Composable
fun AppBackground() {
    val state = LocalAppBackground.current
    val choice = state.selected ?: return
    val image = state.image ?: return
    val colors = LocalPalette.current
    Box(Modifier.fillMaxSize().themeFade(colors, image)) {
        BackgroundImage(choice, image, colors, LocalCoverTinted.current)
    }
}

@Composable
internal fun BackgroundImage(choice: BackgroundChoice, image: ImageBitmap, colors: Palette, coverTinted: Boolean) {
    val opacity = choice.imageAlpha(colors).toFloat()
    if (opacity == 0f) return
    val effect = if (Build.VERSION.SDK_INT >= 31 && choice.blur > 0) Modifier.blur(choice.blur.dp) else Modifier
    Image(
        bitmap = image, contentDescription = null, modifier = Modifier.fillMaxSize().then(effect),
        contentScale = ContentScale.Crop, alpha = opacity
    )
    val veil = if (coverTinted || colors.wallpaperOpacity != null) 1f - MAX_WALLPAPER_SHARE else .68f
    Box(Modifier.fillMaxSize().background(colors["background"].copy(alpha = veil)))
}

@Composable
private fun BackgroundSlider(title: String, value: Float, range: IntRange, label: String, enabled: Boolean, update: (Int) -> Unit) {
    Text("$title  $label", style = MaterialTheme.typography.labelLarge)
    Slider(
        value = value, onValueChange = { update(it.roundToInt()) }, enabled = enabled,
        modifier = Modifier.semantics { contentDescription = title },
        valueRange = range.first.toFloat()..range.last.toFloat()
    )
}

@Composable
internal fun BackgroundSample(
    choice: BackgroundChoice, image: ImageBitmap, colors: Palette,
    coverTinted: Boolean = false
) {
    val style = colors.style
    val typography = remember(style) { style.typography() }
    val shapes = remember(style) { style.shapes() }
    Box(Modifier.fillMaxWidth().heightIn(min = 144.dp).themeFade(colors, image)
        .clip(shapes.large).background(colors["background"])) {
        Box(Modifier.matchParentSize()) { BackgroundImage(choice, image, colors, coverTinted) }
        Column(Modifier.padding(style.space("md", 14)), verticalArrangement = Arrangement.spacedBy(style.space("sm", 12))) {
            Text("发现音乐", style = typography.titleLarge, color = colors["text"])
            Text(
                "每日推荐", color = colors["text"], style = typography.bodyLarge,
                modifier = Modifier.background(
                    colors["background-light"].copy(alpha = choice.componentOpacity / 100f), shapes.medium
                ).padding(style.space("md", 16), style.space("sm", 10))
            )
        }
    }
}

/** The image can follow a changing theme without resetting blur, panel opacity or its grant. */
@Composable
internal fun BackgroundEffects(draft: BackgroundChoice, busy: Boolean, update: (BackgroundChoice) -> Unit) {
    val colors = LocalPalette.current
    val opacity = draft.imageAlpha(colors)
    BackgroundSlider("图片不透明度", (opacity * 100).toFloat(), 0..100, opacity.opacityLabel(), !busy) {
        update(draft.withOpacity(it))
    }
    if (draft.overridesTheme) {
        TextButton({ update(draft.followTheme()) }, enabled = !busy) {
            Text("跟随主题默认 · ${colors.defaultImageAlpha().opacityLabel()}")
        }
    } else Text("当前跟随主题默认值。拖动后将保留手动值。", style = MaterialTheme.typography.bodySmall)
    BackgroundSlider("组件底板不透明度", draft.componentOpacity.toFloat(), MIN_PANEL_OPACITY..100,
        "${draft.componentOpacity}%", !busy) { update(draft.copy(componentOpacity = it)) }
    if (Build.VERSION.SDK_INT >= 31) {
        BackgroundSlider("背景模糊", draft.blur.toFloat(), 0..40, "${draft.blur} dp", !busy) {
            update(draft.copy(blur = it))
        }
    }
    TextButton({ update(draft.followTheme().copy(componentOpacity = 100, blur = 0)) }, enabled = !busy) {
        Text("重置效果")
    }
}

@Composable
private fun PreviewBackground(
    source: BackgroundPreview,
    message: String?,
    busy: Boolean,
    close: () -> Unit,
    save: (BackgroundPreview) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var draft by remember(source) { mutableStateOf(source.choice) }
    PaneAlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("背景预览") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                BackgroundSample(draft, source.image, LocalPalette.current, LocalCoverTinted.current)
                Text("图片上会保留一层主题色，方便阅读。", Modifier.padding(vertical = 10.dp),
                    style = MaterialTheme.typography.bodySmall)
                BackgroundEffects(draft, busy) { draft = it }
                message?.let { Text(it, color = colors.error) }
            }
        },
        confirmButton = { TextButton({ save(source.copy(choice = draft)) }, enabled = !busy) { Text("应用背景") } },
        dismissButton = { TextButton(close, enabled = !busy) { Text("取消") } }
    )
}

/** Preview uses the picker's temporary read permission. A dismissed preview never changes preferences. */
@Composable
internal fun BackgroundSettings(enabled: Boolean, onChange: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val state = LocalAppBackground.current
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<BackgroundPreview?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val selected = state.selected
    val image = state.image
    val ready = enabled && !state.busy

    fun runTask(failure: String, block: suspend () -> Unit) {
        if (state.busy) return
        state.busy = true
        notice = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Background", "image operation failed: " + e.javaClass.simpleName)
                notice = failure
            } finally {
                state.busy = false
            }
        }
    }
    fun save(value: BackgroundPreview?) = runTask("未能保存，请检查文件权限和剩余空间。") {
        state.apply(context, value)
        preview = null
        onChange()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runTask("无法读取图片，请选择有访问权限、12 MB 以内且不超过 4800 万像素的图片。") {
            val choice = selected?.copy(document = uri.toString(), ownsGrant = false)
                ?: BackgroundChoice(uri.toString())
            val decoded = withContext(Dispatchers.IO) { context.decodeBackground(uri) }
            preview = BackgroundPreview(choice, decoded)
        }
    }
    Text("自选背景", style = MaterialTheme.typography.titleMedium)
    Text("仅引用本机图片，不随主题或备份导出。", style = MaterialTheme.typography.bodySmall)
    if (selected != null) Text("调节效果仅影响主界面。播放页选择跟随主界面时会同步换图，独立图片保持不变。原文件不变。",
        style = MaterialTheme.typography.bodySmall)
    if (state.unavailable) {
        Text("图片已移动或授权失效，已显示默认背景。请重新选择或移除。", color = MaterialTheme.colorScheme.error)
    }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        TextButton({
            try {
                picker.launch(arrayOf("image/*"))
            } catch (e: RuntimeException) {
                Log.w("Background", "picker failed: " + e.javaClass.simpleName)
                notice = "无法打开系统文件选择器"
            }
        }, enabled = ready) {
            Text(if (selected == null) "选择图片" else "更换图片")
        }
        if (selected != null) {
            if (image != null) TextButton({
                notice = null
                preview = BackgroundPreview(selected, image)
            }, enabled = ready) { Text("调节效果") }
            TextButton({ save(null) }, enabled = ready) { Text("移除背景") }
        }
    }
    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    val draft = preview
    if (draft != null && draft.choice === selected && draft.image !== image) {
        // An existing-image preview must not keep showing a revoked document on resume.
        // A newly picked image has its own temporary permission and a distinct draft.
        LaunchedEffect(draft) { if (preview === draft) preview = null }
    } else if (draft != null) {
        PreviewBackground(draft, notice, state.busy, { preview = null; notice = null }, ::save)
    } else notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}
