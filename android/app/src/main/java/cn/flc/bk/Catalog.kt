package cn.flc.bk

import android.app.Application
import android.net.Uri
import cn.flc.bk.lyrics.lyricPolicy
import androidx.room.Room
import cn.flc.bk.player.Playback
import cn.flc.bk.player.PlaybackSource
import cn.flc.bk.player.Track
import cn.flc.bk.player.initializePlaybackOptions
import cn.flc.bk.player.playbackOptions
import cn.flc.bk.widget.refreshIdleWidget
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.security.MessageDigest
import uniffi.bk_core.ApiException
import uniffi.bk_core.ArtistCredit
import uniffi.bk_core.BkClient
import uniffi.bk_core.CloudTrack
import uniffi.bk_core.Playback as ApiPlayback
import uniffi.bk_core.Track as ApiTrack

class BKApplication : Application() {
    internal val updates by lazy {
        createAppUpdates(this, Catalog.prefs, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    }

    override fun onCreate() {
        super.onCreate()
        Playback.initialize(this, Catalog::resolve)
        Catalog.start(this)
    }
}

fun ApiTrack.toSong(): Track {
    check(!unavailable) { "此条目仅可在原歌单查看" }
    return Track("kg:$hash:$albumAudioId:$albumId", title, artist, album, cover,
        durationMs, hash = hash, albumId = albumId, audioId = albumAudioId, privilege = privilege, fileId = fileId,
        artists = creditedArtists(artistCredits.map { SongArtist(it.name, it.id) }), vip = vip)
        .withSongPage(officialPage)
}

/** An explicit shield marker is a position in this public collection only. It has no
 * catalogue identity and must not enter a queue, favorite, write request or complete snapshot.
 */
internal fun ApiTrack.publicRow(globalId: String): Track {
    check(publicPlaylistId(globalId)) { "公开歌单编号无效" }
    if (unavailable) {
        check(safeId(fileId) && hash.isEmpty() && albumAudioId.isEmpty()) { "无法确认受限歌单条目" }
        return Track("restricted:$globalId:$fileId", "此条目暂不可用")
    }
    val song = toSong()
    return if (safeId(fileId)) song.asPlaylistRow() else song
}

internal val Track.unavailable get() = id.startsWith("restricted:")
internal fun List<Track>.playableRows() = if (none { it.unavailable }) this else filterNot { it.unavailable }

fun Track.toApi(): ApiTrack {
    check(!unavailable) { "此条目暂不可用" }
    return ApiTrack(hash.orEmpty(), albumId, audioId, title, artist, album, artwork, durationMs, privilege,
        fileId, artists.map { ArtistCredit(it.name, it.id) }, vip)
}

val Track.isCloud get() = id.startsWith("cloud:")

/** A non-playable grant never supplies a decoder URL. Only the catalogue
 * distinguishes a restriction on this recording from a general denial.
 */
internal fun ApiPlayback.toPlaybackSource(cloud: Boolean): PlaybackSource {
    if (access == "preview" && url.isEmpty()) throw cn.flc.bk.player.PreviewOnlySource()
    if (access == "restricted" && !cloud && url.isEmpty() && quality.isEmpty()) {
        throw cn.flc.bk.player.RestrictedTrackSource()
    }
    check(access == "full" && url.startsWith("https://")) { "暂无可用的完整音源，请稍后重试" }
    return PlaybackSource(url, quality)
}

/** Account playlists may list the same recording twice under distinct file IDs. */
internal fun Track.asPlaylistRow(): Track {
    if (!id.startsWith("kg:") || fileId.isBlank() || fileId == "0") return this
    return copy(id = "$recordingId:entry:$fileId")
}

internal val Track.recordingId get() = if (id.startsWith("kg:")) id.substringBefore(":entry:") else id

/** Validate the same identity that toSong put in the queue. A playlist occurrence is
 * irrelevant but a different album, catalogue ID or recording must never share a lookup.
 */
internal fun Track.catalogueRequest(): Track? {
    if (!canOpenCatalogue() || cloudAudioId.isNotBlank() || cloudName.isNotBlank()) return null
    fun optionalId(value: String) = value.isEmpty() || value == "0" || safeId(value)
    if (!optionalId(albumId) || !optionalId(audioId) || !hash.isNullOrEmpty() && libraryHash == null) return null
    if (!recordingId.equals("kg:${hash.orEmpty()}:$audioId:$albumId", ignoreCase = true)) return null
    val canonical = libraryHash.orEmpty()
    val audio = audioId.takeUnless { it == "0" }.orEmpty()
    val album = albumId.takeUnless { it == "0" }.orEmpty()
    // Do not send artwork, display fields, owner-specific playlist IDs or a privilege guess.
    return Track("kg:$canonical:$audio:$album", "", hash = canonical, audioId = audio, albumId = album)
}

internal class ActiveScope(val owner: String, val login: Login?, application: Application) {
    fun isCurrentSession() = Catalog.active.value === this && Account.client === login?.client
    val historyPreference = historyFor(this)
    val historySync get() = historyPreference.takeIf { login != null }
    val localAudio = LocalMusicIndex(application, this)
    private var offline = false
    private val reconnections = MutableStateFlow(0L)
    val imageRequests = reconnections.asStateFlow()

