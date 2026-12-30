package cn.flc.bk.player

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import cn.flc.bk.Catalog
import cn.flc.bk.HistoryConsent
import cn.flc.bk.NotificationArtwork
import cn.flc.bk.RestoreResult
import cn.flc.bk.commitChecked
import cn.flc.bk.commitOrRevert
import cn.flc.bk.importLock
import cn.flc.bk.isCloud
import cn.flc.bk.localContentUri
import cn.flc.bk.localCoverRevision
import cn.flc.bk.localMatchHash
import cn.flc.bk.matchedLocalAudio
import cn.flc.bk.publicMediaLabel
import cn.flc.bk.sameSongQueue
import cn.flc.bk.unavailable
import java.io.File
import java.io.FileNotFoundException
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Process-local identity stays inside the app. SystemUI only sees the display labels. */
internal data class RecentPlayback(val turn: Long, val index: Int, val title: String, val subtitle: String)

/** Main-thread command port. Only PlaybackService creates players and owns audio output. */
object Playback {
    internal val events = PlaybackEvents()
    private val mutable = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = mutable.asStateFlow()
    private val picture = MutableStateFlow<NotificationArtwork?>(null)
    internal val notificationArtwork = picture.asStateFlow()
    private val history = MutableSharedFlow<Pair<String, Track>>(extraBufferCapacity = 32)
    val listened: SharedFlow<Pair<String, Track>> = history.asSharedFlow()
    private val qualitySwitch = QualitySwitch(
        current = { qualityTarget() },
        writes = importLock,
        store = { previous, value ->
            withContext(Dispatchers.IO) {
                // A just-committed import can still be waiting to publish on the main looper.
                if (Catalog.prefs.playbackQuality() != previous) return@withContext false
                commitOrRevert(previous, value) { quality ->
                    Catalog.prefs.commitChecked { putString("quality", quality) }
                } == RestoreResult.SAVED
            }
        },
        applied = { reload -> if (reload) service?.reloadSource() else service?.optionsChanged() }
    )
    val quality = qualitySwitch.quality
    private val preloadSettings = MutableStateFlow(PreloadPolicy())
    internal val preloadPolicy = preloadSettings.asStateFlow()
    internal val preload get() = preloadSettings.value
    internal var smoothTransitions = true
        private set
    internal var gapless = false
        private set
    internal var skipTrailingSilence = true
        private set
    internal var restartOnPreviousNearEnd = false
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queueMessage = MutableStateFlow<QueueMessage?>(null)
    internal val queueMessages = queueMessage.asStateFlow()
    private var messageExpiry: Job? = null
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val disk = Dispatchers.IO.limitedParallelism(1)
    private lateinit var app: Application
    private lateinit var storage: Storage
    private lateinit var resolve: suspend (Track, String, Boolean) -> PlaybackSource
    private var session: PlaybackScope? = null
    internal val matches = LocalMatches()
    private val account get() = checkNotNull(session).owner
    private var generation = 0L
    private var turnSequence = 0L
    /** Only allocated on the main looper. Never reuse a turn after exit, login or an actual replay. */
    internal fun newTurn(): Long = ++turnSequence
    // File cleanup must see the paused queue before deciding which artwork is unused.
    private val ready = MutableStateFlow<PlaybackScope?>(null)
    internal val restoredScope = ready.asStateFlow()
    private val restored get() = ready.value != null
    private var starting = false
    private var ownerRef = WeakReference<PlaybackService>(null)
    private val service get() = ownerRef.get()
    private val commands = ArrayDeque<PlaybackService.() -> Unit>()
    private var saved = QueueSnapshot()
    private var pausedShuffle: ShufflePlan? = null
    private var saveError: String? = null
    private var lastFailure: PlaybackService.Retry? = null
    private var resumeTarget: ResumeTarget? = null
    private var volumeStore: PlayerVolumeStore? = null
    private val currentVolume = MutableStateFlow(PlayerVolume())
    internal val volume = currentVolume.asStateFlow()
    internal var volumeCurveEnabled = false
        private set
    internal val masterGain get() = currentVolume.value.gain(volumeCurveEnabled)

    /** Volume changes update only the active output. An idle player stays idle and
     * neither the system media volume nor the queue checkpoint follows the slider.
     */
    private fun changeVolume(next: PlayerVolume) {
        if (next == currentVolume.value) return
        currentVolume.value = next
        service?.volumeChanged(masterGain)
        volumeStore?.write(next)
    }

