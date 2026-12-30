package cn.flc.bk.lyrics

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.flc.bk.FilledTonalButton
import cn.flc.bk.IconButton
import cn.flc.bk.OutlinedButton
import cn.flc.bk.TextButton
import cn.flc.bk.PageIcon
import cn.flc.bk.ActiveScope
import cn.flc.bk.BrowseModel
import cn.flc.bk.Catalog
import cn.flc.bk.PaneAlertDialog
import cn.flc.bk.PaneDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Main-thread gate. A document provider may ignore cancellation. Drop its ownership
 * synchronously, allowing another operation to proceed before the old read returns.
 */
internal class LyricLibraryJobs(private val scope: CoroutineScope) {
    private var active by mutableStateOf<Job?>(null)
    val busy get() = active != null
    var reading by mutableStateOf(false)
        private set

    fun start(cancellable: Boolean, failure: (Exception) -> Unit, action: suspend () -> Unit) {
        if (busy || !scope.isActive) return
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (active === owner) failure(e)
            } finally {
                if (active === owner) {
                    active = null
                    reading = false
                }
            }
        }
        active = task
        reading = cancellable
        task.start()
    }

    /** Cross the read/commit boundary back on the UI dispatcher. No user cancellation
     * can be accepted after this point. Track changes still cancel the whole job.
     */
    suspend fun finishRead() {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (active !== context.job) throw CancellationException("Lyric read superseded")
        reading = false
    }

    fun cancelRead() {
        if (reading) close()
    }

    fun close() {
        val previous = active
        active = null
        reading = false
        previous?.cancel()
    }
}