    /** Called on the main thread. Repeated capability signals and rotations are not reconnects. */
    fun onNetwork(online: Boolean) {
        if (!isCurrentSession()) return
        if (online && offline) {
            covers.reconnected()
            reconnections.update { it + 1 }
        }
        offline = !online
    }

    val covers = CatalogueCovers(current = { isCurrentSession() }) { songs ->
        Catalog.anonymous(this) { trackCovers(songs.map { it.toApi() }) }
    }

    fun close() {
        localAudio.close()
        covers.close()
        historyPreference.close()
    }
}

object Catalog {
    private lateinit var app: Application
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    val prefs by lazy { app.getSharedPreferences("preferences", 0) }
    val db by lazy {
        Room.databaseBuilder(app, MusicDb::class.java, "library.db")
            .addMigrations(guestHistoryMigration, cloudMigration, artistMigration, localIndexMigration,
                songPageMigration).build().library()
    }
    private val revision = MutableStateFlow(0)
    val lyricRevision = revision.asStateFlow()
    /** Subsequent edits already own importLock and use the preferences loaded at startup. */
    fun applyPlaybackOptions() = Playback.setOptions(prefs.playbackOptions())
    private val installation = InstallationId({ prefs.getString("device", null) }) {
        prefs.edit().putString("device", it).commit()
    }
    val guest by lazy { BkClient(installation.get()) }

    internal val registration by lazy {
        val records = RegistrationFile(app.noBackupFilesDir)
        DeviceRegistration(
            scope, records::read, records::save,
            applyRecord = { guest.useRegistration(it) },
            now = android.os.SystemClock::elapsedRealtime,
            onRecovered = { Account.restore(app, recovering = true) { guest } },
            request = { guest.registerDevice() }
        )
    }

    private val identity = MutableStateFlow<ActiveScope?>(null)
    internal val active = identity.asStateFlow()
    val owner get() = active.value?.owner