    internal fun setVolume(percent: Int) = changeVolume(currentVolume.value.adjust(percent))

    internal fun toggleMute() = changeVolume(currentVolume.value.toggle())

    internal fun setVolumeCurve(enabled: Boolean) {
        if (enabled == volumeCurveEnabled) return
        volumeCurveEnabled = enabled
        service?.volumeChanged(masterGain)
    }

    /** Defer restoration until Catalog supplies the account, including an explicit guest scope. */
    fun initialize(context: Application, resolver: suspend (Track, String, Boolean) -> PlaybackSource) {
        app = context
        PlaybackExit.observe(context, scope, state)
        resumeTarget = ResumeTarget(context)
        if (volumeStore == null) {
            volumeStore = PlayerVolumeStore(context).also { currentVolume.value = it.read() }
        }
        resolve = resolver
    }

    internal fun initialize(context: Application, resolver: suspend (Track, String) -> PlaybackSource) =
        initialize(context) { track, quality, _ -> resolver(track, quality) }

    /** Only the service's authorized single reconnect enters this path. */
    internal suspend fun reconnect(track: Track, quality: String) = resolve(track, quality, true)

    internal fun hasResumeTarget() = resumeTarget?.available() == true

    internal fun rememberPlayback(owner: PlaybackService, order: PlayQueue) {
        if (isCurrent(owner)) resumeTarget?.remember(account, order)
    }

    internal fun lastPlayed(owner: PlaybackService, order: PlayQueue) =
        isCurrent(owner) && commands.isEmpty() && resumeTarget?.permits(account, order) == true

    internal fun canResume(owner: PlaybackService, order: PlayQueue) =
        lastPlayed(owner, order) && Catalog.prefs.queueRestore() != QueueRestore.NONE

    /** Only an untargeted headset resume may use a different row. Keep the
     * account proof, source restriction and restore preference independent of
     * the optional clock. A system card stays bound to the displayed selection.
     */
    internal fun headsetRow(owner: PlaybackService, order: PlayQueue, row: LastPlayedRow?): LastPlayedRow? {
        if (row == null || !isCurrent(owner) || commands.isNotEmpty() || !row.matches(order) ||
            resumeTarget?.permits(account, order.tracks[row.index], row.localOnly) != true) return null
        return when (Catalog.prefs.queueRestore()) {
            QueueRestore.NONE -> null
            QueueRestore.QUEUE -> row.withoutProgress()
            QueueRestore.FULL -> row
        }
    }

    /** SystemUI can browse while a song is audible or after a cold, silent restore.
     * Never resolve a source, fetch art or publish the pending selection here.
     */
    internal fun recentPlayback(): RecentPlayback? {
        val active = Catalog.active.value ?: return null
        val current = mutable.value
        val track = current.current ?: return null
        if (!restored || session?.matches(active.owner, active.login) != true || !active.isCurrentSession() ||
            current.playbackTurn == 0L || current.pending != null || commands.isNotEmpty() ||
            Catalog.prefs.queueRestore() == QueueRestore.NONE ||
            resumeTarget?.permits(active.owner, track, current.localOnly) != true) return null
        return RecentPlayback(current.playbackTurn, current.currentIndex, track.title.publicMediaLabel() ?: return null,
            track.artist.publicMediaLabel() ?: track.album.publicMediaLabel() ?: "BetterKuGou")
    }

    /** An explicit play from the system card uses the same private service and focus
     * arbitration as a headset. Recheck the occurrence again when Android delivers it.
     */
    internal fun resumeRecent(context: Context, expected: RecentPlayback): Boolean {
        if (recentPlayback() != expected || mutable.value.playWhenReady || mutable.value.interrupted) return false
        service?.let { return it.handleResumeButton(toggle = false) }
        return startResume(context, SeekTarget(expected.turn, expected.index))
    }