/** Keep the editor and pending picker in memory across rotation, never in a saved-state bundle. */
internal class LibrarySession(
    val library: LyricLibrary,
    private val scope: CoroutineScope,
    private val drafts: LyricDrafts,
    private val notify: (String) -> Unit
) {
    private val jobs = LyricLibraryJobs(scope)
    private var closed = false
    var book by mutableStateOf<LyricBook?>(null)
    val busy get() = jobs.busy
    val reading get() = jobs.reading
    var picking by mutableStateOf(false)
    var draft by mutableStateOf<LyricDraft?>(null)
    var preview by mutableStateOf<LyricVersionPreview?>(null)
        private set
    var discard by mutableStateOf(false)
    var removing by mutableStateOf<String?>(null)
    var problem by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var directoryWarning by mutableStateOf(false)
        private set

    fun close() {
        closed = true
        preview = null
        picking = false
        jobs.close()
        val edit = draft ?: return
        draft = null
        if (library.sameLogin() && drafts.keep(Catalog.active.value, library.track, edit)) {
            notify("已暂存歌词草稿。返回原曲的“歌词版本”可继续编辑，退出账号或应用后丢失。")
        }
    }

    /** Do not discard a draft or change selection on a failed provider read or disk write. */
    private fun run(
        expectedPreview: LyricVersionPreview? = null, cancellable: Boolean = false, action: suspend () -> Unit
    ) {
        // A late click from the underlying list/editor cannot act on a preview or its successor.
        if (closed || busy || picking || preview !== expectedPreview || !library.current()) return
        problem = null
        notice = null
        jobs.start(cancellable, { e ->
            Log.w("LyricLibrary", "Operation failed: " + e.javaClass.simpleName)
            problem = when (e) {
                is SecurityException -> "无法访问原文件，请重新导入或移除关联"
                is java.io.FileNotFoundException -> "无法打开文件，请检查文件是否已移动"
                is LyricProblem -> e.message ?: "无法读取或保存此版本"
                else -> "操作失败，请检查文件和存储空间后重试"
            }
        }) {
            action()
            if (library.current()) directoryWarning = library.creditMissing
        }
    }

    fun cancelRead() = jobs.cancelRead()

    fun load() = run {
        book = library.readForEditor()
        if (library.current()) {
            draft = drafts.resume(Catalog.active.value, library.track)
            if (draft != null) notice = "已恢复这首歌未保存的草稿。请另存后再退出应用。"
        }
    }

    fun beginPick(): Boolean {
        if (closed || busy || picking || book == null || preview != null || draft != null ||
            removing != null || !library.current()) return false
        picking = true
        return true
    }

    fun addFiles(files: List<Uri>) {
        if (!picking) return
        picking = false
        if (files.isEmpty() || draft != null || removing != null) return
        val before = book ?: return
        run(cancellable = true) {
            val prepared = library.prepareImport(before, files)
            jobs.finishRead()
            if (book !== before || draft != null || removing != null || !library.current()) return@run
            val next = library.commitImport(before, prepared)
            book = next
            notice = "新增 ${next.versions.size - before.versions.size} 份，已使用首个文件。相同文件复用已有副本。"
        }
    }

    fun automatic() = run {
        if (draft != null) return@run
        book = library.automatic(checkNotNull(book))
        notice = "已恢复自动匹配"
    }

    fun inspect(id: String) = run(cancellable = true) {
        val current = checkNotNull(book)
        val next = library.preview(current, id)
        jobs.finishRead()
        if (library.current() && current === book && draft == null) preview = next
    }

    /** Freeze just this editor revision. A late input-method edit may finish after a
     * button press and must not accidentally appear to have passed validation.
     */
    fun inspect(edit: LyricDraft) = run {
        if (draft !== edit) return@run
        val text = edit.text
        val name = edit.label
        val next = withContext(Dispatchers.Default) { LyricVersionPreview.edited(name, edit.base, text) }
        if (library.current() && draft === edit && text == edit.text && name == edit.label) preview = next
    }

    fun leavePreview() {
        jobs.cancelRead()
        if (busy) return
        problem = null
        preview = null
    }

    fun use(value: LyricVersionPreview) = run(value, cancellable = value.id == LINKED_LYRIC) {
        if (value.draft || value.inUse || draft != null) return@run
        val current = checkNotNull(book)
        val linked = if (value.id == LINKED_LYRIC) library.source(current, LINKED_LYRIC).version else null
        jobs.finishRead()
        book = library.use(current, value, linked)
        preview = null
        notice = "已切换歌词版本"
    }

    fun edit(id: String) = run(cancellable = true) {
        val value = checkNotNull(book)
        val text = library.source(value, id).text
        jobs.finishRead()
        val name = value.version(id)?.label ?: "原关联"
        draft = LyricDraft(text, lyricLabel(name.take(70)) + " · 修订")
    }

    fun save(edit: LyricDraft) = run {
        if (edit !== draft || discard) return@run
        val next = library.edit(checkNotNull(book), edit.label, edit.base, edit.text)
        book = next
        draft = null
        notice = if (next.version(next.selected)?.languageReset == true)
            "已另存并使用。时间结构已变更，副本未沿用旧翻译和音译。"
        else "已另存并使用新版本，原版本不变。"
    }

    fun remove(id: String) = run {
        val before = checkNotNull(book)
        book = library.remove(before, id)
        removing = null
        notice = if (before.selected == id) "已移除，恢复自动匹配" else "已移除"
    }
}

/** The account-owned browser controls the lifetime of pending edits and file requests. */
internal class LyricLibraryHost(
    private val login: ActiveScope,
    private val scope: CoroutineScope,
    private val notify: (String) -> Unit
) {
    private val drafts = LyricDrafts(login, scope.coroutineContext.job)
    private var open: LibrarySession? = null

    fun bind(context: Context, target: LyricTarget, visit: () -> LyricTarget?): LibrarySession {
        open?.let {
            if (it.library.target === target && it.library.current()) return it
            it.close()
        }
        val library = LyricLibrary(context.applicationContext, login, target, visit)
        return LibrarySession(library, scope, drafts, notify).also { open = it }
    }

    fun release(session: LibrarySession) {
        if (open === session) {
            session.close()
            open = null
        }
    }
}

