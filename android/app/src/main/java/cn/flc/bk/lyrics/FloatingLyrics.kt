package cn.flc.bk.lyrics

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.flc.bk.Catalog
import cn.flc.bk.SettingsDivider
import cn.flc.bk.SettingsLink
import cn.flc.bk.SettingsToggle
import cn.flc.bk.notificationAccents
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackDisplay
import cn.flc.bk.player.Track
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private data class FloatingState(
    val enabled: Boolean = false,
    val reset: Int = 0,
    val message: String? = null
)

// Permission alone never enables overlay drawing. Only an explicit choice in this process can do that.
private val floating = MutableStateFlow(FloatingState())
private var access: FloatingAccess? = null

private fun disableFloating(message: String? = null) {
    access?.close()
    access = null
    floating.value = FloatingState(message = message)
}

private fun permissionLost() = disableFloating("未取得悬浮窗权限，仍可使用应用内歌词")

private fun enableIfAllowed(context: Context) {
    if (!context.overlayAllowed()) return permissionLost()
    if (floating.value.enabled) return
    val app = context.applicationContext
    val watcher = FloatingAccess(app::overlayAllowed, ::permissionLost)
    access = watcher
    if (watcher.start(app::observeOverlayAccess)) floating.value = FloatingState(enabled = true)
    else disableFloating("无法确认悬浮窗权限，请使用应用内歌词")
}

/** Request the Android special access only after the user explicitly asks to show lyrics. */
@Composable
fun FloatingLyricsSettings() {
    val context = LocalContext.current
    val state by floating.collectAsState()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        enableIfAllowed(context)
    }
    LifecycleResumeEffect(Unit) {
        if (floating.value.enabled && !context.overlayAllowed()) permissionLost()
        onPauseOrDispose { }
    }
    val hint = if (state.enabled) "拖动文字移动，轻点长句翻页。无歌词时隐藏，退出应用后关闭。"
        else "在其他应用上方显示，需悬浮窗权限"
    SettingsToggle("悬浮歌词", state.enabled, detail = state.message ?: hint) { next ->
        if (next == floating.value.enabled) return@SettingsToggle
        when {
            !next -> disableFloating()
            context.overlayAllowed() -> enableIfAllowed(context)
            else -> try {
                permission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName)))
            } catch (e: RuntimeException) {
                Log.w("FloatingLyrics", "permission screen unavailable: " + e.javaClass.simpleName)
                disableFloating("无法打开悬浮窗授权页，可继续使用应用内歌词")
            }
        }
    }
    SettingsDivider()
    FloatingOptionsButton()
    if (state.enabled) {
        SettingsDivider()
        SettingsLink("找回悬浮歌词", value = "重置位置") {
            if (floating.value === state) floating.value = state.copy(reset = state.reset + 1)
        }
    }
}

private fun Context.overlayContext(): Context {
    if (Build.VERSION.SDK_INT < 30) return this
    val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        ?: error("Display unavailable")
    return createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
}

/** Main-thread owner of one window. A document provider can ignore cancellation during read().
 * Detach immediately and never join that read before starting the next confirmed selection.
 */
internal class FloatingLyricSession(
    private val scope: CoroutineScope,
    private val detach: () -> Unit
) : AutoCloseable {
    private var loading: Job? = null

    fun replace(render: suspend (current: () -> Boolean) -> Unit) {
        close()
        val next = scope.launch(start = CoroutineStart.LAZY) { render { isActive } }
        loading = next
        next.start()
    }

    override fun close() {
        val previous = loading
        loading = null
        detach()
        previous?.cancel()
    }
}

