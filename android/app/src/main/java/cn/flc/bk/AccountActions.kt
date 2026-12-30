package cn.flc.bk

import androidx.compose.runtime.*
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import uniffi.bk_core.CollectionInfo

/** Keep editable fields in memory only. An omitted value is different from an explicit clear. */
internal data class ProfileFields(
    val nickname: String, val signature: String, val sex: String, val birthday: String,
    val signatureKnown: Boolean = true, val birthdayKnown: Boolean = true
) {
    fun diff(old: ProfileFields) = ProfilePatch(
        nickname.takeIf { it != old.nickname }?.trim()?.takeIf { it != old.nickname },
        signature.takeIf { it != old.signature },
        sex.takeIf { it != old.sex },
        birthday.takeIf { it != old.birthday }
    )
}

internal data class ProfilePatch(
    val nickname: String? = null, val signature: String? = null,
    val sex: String? = null, val birthday: String? = null
) {
    val empty get() = this == ProfilePatch()
    fun error(): String? = when {
        nickname != null && (nickname.isBlank() || nickname.length > 50) -> "昵称需为 1–50 个字符"
        signature != null && signature.length > 200 -> "签名不能超过 200 个字符"
        sex != null && sex !in setOf("0", "1", "2") -> "性别选项无效"
        !birthday.isNullOrEmpty() && !validBirthday(birthday) -> "生日需为有效的 YYYY-MM-DD 日期"
        else -> null
    }
    fun applyTo(other: ProfileFields) = ProfileFields(nickname ?: other.nickname,
        signature ?: other.signature, sex ?: other.sex, birthday ?: other.birthday,
        other.signatureKnown, other.birthdayKnown)

    fun confirmedBy(other: ProfileFields) = (signature == null || other.signatureKnown) &&
        (birthday == null || other.birthdayKnown) && applyTo(other) == other

    /** Concurrent changes in unrelated fields must survive a save. */
    fun conflicts(old: ProfileFields, now: ProfileFields): Boolean {
        fun changed(before: String, fresh: String, wanted: String?) =
            wanted != null && before != fresh && fresh != wanted
        return changed(old.nickname, now.nickname, nickname) || changed(old.signature, now.signature, signature) ||
            changed(old.sex, now.sex, sex) || changed(old.birthday, now.birthday, birthday)
    }

    private fun validBirthday(text: String): Boolean {
        if (!text.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) return false
        return try { LocalDate.parse(text).toString() == text } catch (_: java.time.DateTimeException) { false }
    }
}

internal enum class ChangeArea { PROFILE, FOLLOW }
internal data class FollowChoice(val artist: CollectionInfo, val follow: Boolean)

/** No profile content or request bodies go into a receipt. One UUID distinguishes repeated attempts. */
internal data class AccountReceipt(
    val area: ChangeArea, val artist: String = "", val follow: Boolean = false,
    val nonce: String = UUID.randomUUID().toString()
) {
    init {
        require(UUID.fromString(nonce).toString() == nonce)
        require(if (area == ChangeArea.PROFILE) artist.isEmpty() && !follow else safeId(artist))
    }
    fun encode() = "${area.name}|$artist|$follow|$nonce"
    companion object {
        fun decode(text: String): AccountReceipt {
            val fields = text.split('|')
            require(fields.size == 4)
            return AccountReceipt(ChangeArea.valueOf(fields[0]), fields[1], fields[2].toBooleanStrict(), fields[3])
        }
    }
}

internal interface AccountActionsPort {
    fun current(): Boolean
    suspend fun receipt(area: ChangeArea): AccountReceipt?
    suspend fun store(area: ChangeArea, receipt: AccountReceipt?)
    suspend fun fields(): ProfileFields
    suspend fun save(patch: ProfilePatch)
    suspend fun artists(): List<CollectionInfo>
    suspend fun follow(id: String, selected: Boolean)
}