/** Keep a picker across rotation but never transfer its result to a later visit, even
 * for a duplicate playlist occurrence with the same recording ID.
 */
@Composable
internal fun LyricLibraryDialog(browser: BrowseModel, target: LyricTarget, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val model = browser.lyricDrafts
    key(model, target) {
        val state = remember { model.bind(context, target) { browser.lyricLibrary } }
        DisposableEffect(state) {
            onDispose {
                if ((context as? Activity)?.isChangingConfigurations != true) model.release(state)
            }
        }
        LyricLibraryContent(state, onDismiss)
    }
}

/** Only a verified, saved copy or linked document can seed an edit. */
@Composable
private fun LyricLibraryContent(state: LibrarySession, onDismiss: () -> Unit) {
    val track = state.library.track
    LaunchedEffect(state) { if (state.book == null) state.load() }
    val picker = rememberLauncherForActivityResult(OpenMultipleDocuments()) { state.addFiles(it) }
    fun pick() {
        if (!state.beginPick()) return
        try {
            picker.launch(arrayOf("*/*"))
        } catch (e: RuntimeException) {
            state.picking = false
            state.problem = "无法打开系统文件选择器"
            Log.w("LyricLibrary", "Picker unavailable: " + e.javaClass.simpleName)
        }
    }
    val draft = state.draft
    val removing = state.removing
    val book = state.book
    val enabled = !state.busy && !state.picking
    val position = rememberLazyListState()
    state.preview?.let { preview ->
        PaneDialog(onDismissRequest = state::leavePreview) {
            VersionPreviewPane(preview, track.title, state.busy, state.problem,
                back = state::leavePreview, use = { state.use(preview) }, reading = state.reading)
        }
        return
    }
    fun back() {
        if (state.reading) return state.cancelRead()
        if (!enabled) return
        state.problem = null
        when {
            state.discard -> state.discard = false
            removing != null -> state.removing = null
            draft?.changed == true -> state.discard = true
            draft != null -> state.draft = null
            else -> onDismiss()
        }
    }
    PaneAlertDialog(
        onDismissRequest = ::back,
        warning = state.discard || removing != null,
        title = {
            Text(when {
                state.discard -> "放弃未保存的修改？"
                removing == LINKED_LYRIC -> "移除文件关联？"
                removing != null -> "删除歌词副本？"
                draft != null -> "另存歌词版本"
                else -> "歌词版本"
            })
        },
        text = {
            Column {
                Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                if (!state.library.target.followsPlayback && (track.artist.isNotBlank() || track.album.isNotBlank())) {
                    Text(listOf(track.artist, track.album).filter(String::isNotBlank).joinToString(" · "),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(8.dp))
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                state.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (state.directoryWarning) {
                    Text("歌词库目录更新失败。可从原曲重新打开“歌词版本”重试，无需重复另存。",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                when {
                    state.discard -> Text("未保存的文本将丢失，已有版本不会改变。")
                    removing != null && book != null -> {
                        val message = if (removing == LINKED_LYRIC) "仅移除旧关联，保留原文件。"
                            else "将从应用中删除“${book.version(removing)?.label}”，不会删除导入前的原文件。"
                        Text(message + if (removing == book.selected) "当前歌词将恢复自动匹配。" else "")
                    }
                    draft != null -> VersionEditor(draft, enabled) { state.inspect(draft) }
                    book != null -> VersionList(book, state, enabled, position, ::pick)
                }
            }
        },
        confirmButton = {
            if (state.reading) {
                TextButton(onClick = state::cancelRead) { Text("取消读取") }
            } else TextButton(enabled = enabled && (draft == null || state.discard || draft.label.isNotBlank()), onClick = {
                when {
                    state.discard -> { state.draft = null; state.discard = false; state.notice = null }
                    removing != null -> state.remove(removing)
                    draft != null -> state.save(draft)
                    book == null -> state.load()
                    else -> onDismiss()
                }
            }) {
                Text(when {
                    state.discard -> "放弃"
                    removing == LINKED_LYRIC -> "移除"
                    removing != null -> "删除副本"
                    draft != null -> "另存并使用"
                    book == null -> "重试"
                    else -> "完成"
                })
            }
        },
        dismissButton = {
            if (draft != null || removing != null || book == null) {
                TextButton(onClick = ::back, enabled = enabled) {
                    Text(if (state.discard) "继续编辑" else "取消")
                }
            }
        }
    )
}

@Composable
private fun VersionList(
    book: LyricBook, state: LibrarySession, enabled: Boolean, position: LazyListState, pick: () -> Unit
) {
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), state = position) {
        item {
            Text("可多选 KRC、LRC 或增强 LRC 文件。全屏和悬浮歌词仅按 KRC 原始词时间逐字高亮。每个版本可单独调整偏移，仅保存在此账号的应用内目录。",
                style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                FilledTonalButton(onClick = pick, enabled = enabled) { Text("导入文件") }
                TextButton(enabled = enabled, onClick = {
                    state.problem = null
                    state.notice = null
                    state.draft = LyricDraft("", "手写歌词")
                }) { Text("新建文本") }
            }
            VersionRow(book, state, AUTOMATIC_LYRIC, "自动匹配", "不使用手选版本", enabled)
            if (book.linked) VersionRow(book, state, LINKED_LYRIC, "原关联文件", "继续读取原文件", enabled)
        }
        itemsIndexed(book.versions.asReversed(), key = { _, item -> item.id }) { index, item ->
            HorizontalDivider()
            val kind = when {
                item.onlineId.isNotEmpty() -> if (book.selected == AUTOMATIC_LYRIC && item == book.latestOnline)
                    "在线副本 · 自动使用中" else "在线副本"
                item.languageReset -> "编辑副本 · 译文已重置"
                item.edited -> "编辑副本"
                else -> "导入副本"
            }
            VersionRow(book, state, item.id, item.label, "$kind · ${book.versions.size - index}", enabled)
        }
    }
}

@Composable
private fun VersionRow(
    book: LyricBook, state: LibrarySession, id: String, label: String, detail: String, enabled: Boolean
) {
    val selected = book.selected == id
    val automatic = id == AUTOMATIC_LYRIC
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 64.dp)
            .clickable(enabled, onClickLabel = if (automatic) "恢复自动匹配" else "预览 $label", role = Role.Button) {
                if (automatic) state.automatic() else state.inspect(id)
            },
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.padding(vertical = 8.dp)) {
                Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(detail, style = MaterialTheme.typography.bodySmall)
                val action = when {
                    automatic -> if (selected) "使用中" else "恢复自动匹配"
                    selected -> "使用中 · 预览"
                    else -> "预览并选择"
                }
                Text(action, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (id != AUTOMATIC_LYRIC) {
            IconButton({ state.edit(id) }, enabled = enabled) { PageIcon(Icons.Default.Edit, "编辑 $label 并另存") }
            IconButton({
                state.notice = null
                state.problem = null
                state.removing = id
            }, enabled = enabled) { PageIcon(Icons.Default.Delete, "移除 $label") }
        }
    }
}

@Composable
private fun VersionEditor(draft: LyricDraft, enabled: Boolean, preview: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = preview, enabled = enabled && draft.text.isNotEmpty()) { Text("预览草稿") }
        OutlinedTextField(draft.label, { if (it.length <= 80) draft.label = it },
            Modifier.fillMaxWidth(), enabled = enabled, singleLine = true, label = { Text("版本名称") })
        OutlinedTextField(draft.text, { draft.text = it },
            Modifier.fillMaxWidth().heightIn(min = 148.dp, max = 240.dp), enabled = enabled,
            label = { Text("带时间标签的原文") }, placeholder = { Text("[00:01.00]第一行") })
        Text("支持 LRC、增强 LRC 的 <分:秒.毫秒> 词标签和已解码的 KRC。修改行时间时，副本会移除未更新的翻译和音译标记。",
            style = MaterialTheme.typography.bodySmall)
    }
}
