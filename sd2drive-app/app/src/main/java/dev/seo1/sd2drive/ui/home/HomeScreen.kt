package dev.seo1.sd2drive.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.seo1.sd2drive.R
import dev.seo1.sd2drive.container
import dev.seo1.sd2drive.data.api.Device
import dev.seo1.sd2drive.data.api.Issue
import dev.seo1.sd2drive.data.api.PiState
import dev.seo1.sd2drive.data.api.Progress
import dev.seo1.sd2drive.data.repo.Live
import dev.seo1.sd2drive.ui.components.SectionCard
import dev.seo1.sd2drive.ui.components.UsageBar
import dev.seo1.sd2drive.ui.components.actionLabel
import dev.seo1.sd2drive.ui.components.errorMessage
import dev.seo1.sd2drive.ui.components.formatBytes
import dev.seo1.sd2drive.ui.components.formatDuration
import dev.seo1.sd2drive.ui.components.formatSpeed
import dev.seo1.sd2drive.ui.components.formatTime
import dev.seo1.sd2drive.ui.components.jobStatusLabel
import dev.seo1.sd2drive.ui.components.kindLabel
import dev.seo1.sd2drive.ui.components.stateLabel
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    onPreview: (String) -> Unit,
    onCardTools: (String) -> Unit,
    onJob: (String) -> Unit,
    onDriveSettings: () -> Unit,
    showMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val repo = LocalContext.current.container.repo
    val ctx = LocalContext.current
    val live by repo.live.collectAsState()
    val scope = rememberCoroutineScope()

    LazyColumn(
        modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        live.driveIssue?.let { issue ->
            item(key = "drive") { DriveBanner(issue, onDriveSettings) }
        }
        item(key = "hero") {
            HeroCard(
                live = live,
                onCancel = { id ->
                    scope.launch { repo.call { cancelJob(id) }.onFailure { showMessage(errorMessage(ctx, it)) } }
                },
            )
        }
        val err = live.lastError
        if (err != null && live.state == "error") {
            item(key = "error") {
                ErrorCard(
                    issue = err,
                    onRetry = err.job_id?.let { jid ->
                        {
                            scope.launch {
                                repo.call { retryJob(jid) }.onFailure { showMessage(errorMessage(ctx, it)) }
                            }
                        }
                    },
                    onDetail = err.job_id?.let { jid -> { onJob(jid) } },
                    onAck = {
                        scope.launch {
                            repo.call { ackError() }.onSuccess { repo.clearLastError() }
                                .onFailure { showMessage(errorMessage(ctx, it)) }
                        }
                    },
                )
            }
        }
        if (live.devices.isEmpty()) {
            item(key = "nocard") {
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Filled.SdCard, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(stringResource(R.string.home_no_card), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        items(live.devices, key = { "dev_" + it.id }) { d ->
            DeviceCard(
                d = d,
                live = live,
                onPreview = { onPreview(d.id) },
                onTools = { onCardTools(d.id) },
            )
        }
        live.lastJob?.let { j ->
            item(key = "last") {
                SectionCard(stringResource(R.string.home_last_job)) {
                    Text("${j.card_label ?: j.device_id} · ${jobStatusLabel(j.status)}")
                    Text(
                        stringResource(R.string.files_bytes, j.files_done, j.files_total, formatBytes(j.bytes_done)),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { onJob(j.id) }) { Text(stringResource(R.string.detail)) }
                }
            }
        }
    }
}

@Composable
private fun DriveBanner(issue: Issue, onDriveSettings: () -> Unit) {
    SectionCard(container = MaterialTheme.colorScheme.errorContainer) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Filled.CloudOff, null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(
                        when (issue.code) {
                            "drive_auth" -> R.string.drive_issue_auth
                            "drive_quota" -> R.string.drive_issue_quota
                            else -> R.string.drive_issue_other
                        },
                    ),
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(issue.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
        FilledTonalButton(onClick = onDriveSettings) { Text(stringResource(R.string.drive_settings_go)) }
    }
}

@Composable
private fun HeroCard(live: Live, onCancel: (String) -> Unit) {
    val state = live.state
    val uploading = state in PiState.UPLOADING
    val busyTool = state in PiState.BUSY_CARD
    val (icon, container) = when {
        state == "error" -> Icons.Filled.Error to MaterialTheme.colorScheme.errorContainer
        uploading || busyTool || state in setOf("mounting", "planning") ->
            Icons.Filled.CloudUpload to MaterialTheme.colorScheme.tertiaryContainer
        state == "done" -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primaryContainer
        state == "awaiting_start" || state == "detected" -> Icons.Filled.SdCard to MaterialTheme.colorScheme.secondaryContainer
        else -> Icons.Filled.HourglassTop to MaterialTheme.colorScheme.surfaceContainerHigh
    }
    SectionCard(container = container, modifier = Modifier.animateContentSize()) {
        AnimatedContent(state, label = "hero") { s ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (s in PiState.BUSY_CARD || s in setOf("mounting", "planning")) {
                    LoadingIndicator(Modifier.size(48.dp))
                } else {
                    Icon(icon, null, modifier = Modifier.size(48.dp))
                }
                Column {
                    Text(stateLabel(s), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    if (s in PiState.BUSY_CARD) {
                        live.cardTool?.let { t ->
                            Text("${actionLabel(t.action)} · ${t.message ?: ""}", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (live.queue > 0) Text(stringResource(R.string.queue_n, live.queue), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        val p = live.progress
        if (p != null && (uploading || state == "awaiting_start")) {
            ProgressBlock(p)
            OutlinedButton(
                onClick = { onCancel(p.job_id) },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.cancel_upload)) }
        }
    }
}

@Composable
fun ProgressBlock(p: Progress) {
    val pct = (p.fraction * 100).toInt()
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$pct", style = MaterialTheme.typography.displayLarge, fontWeight = FontWeight.Bold)
        Text("%", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 10.dp))
    }
    LinearWavyProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth().height(14.dp))
    if (p.phase == "waiting_network") {
        Text(
            stringResource(R.string.waiting_network, formatDuration(p.retry_in_sec), p.retry ?: 0),
            color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold,
        )
    } else if (p.phase == "previews") {
        Text(stringResource(R.string.phase_previews), style = MaterialTheme.typography.bodyMedium)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        BigStat(stringResource(R.string.stat_files), "${p.files_done} / ${p.files_total}")
        BigStat(stringResource(R.string.stat_bytes), "${formatBytes(p.bytes_done)} / ${formatBytes(p.bytes_total)}")
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        BigStat(stringResource(R.string.stat_speed), formatSpeed(p.speed_bps))
        BigStat(stringResource(R.string.stat_eta), formatDuration(p.eta_sec))
    }
    p.by_type.forEach { (k, t) ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${kindLabel(k)} ${t.done} / ${t.total}", style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(
                progress = { if (t.total > 0) t.done.toFloat() / t.total else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    p.current_file?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    }
}

@Composable
private fun BigStat(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ErrorCard(issue: Issue, onRetry: (() -> Unit)?, onDetail: (() -> Unit)?, onAck: () -> Unit) {
    SectionCard(container = MaterialTheme.colorScheme.errorContainer) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Filled.Error, null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Text(issue.message, color = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.weight(1f))
        }
        issue.at?.let { Text(formatTime(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onRetry != null) FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
            if (onDetail != null) TextButton(onClick = onDetail) { Text(stringResource(R.string.detail)) }
            Button(onClick = onAck) { Text(stringResource(R.string.ok)) }
        }
    }
}

@Composable
private fun DeviceCard(d: Device, live: Live, onPreview: () -> Unit, onTools: () -> Unit) {
    val bs = d.backup_status
    val warn = bs != null && bs.missing > 0
    val busyHere = live.currentDeviceId == d.id && (live.state in PiState.UPLOADING || live.state in PiState.BUSY_CARD)
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Filled.SdCard, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
            Column(Modifier.weight(1f)) {
                Text(d.displayName, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    listOfNotNull(d.fs?.uppercase(), formatBytes(d.size), if (d.ejected) stringResource(R.string.ejected) else null)
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        d.usage?.let { u ->
            UsageBar(u.used, u.total)
            Text(stringResource(R.string.usage_used, formatBytes(u.used), formatBytes(u.total)), style = MaterialTheme.typography.bodySmall)
        }
        if (d.cameras.isNotEmpty()) {
            Text(stringResource(R.string.cameras_x, d.cameras.joinToString(", ")), style = MaterialTheme.typography.bodyMedium)
        }
        d.mount_error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val running = live.backupRunning[d.id]
        when {
            running != null -> Text(stringResource(R.string.backup_checking), color = MaterialTheme.colorScheme.tertiary)
            bs != null && bs.computed -> SectionCard(
                container = if (warn) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
            ) {
                val fg: Color = if (warn) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer
                Text(stringResource(R.string.backed_of_total, bs.total, bs.backed_up), color = fg, fontWeight = FontWeight.SemiBold)
                if (warn) Text(stringResource(R.string.unbacked_n_bytes, bs.missing, formatBytes(bs.missing_bytes)), color = fg)
                if (bs.stale) Text(stringResource(R.string.backup_stale), color = fg, style = MaterialTheme.typography.bodySmall)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!busyHere) {
                Button(onClick = onPreview) {
                    Icon(Icons.Filled.Visibility, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.upload_preview), Modifier.padding(start = 6.dp))
                }
            }
            OutlinedButton(onClick = onTools) {
                Icon(Icons.Filled.Build, null, Modifier.size(18.dp))
                Text(stringResource(R.string.tab_tools), Modifier.padding(start = 6.dp))
            }
        }
    }
}