/** Each write is preceded by a fresh read and a durable receipt, then checked against a new read.
 * Refreshing after a disconnect or a process restart can never repeat a mutation.
 */
internal class AccountActions(
    private val port: AccountActionsPort,
    private val announce: (String) -> Unit,
    private val followsChanged: () -> Unit
) {
    var profile by mutableStateOf<ProfileFields?>(null)
        private set
    var draft by mutableStateOf<ProfileFields?>(null)
        private set
    var editing by mutableStateOf(false)
    var pendingArtist by mutableStateOf<FollowChoice?>(null)
    var profileProblem by mutableStateOf<String?>(null)
        private set
    var conflict by mutableStateOf(false)
        private set
    var followed by mutableStateOf(Results())
        private set
    var operation by mutableStateOf<ChangeArea?>(null)
        private set
    var pendingProfile by mutableStateOf<AccountReceipt?>(null)
        private set
    var pendingFollow by mutableStateOf<AccountReceipt?>(null)
        private set
    private var awaiting: Pair<AccountReceipt, ProfilePatch>? = null
    private val inspected = mutableStateMapOf<ChangeArea, AccountReceipt>()
    val busy get() = operation != null
    val changed get() = profile?.let { draft?.diff(it)?.empty == false } == true
    fun canAccept(receipt: AccountReceipt) = inspected[receipt.area] == receipt && !busy
    fun edit(value: ProfileFields) {
        if (profile == null || busy || conflict || pendingProfile != null) return
        draft = value
        profileProblem = null
    }
    fun discard() { if (!busy) { draft = profile; editing = false; conflict = false } }

    fun resolveConflict(keepDraft: Boolean) {
        if (!conflict || busy || pendingProfile != null) return
        if (!keepDraft) draft = profile
        conflict = false
        profileProblem = null
    }

    private suspend fun guard() {
        currentCoroutineContext().ensureActive()
        if (!port.current()) throw CancellationException("Account changed")
    }

    private fun record(area: ChangeArea, value: AccountReceipt?) {
        if (area == ChangeArea.PROFILE) pendingProfile = value else pendingFollow = value
        if (inspected[area] != value) inspected.remove(area)
    }

    private suspend fun mark(area: ChangeArea, value: AccountReceipt?) {
        guard()
        port.store(area, value)
        guard()
        record(area, value)
    }

    /** Share the account mutation lock across windows. Stale dialogs cannot clear another attempt. */
    private suspend fun run(area: ChangeArea, work: suspend (AccountReceipt?) -> Unit) {
        if (busy) return
        operation = area
        if (area == ChangeArea.PROFILE) profileProblem = null
        else followed = followed.copy(loading = true, error = null)
        try {
            PlaylistSync.withSnapshotLock {
                guard()
                val receipt = port.receipt(area)
                guard()
                record(area, receipt)
                work(receipt)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            guard()
            inspected.remove(area)
            val problem = if (e is IllegalStateException && e.message?.any { it in '一'..'龥' } == true &&
                e.message.orEmpty().length < 100 && "://" !in e.message.orEmpty()) e.message!!
                else "无法核对账号状态，请检查网络或可用空间"
            if (area == ChangeArea.PROFILE) profileProblem = problem
            else followed = followed.copy(error = problem)
        } finally {
            if (area == ChangeArea.FOLLOW) followed = followed.copy(loading = false)
            operation = null
        }
    }

    /** Discover interrupted operations without making a network request. */
    suspend fun restore() {
        PlaylistSync.withSnapshotLock {
            for (area in ChangeArea.entries) {
                guard()
                val receipt = port.receipt(area)
                guard()
                record(area, receipt)
            }
        }
    }

    private suspend fun send(check: AccountReceipt, submit: suspend () -> Unit) {
        mark(check.area, check)
        try {
            guard()
            submit()
        } catch (e: CancellationException) {
            throw e
        } catch (e: DefiniteRejection) {
            mark(check.area, null)
            throw e
        } catch (_: Exception) {
            // Transmission may have succeeded. Only a read-back may resolve the receipt.
        }
        guard()
    }

    private suspend fun readProfile(): ProfileFields {
        val fresh = port.fields()
        guard()
        val previous = profile
        val patch = previous?.let { draft?.diff(it) }
        if (pendingProfile == null && patch != null && patch.conflicts(previous, fresh)) {
            conflict = true
        }
        profile = fresh
        draft = patch?.applyTo(fresh) ?: fresh
        if (fresh == draft) conflict = false
        return fresh
    }

    private suspend fun verifyProfile(check: AccountReceipt, fresh: ProfileFields) {
        val patch = awaiting?.takeIf { it.first == check }?.second
        if (patch != null && patch.confirmedBy(fresh)) {
            mark(ChangeArea.PROFILE, null)
            awaiting = null
            draft = fresh
            editing = false
            announce("资料已更新")
        } else {
            inspected[ChangeArea.PROFILE] = check
            profileProblem = "已读取当前资料。请核对云端结果，未重新提交。"
        }
    }

    suspend fun loadProfile() = run(ChangeArea.PROFILE) { check ->
        val fresh = readProfile()
        if (check != null) verifyProfile(check, fresh)
    }

    suspend fun saveProfile() = run(ChangeArea.PROFILE) { pending ->
        check(pending == null) { "请先核对上次资料修改" }
        check(!conflict) { "请先选择采用云端资料或保留草稿" }
        val original = checkNotNull(profile)
        val patch = checkNotNull(draft).diff(original)
        check(!patch.empty) { "资料未变化" }
        patch.error()?.let { error(it) }
        val fresh = readProfile()
        if (patch.confirmedBy(fresh)) {
            draft = fresh
            editing = false
            announce("云端资料已是当前内容")
            return@run
        }
        check(!patch.conflicts(original, fresh)) { "云端资料已变化，请核对后再次保存" }
        val check = AccountReceipt(ChangeArea.PROFILE)
        awaiting = check to patch
        send(check) { port.save(patch) }
        verifyProfile(check, readProfile())
    }

    private suspend fun readArtists(): List<CollectionInfo> {
        val fresh = port.artists()
        guard()
        check(fresh.all { safeId(it.id) } && fresh.distinctBy { it.id }.size == fresh.size) { "关注列表不完整，请刷新" }
        followed = Results(cards = fresh, page = 1, loading = true)
        return fresh
    }

    private suspend fun verifyFollow(check: AccountReceipt, artists: List<CollectionInfo>) {
        if (artists.any { it.id == check.artist } == check.follow) {
            mark(ChangeArea.FOLLOW, null)
            followsChanged()
            announce(if (check.follow) "已关注歌手" else "已取消关注")
        } else {
            inspected[ChangeArea.FOLLOW] = check
            followed = followed.copy(error = "关注状态与预期不一致，已保留云端结果")
        }
    }

    suspend fun loadArtists() = run(ChangeArea.FOLLOW) { check ->
        val fresh = readArtists()
        if (check != null) verifyFollow(check, fresh)
    }

    suspend fun changeFollow(id: String, follow: Boolean) = run(ChangeArea.FOLLOW) { pending ->
        check(pending == null) { "请先核对上次关注操作" }
        check(safeId(id) && followed.page > 0) { "请先刷新关注列表" }
        if (readArtists().any { it.id == id } == follow) {
            followsChanged()
            announce("关注状态已由其他设备更新")
            return@run
        }
        val check = AccountReceipt(ChangeArea.FOLLOW, id, follow)
        send(check) { port.follow(id, follow) }
        verifyFollow(check, readArtists())
    }

    suspend fun accept(check: AccountReceipt) = run(check.area) { current ->
        check(current == check && inspected[check.area] == check) { "待核对操作已变化，请刷新" }
        mark(check.area, null)
        if (check.area == ChangeArea.PROFILE) awaiting = null
        announce("已保留云端现状，没有重新提交")
    }
}