    /** SystemUI may bind while the account is still loading. Reading a tile
     * never opens a session. Only the original, authorized occurrence can be
     * resumed, including the last heard row behind a silent selection.
     */
    internal fun tileCommand(): PlaybackTileCommand? {
        val scope = ready.value ?: return null
        val active = Catalog.active.value ?: return null
        if (!scope.matches(active.owner, active.login) || !active.isCurrentSession() || commands.isNotEmpty()) return null
        val state = mutable.value
        val owner = service
        val target = SeekTarget(state.playbackTurn, state.currentIndex)
        if (state.playWhenReady) {
            if (owner == null || !isCurrent(owner)) return null
            val action = when {
                state.interrupted -> TileAction.CANCEL_RESUME
                !state.playing && state.pending != null -> TileAction.CANCEL_WAIT
                else -> TileAction.PAUSE
            }
            return PlaybackTileCommand(scope, target, state.queueRevision, action, pending = state.pending)
        }
        if (state.interrupted || state.pending != null || state.current == null || state.playbackTurn == 0L) return null
        val index = if (owner != null) {
            owner.tileResumeIndex() ?: return null
        } else {
            val order = saved.order
            if (Catalog.prefs.queueRestore() == QueueRestore.NONE ||
                order.index != state.currentIndex || order.current != state.current) return null
            val proof = resumeTarget ?: return null
            if (proof.permits(active.owner, order)) order.index else {
                val heard = saved.lastPlayed?.takeIf { it.matches(order) } ?: return null
                if (!proof.permits(active.owner, order.tracks[heard.index], heard.localOnly)) return null
                heard.index
            }
        }
        return PlaybackTileCommand(scope, target, state.queueRevision, TileAction.PLAY, resumeIndex = index)
    }

    /** Recheck the exact action on the main thread. A stale pause cannot
     * become a play command or enqueue work for a later login.
     */
    internal fun executeTile(context: Context, expected: PlaybackTileCommand): Boolean {
        if (tileCommand() != expected) return false
        if (expected.action != TileAction.PLAY) return service?.pauseFromTile() == true
        service?.let { return it.handleResumeButton(toggle = false) }
        val previous = expected.resumeIndex.takeIf { it != expected.selected.index }
        return startResume(context, expected.selected, previous)
    }

    private fun startResume(context: Context, selected: SeekTarget, previous: Int? = null): Boolean {
        val command = Intent(context, PlaybackService::class.java).setAction(RESUME_BUTTON)
            .putExtra(RECENT_TURN, selected.turn).putExtra(RECENT_INDEX, selected.index)
        if (previous != null) command.putExtra(TILE_PREVIOUS_INDEX, previous)
        return try {
            context.startForegroundService(command) != null
        } catch (e: IllegalStateException) {
            Log.w("Playback", "system resume unavailable: ${e.javaClass.simpleName}")
            false
        } catch (e: SecurityException) {
            Log.w("Playback", "system resume denied: ${e.javaClass.simpleName}")
            false
        }
    }

    /** The receiver and playback commands share the main looper. Let an attached
     * service decide even when it vetoes a stale key. Never start a second restore
     * over an already queued app command.
     */
    internal fun handleLiveResumeButton(toggle: Boolean): Boolean {
        val owner = service ?: return waitingForService()
        owner.handleResumeButton(toggle)
        return true
    }

    internal fun forgetPlayback() { resumeTarget?.clear() }

    fun setOptions(
        preload: Boolean, smooth: Boolean, unmeteredOnly: Boolean = true, saveBattery: Boolean = true,
        gapless: Boolean = false, restartOnPreviousNearEnd: Boolean = false, skipTrailingSilence: Boolean = true
    ) = setOptions(PlaybackOptions(PreloadPolicy(preload, unmeteredOnly, saveBattery), smooth, gapless,
        restartOnPreviousNearEnd, Catalog.prefs.playbackQuality(), skipTrailingSilence, volumeCurveEnabled))

    internal fun setOptions(options: PlaybackOptions) {
        setVolumeCurve(options.volumeCurveEnabled)
        preloadSettings.value = options.preload
        smoothTransitions = options.smooth
        gapless = options.gapless
        skipTrailingSilence = options.skipTrailingSilence
        restartOnPreviousNearEnd = options.restartOnPreviousNearEnd
        val changed = qualitySwitch.restore(options.quality)
        service?.optionsChanged()
        if (changed) service?.reloadSource()
    }