    /** Load credentials off the main thread. A failed library load must not disable the local player. */
    fun start(application: Application) {
        app = application
        ArtworkCache.observe(app, scope)
        scope.launch(Dispatchers.Main) {
            // Even a headless process must apply the initial policy before restoring or draining commands.
            initializePlaybackOptions({ prefs.playbackOptions() }, Playback::setOptions)
            try {
                withContext(Dispatchers.IO) {
                    registration.restore(identityAvailable = runCatching { installation.get() }.isSuccess)
                    if (Account.restore(app) { guest }) registration.expectReceipt()
                }
            } catch (e: LinkageError) {
                android.util.Log.w("Catalog", "native: ${e.javaClass.simpleName}")
            } catch (e: IllegalStateException) {
                android.util.Log.w("Catalog", "identity: ${e.javaClass.simpleName}")
            }
            Account.login.collect { login ->
                val key = login?.profile?.userId?.let { digest(it.toByteArray()) } ?: "guest"
                identity.value?.close()
                Playback.setScope(key, login)
                val active = ActiveScope(key, login, app)
                identity.value = active
                active.localAudio.start()
                refreshIdleWidget(app)
                active.historyPreference.restore()
                revision.update { it + 1 }
            }
        }
        scope.launch {
            Playback.listened.collect { (key, song) ->
                try {
                    db.save(listOf(Entry("$key:recent", System.currentTimeMillis(), song.copy(id = song.recordingId))))
                } catch (e: android.database.SQLException) {
                    android.util.Log.w("Library", "recent: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    /** Translate typed native failures without disclosing credentials or temporary URLs. */
    suspend fun <T> request(session: BkClient? = active.value?.login?.client, block: suspend BkClient.() -> T): T = withContext(Dispatchers.IO) {
        if (session !== Account.client) throw CancellationException("Account changed")
        try {
            val result = (session ?: guest).block()
            if (session !== Account.client) throw CancellationException("Account changed")
            result
        } catch (e: ApiException) {
            if (session !== Account.client) throw CancellationException("Account changed")
            val reason = when (e) {
                is ApiException.Network -> "无法连接酷狗，请检查网络后重试"
                is ApiException.PlaybackUnavailable -> "音源服务暂时不可用，请稍后重试"
                is ApiException.PlaybackConnectionInterrupted -> "音源连接中断，请稍后重试"
                is ApiException.Timeout -> "连接超时，请稍后重试"
                is ApiException.RateLimited -> "访问频繁，请稍后再试"
                is ApiException.Denied -> "暂无访问权限，可能需要登录、会员或版权授权"
                is ApiException.Challenge -> "需要完成设备验证"
                is ApiException.SessionUnconfirmed -> "暂时无法确认登录状态"
                is ApiException.SessionExpired -> {
                    if (session != null) Account.expired(session)
                    "登录已失效，请重新登录"
                }
                is ApiException.InvalidResponse -> "服务返回的数据不完整，请稍后重试"
                is ApiException.InvalidInput -> "请检查关键词或歌曲标识"
                is ApiException.WriteUnknown -> "云端结果待核对，请勿重复操作"
                is ApiException.WriteRejected -> "服务端拒绝了这次修改，请刷新歌单"
                is ApiException.NoLyrics -> "暂无匹配歌词"
                is ApiException.Instrumental -> "纯音乐，请欣赏"
                is ApiException.Unconfigured -> "此版本未配置在线接口"
                is ApiException.CodeInvalid -> "验证码不正确或已失效"
                is ApiException.CodeExpired -> "验证码已过期，请重新获取"
                is ApiException.MultipleAccounts -> "手机号关联多个账号，请使用扫码登录"
            }
            throw IllegalStateException(reason, e)
        } catch (e: LinkageError) {
            throw IllegalStateException("当前设备无法加载在线服务，本地音乐仍可使用", e)
        }
    }

    /** Public enrichment follows a login's lifetime but always executes on the installation's
     * guest client. A guest request must never invalidate the signed-in session on a 20017.
     */
    internal suspend fun <T> anonymous(session: ActiveScope, block: suspend BkClient.() -> T): T =
        withContext(Dispatchers.IO) {
            ensureActive()
            if (!session.isCurrentSession()) throw CancellationException("Account changed")
            val value = try {
                guest.block()
            } catch (e: LinkageError) {
                throw IllegalStateException("当前设备无法加载曲库资料", e)
            }
            ensureActive()
            if (!session.isCurrentSession()) throw CancellationException("Account changed")
            value
        }

    /** Pass only the same bounded list of public catalogue IDs that playback requested. */
    internal suspend fun shuffleGenres(ids: List<String>): Map<String, List<String>> {
        val session = active.value ?: return emptyMap()
        val selected = ids.asSequence().filter(::safeId).distinct().take(50).toList()
        if (selected.isEmpty()) return emptyMap()
        return anonymous(session) {
            this.shuffleGenres(selected).filter { it.albumAudioId in selected }
                .associate { it.albumAudioId to it.names }
        }
    }

    /** A fresh connection still uses the current login, its limits and the original recording. */
    suspend fun resolve(track: Track, quality: String, freshConnection: Boolean): PlaybackSource {
        val grant = request {
            if (track.isCloud) {
                check(!freshConnection) { "云盘音源不能重发曲库请求" }
                val id = profile().userId
                check(track.id.startsWith("cloud:${digest(id.toByteArray())}:")) { "请切换到原账号再播放" }
                resolveCloud(CloudTrack(track.toApi(), id, track.cloudAudioId, track.cloudName))
            } else {
                if (freshConnection) resolveFresh(track.toApi(), quality)
                else resolve(track.toApi(), quality)
            }
        }
        return grant.toPlaybackSource(cloud = track.isCloud)
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun lyricKey(owner: String, track: Track) = "$owner:lrc:" + digest(track.recordingId.toByteArray())

    internal fun localLyricsChanged(owner: String) {
        if (owner == this.owner) revision.update { it + 1 }
    }

    /** A pre-0.5 URI stays in preferences until the user explicitly removes this link. */
    internal fun linkedLyric(owner: String, track: Track): String? =
        prefs.getString(lyricKey(owner, track), null)

    /** Legacy links are addressed by recording digests. Never open a provider during a directory scan. */
    internal fun linkedLyricDigests(owner: String): Set<String> {
        val prefix = "$owner:lrc:"
        return prefs.all.keys.asSequence().filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }.toSet()
    }

    internal fun unlinkLyric(owner: String, track: Track) {
        // The committed library already records the removal. An older shared grant might be used by
        // a different account or another feature and cannot be released without ownership evidence.
        prefs.edit().remove(lyricKey(owner, track)).apply()
    }

    internal fun readLyricDocument(uri: Uri): Pair<String, String> {
        check(uri.scheme == "content" && !uri.authority.isNullOrBlank()) { "请选择系统文件中的歌词" }
        return app.contentResolver.openInputStream(uri)?.use { cn.flc.bk.lyrics.readLyricFile(it) }
            ?: error("无法读取歌词，请重新选择")
    }

    /** Manual versions take precedence. An unreadable choice never triggers a silent substitution. */
    internal suspend fun lyrics(track: Track): cn.flc.bk.lyrics.LyricInput = withContext(Dispatchers.IO) {
        val session = checkNotNull(active.value)
        val library = cn.flc.bk.lyrics.LyricLibrary(app, session, track)
        val policy = app.lyricPolicy()
        val book = if (policy.enabled) library.read() else null
        try {
            if (book != null && book.selected != cn.flc.bk.lyrics.AUTOMATIC_LYRIC)
                return@withContext library.source(book, book.selected)
            if (track.uri != null) {
                val uri = app.findLocalLyrics(session.owner, track)
                    ?: throw cn.flc.bk.lyrics.LyricProblem("未找到同名 LRC。可授权歌曲目录，或在歌词版本中导入文件。")
                val (key, text) = readLyricDocument(uri)
                ensureActive()
                if (session !== active.value) throw CancellationException("Account changed")
                return@withContext cn.flc.bk.lyrics.LyricInput(key, text)
            }
        } catch (e: java.io.IOException) {
            throw IllegalStateException("歌词文件已移动，请重新选择", e)
        } catch (e: SecurityException) {
            throw IllegalStateException("歌词访问权限已失效，请重新选择", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: cn.flc.bk.lyrics.LyricProblem) {
            throw e
        } catch (e: RuntimeException) {
            throw IllegalStateException("本地歌词暂时无法读取，请检查文件授权", e)
        }
        if (track.isCloud) error("可在歌词版本中导入本地歌词")
        library.online(book, policy) {
            request(session.login?.client) { lyrics(track.toApi()) }
        }
    }
}
