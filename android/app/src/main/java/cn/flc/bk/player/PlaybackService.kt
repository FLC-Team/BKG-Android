package cn.flc.bk.player

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import cn.flc.bk.Catalog
import cn.flc.bk.HistoryConsent
import cn.flc.bk.NotificationArtwork
import cn.flc.bk.fingerprintUri
import cn.flc.bk.localCoverRevision
import cn.flc.bk.mayHaveLocalAudio
import cn.flc.bk.notificationCover
import cn.flc.bk.publicMediaLabel
import cn.flc.bk.widget.PlaybackSurfaces
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** All state changes occur on the main looper. A staging player is silent until STATE_READY. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private lateinit var scope: CoroutineScope
    private val lifetime = SessionLifetime()
    private val running get() = lifetime.running
    private var targetedButton = false
    private var restoringButton = false
    private var foregroundBridge = false
    private lateinit var output: AudioOutput
    private lateinit var continuation: ContinuationLease
    private lateinit var session: MediaSession
    private lateinit var active: ExoPlayer
    private lateinit var events: Player.Listener
    private lateinit var monitor: PreloadMonitor
    private var artwork: Job? = null
    private var noticeCheck: Job? = null
    private var committedQuality = ""
    private var confirmedPreference = ""
    private var recoveredTurn = false
    private var repairedStream: RepairedStream? = null
    private var streamRoute: Any? = null
    private var streamStarted = false
    private var stallWait: Job? = null
    private var rebuffering = false
    private var bufferExpired = false
    private var automaticAttempts: NavigationAttempts? = null
    private var localMatch = false
    private var priorPosition: Long? = null
    private val tail = TrailingSilence()
    private val advance = TailAdvance()
    private var surfaces: PlaybackSurfaces? = null
    private var ticker: Job? = null
    private var idleStop: Job? = null
    private var order = PlayQueue()
    private var lastPlayed: LastPlayedRow? = null
    private var change = TrackChange.SELECT
    private var position = 0L
    private var seekRevision = 0L
    private var playbackTurn = 0L
    private var queueRevision = 0L
    private var queueOnly = true
    private val desired = PlaybackIntent()
    private var resumeEvent: PlaybackReason? = null
    private val scrub = ScrubGuard()
    private val wantsPlay get() = desired.requested
    private val interrupted get() = desired.interrupted
    // A paused decoder still owes the user a resume after a transient loss.
    // Keep the existing media service eligible for the system's GAIN callback.
    private val awaitingFocus get() = interrupted && wantsPlay && output.focusRegistered
    private var error: String? = null
    private var failed: Request? = null
    private var retryIntent = false
    private var actualFormat = ""
    private var staged: Candidate? = null
    private val preparation = PreloadTurn()
    private val previewConditions get() = monitor.conditions.forPreview(order)
    private var votes = ShuffleVotes()
    private var genreRead: Job? = null
    private var listening = Listening()
    private var upcoming = emptyList<Track>()
    private var lastSaved = 0L
    private val crossing get() = staged?.takeIf { it.join != null && !it.preview }
    private val hasSource get() = !bufferExpired && crossing == null && active.mediaItemCount != 0 && active.playerError == null
    private val duration get() = crossing?.join?.durationMs ?: active.duration.takeIf { it > 0 }
        ?: order.current?.durationMs ?: 0L
    private val pending get() = staged?.pending
    private var confirmedQualityTarget = QualityTarget()
    internal val qualityTarget: QualityTarget?
        get() {
            val candidate = staged?.takeUnless { it.preview }
            if (candidate != null) return candidate.qualityTarget.takeUnless { candidate.request.localOnly }
            return confirmedQualityTarget.takeIf { hasSource && !order.localOnly }
        }

    private lateinit var headset: HeadsetControls

    internal data class Request(
        val choice: Choice,
        val automatic: Boolean = false,
        val resume: Boolean = false,
        val signal: Double? = null,
        val navigation: NavigationAttempts? = null,
        val onlineOnly: Boolean = false,
        val replayAt: Long? = null,
        val recovered: Boolean = false,
        val reopening: Boolean = false,
        val previousListen: LastPlayedRow? = null,
        val manualSelection: Boolean = false
    ) {
        val localOnly get() = choice.localOnly
        val allowsQuality get() = !localOnly && choice.track.supportsQuality

        /** PLAY belongs to the selected occurrence until it is ready. Retrying
         * or changing quality on that selection can clear the grant retry flag
         * without making the old deck the target of transport commands.
         */
        val ownsPlayCommand get() = previousListen != null || !automatic && !resume && replayAt == null

        /** A preload can predate an index change or contain an old grant. Replays
         * also need their own starting position, even for the same recording.
         */
        fun acceptsPreload(other: Request, sameQuality: Boolean) =
            replayAt == null && !localOnly && !other.localOnly && !resume && !onlineOnly &&
                other.choice.track == choice.track && (!choice.track.supportsQuality || sameQuality)

        fun canRetryOnline(matched: Boolean) = matched && !localOnly

        /** Identify the same queue occurrence even before its policy reaches the confirmed row. */
        fun alreadyChecking(next: Choice) =
            localOnly && next.base === choice.base && next.index == choice.index

        val change get() = when {
            automatic -> TrackChange.AUTO
            choice.direction < 0 -> TrackChange.PREVIOUS
            choice.direction == 0 -> TrackChange.SELECT
            choice.base.mode == PlayMode.SHUFFLE && choice.priorityCount == 0 -> TrackChange.SHUFFLE
            else -> TrackChange.NEXT
        }
    }

    /** Retained in process only. No player, service, transient URI or authorization result escapes. */
    internal data class Retry(val request: Request, val play: Boolean, val reason: String?)

    internal fun retry() = failed?.let { Retry(it, retryIntent, error) }

    /** A replacement may race the original. Preserve the same deadline and route
     * exclusion if a local match fails and the candidate then needs a grant.
     */
    private class BufferRepair(val excludedRoute: Any?, var expired: Boolean)

    private class Candidate(
        initial: Request, preload: Boolean, val repairing: Boolean, val bufferRepair: BufferRepair?,
        val failureAwaitingFocus: String? = null, val freshGrant: Boolean = false
    ) : CandidateLoad<Request>(initial, preload) {
        // Only the live automatic operation owns this flag. A subsequent manual
        // retry can carry Request.recovered but has no network wait or lease.
        val restoringStream = repairing && initial.resume
        var grantedRoute: Any? = null
        var openedRoute: Any? = null
        val qualityTarget = QualityTarget()
        val preference = Playback.quality.value
        var reportedQuality = ""
        var checkingLocal = failureAwaitingFocus == null && (request.localOnly ||
            Playback.matches.canTry(request.choice.track, request.onlineOnly) &&
            (!preview || mayHaveLocalAudio(request.choice.track)))
        var localMatch = false
        var localGrant: String? = null
        val effectiveTrack get() = request.choice.track.let { track ->
            if (localGrant == null) track else track.copy(uri = localGrant)
        }
        val usesLocal get() = checkingLocal || localMatch || effectiveTrack.preloadsLocally()
        var job: Job? = null
        var player: ExoPlayer? = null
        var listener: Player.Listener? = null
        var alignmentAttempts = 0
        var waitedForNetwork = false
        var ready = false
        var join: TimelineJoin? = null
        val gapless = preview && Playback.gapless
    }

    override fun onCreate() {
        super.onCreate()
        if (lifetime.open(Playback.waitingForService())) openSession()
    }

    /** Rapid handoffs can leave the preparation notice or a previous title in place
     * when Android drops the last update. Check the settled deck once after the burst.
     * Do not recreate a dismissed notification or change the foreground decision.
     */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (!running || !::session.isInitialized || session !== this.session) return
        noticeCheck?.cancel()
        noticeCheck = null
        if (awaitingFocus) {
            // Media3 otherwise detaches the service on PAUSED. Android can then
            // freeze the process before the other app returns transient focus.
            // Keep the real paused transport state and the same media notification.
            if (hasSource && (active.playbackState == Player.STATE_READY ||
                    active.playbackState == Player.STATE_BUFFERING)) {
                super.onUpdateNotification(session, true)
                foregroundBridge = true
            } else protectPlayback()
            return
        }
        // The old decoder may already be IDLE/ENDED while its successor is being
        // authorized. Do not let that intermediate notification drop foreground status.
        if (!startInForegroundRequired && foregroundBridge && (restoringButton ||
                desired.allowsResume && (pending != null || active.playWhenReady))) return
        super.onUpdateNotification(session, startInForegroundRequired)
        if (startInForegroundRequired && active.playWhenReady) foregroundBridge = false
        if (startInForegroundRequired != active.playWhenReady) return
        val player = active
        val mediaId = player.currentMediaItem?.mediaId ?: return
        noticeCheck = scope.launch {
            fun stillCurrent() = running && session === this@PlaybackService.session && active === player &&
                !foregroundBridge && hasSource && player.playWhenReady == startInForegroundRequired &&
                player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED &&
                player.currentMediaItem?.mediaId == mediaId && isSessionAdded(session)
            delay(1_200)
            if (!stillCurrent()) return@launch
            val manager = getSystemService(NotificationManager::class.java) ?: return@launch
            val extras = try {
                withContext(Dispatchers.IO) {
                    manager.activeNotifications.firstOrNull {
                        it.id == DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID && it.packageName == packageName
                    }?.notification?.extras
                } ?: return@launch
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                Log.w("Playback", "read media notification: ${error.javaClass.simpleName}")
                return@launch
            }
            if (!stillCurrent()) return@launch
            val title = player.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: return@launch
            val token = BundleCompat.getParcelable(extras, Notification.EXTRA_MEDIA_SESSION,
                android.media.session.MediaSession.Token::class.java)
            if (token != session.platformToken) return@launch
            val artist = player.mediaMetadata.artist?.toString().orEmpty()
            if (extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title &&
                extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty() == artist) return@launch
            super@PlaybackService.onUpdateNotification(session, startInForegroundRequired)
        }
    }

    /** A bound service may receive a new explicit play command before Android destroys the previous instance. */
    private fun openSession() {
        // attach() may immediately flush a play request and set this false again.
        queueOnly = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        output = AudioOutput(this, scope, ::focusChanged, Playback.masterGain)
        continuation = ContinuationLease.create(this)
        active = deck()
        events = Events(active)
        active.addListener(events)
        headset = HeadsetControls(desired, scope,
            next = { if (Playback.isCurrent(this)) navigate(1, playOnSelection = false) },
            transport = { if (Playback.isCurrent(this)) intent(it, pauseReason = PlaybackReason.HEADSET_PAUSE) },
            resumePrevious = { !targetedButton && !restoringButton && resumePreviousListen() },
            duringRestore = ::handleRestoringButton,
            doubleTapEnabled = !packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        ) { intent(false, smooth = false, pauseReason = it) }
        val builder = MediaSession.Builder(this, Controls(active)).setCallback(headset)
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            builder.setSessionActivity(PendingIntent.getActivity(this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        session = builder.build()
        // In-process UI commands do not establish a MediaController connection.
        addSession(session)
        ContextCompat.registerReceiver(this, headset, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        monitor = PreloadMonitor(this) {
            optionsChanged()
            // A paused or buffering player has no ticker to publish a changed power budget.
            publish()
        }
        monitor.start()
        Playback.attach(this)
        surfaces = PlaybackSurfaces(this)
        stopIfEmpty()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        if (lifetime.canFallback(targetedButton)) session else null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == RESUME_BUTTON) {
            if (!running && !Playback.waitingForService()) {
                val requested = if (intent.hasExtra(RECENT_TURN)) SeekTarget(
                    intent.getLongExtra(RECENT_TURN, 0L), intent.getIntExtra(RECENT_INDEX, -1)) else null
                resumeFromButton(requested, intent.getIntExtra(TILE_PREVIOUS_INDEX, -1))
            } else {
                // A prior hardware key or an app command started the service
                // after dispatch. Only a still-unconfirmed cold wait can be
                // cancelled here. Never replay a toggle over a newer selection.
                if (lifetime.open(Playback.waitingForService())) openSession()
                if (running) {
                    protectPlayback()
                    if (intent.getBooleanExtra(RESUME_TOGGLE, false) &&
                        handleRestoringButton(cancel = true)) return START_NOT_STICKY
                    publish()
                } else stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        if (lifetime.open(Playback.waitingForService())) openSession()
        if (!running) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Media3 resolves a notification's session URI first. Never fall back to a new session
        // when a stale button targets one that was released on exit or account change.
        targetedButton = intent?.action == Intent.ACTION_MEDIA_BUTTON && intent.data != null
        try {
            super.onStartCommand(intent, flags, startId)
        } finally {
            targetedButton = false
        }
        // A killed service must not be recreated solely to sit idle on a restored paused queue.
        return START_NOT_STICKY
    }

    /** A headset can reach a paused session or a new one. In either case prepare
     * the last heard occurrence independently of the silent row's decoder. The
     * displayed selection remains usable until the original is ready to commit.
     */
    private fun resumePreviousListen(): Boolean {
        if (!running || wantsPlay || interrupted || desired.pendingPause || pending != null ||
            scrub.held || active.isPlaying || lastPlayed == null || Playback.lastPlayed(this, order)) return false
        val heard = Playback.headsetRow(this, order, lastPlayed) ?: return false
        val choice = heard.selection(order)
        desired.request(true)
        resumeEvent = PlaybackReason.USER_RESUMED
        request(Request(choice, resume = true, previousListen = heard,
            reopening = !heard.localOnly && choice.track.uri == null))
        return true
    }

    /** A second toggle can arrive through the receiver or the newly attached session
     * before the account queue is ready. Retire only the cold wait. Keep restoringButton
     * set through release so the empty service cannot overwrite the real checkpoint.
     */
    private fun handleRestoringButton(cancel: Boolean): Boolean {
        if (!running || !restoringButton || Playback.isCurrent(this)) return false
        if (cancel && !Playback.waitingForRestore(this)) endSession()
        return true
    }

    /** The OS can still use the receiver while the requested decoder is starting.
     * Another toggle cancels that resume through buffering. Repeated PLAY is
     * idempotent, and fallback events never pause an audible session.
     */
    internal fun handleResumeButton(toggle: Boolean): Boolean {
        if (handleRestoringButton(cancel = toggle)) return true
        if (!running || restoringButton || desired.pendingPause) return false
        val selection = pending
        if (selection?.previousListen != null) {
            if (!toggle || !wantsPlay || !Playback.isCurrent(this)) return false
            intent(false, smooth = false, pauseReason = PlaybackReason.HEADSET_PAUSE)
            return true
        }
        if (!Playback.lastPlayed(this, order)) return resumePreviousListen()
        if (wantsPlay) {
            if (!toggle || hasSource || selection?.resume != true ||
                (!selection.reopening && staged?.loadStage != PlaybackLoadStage.WAITING_FOR_NETWORK) ||
                selection.choice.index != order.index ||
                selection.choice.track != order.current) return false
            intent(false, smooth = false, pauseReason = PlaybackReason.HEADSET_PAUSE)
            return true
        }
        if (interrupted || selection != null) return false
        intent(true)
        return true
    }

    /** The tile is generic, so it may use the same verified fallback as the
     * headset. Do not display a play action while another selection owns it.
     */
    internal fun tileResumeIndex(): Int? {
        if (!running || restoringButton || desired.pendingPause || wantsPlay || interrupted || pending != null) return null
        if (Playback.lastPlayed(this, order)) return order.index
        return Playback.headsetRow(this, order, lastPlayed)?.index
    }

    internal fun pauseFromTile(): Boolean {
        if (!running || !wantsPlay || !Playback.isCurrent(this)) return false
        intent(false, pauseReason = PlaybackReason.MEDIA_PAUSE)
        return true
    }

    /** A system button is an explicit resume, never an instruction to swap queues.
     * The private player resolves the item again because session controllers cannot
     * supply media items, stale grants or file URIs. Do not wait on the main thread.
     */
    private fun resumeFromButton(requested: SeekTarget?, previousIndex: Int) {
        if (!lifetime.open(waitingForCommand = true)) return
        restoringButton = true
        openSession()
        protectPlayback()
        if (!foregroundBridge) {
            endSession()
            return
        }
        scope.launch {
            val restored = withTimeoutOrNull(8_000) { Playback.restoredScope.filterNotNull().first() }
            if (!restoringButton) return@launch
            if (restored == null || requested != null && !requested.matches(playbackTurn, order.index)) {
                endSession()
            } else if (previousIndex >= 0) {
                if (requested == null || lastPlayed?.index != previousIndex || !resumePreviousListen()) endSession()
            } else if (Playback.canResume(this@PlaybackService, order)) {
                intent(true)
            } else if (requested != null || !resumePreviousListen()) {
                endSession()
            }
        }
    }

    private fun protectPlayback() {
        if (!foregroundBridge) foregroundBridge = promoteForPlayback(session)
    }

    /** On Android 15, the delayed headset single-tap handler must regain foreground
     * service status before a new focus request. A held focus lease needs no work.
     */
    private fun acquireFocus() = output.acquire {
        if (Build.VERSION.SDK_INT >= 35) protectPlayback()
    }

    private fun deck(network: Boolean = false) = ExoPlayer.Builder(this)
        .setWakeMode(if (network) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
        .setSeekBackIncrementMs(10_000L)
        .setSeekForwardIncrementMs(10_000L)
        .setLoadControl(DefaultLoadControl.Builder()
            .setBufferDurationsMs(5_000, MAX_PLAYBACK_BUFFER_MS, 1_000, 2_000).build())
        .build()

    /** System transport keys use the same queue and play intent as the application controls. */
    private inner class Controls(private val source: ExoPlayer) : ForwardingPlayer(source) {
        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS).remove(Player.COMMAND_SET_MEDIA_ITEM)
            // A linked successor is private speculative state, not a second public queue.
            .remove(Player.COMMAND_GET_TIMELINE)
            .remove(Player.COMMAND_SET_REPEAT_MODE).remove(Player.COMMAND_SET_SHUFFLE_MODE)
            .remove(Player.COMMAND_SET_SPEED_AND_PITCH).remove(Player.COMMAND_SET_VOLUME)
            .build()

        override fun isCommandAvailable(command: Int) = availableCommands.contains(command)
        private inline fun dispatch(action: () -> Unit) {
            if (lifetime.accepts(source, active)) action()
        }

        override fun prepare() = dispatch {
            // Media3 can send PREPARE before PLAY on an idle session. A paused online
            // row has no grant to warm up. Let PLAY own network validation and retry.
            if (!hasSource && pending == null) {
                val target = currentRequest(reopen = true)
                if (target != null && (!target.reopening || desired.allowsResume)) request(target)
            }
        }
        override fun play() = dispatch { intent(true) }
        override fun pause() = dispatch { intent(false, pauseReason = PlaybackReason.MEDIA_PAUSE) }
        override fun setPlayWhenReady(playWhenReady: Boolean) = dispatch {
            intent(playWhenReady, pauseReason = PlaybackReason.MEDIA_PAUSE)
        }
        override fun stop() = dispatch { Playback.exitPlayback() }
        override fun seekToNext() = dispatch { navigate(1) }
        override fun seekToNextMediaItem() = seekToNext()
        override fun seekToPrevious() = dispatch { navigate(-1) }
        override fun seekToPreviousMediaItem() = seekToPrevious()
        override fun seekTo(positionMs: Long) = dispatch { seekPosition(positionMs) }
        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            if (mediaItemIndex == 0) seekTo(positionMs)
        }
        override fun seekBack() = dispatch {
            if (hasSource && !changingQuality) seekPosition(source.currentPosition - source.seekBackIncrement)
        }
        override fun seekForward() = dispatch {
            if (hasSource && !changingQuality && source.duration > 0L) {
                seekPosition(source.currentPosition + source.seekForwardIncrement)
            }
        }
        // Media3 may precede a controller PLAY at ENDED with a default seek. The
        // pending selection already owns that play. An explicit seekTo(0) above
        // still lets the listener cancel the handoff and replay the current row.
        override fun seekToDefaultPosition() = dispatch {
            if (source.playbackState != Player.STATE_ENDED || pending == null) seekPosition(0L)
        }
        override fun seekToDefaultPosition(mediaItemIndex: Int) {
            if (mediaItemIndex == 0) seekToDefaultPosition()
        }
    }

    /** Restore the real decoder position immediately when a window starts reading it again.
     * Only the progress ticker is throttled. Transport, focus, and Media3 callbacks never wait.
     */
    private fun startTicker(player: ExoPlayer) {
        ticker?.cancel()
        ticker = scope.launch {
            PlaybackDisplay.visible.collectLatest { visible ->
                if (visible && active === player && player.isPlaying) publish()
                while (isActive && active === player && player.isPlaying) {
                    delay(progressDelayMs(visible, duration, player.currentPosition,
                        tail.skipAt.takeUnless { advance.issued || pending != null }))
                    if (active !== player) break
                    tick()
                }
            }
        }
    }

    /** A callback queued by the outgoing deck must never close or advance the new listen. */
    private inner class Events(
        private val player: ExoPlayer,
        private var awaitingReconnectedPlayback: Boolean = false
    ) : Player.Listener {
        private var positiveGain = player.volume > 0f

        override fun onVolumeChanged(volume: Float) {
            if (!running || active !== player || positiveGain == (volume > 0f)) return
            positiveGain = volume > 0f
            if (positiveGain) beginListening() else listening.resetAnchor()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!running || active !== player || player.isPlaying != isPlaying) return
            if (!isPlaying) staged?.join?.invalidateClock()
            if (isPlaying) confirmJoinedIfReady()
            priorPosition = null
            if (isPlaying) {
                streamStarted = true
                awaitingReconnectedPlayback = false
                if (desired.allowsResume) resumeEvent?.let(::note)
                resumeEvent = null
                beginListening()
                actualFormat = describeFormat()
                analyzeTail()
                startTicker(player)
            } else {
                ticker?.cancel()
                ticker = null
                cancelGenres()
                finishListening()
                persist()
            }
            publish()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (!running || active !== player) return
            val next = staged
            val link = next?.join
            if (next?.preview == true && link != null && link.crossed(oldPosition, newPosition, reason)) {
                if (!link.forcedByRenderer(player, newPosition)) reachedBoundary(next, oldPosition.positionMs)
                return
            }
            link?.invalidateClock()
            if (crossing != null) return
            finishListening(oldPosition.positionMs)
            beginListening(newPosition.positionMs)
            priorPosition = null
            publish()
            // A background seek can land inside the final second of the track.
            if (player.isPlaying) startTicker(player)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!running || active !== player || player.playbackState != playbackState) return
            if (playbackState == Player.STATE_READY && staged?.bufferRepair != null) {
                // The original connection won the race. Keep its decoder, clock and focus.
                if (desired.allowsResume) resumeEvent = PlaybackReason.RECOVERED
                discard()
                publish()
            }
            if (playbackState == Player.STATE_BUFFERING) {
                // Let the audible stream recover without competing with a second downloader.
                // The shared timeline is already sequenced by ExoPlayer. Never stop a handoff.
                val other = staged
                if (other != null && other.preview && other.join == null && !other.usesLocal) {
                    preparation.defer(other.effectiveTrack, buffering = true)
                    discard()
                }
            }
            if (playbackState == Player.STATE_READY) confirmJoinedIfReady()
            if (playbackState == Player.STATE_ENDED) crossing?.let {
                fail(it, "此音源缺少可播放的内容，请重试", trackFailure = true)
                return
            }
            if (playbackState == Player.STATE_ENDED && wantsPlay && !interrupted && pending?.resume != false) {
                finishListening()
                if (pending?.resume == true) discard()
                if (scrub.held) publish() else navigate(1, automatic = true)
            }
        }

        override fun onPlayerError(exception: PlaybackException) {
            if (!running || active !== player || !Playback.isCurrent(this@PlaybackService)) return
            cancelStallWait()
            if (staged?.bufferRepair != null && !streamInterrupted(exception)) discard()
            scrub.cancel()
            val next = staged
            val join = next?.join
            if (next?.preview == true) join?.returnFromForcedAdvance(player, exception)
            if (next?.preview == true && join != null && join.unfinishedPredecessor(player, exception)) {
                // The failed period is B, not the confirmed A. Keep A's focus,
                // gain and listen. Retire this attempt without reopening the
                // preload budget. Only a real ENDED can select another source.
                position = player.currentPosition
                finishListening(position)
                priorPosition = null
                discard()
                if (running && active === player && staged == null && Playback.isCurrent(this@PlaybackService)) {
                    join.preparePredecessor(player, desired)
                    publish()
                }
                return
            }
            output.settle()
            if (next != null && next.join?.failedNext(player, exception) == true) {
                val track = next.effectiveTrack
                // Media3 can fail while reading a future period, before the audible item ends.
                // A fatal timeline error must not promote restricted speculative IO to direct IO.
                val restricted = next.preview && next.localMatch && !Playback.preload.allowsNetwork(previewConditions)
                val crossed = !next.preview || next.join?.current(player) == true
                if (next.preview) {
                    finishListening(position)
                    next.promote(automaticContinuation(next))
                }
                if (restricted) {
                    Playback.matches.reject(track)
                    fail(next, "本机文件无法播放，在线重试需使用网络", retryMatch = false)
                } else fail(next, playbackProblem(track, exception.errorCode), trackPlaybackFailure(track, exception),
                    networkStall = crossed && streamInterrupted(exception))
                return
            }
            finishListening()
            // READY may precede the first decoder error. Rebuild the choice from the live
            // row and carry only this automatic handoff's remaining attempts through repairs.
            val current = currentRequest()?.copy(navigation = automaticAttempts)
            val matched = localMatch
            val retryOnline = current?.takeIf { it.canRetryOnline(localMatch) }
            if (retryOnline != null) Playback.matches.reject(retryOnline.choice.track)
            localMatch = false
            if (pending == null) {
                if (staged?.preview == true) cancelPreview()
                // A confirmed local replacement can fail while transient focus
                // is away. Keep the same gated online fallback as before READY.
                val waitForFocus = awaitingFocus && !desired.pendingPause
                if (retryOnline != null && (desired.allowsResume || waitForFocus)) {
                    position = player.currentPosition.takeIf { it > 0L } ?: position
                    // A file used for stream recovery can also fail after READY.
                    // The original online retry is still subject to route checks.
                    if (recoveredTurn || waitForFocus) request(retryOnline.copy(recovered = true, onlineOnly = true), repairing = true)
                    else request(retryOnline)
                    return
                }
                // A later network handover can interrupt a healthy replacement.
                // Preserve the original one-shot limit for immediate repeats and HTTP failures.
                val canRepair = !recoveredTurn ||
                    repairedStream?.canHandover(listening.elapsedMs, exception.errorCode) == true
                if (current != null && canRepair && !awaitingReconnectedPlayback && streamInterrupted(exception)) {
                    val repair = current.recovery(confirmed = true, local = matched, preference = confirmedPreference)
                    if (repair != null) {
                        position = player.currentPosition.takeIf { it > 0L } ?: position
                        request(repair, repairing = true)
                        return
                    }
                }
                if (!matched && current != null && !SleepTimer.stops(this@PlaybackService, playbackTurn) &&
                    trackPlaybackFailure(current.choice.track, exception)) {
                    if (deferTrackFailure(current, playbackProblem(order.current, exception.errorCode))) return
                    current.afterTrackFailure(votes, desired)?.let {
                        request(it)
                        return
                    }
                }
                retryIntent = wantsPlay && !desired.pendingPause
                note(PlaybackReason.STREAM_FAILED)
                resumeEvent = null
                if (streamStarted && decoderPosition > 0L) position = decoderPosition
                desired.request(false)
                failed = current?.copy(navigation = null)
                error = if (current?.localOnly == true) LOCAL_MATCH_PROBLEM
                    else playbackProblem(order.current, exception.errorCode)
                // Media3 can be idle with playWhenReady still true after a read failure.
                // Leave the session paused so the next key is an explicit fresh request.
                output.pause(player, smooth = false)
                if (awaitingStreamRetry()) persist()
                publish()
                stopIfEmpty()
            }
        }
    }

    /** Show what the decoder actually received, independent of the requested streaming quality. */
    private fun describeFormat(): String {
        val audio = active.audioFormat
        return actualQuality(audio?.sampleMimeType, audio?.averageBitrate ?: 0, audio?.sampleRate ?: 0,
            committedQuality)
    }

    /** The mandatory handoff checks prevent a still-visible old row from sampling the next
     * item on a shared timeline. Read only ExoPlayer's main-looper clock, with no side effects.
     */
    internal fun lyricPosition(clock: LyricClock): Long? {
        if (!running || !clock.accepts(playbackTurn, seekRevision) || !wantsPlay || interrupted ||
            crossing != null || monitor.conditions.lowPower || !active.isPlaying) return null
        return active.currentPosition.takeIf { it >= 0L }
    }

    // Media3 can finish a few milliseconds past the final frame. Only a known
    // decoder duration may cap displayed and saved progress, never a catalogue hint.
    private val decoderPosition: Long
        get() = active.currentPosition.coerceIn(0L, active.duration.takeIf { it > 0L } ?: Long.MAX_VALUE)

    private val changingQuality get() = hasSource && staged?.bufferRepair == null && pending?.let {
        it.resume && it.previousListen == null && it.allowsQuality
    } == true

    private fun cancelStallWait() {
        stallWait?.cancel()
        stallWait = null
        rebuffering = false
    }

    private fun waitingForStream() = running && streamStarted && !localMatch && desired.allowsResume &&
        active.playWhenReady && active.playbackState == Player.STATE_BUFFERING && hasSource &&
        !scrub.held && (pending == null || staged?.bufferRepair != null) &&
        staged?.join?.onPredecessor(active) != false &&
        failed == null && !order.localOnly && order.current?.uri == null

    /** A network handover and an idle stream share one attempt per source.
     * Only a confirmed recording can be repaired at its current position.
     */
    private fun repairBuffer(expired: Boolean): Boolean {
        val origin = streamRoute ?: return false
        if (pending != null || recoveredTurn && repairedStream?.stable(listening.elapsedMs) != true) return false
        val current = currentRequest()?.copy(navigation = automaticAttempts) ?: return false
        val repair = current.recovery(confirmed = true, local = false, preference = confirmedPreference) ?: return false
        val exclude = if (expired) repairedStream?.route else origin
        streamRoute = null
        position = decoderPosition
        // The replacement needs the staging slot. Drop only the future audio, retaining
        // the queue and shuffle draw. Whichever stream wins can then prepare B again.
        if (staged?.preview == true) cancelPreview()
        request(repair, repairing = true, bufferRepair = BufferRepair(exclude, expired))
        return true
    }

    /** Keep the media session and the checked position available to the next
     * media key. A stopped decoder cannot restart from a delayed loader callback.
     */
    private fun expireBuffer(reason: String = "音频缓冲超时，请重试") {
        if (!waitingForStream() || pending != null || !Playback.isCurrent(this)) return
        val target = currentRequest(reopen = true) ?: return
        position = decoderPosition
        finishListening(position)
        cancelStallWait()
        cancelPreview()
        bufferExpired = true
        streamStarted = false
        streamRoute = null
        resumeEvent = null
        note(PlaybackReason.BUFFER_TIMEOUT)
        retryIntent = true
        desired.request(false)
        failed = target
        error = reason
        output.pause(active, smooth = false)
        active.stop()
        persist()
        publish()
    }

    /** A new route can start the repair early. Even if that grant fails the
     * original retains its entire window to deliver more buffered audio.
     */
    private fun observeStall() {
        if (!waitingForStream()) {
            if (stallWait != null) cancelStallWait()
            return
        }
        if (stallWait != null) return
        val origin = streamRoute
        val route = monitor.playbackRoute
        val player = active
        val turn = playbackTurn
        val revision = seekRevision
        fun current() = active === player && playbackTurn == turn && seekRevision == revision &&
            Playback.isCurrent(this@PlaybackService) && waitingForStream()
        stallWait = scope.launch {
            launch {
                delay(700)
                if (current()) {
                    rebuffering = true
                    publish()
                }
            }
            val handover = if (origin != null && route != null) launch {
                route.awaitStallHandover(origin)
                if (current() && route.allowsPlayback(true, origin)) repairBuffer(expired = false)
            } else null
            awaitBufferTimeout { player.bufferedPosition }
            handover?.cancel()
            if (!current()) return@launch
            val recovery = staged?.bufferRepair
            if (recovery != null) recovery.expired = true
            else if (!repairBuffer(expired = true)) expireBuffer()
        }
    }

    private fun publish() {
        SleepTimer.update(this, playbackTurn)
        if (stallWait != null || streamStarted && !active.isPlaying) observeStall()
        if (hasSource) {
            position = decoderPosition
            staged?.join?.observe(active, position)
        }
        val candidate = staged?.takeIf { !it.preview && accepts(it) }
        val selection = candidate?.pending
        // A paused deck no longer protects a background media-key command. Cover
        // the grant and preparation, without taking focus before READY.
        val needsBridge = selection != null &&
            (!hasSource || selection.previousListen != null || active.playbackState == Player.STATE_ENDED ||
                selection.manualNavigation && !output.continues(active))
        if (awaitingFocus || needsBridge && desired.allowsResume) {
            protectPlayback()
        } else if (foregroundBridge && !restoringButton && !desired.allowsResume) {
            foregroundBridge = false
            stopForeground(if (hasSource) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        }
        continuation.update(selection, needsBridge, desired)
        val retrySession = !hasSource && staged == null && awaitingStreamRetry()
        val shuffle = if (selection == null && failed == null) votes.plan(order) else null
        Playback.publish(this, PlaybackState(
            queue = order.tracks, currentIndex = order.index, pending = selection?.choice?.track,
            loadStage = when {
                candidate?.failureAwaitingFocus != null -> PlaybackLoadStage.WAITING_FOR_FOCUS
                candidate?.repairing == true && candidate.checkingLocal -> PlaybackLoadStage.CHECKING_LOCAL
                else -> candidate?.loadStage
            },
            queueRevision = queueRevision,
            priorityRows = order.priority,
            nextRow = shuffle?.next?.index ?: order.knownNext(),
            previousRow = if (Playback.restartOnPreviousNearEnd && restartsOnPrevious(true,
                hasSource && active.isCurrentMediaItemSeekable,
                pending != null || active.playbackState == Player.STATE_BUFFERING,
                duration, position)) order.index else shuffle?.previous?.index ?: order.knownPrevious(),
            localOnly = order.localOnly, pendingLocalOnly = selection?.localOnly == true,
            rebuffering = rebuffering && selection == null,
            playing = active.isPlaying, playWhenReady = wantsPlay, positionMs = position,
            durationMs = duration, mode = order.mode, error = error, upcoming = upcoming,
            failed = failed?.choice?.track, change = change,
            previewChange = selection?.change ?: failed?.change?.rollback() ?: change,
            actualFormat = actualFormat,
            changingQuality = changingQuality,
            lowPower = monitor.conditions.lowPower, sessionActive = hasSource || staged != null || retrySession,
            waitingForStreamRetry = retrySession,
            interrupted = interrupted, localMatch = localMatch && (hasSource || crossing != null),
            seekRevision = seekRevision, playbackTurn = playbackTurn
        ))
    }

    private fun persist(heard: Track? = null, claim: HistoryConsent? = null) {
        if (order.current == null && order.tracks.isNotEmpty()) return
        if (hasSource) position = decoderPosition
        Playback.save(this, QueueSnapshot(order, position, listening.elapsedMs, listening.reported,
            listening.coverage(), votes.snapshot(), listening.localHistoryOnly,
            listening.syncElapsedMs, listening.syncReported, lastPlayed), heard, claim)
        lastSaved = SystemClock.elapsedRealtime()
    }

    private fun updateQueue(next: PlayQueue) {
        cancelGenres()
        votes.invalidateChoice()
        if (next.tracks.isEmpty()) votes.genres.clear(resetClock = false)
        if (next.priority != order.priority || next.tracks != order.tracks || next.mode != order.mode) queueRevision++
        lastPlayed = lastPlayed?.remap(order, next)
        order = next
        upcoming = next.priority.map { next.tracks[it] }
        preparation.reset()
    }

    internal fun restore(snapshot: QueueSnapshot, retry: Retry?, plan: ShufflePlan?) {
        updateQueue(snapshot.order)
        lastPlayed = snapshot.lastPlayed
        position = snapshot.positionMs
        // Retiring the service while lyrics are open must not look like a new seek.
        seekRevision = Playback.state.value.seekRevision
        playbackTurn = Playback.state.value.playbackTurn
        queueRevision = Playback.state.value.queueRevision
        listening = snapshot.resumeListening()
        votes.restore(snapshot.votes, plan?.takeIf { it.matches(order) })
        failed = retry?.request
        retryIntent = retry?.play ?: false
        error = retry?.reason
    }

    /** Close the last audible interval at the instant of mute. A positive volume
     * callback starts a fresh listening anchor only if the decoder is playing.
     */
    internal fun volumeChanged(level: Float) {
        if (!running) return
        if (level == 0f && active.volume > 0f) finishListening()
        output.setMaster(active, level)
    }

    internal fun optionsChanged() {
        analyzeTail()
        if (genreRead != null && order.current?.let { Playback.preload.allows(it, monitor.conditions) } != true) {
            cancelGenres()
        }
        val preview = staged?.takeIf { it.preview }
        if (preview != null) {
            val track = preview.effectiveTrack
            if (preview.gapless != Playback.gapless ||
                track.supportsQuality && preview.preference != Playback.quality.value) {
                cancelPreview()
            } else if (!allowsPreview(preview)) {
                preparation.defer(track, match = preview.checkingLocal || preview.localMatch)
                discard()
            }
        }
        preparation.reconsider(Playback.preload, previewConditions)
    }

    /** Recheck a reselected document before opening it. An index miss clears checkingLocal
     * in allowGrant, so even a connected device cannot turn a strict preview into a grant.
     */
    private fun allowsPreview(candidate: Candidate): Boolean {
        if (!candidate.usesLocal) return Playback.preload.allowsNetwork(previewConditions)
        if (order.localOnly && candidate.effectiveTrack.uri != null && candidate.effectiveTrack.fingerprintUri() == null) {
            return false
        }
        return Playback.preload.allowsLocal(previewConditions)
    }

    /** Keep the confirmed decoder. Uncommitted candidates cannot inherit a retired index.
     * Restart a direct selection with the same intent, including a pause during verification.
     */
    internal fun localIndexChanged() {
        val next = staged
        if (next != null && !next.preview && (next.checkingLocal || next.localMatch)) {
            // An invalidated repair cannot repeatedly reopen an obsolete file
            // or bypass the original online recovery by becoming a fresh request.
            if (next.repairing) request(next.request.copy(onlineOnly = true), repairing = true,
                bufferRepair = next.bufferRepair, freshGrant = next.freshGrant)
            else request(next.request)
        } else if (next == null || next.preview && Playback.matches.canTry(next.request.choice.track)) {
            cancelPreview()
        }
    }

    private fun cancelPreview() {
        if (staged?.preview == true) discard()
        preparation.reset()
    }

    private fun cancelGenres() {
        votes.genres.cancel()
        genreRead?.cancel()
        genreRead = null
    }

    /** Let real playback and audio preparation go first. Only future draws observe accepted tags. */
    private fun readGenres(now: Long) {
        if (localMatch || order.mode != PlayMode.SHUFFLE || !listening.sampling || !wantsPlay || interrupted || pending != null) {
            if (genreRead != null) cancelGenres()
            return
        }
        if (staged?.ready == false || output.crossfading) return
        val genres = votes.genres
        val batch = genres.begin(order, listening, now, Playback.preload, monitor.conditions) ?: return
        genreRead = scope.launch {
            try {
                val owner = Catalog.active.value ?: return@launch
                if (!owner.isCurrentSession()) return@launch
                val result = Catalog.shuffleGenres(batch.ids)
                if (running && votes.genres === genres && owner.isCurrentSession() && active.isPlaying &&
                    wantsPlay && !interrupted && pending == null) {
                    genres.accept(batch, order, listening, Playback.preload, monitor.conditions, result)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Playback", "shuffle metadata unavailable: ${e.javaClass.simpleName}")
            } finally {
                genres.cancel(batch)
            }
        }
    }

    private fun historyConsent(track: Track): HistoryConsent? =
        if (localMatch || order.localOnly || listening.localHistoryOnly || listening.syncReported) null
        else Playback.historyConsent(this, track)

    /** Begin at the first audible position, including a resumed player still in a pause fade. */
    private fun beginListening(at: Long = active.currentPosition) {
        if (crossing != null || listening.sampling || !active.isPlaying || !wantsPlay || interrupted || active.volume <= 0f) return
        lastPlayed = null
        Playback.rememberPlayback(this, order)
        val now = SystemClock.elapsedRealtime()
        listening.begin(now, at.coerceAtLeast(0L), output.audible(now, boundary = true),
            order.current?.let(::historyConsent))
    }

    private fun finishListening(at: Long = active.currentPosition) {
        if (listening.sampling) creditListening(SystemClock.elapsedRealtime(), at.coerceAtLeast(0L), closing = true)
    }

    /** Claim before mutating the queue. The local event and verified disk write refer to the same track. */
    private fun creditListening(now: Long, at: Long, closing: Boolean, boundary: Boolean = closing) {
        val track = order.current ?: return
        val length = duration
        val consent = historyConsent(track)
        val audible = wantsPlay && !interrupted && active.volume > 0f &&
            output.audible(now, boundary = boundary, nearClaim = listening.nearClaim(length, consent))
        val wasLocalOnly = listening.localHistoryOnly
        val claim = if (closing) listening.finish(now, at, audible, localMatch, consent, length)
            else listening.sample(now, at, audible, localMatch, consent, length)
        val recent = audible && listening.claim(length)
        if (recent) Playback.heard(this, track)
        // Local recents can have qualified long before online time reaches its own threshold.
        if (claim != null) persist(track, claim)
        else if (recent || !wasLocalOnly && listening.localHistoryOnly) persist()
    }

    /** Inspect only the exact confirmed file. A remote stream, missing duration or
     * a different login cannot borrow a result from another copy of the recording.
     */
    private fun analyzeTail() {
        if (!Playback.skipTrailingSilence || !running || !hasSource ||
            !localMatch && order.current?.uri == null ||
            Playback.preload.saveBattery && monitor.conditions.lowPower) {
            tail.clear()
            return
        }
        if (!active.isPlaying || !Playback.isCurrent(this)) return
        val media = active.currentMediaItem
        val uri = media?.localConfiguration?.uri
        val length = active.duration
        // A 1.5 s silent suffix cannot fit in the final tenth of a shorter recording.
        if (media == null || uri == null || uri.scheme != "content" || length !in 15_000L..600_000L) {
            tail.clear()
            return
        }
        tail.analyze(scope, media.mediaId, length) { decodeLocalTail(applicationContext, uri, length) }
    }

    /** Never infer completion from a seek. Prepare at most one next source per confirmed turn. */
    private fun tick() {
        if (!active.isPlaying || crossing != null) return
        publish()
        val now = SystemClock.elapsedRealtime()
        creditListening(now, position, closing = false)
        if (now - lastSaved >= 5_000L) persist()
        val previous = priorPosition
        priorPosition = position
        val eligible = desired.allowsResume && !scrub.held && !output.crossfading && pending == null &&
            active.playbackState == Player.STATE_READY && Playback.isCurrent(this)
        val trim = advance.observe(previous, position, tail.skipAt, eligible)
        if (!eligible || advance.issued || SleepTimer.stops(this, playbackTurn)) return
        if (trim && Playback.skipTrailingSilence && position < duration) {
            advance.claim()
            val joined = staged?.takeIf { it.preview }?.join
            if (joined == null || !joined.skipTail(active)) navigate(1, automatic = true)
            return
        }
        if (!Playback.preload.enabled || order.mode == PlayMode.SINGLE) return
        val left = duration - position
        if (left in 1..PREPARE_LEAD_MS && order.tracks.size > 1) {
            preparation.select(order, votes, Playback.preload, previewConditions, mayMatch = {
                Playback.matches.canTry(it) && mayHaveLocalAudio(it)
            })?.let { next ->
                request(Request(next, automatic = true), preview = true)
            }
        }
        if (!Playback.gapless && staged?.request?.choice?.track?.navigationKey != order.current?.navigationKey &&
            canCrossfade(duration, position, previous, wantsPlay, interrupted,
                staged?.ready == true, Playback.smoothTransitions)) {
            advance.claim()
            navigate(1, automatic = true)
        } else readGenres(now)
    }

    /** A transient loss can resume only if no pause or account change intervened. */
    /** Capture only the controller decision, never a generic Media3 buffering or
     * deck transition. Late callbacks must not write into a replacement login.
     */
    private fun note(reason: PlaybackReason) {
        if (!running || !Playback.isCurrent(this)) return
        Playback.events.record(PlaybackEvent(reason, monitor.conditions.lowPower, !PlaybackDisplay.visible.value))
    }

    private fun focusChanged(change: Int) {
        if (!running || !Playback.isCurrent(this)) return
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> intent(false, smooth = false,
                pauseReason = if (desired.pendingPause) PlaybackReason.HEADSET_PAUSE else PlaybackReason.FOCUS_LOST)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (desired.pendingPause) return intent(false, smooth = false, pauseReason = PlaybackReason.HEADSET_PAUSE)
                if (wantsPlay && !interrupted) output.duck(active, true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // A pause already pressed on the headset vetoes automatic resume, even
                // when the focus event arrives inside the double-tap timeout.
                if (desired.pendingPause) return intent(false, smooth = false, pauseReason = PlaybackReason.HEADSET_PAUSE)
                cancelGenres()
                cancelPreview()
                finishListening()
                val resume = desired.interrupt()
                if (resume) note(PlaybackReason.FOCUS_TRANSIENT)
                output.pause(active, smooth = false, abandonFocus = !resume)
                publish()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                output.duck(active, false)
                if (!desired.regain()) return
                note(PlaybackReason.FOCUS_RETURNED)
                if (hasSource && active.playbackState != Player.STATE_ENDED || crossing != null) {
                    output.play(active, if (Playback.smoothTransitions) 150L else 0L)
                } else if (hasSource && pending == null && !scrub.held) navigate(1, automatic = true)
                val waiting = staged
                val reason = waiting?.failureAwaitingFocus
                if (reason != null && desired.allowsResume && accepts(waiting)) {
                    discard()
                    failNavigation(waiting.request, reason, trackFailure = true)
                    return
                }
                publish()
            }
        }
    }

    private fun currentRequest(reopen: Boolean = false): Request? = order.at(order.index)?.let {
        Request(it, resume = true, reopening = reopen && !it.localOnly && it.track.uri == null)
    }

    internal fun togglePlaying() = intent(!wantsPlay)

    private fun intent(
        play: Boolean, smooth: Boolean = true, pauseReason: PlaybackReason = PlaybackReason.APP_PAUSE
    ) {
        if (handleRestoringButton(cancel = !play)) return
        if (!play) {
            if (wantsPlay || restoringButton) note(pauseReason)
            resumeEvent = null
        } else if (!wantsPlay && order.current != null && !active.isPlaying) {
            resumeEvent = PlaybackReason.USER_RESUMED
        }
        restoringButton = false
        if (!play) finishListening()
        // Cancel before clearing transient focus, which can wake the route waiter synchronously.
        if (!play && (pending?.previousListen != null || pending?.reopening == true || staged?.restoringStream == true ||
                staged?.failureAwaitingFocus != null || staged?.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK)) {
            discard()
            stopIfEmpty()
        }
        desired.request(play)
        if (failed != null) retryIntent = play
        if (!play) {
            cancelGenres()
            cancelPreview()
            output.pause(active, smooth && Playback.smoothTransitions)
            persist()
        } else if (pending?.ownsPlayCommand == true) {
            // A controller can still show a paused original while the insert
            // loads. Re-arm its preparation only. confirm() will take focus.
            publish()
            return
        } else if (!hasSource && pending == null) {
            // A cold media key can arrive before Android has validated its default network.
            val target = currentRequest(reopen = true) ?: failed
            if (target != null) request(target) else desired.request(false)
        } else if ((hasSource || crossing != null) && !interrupted) {
            if (acquireFocus()) {
                if (active.playbackState == Player.STATE_ENDED && (pending != null || !restartCompleted())) {
                    publish()
                    return
                }
                if (failed == null) error = null
                output.play(active, if (Playback.smoothTransitions) 150L else 0L)
                beginListening()
            } else focusDenied()
        }
        publish()
    }

    private fun focusDenied() {
        resumeEvent = null
        note(PlaybackReason.FOCUS_DENIED)
        desired.request(false)
        error = "其他应用正在使用音频，请稍后重新播放"
    }

    /** Do not pause the audible song. Remove only the speculative timeline that could start
     * another item on its own. A separate muted deck can wait for cancellation or release.
     */
    internal fun beginScrub(target: SeekTarget, revision: Long): ScrubGuard.Drag? {
        if (!running || !hasSource || pending != null || revision != seekRevision ||
            !target.matches(playbackTurn, order.index)) return null
        val drag = scrub.begin(target, revision)
        priorPosition = null
        if (staged?.gapless == true) cancelPreview()
        return drag
    }

    /** Commit once on release, even when the original reached ENDED. A cancellation after
     * that boundary owes exactly one continuation, unless pause, focus or a new command vetoes it.
     */
    internal fun endScrub(drag: ScrubGuard.Drag, target: Long?) {
        if (!scrub.release(drag) || !running || !hasSource || pending != null) return
        val ended = active.playbackState == Player.STATE_ENDED
        if (target != null && drag.matches(playbackTurn, order.index, seekRevision)) {
            if (!ended || duration <= 0L || target < duration) {
                seekPosition(target, drag.target)
                return
            }
            // Already at the exact end. Do not issue another seek which could deliver ENDED twice.
            seekRevision++
            publish()
        }
        if (ended && wantsPlay && !interrupted) navigate(1, automatic = true)
    }

    /** Withdraw a speculative join so the next decoder cannot start before ENDED. */
    internal fun scheduleStop(target: SeekTarget, minutes: Int) {
        if (!target.matches(playbackTurn, order.index) || !Playback.isCurrent(this)) return
        if (minutes != 0 && (!hasSource || pending != null || crossing != null)) return
        if (minutes == -1) cancelPreview()
        SleepTimer.set(this, scope, minutes, playbackTurn)
    }

    internal fun playLyric(target: SeekTarget, ms: Long) {
        if (!target.matches(playbackTurn, order.index) || pending != null || order.current == null ||
            !Playback.isCurrent(this) || (duration > 0 && ms >= duration)) return
        seekPosition(ms, target)
        if (target.matches(playbackTurn, order.index) && !wantsPlay && Playback.isCurrent(this)) intent(true)
    }

    internal fun seekPosition(ms: Long, targetRow: SeekTarget? = null) {
        if (order.current == null) return
        if (targetRow != null && (!targetRow.matches(playbackTurn, order.index) || !Playback.isCurrent(this))) return
        cancelStallWait()
        if (staged?.bufferRepair != null && hasSource) discard()
        // A seek still targets the visible, silent row until the other deck commits.
        if (pending?.previousListen != null) intent(false, smooth = false)
        val ended = hasSource && active.playbackState == Player.STATE_ENDED
        val target = ms.coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE / 1000)
        val replay = if (ended) order.replayRequest(at = target) else null
        // A second seek to the exact end cannot generate ENDED again. Do not strand
        // the old item by withdrawing its already requested continuation.
        if (ended && (replay != null || pending?.automatic == true) && duration > 0L && ms >= duration) return
        scrub.cancel()
        // Dragging the confirmed song back from its tail supersedes a successor even
        // when that successor is still resolving a grant or skipping a broken recording.
        val replacing = pending?.automatic == true || pending?.replayAt != null
        if (replacing) discard()
        cancelPreview()
        advance.reset()
        priorPosition = null
        finishListening()
        output.finishTransition(active)
        if (replay != null) {
            // Seeking back after ENDED must not revive the previous turn's source.
            if (pending == null) request(replay)
            return
        }
        position = target
        // Media3 can synchronously publish the new position from onPositionDiscontinuity.
        // Advance its lyric clock first, including seeks to the same paused millisecond.
        seekRevision++
        if (hasSource) {
            val player = active
            val revision = seekRevision
            player.seekTo(position)
            // Focus may have returned while a drag held ENDED or while a successor
            // owned the resume. An app, lyric or controller seek can now keep this
            // decoder. Recheck it after any synchronous Media3 callbacks.
            if (active === player && revision == seekRevision && running && Playback.isCurrent(this) &&
                hasSource && desired.resumeOnTailSeek(ended, pending != null, player.playWhenReady)) {
                if (acquireFocus()) output.play(player, if (Playback.smoothTransitions) 150L else 0L)
                else focusDenied()
            }
        } else if (replacing) currentRequest()?.let { request(it) }
        beginListening()
        publish()
        persist()
    }

    internal fun select(track: Track) = choose(order.select(track))

    /** Never reuse an already playing decoder for an explicit match check. The old
     * source stays attached until the new file has been verified and decoded.
     */
    internal fun selectLocalMatch(track: Track) {
        desired.request(true)
        request(Request(order.select(track, localOnly = true)))
    }

    internal fun selectAt(index: Int) {
        val row = order.at(index) ?: return
        // A tap on the queue while a local pick is being checked must not replace
        // that check with an ordinary grant, even after a failed attempt.
        when {
            pending?.alreadyChecking(row) == true -> {
                desired.request(true)
                publish()
            }
            failed?.alreadyChecking(row) == true -> {
                desired.request(true)
                request(Request(row.copy(localOnly = true)))
            }
            else -> choose(row)
        }
    }

    internal fun replace(tracks: List<Track>, index: Int) {
        PlayQueue(tracks).withMode(order.mode).at(index)?.let(::choose)
    }

    /** A direct re-selection can supersede an unconfirmed switch without starting a new listen.
     * Keep the live decoder, its focus lease and any unrelated speculative successor. A paused
     * player must go through the same focus and interruption checks as the Play button.
     */
    private fun choose(choice: Choice) {
        scrub.cancel()
        desired.cancelTap()
        if (choice.reselects(order) && choice.localOnly == order.localOnly && hasSource &&
            (active.playbackState == Player.STATE_READY || active.playbackState == Player.STATE_BUFFERING)) {
            automaticAttempts = null
            if (pending != null || choice.queuedSelection) {
                discard()
                preparation.reset()
            }
            failed = null
            error = null
            retryIntent = false
            // A withdrawn candidate can own a play request while the confirmed deck is
            // still fading to pause. Explicitly selecting that deck reverses its own ramp.
            if (!wantsPlay || !output.continues(active)) intent(true)
            // Preserve a queued replay if focus was refused or is still held by another app.
            if (choice.queuedSelection && wantsPlay && !interrupted && output.continues(active) && choice.base === order) {
                updateQueue(order.copy(priority = order.priority - choice.index))
                persist()
            }
            publish()
            return
        }
        desired.request(true)
        request(Request(choice, manualSelection = true))
    }

    /** Only an explicit local file can restart immediately. Keep the confirmed
     * queue and listening claim until the replacement source is ready.
     */
    private fun restartCompleted(automatic: Boolean = false): Boolean {
        scrub.cancel()
        cancelGenres()
        finishListening()
        val signal = if (automatic && order.mode == PlayMode.SHUFFLE) listening.signal(duration, auto = true) else null
        order.replayRequest(automatic, signal = signal)?.let {
            request(it)
            return false
        }
        if (signal != null) order.current?.let { votes.record(it, signal) }
        listening = Listening()
        playbackTurn = Playback.newTurn()
        recoveredTurn = false
        repairedStream = null
        automaticAttempts = null
        confirmedQualityTarget = QualityTarget()
        advance.reset()
        priorPosition = null
        active.seekTo(0L)
        if (!automatic) seekRevision++
        persist()
        return true
    }

    /** Sample once at the button press. A failed switch can be retried after the old song has played on. */
    private fun leaveSignal(automatic: Boolean): Double? {
        if (order.mode != PlayMode.SHUFFLE) return null
        val at = if (hasSource) active.currentPosition.coerceAtLeast(0L) else position
        if (!automatic && listening.sampling && active.isPlaying) {
            creditListening(SystemClock.elapsedRealtime(), at, closing = false, boundary = true)
        }
        return listening.signal(duration, automatic, at)
    }

    /** Explicit previous/next requests play the selected row. Natural transitions and the
     * headset toggle's double tap inherit the live intent. Never force play at confirmation:
     * a later pause, focus interruption or disconnection still owns the final decision.
     */
    internal fun navigate(direction: Int, automatic: Boolean = false, playOnSelection: Boolean = !automatic) {
        if (automatic && SleepTimer.stops(this, playbackTurn)) {
            SleepTimer.clear(this)
            if (pending == null) intent(false, smooth = false)
            return
        }
        // A failed early handoff has already exhausted this turn. The original
        // decoder can now reach ENDED, but must not grant itself another attempt.
        if (automatic && advance.issued && failed?.automatic == true && pending == null &&
            active.playbackState == Player.STATE_ENDED) {
            keepConfirmedIntent()
            publish()
            return
        }
        if (!automatic) desired.cancelTap()
        if (direction < 0 && !automatic && restartsOnPrevious(
                Playback.restartOnPreviousNearEnd, hasSource && active.isCurrentMediaItemSeekable,
                pending != null || active.playbackState == Player.STATE_BUFFERING,
                active.duration, active.currentPosition
            )) {
            // Retire the speculative successor, but keep the insertion order and shuffle cursor.
            cancelPreview()
            if (!wantsPlay || interrupted) output.pause(active, smooth = false, abandonFocus = !interrupted)
            else output.finishTransition(active)
            failed = null
            error = null
            retryIntent = false
            if (playOnSelection) desired.request(true)
            if (restartCompleted() && desired.allowsResume && !output.continues(active)) intent(true)
            else publish()
            return
        }
        if (automatic && hasSource && pending == null && (order.mode == PlayMode.SINGLE ||
                order.tracks.size == 1 && order.priority.isEmpty())) {
            if (restartCompleted(automatic = true) && wantsPlay && !interrupted) {
                if (active.playWhenReady) active.play()
                else output.play(active, if (Playback.smoothTransitions) 150L else 0L)
            }
            publish()
            return
        }
        val moving = pending
        val previous = moving?.choice ?: failed?.choice?.takeIf {
            !automatic && it.direction == direction && it.base === order
        }
        val base = previous?.base ?: order
        val standby = staged?.takeIf { it.preview && direction > 0 }?.request?.choice
        // Further rapid presses navigate from the pending proposal, never from the old preview.
        val planned = if (previous == null) votes.plan(order) else null
        val next = standby ?: (if (direction > 0) planned?.next else planned?.previous)
            ?: base.navigate(direction, automatic, previous, votes) ?: return
        if (playOnSelection) desired.request(true)
        if (moving?.alreadyChecking(next) == true) {
            publish()
            return
        }
        if (!automatic && moving != null && !moving.automatic && !moving.resume &&
            hasSource && active.playbackState != Player.STATE_ENDED &&
            next.reversesNavigation(order, previous, direction)) {
            // No handoff took place. Keep playback position, focus ownership and the existing
            // listening claim, and leave every unconfirmed priority turn and shuffle vote alone.
            discard()
            preparation.reset()
            if (wantsPlay && !interrupted && !output.continues(active)) intent(true) else publish()
            return
        }
        val signal = if (direction > 0) leaveSignal(automatic) else null
        request(Request(next, automatic, signal = signal, navigation = NavigationAttempts(next.base.current?.navigationKey),
            manualSelection = !automatic))
    }

    private fun failedFirst(target: Track) = order.tracks.isEmpty() && !hasSource &&
        staged == null && failed?.choice?.track === target

    /** A detached service or a late click must not clear a newer command or a valid queue. */
    internal fun dismissFirstFailure(target: Track) {
        if (!failedFirst(target)) return
        failed = null
        retryIntent = false
        error = null
        publish()
        stopIfEmpty()
    }

    internal fun retryLoad(first: Track? = null) {
        if (first != null && !failedFirst(first)) return
        val retry = failed
        if (retry != null) {
            desired.request(retryIntent)
            request(if (retry.signal == null) retry else retry.copy(signal = leaveSignal(retry.automatic)))
        } else if (error != null && hasSource) intent(true)
        else persist()
    }

    internal fun reloadSource() {
        cancelPreview()
        val source = pending ?: currentRequest() ?: return
        if (!source.allowsQuality || pending == null && !hasSource) return
        discard()
        // A quality change is a request for this specific song, even during a pending navigation.
        request(source.copy(navigation = null, onlineOnly = true, reopening = false, manualSelection = false))
    }

    /** Mirror harmless additions into a pending replacement so its later commit cannot lose edits. */
    private fun edit(change: (PlayQueue) -> PlayQueue) {
        cancelPreview()
        val before = order
        updateQueue(change(before))
        fun revise(r: Request): Request {
            val next = if (r.choice.base === before) order else change(r.choice.base)
            return r.copy(choice = r.choice.afterEdit(next))
        }
        staged?.let { it.request = revise(it.request) }
        failed = failed?.let(::revise)
        publish()
        persist()
    }

    internal fun enqueue(batch: List<Track>) {
        if (batch.isEmpty()) return
        val initial = if (staged == null) order.initialBatch(batch) else null
        if (initial != null) {
            choose(initial)
        } else {
            // A pending first song owns the proposed queue. Never publish an unconfirmed list with no cursor.
            edit { if (it.tracks.isEmpty()) it else it.enqueueAll(batch) }
        }
    }

    internal fun unqueue(track: Track) = edit { it.cancelNext(track) }

    /** Gesture edits are atomic and never transplant a stale order into a pending
     * decoder, a failed retry or a newer listen. Keep the active audio and its clock.
     */
    internal fun applyQueueEdit(action: QueueEdit): QueueEdit.Undo? {
        if (pending != null || failed != null || order.current == null) return null
        val before = order
        val updated = before.edited(action)
        if (before == updated) return null
        val undo = QueueEdit.Undo(before, lastPlayed)
        cancelPreview()
        updateQueue(updated)
        if (action is QueueEdit.Undo && lastPlayed == null) {
            lastPlayed = action.previous?.takeIf { it.matches(order) }
        }
        persist()
        publish()
        return undo
    }

    /** A deferred swipe must not wake a paused player, even when the service has
     * already been released. Only an already playing session may start a successor.
     */
    internal fun finishCurrentRemoval() {
        if (pending != null || failed != null || order.current == null || interrupted) return
        if (order.tracks.size == 1 || wantsPlay && active.isPlaying) return removeRow(order.index)
        if (wantsPlay) return
        val replacement = order.replacement(votes) ?: return
        Playback.forgetPlayback()
        finishListening()
        discard()
        desired.request(false)
        silence()
        error = null
        listening = Listening()
        playbackTurn = Playback.newTurn()
        updateQueue(replacement.confirm())
        position = 0L
        persist()
        publish()
        stopIfEmpty()
    }

    /** A null target cycles. Return before edit() so repeated menu selections keep the
     * preloaded decoder, reserved draw, pending navigation and confirmed timeline intact.
     */
    internal fun changeMode(target: PlayMode?) {
        val mode = target ?: order.mode.cycled()
        if (mode == order.mode) return
        edit { it.withMode(mode) }
    }

    internal fun removeRow(index: Int) {
        if (index !in order.tracks.indices) return
        if (order.tracks.size == 1) return clearQueue()
        if (index == order.index) {
            // Removing the active row is transactional. On failure the original player is still usable.
            discard()
            order.replacement(votes)?.let(::choose)
            return
        }
        cancelPreview()
        val updated = order.remove(index)
        fun revise(r: Request): Request? = r.choice.afterRemoval(order, index, updated)?.let {
            r.copy(choice = it, previousListen = r.previousListen?.copy(index = it.index))
        }
        staged?.let { candidate ->
            val replacement = revise(candidate.request)
            if (replacement != null) {
                // Keep both the player's media identity and the original navigation attempt budget.
                candidate.request = replacement
            } else {
                discard()
                keepConfirmedIntent()
            }
        }
        failed?.let { retry ->
            failed = revise(retry)
            if (failed == null) {
                retryIntent = false
                error = null
            }
        }
        updateQueue(updated)
        persist()
        publish()
    }

    /** A cancelled lookup can finish after logout or after the index has been replaced. */
    private fun accepts(next: Candidate) = running && staged === next && Playback.isCurrent(this)

    /** Recheck before requesting a grant and again before opening it. A hint can be wrong,
     * a document can have moved to another provider, or the current stream may have stalled.
     */
    private fun withinBudget(next: Candidate): Boolean {
        if (!next.preview) return true
        val allowed = allowsPreview(next)
        if (allowed && (next.usesLocal || active.isPlaying)) return true
        // A bad local hint or a document moved to another provider cannot be repaired
        // by a network update. Retire this preview until the index or queue changes.
        if (order.localOnly && Playback.preload.allowsLocal(previewConditions)) return false
        preparation.defer(next.effectiveTrack, buffering = allowed, match = next.checkingLocal || next.localMatch)
        return false
    }

    /** A promoted preload owns the live navigation request. Recheck the index for
     * its exact recording, even without a network monitor, just as for the active deck.
     * A miss still needs the original route, focus and one-shot grant checks.
     */
    private fun Request.recovery(confirmed: Boolean, local: Boolean, preference: String): Request? =
        planRecovery(confirmed, local, preference == Playback.quality.value, desired) {
            Playback.matches.canTry(it) && mayHaveLocalAudio(it)
        }?.takeIf { !it.onlineOnly || monitor.playbackRoute != null }

    /** Wait inside the existing candidate job so replacing the selection or closing
     * the session also retires the network subscription. A pause is a cancellation.
     */
    private suspend fun allowGrant(next: Candidate, repairing: Boolean, resetRoute: Any? = null): Boolean {
        next.checkingLocal = false
        if (!accepts(next) || !withinBudget(next)) return false
        val route = monitor.playbackRoute
        val excluding = next.bufferRepair?.excludedRoute ?: if (next.restoringStream) repairedStream?.route else null
        val allowed = next.awaitContinuation(route, desired, repairing, excluding = excluding, resetRoute = resetRoute,
            focusRegistered = { output.focusRegistered }, publish = {
            if (next.loadStage == PlaybackLoadStage.WAITING_FOR_NETWORK &&
                (repairing && !interrupted || route?.allowsPlayback(repairing, excluding, resetRoute) == false)) {
                next.waitedForNetwork = true
                note(PlaybackReason.NETWORK_WAIT)
            }
            publish()
        }) {
            accepts(next) && (!next.request.allowsQuality || next.preference == Playback.quality.value)
        }
        if (allowed) {
            if (next.restoringStream) {
                recoveredTurn = true
                // If the old stream wins it must make real progress before a later
                // connection error can use a new recovery budget.
                next.bufferRepair?.excludedRoute?.let { repairedStream = RepairedStream(it, listening.elapsedMs) }
            }
            if (next.repairing && next.request.recovered) next.grantedRoute = route?.validatedRoute
            return true
        }
        if (!accepts(next)) return false
        if (!wantsPlay || desired.pendingPause) {
            discard()
            publish()
            stopIfEmpty()
        } else {
            fail(next, when {
                interrupted -> "音频仍被其他应用占用，请稍后重试"
                next.request.allowsQuality && next.preference != Playback.quality.value -> "音质已更改，请重试"
                else -> "网络尚未恢复，请检查网络后重试"
            })
        }
        return false
    }

    /** A selection can promote an in-flight preload. Time the original grant, then
     * check the live command at failure. Keep the confirmed deck and its queue
     * until the new source is ready. Only one fresh connection fits this command.
     */
    private suspend fun resolveSource(next: Candidate): PlaybackSource? {
        val request = next.request
        val track = request.choice.track
        var sentAt: Long? = null
        try {
            return Playback.source(track, next.preference, next.checkingLocal, request.localOnly,
                freshConnection = next.freshGrant) {
                val allowed = allowGrant(next, next.repairing)
                if (allowed) sentAt = SystemClock.elapsedRealtime()
                allowed
            }
        } catch (failure: IllegalStateException) {
            if (failure is CancellationException || !accepts(next) || next.preview ||
                hasSource && next.bufferRepair == null && !next.request.manualSelection) throw failure
            val elapsed = SystemClock.elapsedRealtime() - (sentAt ?: throw failure)
            val resetRoute = next.grantedRoute.takeIf { next.restoringStream }
            val remaining = next.request.reconnectBudget(failure, elapsed,
                next.preference == Playback.quality.value, desired, resetRoute) ?: throw failure
            // Waiting for a validated route and focus spends the same deadline.
            // Automatic handoffs use the separate navigation budget.
            next.request = next.request.copy(onlineOnly = true)
            return withTimeout(remaining) {
                if (!allowGrant(next, repairing = true, resetRoute = resetRoute)) return@withTimeout null
                Playback.reconnect(track, next.preference)
            }
        }
    }

    /** Create a paused candidate. Only the original automatic repair can wait on behalf
     * of a failed stream. Explicit retries may carry its history, never its subscription.
     */
    private fun request(
        request: Request, preview: Boolean = false, repairing: Boolean = false, bufferRepair: BufferRepair? = null,
        freshGrant: Boolean = false
    ) {
        if (!preview) restoringButton = false
        queueOnly = false
        idleStop?.cancel()
        val waiting = staged
        if (!preview) {
            scrub.cancel()
            if (!request.resume) resumeEvent = null
            // A third decoder must never be prepared while the prior song is still fading out.
            output.finishTransition(active)
            cancelGenres()
            if (!request.resume) votes.invalidateChoice()
            failed = null
            error = null
        }
        if (!preview && waiting != null && waiting.preview && waiting.join == null &&
            request.acceptsPreload(waiting.request, waiting.preference == Playback.quality.value)) {
            waiting.promote(request)
            if (waiting.ready) confirm(waiting) else publish()
            return
        }
        discard()
        val next = Candidate(request, preview, repairing, bufferRepair, freshGrant = freshGrant)
        staged = next
        publish()
        next.job = scope.launch {
            val track = request.choice.track
            try {
                if (!accepts(next)) return@launch
                val source = resolveSource(next)
                if (!accepts(next)) return@launch
                if (request.localOnly && source?.localMatch != true) {
                    fail(next, LOCAL_MATCH_PROBLEM)
                    return@launch
                }
                if (source == null) {
                    discard()
                    return@launch
                }
                next.checkingLocal = false
                next.localMatch = source.localMatch
                if (track.uri == null && !request.localOnly) next.openedRoute = monitor.playbackRoute?.validatedRoute
                next.reportedQuality = source.quality
                if (track.uri != null && source.url != track.uri) next.localGrant = source.url
                if (!withinBudget(next)) {
                    discard()
                    return@launch
                }
                val uri = Uri.parse(source.url)
                if (uri.scheme != if (track.uri != null || source.localMatch) "content" else "https") {
                    fail(next, "此音源不可用，请重新选择")
                    return@launch
                }
                // Supply explicit empty credits too. A missing field can fall back to embedded file tags.
                val title = track.title.publicMediaLabel() ?: "BetterKuGou"
                val artist = track.artist.publicMediaLabel().orEmpty()
                val album = track.album.publicMediaLabel().orEmpty()
                val metadata = MediaMetadata.Builder()
                    .setTitle(title).setDisplayTitle(title)
                    .setArtist(artist).setSubtitle(artist).setAlbumArtist(artist)
                    .setAlbumTitle(album).setDescription(album)
                // Attach only the sanitized thumbnail after confirmation. System clients must not
                // receive private content URIs or independently fetch an online album image.
                // Session controllers must not receive a user's content URI as a stable media ID.
                val item = MediaItem.Builder().setMediaId(UUID.randomUUID().toString()).setUri(uri)
                    .setMediaMetadata(metadata.build()).build()
                if (!next.sourceReady(staged)) return@launch
                if (!next.preview) {
                    publish()
                    if (!accepts(next)) return@launch
                }
                if (next.preview && next.gapless && Playback.gapless && wantsPlay && !interrupted &&
                    next.request.choice.base === order) {
                    next.join = TimelineJoin.append(active, item)
                    if (next.join != null) return@launch
                }
                val player = deck(network = uri.scheme == "https")
                next.player = player
                val listener = object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (staged !== next) return
                        if (playbackState == Player.STATE_ENDED) {
                            val saved = next.request.previousListen?.positionMs ?: position
                            if (next.request.resume && !next.restoringStream &&
                                (!hasSource || next.request.previousListen != null) && saved > 0L &&
                                next.alignmentAttempts == 0 && resumeTarget(saved, null, player.duration) == 0L) {
                                next.alignmentAttempts++
                                player.seekTo(0L)
                                return
                            }
                            fail(next, "此音源缺少可播放的内容，请重试", trackFailure = true)
                            return
                        }
                        if (playbackState != Player.STATE_READY) {
                            if (next.ready && next.preview) discard()
                            return
                        }
                        if (next.request.resume && !aligned(next, player)) return
                        next.ready = true
                        next.job?.cancel()
                        if (!next.preview) confirm(next)
                    }

                    override fun onPlayerError(exception: PlaybackException) {
                        if (staged === next) fail(next, playbackProblem(track, exception.errorCode),
                            trackPlaybackFailure(next.effectiveTrack, exception),
                            networkStall = streamInterrupted(exception))
                    }
                }
                next.listener = listener
                player.addListener(listener)
                val start = if (request.resume) request.previousListen?.positionMs ?: position else request.replayAt ?: 0L
                player.setMediaItem(item, start)
                player.prepare()
                delay(20_000)
                if (staged === next && !next.ready) fail(next, "音频缓冲超时，请重试", networkStall = true)
            } catch (_: TimeoutCancellationException) {
                if (staged === next) fail(next, "音源请求超时，请重试", networkStall = !next.checkingLocal)
            } catch (e: CancellationException) {
                if (staged === next && !next.ready) fail(next, "播放请求已取消，请重试", retryMatch = false)
                throw e
            } catch (e: Exception) {
                Log.w("Playback", "prepare failed: ${e.javaClass.simpleName}")
                val reason = (e as? IllegalStateException)?.message?.takeIf {
                    it.length <= 100 && it.any { c -> c in '\u4e00'..'\u9fff' } && "://" !in it
                }
                if (staged === next) fail(next, if (next.localMatch) "本机文件无法读取，请重试"
                    else reason ?: playbackProblem(track), e is TrackRestriction, grantFailure = e)
            }
        }
    }

    /** Do not release the old source while a quality change is still buffering the latest seek. */
    private fun aligned(candidate: Candidate, player: ExoPlayer): Boolean {
        // A failed live decoder leaves a real playback position. Treating it as
        // a stale startup snapshot could restart a shorter replacement at zero.
        val latest = if (candidate.restoringStream) position
            else resumeTarget(candidate.request.previousListen?.positionMs ?: position,
                if (hasSource && candidate.request.previousListen == null) active.currentPosition else null, player.duration)
        return when (alignmentDecision(latest, player.currentPosition, player.duration, active.isPlaying,
            candidate.alignmentAttempts)) {
            AlignmentDecision.CONFIRM -> true
            AlignmentDecision.REJECT -> {
                fail(candidate, "新音源无法同步到当前进度")
                false
            }
            AlignmentDecision.SEEK -> {
                candidate.alignmentAttempts++
                player.seekTo(latest)
                // A buffered in-place seek need not emit another state callback.
                player.playbackState == Player.STATE_READY && player.currentPosition == latest
            }
        }
    }

    /** A local scan can replace a document while paused. Recheck its permission and thumbnail
     * on revision changes. Online pictures never reload in response to local library edits.
     */
    private fun updateArtwork(track: Track, player: ExoPlayer) {
        artwork?.cancel()
        Playback.publishArtwork(this, null)
        val item = player.currentMediaItem ?: return
        val owner = Catalog.active.value ?: return
        val revisions = if (track.uri != null) localCoverRevision else flowOf(0)
        artwork = scope.launch {
            revisions.collectLatest { revision ->
                fun current() = isActive && active === player && order.current == track &&
                    player.currentMediaItem?.mediaId == item.mediaId && owner.isCurrentSession() &&
                    Playback.isCurrent(this@PlaybackService) && (track.uri == null || revision == localCoverRevision.value)
                try {
                    if (!current()) return@collectLatest
                    val image = notificationCover(this@PlaybackService, track)
                    if (!current()) return@collectLatest
                    val live = player.currentMediaItem ?: return@collectLatest
                    if (image != null || live.mediaMetadata.artworkData != null) {
                        val updated = live.mediaMetadata.buildUpon()
                            .setArtworkData(image, if (image == null) null else MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
                        player.replaceMediaItem(player.currentMediaItemIndex, live.buildUpon().setMediaMetadata(updated).build())
                    }
                    Playback.publishArtwork(this@PlaybackService, image?.let { NotificationArtwork(owner, track, revision, it) })
                } catch (e: RuntimeException) {
                    if (e is CancellationException) throw e
                    Log.w("Playback", "notification artwork: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun playbackProblem(track: Track?, code: Int? = null): String = when {
        track?.uri != null -> "本地文件无法读取或格式不支持，请重新选择"
        code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "网络连接失败，请检查网络后重试"
        code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "音频连接超时，请检查网络后重试"
        code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "音源已失效或不可用，请重试"
        else -> "无法加载音源，请检查网络或播放权限"
    }

    /** Reject only the indexed bytes. An ordinary catalogue request retains its choice,
     * position, quality and skip budget. No speculative failure can authorize a grant.
     */
    private fun fail(
        candidate: Candidate, reason: String, trackFailure: Boolean = false, retryMatch: Boolean = true,
        networkStall: Boolean = false, grantFailure: Throwable? = null
    ) {
        if (!accepts(candidate)) return
        discard()
        val track = candidate.request.choice.track
        if (retryMatch && candidate.request.canRetryOnline(candidate.localMatch)) {
            // Two occurrences can already be decoding the same file. Reject it for all
            // subsequent lookups, but let the surviving request try the catalogue once.
            Playback.matches.reject(track)
            if (candidate.preview && order.localOnly) return
            if (candidate.preview && (!Playback.preload.allowsNetwork(previewConditions) || !active.isPlaying)) {
                preparation.defer(track, buffering = Playback.preload.allowsNetwork(previewConditions))
                return
            }
            if (candidate.repairing) request(candidate.request.copy(onlineOnly = true), repairing = true,
                bufferRepair = candidate.bufferRepair, freshGrant = candidate.freshGrant)
            else request(candidate.request, candidate.preview)
            return
        }
        if (candidate.preview) return
        if (candidate.bufferRepair != null && hasSource) {
            // Give the original time to recover, but do not leave a dead stream waiting forever.
            if (candidate.bufferRepair.expired && waitingForStream()) return expireBuffer(reason)
            publish()
            return
        }
        val interruptedGrant = grantFailure != null && grantInterrupted(grantFailure)
        if ((networkStall || interruptedGrant) && running && staged == null && Playback.isCurrent(this)) {
            val repair = candidate.request.recovery(confirmed = false, local = candidate.localMatch,
                preference = candidate.preference)
            if (repair != null) {
                request(repair, repairing = true, freshGrant = repair.freshHandoverGrant(grantFailure))
                return
            }
        }
        failNavigation(candidate.request, reason, trackFailure && !candidate.localMatch && !candidate.request.localOnly)
    }

    /** A definitive song failure can arrive between transient loss and gain. Keep the
     * same navigation in the normal pending slot, without a decoder, job or new grant.
     * Queue edits still remap it and a pause or replacement can discard it. Only GAIN
     * may spend the next attempt, using the updated queue and existing skip budget.
     */
    private fun deferTrackFailure(request: Request, reason: String): Boolean {
        if (!awaitingFocus || desired.pendingPause || request.confirmedNavigation == null || staged != null) return false
        staged = Candidate(request, preload = false, repairing = false, bufferRepair = null,
            failureAwaitingFocus = reason)
        publish()
        return true
    }

    /** The caller has detached the failing candidate. Do not commit rejected rows, duplicate the
     * original skip signal, or carry a failed navigation's search over to an explicit retry.
     */
    private fun failNavigation(request: Request, reason: String, trackFailure: Boolean) {
        if (!running || staged != null || !Playback.isCurrent(this)) return
        val maySkip = trackFailure && !(SleepTimer.stops(this, playbackTurn) &&
            (request.automatic || request.resume))
        if (maySkip && deferTrackFailure(request, reason)) return
        val next = if (maySkip) request.afterTrackFailure(votes, desired) else null
        if (next != null) {
            this.request(next)
            return
        }
        failed = request.copy(navigation = null, reopening = false, manualSelection = false)
        if (request.automatic || request.resume && !hasSource) {
            note(if (request.automatic) PlaybackReason.HANDOFF_FAILED else PlaybackReason.STREAM_FAILED)
        }
        resumeEvent = null
        retryIntent = wantsPlay && !desired.pendingPause
        error = when {
            request.localOnly -> LOCAL_MATCH_PROBLEM
            request.resume && request.previousListen == null && hasSource && request.allowsQuality ->
                "音质切换失败，保留原音源。$reason"
            else -> reason
        }
        keepConfirmedIntent()
        publish()
        stopIfEmpty()
    }

    /** With the requested row gone, retain the old decoder's real intent. A failed selection
     * keeps its own retry intent, but cannot unpause a paused or still fading-out original.
     */
    private fun keepConfirmedIntent() {
        if (!hasSource || active.playbackState == Player.STATE_ENDED) {
            // ENDED keeps ExoPlayer's playWhenReady. Clear it before returning focus so a
            // seek back into the retained item cannot restart it. Keep retryIntent above.
            desired.request(false)
            output.pause(active, smooth = false)
        } else if (!interrupted && !output.continues(active)) desired.request(false)
    }

    private fun automaticContinuation(next: Candidate) = next.request.copy(
        signal = leaveSignal(automatic = true), navigation = NavigationAttempts(order.current?.navigationKey)
    )

    /** Media3 has changed items on the same audio sink. Close the old sample using its own
     * duration and position. While buffering, do not let the new clock overwrite that checkpoint.
     */
    private fun reachedBoundary(next: Candidate, endMs: Long) {
        next.promote()
        position = endMs.coerceAtLeast(0)
        priorPosition = null
        finishListening(position)
        next.request = automaticContinuation(next)
        tail.clear()
        cancelGenres()
        if (!confirmJoinedIfReady()) {
            publish()
            next.job = scope.launch {
                delay(20_000)
                if (crossing === next) fail(next, "音频缓冲超时，请重试", networkStall = true)
            }
        }
    }

    /** Commit exactly one confirmed successor. No play/pause, focus request, gain ramp or
     * player replacement is needed for an uninterrupted timeline transition.
     */
    private fun confirmJoinedIfReady(): Boolean {
        val next = crossing ?: return false
        val link = next.join ?: return false
        if (!accepts(next)) return false
        if (active.playbackState != Player.STATE_READY || active.playerError != null || !link.current(active)) {
            return false
        }
        staged = null
        next.job?.cancel()
        val request = next.request
        error = null
        failed = null
        change = request.change
        votes.confirm(order, request.choice, request.signal ?: 0.0)
        listening = Listening()
        playbackTurn = Playback.newTurn()
        confirmedQualityTarget = next.qualityTarget
        updateQueue(request.choice.confirm().withLocalGrant(next.localGrant))
        position = active.currentPosition.coerceAtLeast(0)
        committedQuality = next.reportedQuality
        confirmedPreference = next.preference
        recoveredTurn = request.recovered
        repairedStream = null
        cancelStallWait()
        streamRoute = next.openedRoute
        streamStarted = active.isPlaying
        automaticAttempts = request.confirmedNavigation
        localMatch = next.localMatch
        actualFormat = describeFormat()
        // A gapless transition reuses the previous deck even across local/online sources.
        active.setWakeMode(if (next.localMatch || request.choice.track.uri != null) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
        link.trim(active)
        advance.reset()
        analyzeTail()
        beginListening(position)
        publish()
        updateArtwork(checkNotNull(order.current), active)
        persist()
        return true
    }

    /** The new selection can be interrupted after READY, before its first positive
     * gain. Preserve the previous listen until beginListening confirms the new one.
     * A play-all replacement or a removed row must retire the fallback.
     */
    private fun retainLastListen(choice: Choice) {
        if (choice.base.index < 0 || choice.base.removingCurrent) {
            lastPlayed = null
        } else if (active.playbackState != Player.STATE_ENDED && Playback.lastPlayed(this, order)) {
            lastPlayed = LastPlayedRow(order.index, order.localOnly, if (hasSource) decoderPosition else position,
                listening.elapsedMs, listening.reported, listening.coverage(), listening.localHistoryOnly,
                listening.syncElapsedMs, listening.syncReported)
        }
    }

    /** Change the session and the public queue together, only after the latest deck is playable. */
    private fun confirm(candidate: Candidate) {
        val player = candidate.player ?: return
        if (!accepts(candidate)) return
        val previous = candidate.request.previousListen
        if (previous != null && (previous != Playback.headsetRow(this, order, lastPlayed) ||
                candidate.request.choice.index != previous.index || candidate.request.choice.base !== order)) {
            intent(false, smooth = false)
            return
        }
        candidate.listener?.let { player.removeListener(it) }
        candidate.listener = null
        staged = null
        val request = candidate.request
        val old = active
        val choice = request.choice
        finishListening()
        val transition = transitionDuration(
            Playback.smoothTransitions, request.automatic, request.resume, Playback.gapless, old.isPlaying,
            old.playbackState == Player.STATE_ENDED, choice.track.navigationKey == order.current?.navigationKey
        )
        if (previous != null) {
            change = TrackChange.SELECT
            playbackTurn = Playback.newTurn()
            position = player.currentPosition.coerceAtLeast(0)
            listening = previous.resumeListening()
            updateQueue(choice.confirm().withLocalGrant(candidate.localGrant))
        } else if (request.resume) {
            position = player.currentPosition.coerceAtLeast(0)
            listening.resetAnchor()
            if (candidate.localGrant != null) updateQueue(order.withLocalGrant(candidate.localGrant))
        } else {
            change = request.change
            retainLastListen(choice)
            votes.confirm(order, choice, request.signal ?: 0.0)
            listening = Listening()
            playbackTurn = Playback.newTurn()
            updateQueue(choice.confirm().withLocalGrant(candidate.localGrant))
            position = 0L
            // A manual replay commits its seek only after the new source is ready.
            if (request.replayAt != null && !request.automatic) seekRevision++
        }
        old.removeListener(events)
        ticker?.cancel()
        active = player
        bufferExpired = false
        tail.clear()
        advance.reset()
        confirmedQualityTarget = candidate.qualityTarget
        committedQuality = candidate.reportedQuality
        confirmedPreference = candidate.preference
        recoveredTurn = request.recovered || request.resume && recoveredTurn
        repairedStream = candidate.grantedRoute?.let { RepairedStream(it, listening.elapsedMs) }
        cancelStallWait()
        streamRoute = candidate.openedRoute
        streamStarted = false
        automaticAttempts = request.confirmedNavigation
        localMatch = candidate.localMatch
        actualFormat = describeFormat()
        // A successful grant retry may still fail before the decoder starts. Wait
        // for playback before allowing a separate, one-shot repair of that stream.
        events = Events(player, awaitingReconnectedPlayback = request.reopening && request.onlineOnly)
        player.addListener(events)
        session.setPlayer(Controls(player))
        if (wantsPlay) {
            if (candidate.repairing && candidate.localMatch && !request.onlineOnly) {
                resumeEvent = PlaybackReason.LOCAL_RECOVERED
            } else if (candidate.waitedForNetwork) resumeEvent = PlaybackReason.RECOVERED
        }
        if (desired.allowsResume && acquireFocus()) {
            output.transition(old, player, transition)
        } else {
            if (desired.allowsResume) focusDenied()
            output.settle()
            old.release()
            output.silenceDeck(player)
            if (!interrupted) output.abandon()
        }
        publish()
        // The artwork cache checks the public, confirmed track before accessing an online image.
        updateArtwork(checkNotNull(order.current), player)
        persist()
    }

    private fun discard() {
        val prior = staged ?: return
        // A failed or cancelled switch must not re-arm a pending write for the previous row.
        if (!prior.preview) confirmedQualityTarget = QualityTarget()
        prior.join?.let { link ->
            if (link.current(active)) {
                // A buffering successor was superseded after the previous item ended. Never
                // allow its decoder to start while another request is being resolved.
                active.stop()
                active.clearMediaItems()
            } else link.trim(active)
        }
        staged = null
        prior.job?.cancel()
        prior.player?.release()
    }

    private fun silence() {
        cancelStallWait()
        bufferExpired = false
        streamRoute = null
        streamStarted = false
        tail.clear()
        advance.reset()
        continuation.close()
        scrub.cancel()
        cancelGenres()
        artwork?.cancel()
        artwork = null
        committedQuality = ""
        confirmedPreference = ""
        recoveredTurn = false
        repairedStream = null
        automaticAttempts = null
        localMatch = false
        output.settle()
        output.abandon()
        actualFormat = ""
        ticker?.cancel()
        ticker = null
        priorPosition = null
        active.stop()
        active.clearMediaItems()
    }

    internal fun clearQueue() {
        SleepTimer.clear(this)
        Playback.forgetPlayback()
        restoringButton = false
        val mode = order.mode
        finishListening()
        discard()
        desired.request(false)
        silence()
        error = null
        failed = null
        listening = Listening()
        playbackTurn = 0L
        updateQueue(PlayQueue(mode = mode))
        position = 0L
        persist()
        publish()
        stopIfEmpty()
    }

    /** An idle decoder may still be the last player the user actually heard. Keep its
     * session for explicit retry across queue edits, without holding focus or a wake lock.
     * A cold selection, an unplayed successor or a different account cannot qualify.
     */
    private fun awaitingStreamRetry(): Boolean {
        if (!bufferExpired && !(streamStarted && active.playerError != null)) return false
        val retry = failed ?: return false
        return retry.resume && retry.previousListen == null && !retry.localOnly && retry.choice.track.uri == null &&
            retry.choice.index == order.index && retry.choice.track == order.current && Playback.lastPlayed(this, order)
    }

    private fun idleWithoutSession() = running && !restoringButton && staged == null && !hasSource && !awaitingStreamRetry()

    /** An invalid command, failed first song or cleared queue must not leave a foreground service running. */
    internal fun stopIfEmpty() {
        idleStop?.cancel()
        if (!idleWithoutSession()) return
        idleStop = scope.launch {
            delay(750)
            if (idleWithoutSession() && !Playback.waitingForRestore(this@PlaybackService)) {
                endSession()
            }
        }
    }

    /** Explicit exit preserves only the confirmed position. A later play must issue a fresh source request. */
    internal fun exitPlayback() = endSession(keepRetry = false)

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!running) return
        if (!wantsPlay && !Playback.waitingForRestore(this)) endSession() else persist()
    }

    private fun endSession(keepRetry: Boolean = true) {
        if (!running) return
        releaseSession(keepRetry)
        stopSelf()
    }

    /** stopSelf may leave controller bindings alive. Retire the engine now, once, before another session starts. */
    private fun releaseSession(keepRetry: Boolean) {
        if (!lifetime.close()) return
        SleepTimer.clear(this)
        val unconfirmedButton = restoringButton
        resumeEvent = null
        restoringButton = false
        foregroundBridge = false
        noticeCheck?.cancel()
        noticeCheck = null
        headset.close()
        finishListening()
        if (!unconfirmedButton) persist()
        desired.request(false)
        if (!keepRetry) failed = null
        discard()
        active.removeListener(events)
        silence()
        monitor.close()
        unregisterReceiver(headset)
        surfaces?.close()
        surfaces = null
        if (isSessionAdded(session)) removeSession(session)
        // Let Media3 invalidate pending artwork notifications while the retired session
        // is still alive. A later disconnect must not act on a replacement session.
        super.onUpdateNotification(session, false)
        session.release()
        active.release()
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        // A paused notification may already have detached from its foreground service.
        getSystemService(NotificationManager::class.java)?.cancel(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID)
        Playback.detach(this, queueOnly, votes)
        failed = null
        error = null
        retryIntent = false
        change = TrackChange.SELECT
        updateQueue(PlayQueue())
        position = 0L
        votes = ShuffleVotes()
        listening = Listening()
    }

    override fun onDestroy() {
        releaseSession(keepRetry = true)
        super.onDestroy()
    }
}
