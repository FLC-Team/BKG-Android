package cn.flc.bk

import android.app.Application
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.bk_core.ApiException
import uniffi.bk_core.BkClient

/** Bind requests to the original login instance even if the same user logs in again. */
internal class AccountActionClient(
    private val app: Application, private val active: ActiveScope
) : AccountActionsPort {
    private val login = checkNotNull(active.login)
    override fun current() = Catalog.active.value === active && Account.client === login.client

    private suspend fun <T> read(block: suspend BkClient.() -> T): T {
        if (!current()) throw CancellationException("Account changed")
        return Catalog.request(login.client, block)
    }

    private suspend fun write(block: suspend BkClient.() -> Unit) {
        try {
            read(block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            when (e.cause) {
                is ApiException.InvalidInput -> throw DefiniteRejection("请检查资料格式或歌手编号")
                is ApiException.WriteRejected -> throw DefiniteRejection("酷狗未接受修改，请刷新后核对")
                is ApiException.Unconfigured,
                is ApiException.Challenge, is ApiException.Denied, is ApiException.RateLimited ->
                    throw DefiniteRejection(e.message ?: "修改未获批准")
                else -> throw e
            }
        }
    }

    private fun file(area: ChangeArea) =
        AtomicFile(File(app.noBackupFilesDir, "check-${active.owner}-${area.name}"))

    override suspend fun receipt(area: ChangeArea) = withContext(Dispatchers.IO) {
        try {
            val text = file(area).openRead().bufferedReader().use { it.readText() }
            if (text.isEmpty()) null else AccountReceipt.decode(text).also { check(it.area == area) }
        } catch (_: FileNotFoundException) {
            // This account has never attempted the operation.
            null
        }
    }

    override suspend fun store(area: ChangeArea, receipt: AccountReceipt?) = withContext(Dispatchers.IO) {
        require(receipt == null || receipt.area == area)
        val file = file(area)
        val bytes = receipt?.encode().orEmpty().toByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        check(file.readFully().contentEquals(bytes)) { "无法记录操作状态，请检查可用空间" }
    }

    override suspend fun fields() = read {
        val value = userProfile()
        check(value.userId == login.profile.userId) { "账号已变化，请重新打开资料" }
        ProfileFields(value.nickname, value.signature, value.sex, value.birthday,
            value.signatureKnown, value.birthdayKnown)
    }

    override suspend fun save(patch: ProfilePatch) = write {
        updateProfile(patch.nickname, patch.signature, patch.sex, patch.birthday)
    }
    override suspend fun artists() = read { followedArtists() }
    override suspend fun follow(id: String, selected: Boolean) = write { setArtistFollow(id, selected) }
}