    /** A menu may still be displaying the previous frame. Capture before its coroutine runs. */
    internal fun qualityTarget(shown: PlaybackState? = null): QualityTarget? {
        val live = mutable.value
        if (shown != null && (shown.playbackTurn != live.playbackTurn || shown.currentIndex != live.currentIndex ||
                shown.pending !== live.pending)) return null
        return service?.takeIf(::isCurrent)?.qualityTarget
    }

    /** A dismissed menu cannot cancel an accepted device preference. */
    suspend fun chooseQuality(value: String) = scope.async { qualitySwitch.choose(value) }.await()

    internal suspend fun chooseQuality(value: String, target: QualityTarget?) =
        scope.async { qualitySwitch.choose(value, target) }.await()

    internal fun heard(owner: PlaybackService, track: Track) {
        if (service === owner && restored && !history.tryEmit(account to track)) {
            Log.w("Playback", "recent history consumer unavailable")
        }
    }

    /** Stop the previous account immediately. A late disk read cannot overwrite the new scope. */
    fun setScope(scope: String, login: Any? = null) {
        val next = scope.ifBlank { "guest" }
        if (session != null) {
            if (session?.matches(next, login) == true) return
            exitPlayback()
        }
        events.clear()
        session = PlaybackScope(next, login)
        matches.reset()
        load()
    }

    /** Room has published a replacement index. Never start an idle service to invalidate a preview. */
    internal fun localIndexChanged() {
        matches.reset()
        service?.localIndexChanged()
    }

    /** The account client can be retired before the main-thread login collector runs. */
    internal fun isCurrent(owner: PlaybackService): Boolean {
        val active = Catalog.active.value ?: return false
        return restored && service === owner && session?.matches(active.owner, active.login) == true &&
            active.isCurrentSession()
    }

    /** A frame read on the application's main looper must never start playback or publish a tick. */
    internal fun lyricPosition(clock: LyricClock): Long? {
        val owner = service ?: return null
        return if (isCurrent(owner)) owner.lyricPosition(clock) else null
    }

    /** An old service cannot accrue online time for an incoming account, even before teardown. */
    internal fun historyConsent(owner: PlaybackService, track: Track): HistoryConsent? {
        val active = Catalog.active.value ?: return null
        if (!restored || service !== owner || session?.matches(active.owner, active.login) != true) return null
        return active.historySync?.consent(track)
    }

