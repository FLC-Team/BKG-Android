package cn.flc.bk

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import uniffi.bk_core.CollectionInfo

@Composable
internal fun PersonalFooter(pages: PersonalPages<*>, empty: String) {
    val problem = pages.error
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        when {
            pages.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            problem != null -> {
                Text(problem, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(pages::retry) { Text("重试") }
            }
            pages.loaded && pages.rows.isEmpty() -> Text(empty)
            pages.more -> TextButton({ pages.load(append = true) }) { Text("加载更多") }
        }
    }
}

/** The server can return multiple recommendation sets for one day. Keep its lookup key in memory. */
@Composable
internal fun DailyIssueDialog(model: BrowseModel) {
    if (!model.signedIn || !model.showIssues) return
    val issues = model.issues
    val labels = remember(issues.rows) {
        val totals = issues.rows.groupingBy { it.date }.eachCount()
        val seen = mutableMapOf<String, Int>()
        issues.rows.map { issue ->
            val n = (seen[issue.date] ?: 0) + 1
            seen[issue.date] = n
            if (totals[issue.date] == 1) issue.date else "${issue.date} · 第 ${n} 期"
        }
    }
    PaneAlertDialog(
        onDismissRequest = { model.showIssues = false },
        title = { Text("往期每日推荐") },
        text = {
            LazyColumn(Modifier.heightIn(max = 450.dp)) {
                itemsIndexed(issues.rows) { index, issue ->
                    val label = labels[index]
                    TextButton({
                        model.showIssues = false
                        val key = fingerprint(issue.date + "\u0000" + issue.historyName)
                        model.open(Sheet(Kind.ARCHIVE, CollectionInfo("day-$key", "每日推荐 · $label", ""), issue = issue))
                    }, Modifier.fillMaxWidth()) { Text(label) }
                }
                item { PersonalFooter(issues, "暂无往期推荐") }
            }
        },
        dismissButton = { TextButton({ issues.load() }, enabled = !issues.loading) { Text("刷新") } },
        confirmButton = { TextButton({ model.showIssues = false }) { Text("关闭") } }
    )
}
