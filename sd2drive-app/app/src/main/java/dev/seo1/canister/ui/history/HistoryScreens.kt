package dev.seo1.canister.ui.history

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.History
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.RemoveCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import dev.seo1.canister.R
import dev.seo1.canister.container
import dev.seo1.canister.data.api.Job
import dev.seo1.canister.data.api.JobFile
import dev.seo1.canister.data.repo.PiEvent
import dev.seo1.canister.ui.components.CenterLoading
import dev.seo1.canister.ui.components.ConnectedChoice
import dev.seo1.canister.ui.components.ErrorBox
import dev.seo1.canister.ui.components.LabelValue
import dev.seo1.canister.ui.components.SectionCard
import dev.seo1.canister.ui.components.errorMessage
import dev.seo1.canister.ui.components.errorText
import dev.seo1.canister.ui.components.fileStatusLabel
import dev.seo1.canister.ui.components.formatBytes
import dev.seo1.canister.ui.components.formatDuration
import dev.seo1.canister.ui.components.formatTime
import dev.seo1.canister.ui.components.jobStatusLabel
import dev.seo1.canister.ui.components.kindLabel
import kotlinx.coroutines.launch

private const val PAGE = 30

@Composable
private fun statusLook(status: String): Pair<ImageVector, Color> = when (status) {
    "done" -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
    "partial" -> Icons.Filled.Warning to MaterialTheme.colorScheme.error
    "failed", "error" -> Icons.Filled.Error to MaterialTheme.colorScheme.error
    else -> Icons.Filled.RemoveCircle to MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
fun HistoryScreen(onJob: (String) -> Unit) {
    val repo = LocalContext.current.container.repo
    val jobs = remember { mutableStateListOf<Job>() }
    var total by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<Throwable?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(refreshKey) {
        loading = true
        repo.call { jobs(PAGE, 0) }
            .onSuccess { jobs.clear(); jobs.addAll(it.jobs); total = it.total; error = null }
            .onFailure { error = it }
        loading = false
    }
    LaunchedEffect(Unit) {
        repo.events.collect { if (it is PiEvent.JobFinished) refreshKey++ }
    }

    PullToRefreshBox(isRefreshing = loading && jobs.isNotEmpty(), onRefresh = { refreshKey++ }, modifier = Modifier.fillMaxSize()) {
        when {
            loading && jobs.isEmpty() -> CenterLoading()
            error != null && jobs.isEmpty() -> Column(Modifier.padding(16.dp)) { ErrorBox(errorText(error), { refreshKey++ }) }
            jobs.isEmpty() -> Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Filled.History, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.history_empty), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.history_empty_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
                items(jobs, key = { it.id }) { j ->
                    val (icon, tint) = statusLook(j.status)
                    ListItem(
                        modifier = Modifier.clickable { onJob(j.id) },
                        leadingContent = { Icon(icon, null, tint = tint) },
                        supportingContent = {
                            Text(
                                "${formatTime(j.started_at ?: j.created_at)} · " +
                                    stringResource(R.string.files_bytes, j.files_done, j.files_total, formatBytes(j.bytes_total)) +
                                    (j.duration_sec?.let { " · " + formatDuration(it.toLong()) } ?: ""),
                            )
                        },
                    ) { Text("${j.card_label ?: j.device_id} · ${jobStatusLabel(j.status)}") }
                    HorizontalDivider()
                }
                if (jobs.size < total) {
                    item {
                        TextButton(onClick = {
                            scope.launch {
                                repo.call { jobs(PAGE, jobs.size) }.onSuccess { jobs.addAll(it.jobs.filter { n -> jobs.none { o -> o.id == n.id } }); total = it.total }
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.load_more)) }
                    }
                }
            }
        }
    }
}