    private fun load() {
        val token = ++generation
        val key = MessageDigest.getInstance("SHA-256").digest(account.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = Storage(app.noBackupFilesDir, key, Catalog.prefs.queueRestore())
        storage = file
        ready.value = null
        saved = QueueSnapshot()
        pausedShuffle = null
        lastFailure = null
        saveError = null
        picture.value = null
        mutable.value = PlaybackState()
        scope.launch {
            val (snapshot, problem, plan) = withContext(disk) {
                val (queue, issue) = try {
                    file.read() to null
                } catch (_: FileNotFoundException) {
                    QueueSnapshot() to null
                } catch (_: NewerQueueVersion) {
                    QueueSnapshot() to "队列来自更新版本，已保留原文件"
                } catch (e: Exception) {
                    Log.w("Playback", "restore failed: ${e.javaClass.simpleName}")
                    QueueSnapshot() to "无法恢复已保存的队列，请重新选歌"
                }
                Triple(queue, issue, queue.planShuffle())
            }
            if (generation != token) return@launch
            saved = snapshot
            pausedShuffle = plan
            mutable.value = snapshot.asPaused(plan).copy(error = problem,
                playbackTurn = if (snapshot.order.current != null) newTurn() else 0L)
            // A cold media-button waiter runs immediately on the main thread. It must
            // see the confirmed row in the service before it can resume or release it.
            service?.let { restoreService(it, null) }
            ready.value = session
            flush()
        }
    }

    /** The serialized disk dispatcher owns the queue key and writes only tiny progress updates while playing. */
    private class Storage(directory: File, key: String, mode: QueueRestore) {
        private val recovery = QueueRecovery(mode)
        private val queue = AtomicFile(File(directory, "queue-$key.json"))
        private val checkpoint = AtomicFile(File(directory, "position-$key.json"))
        private var written: PlayQueue? = null
        private var preferences: VoteSnapshot? = null
        private var localHistoryOnly = false
        private var syncReported = false
        private var lastPlayed: LastPlayedRow? = null
        private var version = ""
        private var fromNewerApp = false

        fun read(): QueueSnapshot {
            val json = queue.openRead().bufferedReader().use { it.readText() }
            val progress = try {
                checkpoint.openRead().bufferedReader().use { it.readText() }
            } catch (_: java.io.IOException) {
                // Missing or damaged progress still leaves a complete queue.
                null
            }
            return try {
                // Decode even for NONE so an unsupported format stays protected against writes.
                recovery.open(QueueSnapshot.decode(json, progress))
            } catch (e: NewerQueueVersion) {
                fromNewerApp = true
                throw e
            }
        }

        fun write(confirmed: QueueSnapshot, verify: Boolean) {
            if (fromNewerApp) throw NewerQueueVersion()
            val snapshot = recovery.forStorage(confirmed) ?: run {
                check(!verify)
                return
            }
            // Losing a checkpoint must never undo a privacy boundary or an online claim.
            val updated = verify || written !== snapshot.order || preferences != snapshot.votes ||
                localHistoryOnly != snapshot.localHistoryOnly || syncReported != snapshot.syncReported ||
                lastPlayed != snapshot.lastPlayed
            val next = if (updated) UUID.randomUUID().toString() else version
            val file = if (updated) queue else checkpoint
            val data = if (updated) snapshot.encode(next) else snapshot.encodeProgress(next)
            val bytes = data.toByteArray()
            val out = file.startWrite()
            try {
                out.write(bytes)
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
            if (verify) {
                // AtomicFile can log a failed rename. Confirm this claim before any external write.
                file.openRead().use { input ->
                    val buffer = ByteArray(8192)
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = input.read(buffer, 0, minOf(buffer.size, bytes.size - offset))
                        check(count > 0 && (0 until count).all { buffer[it] == bytes[offset + it] })
                        offset += count
                    }
                    check(input.read() == -1)
                }
            }
            version = next
            written = snapshot.order
            preferences = snapshot.votes
            localHistoryOnly = snapshot.localHistoryOnly
            syncReported = snapshot.syncReported
            lastPlayed = snapshot.lastPlayed
        }
    }

    /** Write in request order and let AtomicFile retain the previous snapshot on low-storage failure. */
    internal fun save(owner: PlaybackService, snapshot: QueueSnapshot, heard: Track?, claim: HistoryConsent?) {
        if (service !== owner || !restored || snapshot == saved && saveError == null) return
        saved = snapshot
        val token = generation
        val file = storage
        val sync = Catalog.active.value?.takeIf { session?.matches(it.owner, it.login) == true }?.historySync
        val ticket = if (claim != null && heard != null && snapshot.canSync(heard))
            sync?.ticket(heard, System.currentTimeMillis() / 1000L, claim) else null
        scope.launch {
            val error = withContext(disk) {
                try {
                    file.write(snapshot, verify = ticket != null)
                    null
                } catch (_: NewerQueueVersion) {
                    "已保留更新版本的播放队列，当前会话仅在内存中保存"
                } catch (e: Exception) {
                    Log.w("Playback", "snapshot failed: ${e.javaClass.simpleName}")
                    "播放进度保存失败，请检查存储空间"
                }
            }
            if (generation != token) return@launch
            if (error == null && ticket != null) sync?.committed(ticket)
            val previousError = saveError
            saveError = error
            if (error != null || mutable.value.error == previousError) {
                mutable.value = mutable.value.copy(error = error)
            }
        }
    }

    /** Start on the service looper. Local index and catalogue lookups dispatch their own IO.
     * A timed-out lookup must not consume the online request's timeout or bypass its budget.
     */
    internal suspend fun source(
        track: Track, quality: String, checkLocal: Boolean, localOnly: Boolean = false,
        freshConnection: Boolean = false, allowNetwork: suspend () -> Boolean
    ): PlaybackSource? {
        if (!localOnly && track.uri != null) return withTimeout(20_000) {
            withContext(Dispatchers.IO) { localSource(track, track.uri) }
        }
        return catalogueSource(track, quality, checkLocal,
            lookup = { withTimeoutOrNull(20_000) { matchedLocalAudio(it) } },
            allowNetwork = allowNetwork,
            resolve = { song, target -> withTimeout(20_000) { resolve(song, target, freshConnection) } },
            localOnly = localOnly)
    }

    /** A restored queue can retain an old grant after reselecting the same local file. */
    private suspend fun localSource(track: Track, original: String): PlaybackSource {
        val replacement = try {
            Catalog.db.currentLocalUri(track)?.takeIf(::localContentUri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Playback", "local grant lookup failed: ${e.javaClass.simpleName}")
            null
        }
        return PlaybackSource(replacement ?: original)
    }

    internal fun publish(owner: PlaybackService, value: PlaybackState) {
        if (service === owner && restored) {
            if (!value.sessionActive || value.current != mutable.value.current) picture.value = null
            queueMessage.value?.let { message ->
                val expected = message.expected
                if (expected != null && (!expected.sameSongQueue(value) || value.failed != null ||
                        message.deferred && !message.canFinish(value))) clearQueueMessage()
            }
            mutable.value = if (saveError != null && value.error == null) value.copy(error = saveError) else value
        }
    }

    /** Only expose the current player's sanitized artwork, separately from position ticks. */
    internal fun publishArtwork(owner: PlaybackService, image: NotificationArtwork?) {
        if (!isCurrent(owner)) return
        val confirmed = mutable.value
        if (image == null || confirmed.sessionActive &&
            image.current(Catalog.active.value, confirmed.current, localCoverRevision.value)) picture.value = image
    }

    /** Give the new service the very proposals already visible on the paused capsule. */
    private fun restoreService(owner: PlaybackService, retry: PlaybackService.Retry?) {
        owner.restore(saved, retry, pausedShuffle)
        pausedShuffle = null
    }

    internal fun attach(owner: PlaybackService) {
        picture.value = null
        ownerRef = WeakReference(owner)
        starting = false
        if (restored) restoreService(owner, lastFailure)
        lastFailure = null
        flush()
    }

    /** A short-lived queue edit never started a new listen. Keep a menu opened after
     * the edit valid across idle release, but always retire a real player or candidate.
     */
    internal fun detach(owner: PlaybackService, queueOnly: Boolean, votes: ShuffleVotes) {
        if (service !== owner) return
        picture.value = null
        ownerRef.clear()
        lastFailure = owner.retry()
        val previous = mutable.value
        pausedShuffle = votes.plan(saved.order)
        mutable.value = saved.asPaused(pausedShuffle).copy(
            seekRevision = previous.seekRevision, queueRevision = previous.queueRevision,
            playbackTurn = when {
                saved.order.current == null -> 0L
                queueOnly && previous.current == saved.order.current && previous.currentIndex == saved.order.index ->
                    previous.playbackTurn
                else -> newTurn()
            },
            failed = lastFailure?.request?.choice?.track,
            error = lastFailure?.reason ?: saveError
        )
    }

    internal fun waitingForRestore(owner: PlaybackService) =
        service === owner && !restored && commands.isNotEmpty()

    internal fun waitingForService() = starting && commands.isNotEmpty()

    /** Never start a service just to stop it. The confirmed snapshot remains available to the capsule. */
    fun exitPlayback() {
        clearQueueMessage()
        forgetPlayback()
        commands.clear()
        starting = false
        lastFailure = null
        val owner = service
        if (owner != null) owner.exitPlayback()
        else if (mutable.value.failed != null) mutable.value = mutable.value.copy(failed = null, error = saveError)
    }

    /** Dismiss an empty player's failure without starting a service or changing any confirmed queue. */
    internal fun dismissFirstFailure(target: Track) {
        if (mutable.value.firstFailure !== target) return
        val owner = service
        if (owner != null) owner.dismissFirstFailure(target)
        else if (lastFailure?.request?.choice?.track === target) {
            lastFailure = null
            mutable.value = mutable.value.copy(failed = null, error = saveError)
        }
    }

    internal fun retryFirstFailure(target: Track) {
        if (mutable.value.firstFailure === target) send { retryLoad(target) }
    }

    /** No large playlist, account data or media URI travels through intent extras or Binder. */
    private fun send(command: PlaybackService.() -> Unit) {
        commands.add(command)
        flush()
    }

    private fun flush() {
        val owner = service
        if (owner == null) {
            if (starting || commands.isEmpty()) return
            starting = true
            try {
                checkNotNull(app.startService(Intent(app, PlaybackService::class.java)))
            } catch (e: IllegalStateException) {
                starting = false
                commands.clear()
                Log.w("Playback", "service unavailable: ${e.javaClass.simpleName}")
                mutable.value = mutable.value.copy(error = "请在应用前台重新开始播放")
            }
            return
        }
        if (!restored) return
        while (commands.isNotEmpty()) commands.removeFirst().invoke(owner)
        owner.stopIfEmpty()
    }

    fun play(track: Track) = send { select(track) }

    /** An offline directory entry is a catalogue identity, not a file grant. Verify again
     * inside the same login even if a cold service has to finish restoring its queue first.
     */
    internal fun playLocalMatch(track: Track) {
        val owner = session ?: return
        val selectionScope = Catalog.active.value ?: return
        if (!selectionScope.isCurrentSession() || !owner.matches(selectionScope.owner, selectionScope.login) ||
            track.localMatchHash() == null) return
        send {
            if (Playback.session === owner && selectionScope.isCurrentSession() && Playback.isCurrent(this)) {
                selectLocalMatch(track)
            }
        }
    }

    fun playAll(tracks: List<Track>, index: Int = 0) {
        if (index !in tracks.indices) return
        val queue = tracks.toList()
        send { replace(queue, index) }
    }
    fun playAt(index: Int) = send { selectAt(index) }
    fun enqueueNext(track: Track) = send { enqueue(listOf(track)) }

    /** Send a multi-selection as one queue edit and one persistence request, even across service startup. */
    fun enqueueNext(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val batch = tracks.toList()
        send { enqueue(batch) }
    }
    fun cancelNext(track: Track) = send { unqueue(track) }
    fun remove(index: Int) = send { removeRow(index) }

    /** A library menu may start an idle service. Check both the login and the queue again
     * when the service receives the edit, before interpreting a position or a priority.
     */
    private fun editFromSong(expected: PlaybackState, edit: PlaybackService.(PlaybackState) -> Unit) {
        val owner = session ?: return
        val active = Catalog.active.value ?: return
        if (!restored || waitingForService() || !active.isCurrentSession() ||
            !owner.matches(active.owner, active.login) || !expected.sameSongQueue(mutable.value)) return
        send {
            val live = mutable.value
            if (Playback.session === owner && Playback.isCurrent(this) && expected.sameSongQueue(live)) {
                edit(live)
            }
        }
    }

    /** Use the actual queued occurrence, even when the library row was a recording alias. */
    internal fun cancelNext(track: Track, expected: PlaybackState) {
        val slot = expected.upcoming.indexOfFirst { it === track }
        if (slot < 0) return
        editFromSong(expected) { live -> unqueue(live.upcoming[slot]) }
    }

    internal fun remove(index: Int, expected: PlaybackState) {
        if (index !in expected.queue.indices) return
        if (index == expected.currentIndex || expected.failed != null)
            editFromSong(expected) { removeRow(index) }
        else editQueue(expected, QueueEdit.Remove(index))
    }

    private fun clearQueueMessage() {
        messageExpiry?.cancel()
        messageExpiry = null
        queueMessage.value = null
    }

    /** Only one undo can be live. Rotation does not restart its timer, and rendering
     * delays cannot extend the validity of a gesture after an account or queue change.
     */
    private fun queueNotice(text: String, expected: PlaybackState? = null, undo: QueueEdit.Undo? = null,
                            deferred: Boolean = false) {
        clearQueueMessage()
        val timeout = if (undo != null || deferred) 5000L else 2000L
        val event = QueueMessage(text, expected, undo, deferred, SystemClock.elapsedRealtime() + timeout)
        queueMessage.value = event
        messageExpiry = scope.launch {
            delay(timeout)
            if (queueMessage.value !== event) return@launch
            queueMessage.value = null
            if (deferred && expected != null && event.canFinish(mutable.value)) {
                editFromSong(expected) { live ->
                    if (event.canFinish(live)) finishCurrentRemoval()
                }
            }
        }
    }

    internal fun undoQueue(event: QueueMessage) {
        if (event !== queueMessage.value || !event.actionable || SystemClock.elapsedRealtime() >= event.until) return
        clearQueueMessage()
        val expected = event.expected ?: return
        if (!expected.sameSongQueue(mutable.value)) return
        if (event.deferred) queueNotice("已撤销")
        else event.undo?.let { editQueue(expected, it) }
    }

    /** A horizontal gesture only inserts a priority turn. Unlike explicit play-next,
     * it never selects an initial song when a queue has not been created.
     */
    internal fun swipeNext(track: Track) {
        val expected = mutable.value
        val owner = session ?: return
        if (track.unavailable || track.id.isBlank() || track.isCloud && !track.id.startsWith("cloud:${owner.owner}:")) return
        if (expected.current == null) return queueNotice("请先选择歌曲播放")
        val position = expected.upcoming.indexOfFirst { it.queueRecording == track.queueRecording }
        if (position >= 0) {
            // Preserve an existing undo on a duplicate swipe.
            if (queueMessage.value?.actionable != true) queueNotice("已在插播队列 · 第 ${position + 1} 首")
            return
        }
        editQueue(expected, QueueEdit.Insert(track))
    }

    /** Validate twice. In particular, an old swipe must not remove a newly selected
     * current row. The live row stays audible during its five-second grace period.
     */
    internal fun editQueue(expected: PlaybackState, action: QueueEdit) {
        val current = mutable.value
        if (!expected.sameSongQueue(current) || current.current == null || current.failed != null ||
            waitingForService()) return queueNotice("队列已变化或正在准备，请稍后重试")
        if (action is QueueEdit.Remove && action.index == current.currentIndex) {
            queueNotice("5 秒后移除当前歌曲", current, deferred = true)
            return
        }
        editFromSong(current) {
            val undo = applyQueueEdit(action) ?: return@editFromSong
            val after = mutable.value
            if (action is QueueEdit.Undo) queueNotice("已撤销")
            else queueNotice(after.editMessage(action), after, undo)
        }
    }

    fun clear() = send { clearQueue() }
    fun next() = send { navigate(1) }
    fun previous() = send { navigate(-1) }
    fun toggle() = send { togglePlaying() }
    fun seek(ms: Long) = send { seekPosition(ms) }

    /** The lyric play button explicitly requests playback. An ordinary double-tap remains seek only. */
    internal fun playFrom(target: SeekTarget, ms: Long) {
        val owner = session ?: return
        val live = mutable.value
        if (live.pending != null || !target.matches(live.playbackTurn, live.currentIndex)) return
        send {
            if (Playback.session === owner && Playback.isCurrent(this)) playLyric(target, ms)
        }
    }

    internal fun setTimer(target: SeekTarget, minutes: Int) {
        service?.takeIf(::isCurrent)?.scheduleStop(target, minutes)
    }

    /** Dragging a restored, paused queue must never start a service. Only its explicit
     * commit may do that. A running service grants a short-lived hold on natural handoff.
     */
    internal fun beginScrub(target: SeekTarget, revision: Long): ScrubGuard.Drag? =
        service?.takeIf(::isCurrent)?.beginScrub(target, revision)

    internal fun endScrub(drag: ScrubGuard.Drag, position: Long?) {
        service?.takeIf(::isCurrent)?.endScrub(drag, position)
    }

    /** The UI may still be drawing the previous frame. Reject it before starting an idle
     * service and recheck on delivery, since queued commands can change the confirmed item.
     */
    internal fun seekFrom(target: SeekTarget, ms: Long) {
        val live = mutable.value
        if (!target.matches(live.playbackTurn, live.currentIndex)) return
        val active = Catalog.active.value ?: return
        if (!active.isCurrentSession() || session?.matches(active.owner, active.login) != true) return
        send { seekPosition(ms, target) }
    }

    fun cycleMode() = modeCommand(null)
    fun selectMode(mode: PlayMode) = modeCommand(mode)

    /** An earlier queued selection or a restoring snapshot can change the apparent mode.
     * Only skip an idle no-op when we already know the final value. Recheck the account
     * on delivery, including a client retired before the login collector can clear commands.
     */
    private fun modeCommand(mode: PlayMode?) {
        val owner = session ?: return
        val active = Catalog.active.value ?: return
        if (!active.isCurrentSession() || !owner.matches(active.owner, active.login)) return
        if (restored && commands.isEmpty() && mode == mutable.value.mode) return
        send {
            if (Playback.session === owner && Playback.isCurrent(this)) changeMode(mode)
        }
    }

    fun retry() = send { retryLoad() }
    fun reloadCurrent() = send { reloadSource() }
}
