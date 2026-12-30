package cn.flc.bk.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import cn.flc.bk.Catalog
import cn.flc.bk.MainActivity
import cn.flc.bk.R
import cn.flc.bk.coverKey
import cn.flc.bk.localCoverRevision
import cn.flc.bk.publicMediaLabel
import cn.flc.bk.lyrics.FloatingLyrics
import cn.flc.bk.player.Playback
import cn.flc.bk.player.Track
import cn.flc.bk.widgetCover
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val PREVIOUS = "cn.flc.bk.widget.PREVIOUS"
private const val NEXT = "cn.flc.bk.widget.NEXT"
private const val TOGGLE = "cn.flc.bk.widget.TOGGLE"

private fun appIntent(context: Context) = Intent(context, MainActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

/** A process death can leave the launcher holding a previous account's RemoteViews.
 * Reconcile on cold start and login changes even when no playback service is needed.
 */
internal fun refreshIdleWidget(context: Context) {
    if (PlaybackSurfaces.active == null) renderWidget(context, null, false, null)
}

/** Only explicit, immutable intents reach this private receiver. Never revive an unknown queue. */
class PlaybackWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val active = PlaybackSurfaces.active
        if (active == null) renderWidget(context, null, false, null)
        else active.updateWidget()
    }

    override fun onAppWidgetOptionsChanged(
        context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle
    ) {
        // Android 12+ already has all three alternatives in the launcher process.
        if (Build.VERSION.SDK_INT >= 31) return
        val active = PlaybackSurfaces.active
        if (active == null) {
            renderWidget(context, null, false, null, ids = intArrayOf(id), resized = newOptions)
        } else active.widget.resize(id) { state, image, key ->
            renderWidget(context, state?.track, state?.playing == true, image, key, intArrayOf(id),
                interrupted = state?.interrupted == true, resized = newOptions)
        }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        PlaybackSurfaces.active?.widget?.deleted(ids)
    }

    override fun onDisabled(context: Context) {
        PlaybackSurfaces.active?.widget?.clear()
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            PREVIOUS, NEXT, TOGGLE -> {
                val active = PlaybackSurfaces.active
                val ids = widgetIds(context)
                if (ids.isEmpty()) {
                    active?.widget?.clear()
                    return
                }
                val state = Playback.state.value
                if (active == null || !state.sessionActive || state.current == null) {
                    active?.widget?.clear()
                    renderWidget(context, null, false, null, ids = ids)
                    context.startActivity(appIntent(context))
                } else if (!active.widget.accepts(intent.data?.schemeSpecificPart)) {
                    active.updateWidget()
                } else when (intent.action) {
                    PREVIOUS -> Playback.previous()
                    NEXT -> Playback.next()
                    TOGGLE -> Playback.toggle()
                }
            }
            else -> super.onReceive(context, intent)
        }
    }
}

private fun widgetIds(context: Context): IntArray = try {
    AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, PlaybackWidget::class.java))
} catch (e: RuntimeException) {
    Log.w("PlaybackWidget", "launcher check failed: " + e.javaClass.simpleName)
    intArrayOf()
}

/** RemoteViews must never contain an access URL, a content URI, or the playback queue. */
private fun renderWidget(
    context: Context, track: Track?, playing: Boolean, cover: Bitmap?, viewId: String? = null,
    ids: IntArray = widgetIds(context), interrupted: Boolean = false, resized: Bundle? = null
): Boolean = try {
    if (ids.isEmpty()) false else {
        val manager = AppWidgetManager.getInstance(context)
        val views = WidgetViews(context, track, playing, cover, viewId, interrupted)
        if (Build.VERSION.SDK_INT >= 31) {
            manager.updateAppWidget(ids, RemoteViews(WidgetSize.entries.associate {
                SizeF(it.width.toFloat(), it.height.toFloat()) to views.build(it)
            }))
            true
        } else {
            val groups = ids.groupBy { id ->
                try {
                    (resized ?: manager.getAppWidgetOptions(id)).widgetSizes()
                } catch (e: RuntimeException) {
                    Log.w("PlaybackWidget", "size unavailable: " + e.javaClass.simpleName)
                    widgetOrientations()
                }
            }
            var sent = false
            for ((sizes, copies) in groups) {
                try {
                    manager.updateAppWidget(copies.toIntArray(), views.legacy(sizes))
                    sent = true
                } catch (e: RuntimeException) {
                    Log.w("PlaybackWidget", "legacy update failed: " + e.javaClass.simpleName)
                }
            }
            sent
        }
    }
} catch (e: RuntimeException) {
    // A removed launcher or a failed RemoteViews update must not stop playback.
    Log.w("PlaybackWidget", "update failed: " + e.javaClass.simpleName)
    false
}

internal fun Bundle.widgetSizes() = widgetOrientations(
    getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH), getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH),
    getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT), getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
)