@Composable
fun JobDetailScreen(jobId: String, onRetried: () -> Unit, showMessage: (String) -> Unit) {
    val repo = LocalContext.current.container.repo
    val ctx = LocalContext.current
    val live by repo.live.collectAsState()
    var job by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<Throwable?>(null) }
    var onlyFailed by remember { mutableStateOf(true) }
    var type by remember { mutableStateOf<String?>(null) }
    val files = remember { mutableStateListOf<JobFile>() }
    var filesTotal by remember { mutableIntStateOf(0) }
    var reload by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(reload) {
        repo.call { job(jobId) }.onSuccess { job = it; error = null }.onFailure { error = it }
    }
    LaunchedEffect(onlyFailed, type, reload) {
        repo.call { jobFiles(jobId, if (onlyFailed) "failed" else null, type, 200, 0) }
            .onSuccess { files.clear(); files.addAll(it.files); filesTotal = it.total }
    }

    val j = job
    when {
        j == null && error != null -> Column(Modifier.padding(16.dp)) { ErrorBox(errorText(error), { reload++ }) }
        j == null -> CenterLoading()
        else -> LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SectionCard {
                    Text("${j.card_label ?: j.device_id}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(jobStatusLabel(j.status), color = statusLook(j.status).second, fontWeight = FontWeight.SemiBold)
                    LabelValue(stringResource(R.string.started_at), formatTime(j.started_at ?: j.created_at))
                    LabelValue(stringResource(R.string.finished_at), formatTime(j.finished_at))
                    j.duration_sec?.let { LabelValue(stringResource(R.string.duration), formatDuration(it.toLong())) }
                    LabelValue(stringResource(R.string.stat_files), "${j.files_done} / ${j.files_total}")
                    LabelValue(stringResource(R.string.stat_bytes), "${formatBytes(j.bytes_done)} / ${formatBytes(j.bytes_total)}")
                    j.counts.forEach { (k, v) -> LabelValue(fileStatusLabel(k), v.toString()) }
                    j.error?.let { Text(it.message, color = MaterialTheme.colorScheme.error) }
                }
            }
            if (j.by_type.isNotEmpty()) {
                item {
                    SectionCard(stringResource(R.string.by_type)) {
                        j.by_type.forEach { (k, t) ->
                            LabelValue(kindLabel(k), "${t.done} / ${t.total} · ${formatBytes(t.bytes_total)}")
                        }
                    }
                }
            }
            val failed = j.counts["failed"] ?: 0
            val pending = j.counts["pending"] ?: 0
            if (failed + pending > 0) {
                item {
                    val present = live.devices.any { it.id == j.device_id }
                    Button(
                        enabled = present,
                        onClick = {
                            scope.launch {
                                repo.call { retryJob(jobId) }
                                    .onSuccess { onRetried() }
                                    .onFailure { showMessage(errorMessage(ctx, it)) }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.retry_failed, failed + pending)) }
                    if (!present) Text(stringResource(R.string.retry_needs_card), style = MaterialTheme.typography.bodySmall)
                }
            }
            item {
                Text(stringResource(R.string.files_title, filesTotal), style = MaterialTheme.typography.titleMedium)
                ConnectedChoice(
                    listOf(true to stringResource(R.string.filter_failed), false to stringResource(R.string.filter_all)),
                    onlyFailed, { onlyFailed = it },
                )
                ConnectedChoice(
                    listOf(
                        null to stringResource(R.string.filter_all),
                        "photo" to stringResource(R.string.kind_photo),
                        "video" to stringResource(R.string.kind_video),
                    ),
                    type, { type = it }, modifier = Modifier.padding(top = 8.dp),
                )
            }
            if (files.isEmpty()) item { Text(stringResource(R.string.files_none), Modifier.height(48.dp)) }
            items(files, key = { it.id }) { f ->
                Column(Modifier.fillMaxWidth()) {
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text(f.src, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                            modifier = Modifier.weight(1f))
                        Text(fileStatusLabel(f.status), style = MaterialTheme.typography.labelMedium,
                            color = if (f.status == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    f.dest?.let { Text("→ $it", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) }
                    f.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    HorizontalDivider(Modifier.padding(top = 6.dp))
                }
            }
        }
    }
}