/** One view per live playback service. No secondary audio, independent clock or background polling. */
internal class FloatingLyrics(private val context: Context, scope: CoroutineScope) : AutoCloseable {
    private var manager: WindowManager? = null
    private var view: FloatingBar? = null
    private var displacement = 0
    private var y: Int? = null
    private var reset = 0
    private var touching = false
    private var lineRevision = 0L
    private val session = FloatingLyricSession(scope, ::removeWindow)
    private val appearance = MutableStateFlow<FloatingStyle?>(null)
    private val observer: Job
    private val recenter: Job
    private val reflow = View.OnLayoutChangeListener { bar, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
            bar.post { if (view === bar) move() }
        }
    }

    init {
        observer = scope.launch {
            val screen = context.overlayScreen().catch { error ->
                Log.w("FloatingLyrics", "display state unavailable: " + error.javaClass.simpleName)
                disableFloating("无法确认屏幕状态，已暂停悬浮歌词")
            }
            val styles = LyricSettingsRevision.map { context.floatingStyle() }.distinctUntilChanged().catch {
                Log.w("FloatingLyrics", "options unavailable: " + it.javaClass.simpleName)
                disableFloating("未能读取悬浮设置，请重新开启")
            }.onEach { appearance.value = it }
            val selections = combine(Playback.state, Catalog.lyricRevision, styles, fullLyrics.visible) {
                state, revision, style, inside ->
                state.eligibleFloatingTrack(style.options, inside)?.let { it to revision }
            }
            session.observeSelections(floating.map { it.enabled }, screen, selections, ::observePlayback)
        }
        recenter = scope.launch {
            floating.collect { state ->
                if (reset != state.reset) {
                    reset = state.reset
                    displacement = 0
                    y = null
                    move()
                }
            }
        }
    }

    /** Read only while the selected track, owner, screen and permission are current.
     * A gap keeps its timeline but has no window. The first real line attaches the view.
     */
    private suspend fun observePlayback(track: Track, revision: Int, active: () -> Boolean) {
        val owner = Catalog.active.value ?: return
        fun current(): Boolean {
            val choice = appearance.value?.options ?: return false
            return active() && floating.value.enabled && owner.isCurrentSession() &&
                Catalog.lyricRevision.value == revision &&
                Playback.state.value.eligibleFloatingTrack(choice, fullLyrics.visible.value) == track
        }
        if (!current()) return
        lateinit var bar: FloatingBar
        if (!guarded {
            bar = FloatingBar(context.overlayContext()) { if (current() && view === bar) move() }
        }) return
        val target = bar.line
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        // When there is no window, keep watching the timeline for the next real line.
        // An attached window hidden by Android, however, must suspend its position lease.
        val ready = MutableStateFlow(true)
        fun hide() {
            if (view === bar) removeWindow()
            target.clearLine()
            ready.value = true
        }
        coroutineScope {
            launch {
                target.displayed.collect { displayed ->
                    if (view === bar) {
                        if (!displayed) {
                            touching = false
                            target.stopTransition()
                        }
                        ready.value = displayed
                    }
                }
            }
            launch {
                combine(appearance.filterNotNull(), target.displayed) { style, visible ->
                    visible && style.options.effects.needsCover
                }.distinctUntilChanged().collectLatest { enabled ->
                    if (!current()) return@collectLatest
                    if (!enabled) target.setCoverAccent(null)
                    else context.notificationAccents().collect { rgb ->
                        if (current()) target.setCoverAccent(rgb)
                    }
                }
            }
            try {
                observeLyrics(context, track, revision) refresh@{ loaded, _ ->
                    if (!current()) return@refresh
                    if (loaded == null || loaded.timeline.rows.size == 0) {
                        hide()
                        return@refresh
                    }
                    val options = context.floatingStyle().options
                    if (!current() || loaded.settingsRevision != LyricSettingsRevision.value) return@refresh
                    val style = loaded.settings.copy(highlightWords = options.highlightWords(loaded.settings))
                    var shown: Int? = null
                    loaded.copy(settings = style).followFloating(ready, Playback.state,
                        current = { current() && loaded.settingsRevision == LyricSettingsRevision.value },
                        observe = PlaybackDisplay::observe, options = options,
                        motion = { ValueAnimator.areAnimatorsEnabled() && accessibility?.isTouchExplorationEnabled != true },
                        transitionReady = { view === bar && target.displayed.value && !touching },
                        stopTransition = target::stopTransition,
                        fillOverlaps = target::fillOverlaps,
                        fill = target::fill) { frame, transition ->
                        if (shown != frame.index) {
                            shown = frame.index
                            val line = loaded.timeline.lines.getOrNull(frame.index)
                            if (line == null || line.text.isBlank()) {
                                hide()
                                return@followFloating
                            }
                            if (!context.overlayAllowed()) {
                                permissionLost()
                                return@followFloating
                            }
                            val next = if (options.second == "next" || options.second == "auto")
                                loaded.timeline.nextFloatingText(frame.index) else null
                            val alignment = bar.horizontal
                            lineRevision++
                            target.showLine(line, style, options, next, transition = transition)
                            if (view !== bar) {
                                if (!show(bar)) return@followFloating
                                ready.value = target.displayed.value
                            } else if (alignment != bar.horizontal) move()
                        }
                        target.follow(frame.anchor)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current()) {
                    hide()
                    Log.w("FloatingLyrics", "lyrics unavailable: " + e.javaClass.simpleName)
                }
            }
        }
    }

    /** Do not propagate a vendor window-manager failure into the audio service. */
    private fun guarded(operation: () -> Unit): Boolean = try {
        if (context.overlayAllowed()) {
            operation()
            true
        } else {
            permissionLost()
            false
        }
    } catch (e: RuntimeException) {
        Log.w("FloatingLyrics", "window unavailable: " + e.javaClass.simpleName)
        disableFloating("此设备无法显示悬浮窗，可继续使用应用内歌词")
        false
    }

    /** Only a populated, current lyric can accept a touch. Blank intervals never own a window. */
    private fun show(bar: FloatingBar): Boolean = guarded {
        check(view == null && bar.line.text.isNotBlank())
        val display = bar.context
        val wm = display.getSystemService(WindowManager::class.java) ?: error("Window service unavailable")
        bar.line.setOnTouchListener(Drag(ViewConfiguration.get(display).scaledTouchSlop))
        // Overlays do not inherit the activity's accelerated window. RenderNode blur
        // is available from Android 12, with the same transparent, non-focusable surface.
        val hardware = if (Build.VERSION.SDK_INT >= 31) WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED else 0
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or hardware,
            PixelFormat.TRANSLUCENT
        )
        place(bar, params)
        wm.addView(bar, params)
        manager = wm
        view = bar
        bar.addOnLayoutChangeListener(reflow)
    }

    private fun place(bar: FloatingBar, params: WindowManager.LayoutParams) {
        val metrics = bar.resources.displayMetrics
        params.gravity = Gravity.TOP or bar.horizontal
        params.x = floatingX(bar.horizontal, metrics.widthPixels, bar.width,
            (12 * metrics.density).roundToInt(), displacement)
        params.y = (y ?: (metrics.heightPixels / 4)).coerceIn(0, (metrics.heightPixels - bar.height).coerceAtLeast(0))
    }

    private fun move() {
        val bar = view ?: return
        guarded {
            val params = bar.layoutParams as WindowManager.LayoutParams
            val x = params.x
            val top = params.y
            val gravity = params.gravity
            place(bar, params)
            if (x != params.x || top != params.y || gravity != params.gravity) {
                manager?.updateViewLayout(bar, params)
            }
        }
    }

    private inner class Drag(private val slop: Int) : View.OnTouchListener {
        private var startX = 0f
        private var startY = 0f
        private var downX = 0f
        private var downY = 0f
        private var moving = false
        private var pressedLine = -1L
        override fun onTouch(target: View, event: MotionEvent): Boolean {
            val bar = view ?: return false
            if (target !== bar.line || !floating.value.enabled) return false
            val params = bar.layoutParams as? WindowManager.LayoutParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touching = true
                    pressedLine = lineRevision
                    bar.line.stopTransition()
                    moving = false
                    downX = event.rawX
                    downY = event.rawY
                    val inset = (12 * bar.resources.displayMetrics.density).roundToInt()
                    val delta = when (bar.horizontal) {
                        Gravity.LEFT -> params.x - inset
                        Gravity.RIGHT -> inset - params.x
                        else -> params.x
                    }
                    startX = event.rawX - delta
                    startY = event.rawY - params.y
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!moving && kotlin.math.abs(event.rawX - downX) <= slop &&
                        kotlin.math.abs(event.rawY - downY) <= slop) return true
                    moving = true
                    displacement = (event.rawX - startX).roundToInt()
                    y = (event.rawY - startY).roundToInt()
                    move()
                }
                MotionEvent.ACTION_POINTER_DOWN -> pressedLine = -1L
                MotionEvent.ACTION_CANCEL -> touching = false
                MotionEvent.ACTION_UP -> {
                    val tap = touching && !moving && pressedLine == lineRevision
                    touching = false
                    if (tap) target.performClick()
                }
            }
            return true
        }
    }

    override fun close() {
        observer.cancel()
        recenter.cancel()
        session.close()
    }

    private fun removeWindow() {
        val bar = view ?: return
        // A deliberate detach must not be mistaken for Android hiding an attached window.
        view = null
        touching = false
        try {
            bar.line.stopTransition()
            bar.removeOnLayoutChangeListener(reflow)
            bar.line.setOnTouchListener(null)
            manager?.removeViewImmediate(bar)
        } catch (e: RuntimeException) {
            Log.w("FloatingLyrics", "window already detached: " + e.javaClass.simpleName)
        } finally {
            manager = null
        }
    }
}