/** One immutable set of actions per update, shared across sizes and orientations. */
internal class WidgetViews(
    private val context: Context, track: Track?, private val playing: Boolean,
    private val cover: Bitmap?, private val viewId: String?, private val interrupted: Boolean = false
) {
    private val open = PendingIntent.getActivity(context, 1, appIntent(context), PendingIntent.FLAG_IMMUTABLE)
    private val active = viewId != null && track != null
    private val song = track?.takeIf { active }
    private val previous = control(PREVIOUS)
    private val toggle = control(TOGGLE)
    private val next = control(NEXT)

    private fun control(action: String): PendingIntent {
        if (!active) return open
        val intent = Intent(context, PlaybackWidget::class.java).setAction(action)
            .setData(Uri.fromParts("bk-widget", checkNotNull(viewId), null))
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    fun legacy(sizes: WidgetOrientations): RemoteViews {
        val portrait = build(sizes.portrait)
        return if (sizes.portrait == sizes.landscape) portrait
        else RemoteViews(build(sizes.landscape), portrait)
    }

    private fun layout(size: WidgetSize) = when (size) {
        WidgetSize.NARROW -> R.layout.playback_widget_narrow
        WidgetSize.COMPACT -> R.layout.playback_widget
        WidgetSize.LARGE -> R.layout.playback_widget_large
    }

    /** The idle widget is one open-app action. Retain all active buttons at large font sizes. */
    fun build(size: WidgetSize) = RemoteViews(context.packageName, layout(size)).apply {
        setViewVisibility(R.id.widget_controls, if (active) View.VISIBLE else View.GONE)
        val showArtist = !active || context.resources.configuration.fontScale <= if (size == WidgetSize.LARGE) 1.5f else 1.2f
        setViewVisibility(R.id.widget_artist, if (showArtist) View.VISIBLE else View.GONE)
        setTextViewText(R.id.widget_title, song?.title?.publicMediaLabel() ?: context.getString(R.string.widget_name))
        val fallback = when {
            song == null -> R.string.widget_open
            song.uri != null -> R.string.widget_local
            else -> R.string.widget_artist_unknown
        }
        val resuming = active && playing && interrupted
        setTextViewText(R.id.widget_artist, if (resuming) context.getString(R.string.widget_interrupted)
            else song?.artist?.publicMediaLabel() ?: context.getString(fallback))
        if (cover == null || !active) setImageViewResource(R.id.widget_art, if (active) R.drawable.widget_disc else R.drawable.logo)
        else setImageViewBitmap(R.id.widget_art, cover)
        setImageViewResource(
            R.id.widget_toggle,
            if (playing) R.drawable.bk_pause else R.drawable.bk_play
        )
        setContentDescription(
            R.id.widget_toggle,
            context.getString(when {
                resuming -> R.string.widget_cancel_resume
                playing -> R.string.widget_pause
                else -> R.string.widget_play
            })
        )
        setOnClickPendingIntent(R.id.widget_open, open)
        setOnClickPendingIntent(R.id.widget_previous, previous)
        setOnClickPendingIntent(R.id.widget_toggle, toggle)
        setOnClickPendingIntent(R.id.widget_next, next)
    }
}

/** The playback service owns both surfaces. Position ticks must never update the launcher. */
class PlaybackSurfaces(private val context: Context) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val overlay = FloatingLyrics(context, scope)
    internal val widget = WidgetDisplay<Bitmap>(
        scope, installed = { widgetIds(context) }, current = ::widgetContent,
        render = { ids, state, image, id ->
            renderWidget(context, state?.track, state?.playing == true, image, id, ids,
                interrupted = state?.interrupted == true)
        },
        read = { track ->
            try {
                widgetCover(context, track)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("PlaybackWidget", "thumbnail failed: " + e.javaClass.simpleName)
                null
            }
        }
    )

    companion object {
        private var owner = java.lang.ref.WeakReference<PlaybackSurfaces>(null)
        internal val active get() = owner.get()
    }

    init {
        owner = java.lang.ref.WeakReference(this)
        scope.launch {
            Playback.state.map { state ->
                Triple(state.current?.takeIf { state.sessionActive }, state.playWhenReady, state.interrupted)
            }.distinctUntilChanged()
                .combine(localCoverRevision) { state, revision ->
                    state to if (state.first?.uri == null) 0 else revision
                }.distinctUntilChanged().combine(Catalog.active) { state, session -> state to session }
                .collect { updateWidget() }
        }
    }

    private fun widgetContent(): WidgetContent? {
        if (active !== this) return null
        val session = Catalog.active.value ?: return null
        val playback = Playback.state.value
        val track = playback.current ?: return null
        if (!playback.sessionActive || !session.isCurrentSession()) return null
        return WidgetContent(session, track, playback.playWhenReady, track.coverKey(),
            if (track.uri == null) 0 else localCoverRevision.value, playback.interrupted)
    }

    internal fun updateWidget() {
        if (active === this) widget.update() else widget.clear()
    }

    override fun close() {
        widget.clear()
        scope.cancel()
        overlay.close()
        if (active === this) {
            owner.clear()
            renderWidget(context, null, false, null)
        }
    }
}
