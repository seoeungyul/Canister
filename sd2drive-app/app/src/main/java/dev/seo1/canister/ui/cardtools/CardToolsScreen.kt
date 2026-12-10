package dev.seo1.canister.ui.cardtools

import androidx.compose.material3.AlertDialog
import dev.seo1.canister.ui.components.excludedMissing
import androidx.compose.runtime.rememberUpdatedState
import dev.seo1.canister.ui.components.Tone
import dev.seo1.canister.ui.components.toneContainer
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.SdCardAlert
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Eject
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.seo1.canister.R
import dev.seo1.canister.container
import dev.seo1.canister.data.api.BackupStatus
import dev.seo1.canister.data.api.CardAction
import dev.seo1.canister.data.api.CardToolFinished
import dev.seo1.canister.data.api.Device
import dev.seo1.canister.data.api.PiState
import dev.seo1.canister.data.api.SonyBackup
import dev.seo1.canister.data.api.SonyBackups
import dev.seo1.canister.data.api.SonyDb
import dev.seo1.canister.data.repo.PiEvent
import dev.seo1.canister.ui.components.ConfirmActionDialog
import dev.seo1.canister.ui.components.ConnectedChoice
import dev.seo1.canister.ui.components.ExpandableList
import dev.seo1.canister.ui.components.LabelValue
import dev.seo1.canister.ui.components.SectionCard
import dev.seo1.canister.ui.components.actionLabel
import dev.seo1.canister.ui.components.backupPhase
import dev.seo1.canister.ui.components.errorMessage
import dev.seo1.canister.ui.components.formatBytes
import dev.seo1.canister.ui.components.formatTime
import dev.seo1.canister.ui.components.kindLabel
import dev.seo1.canister.ui.preview.MediaChoice
import dev.seo1.canister.ui.preview.mediaOptions
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private data class DialogReq(val action: CardAction, val body: JsonObject, val title: String, val confirm: String)

private enum class FsChoice(val value: String) { AUTO("auto"), EXFAT("exfat"), FAT32("fat32") }

@Composable
fun CardToolsScreen(
    initialDeviceId: String?,
    onGoUpload: (String) -> Unit,
    onGallery: (String) -> Unit,
    showMessage: (String) -> Unit,
) {
    val repo = LocalContext.current.container.repo
    val ctx = LocalContext.current
    val live by repo.live.collectAsState()
    val scope = rememberCoroutineScope()
    var selected by rememberSaveable { mutableStateOf(initialDeviceId) }
    val device: Device? = live.device(selected) ?: live.devices.firstOrNull()
    val id = device?.id

    var backup by remember { mutableStateOf<BackupStatus?>(null) }
    var sony by remember { mutableStateOf<SonyDb?>(null) }
    var backups by remember { mutableStateOf<SonyBackups?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf<DialogReq?>(null) }

    var deleteChoice by rememberSaveable { mutableStateOf(MediaChoice.BOTH) }
    var includeVideoDb by rememberSaveable { mutableStateOf(false) }
    var fs by rememberSaveable { mutableStateOf(FsChoice.AUTO) }
    var label by rememberSaveable(id) { mutableStateOf(device?.label ?: "") }
    var sonyBusy by remember { mutableStateOf(false) }
    var ignoreAsk by remember { mutableStateOf<List<String>?>(null) }

    LaunchedEffect(id, reload) {
        if (id == null) return@LaunchedEffect
        repo.call { backupStatus(id) }.onSuccess { backup = it }
        repo.call { sonyDb(id) }.onSuccess { sony = it }
        repo.call { sonyBackups(id) }.onSuccess { backups = it }
    }
    val currentId by rememberUpdatedState(id)
    LaunchedEffect(Unit) {
        repo.events.collect { ev ->
            when (ev) {
                is PiEvent.Backup -> if (!ev.ev.running && ev.ev.device_id == currentId) {
                    // 결과가 이벤트에 없으면(오류 등) 저장된 상태를 다시 읽는다
                    ev.ev.result?.let { backup = it } ?: reload++
                    ev.ev.message?.let(showMessage)
                }
                is PiEvent.ToolFinished -> reload++
                else -> {}
            }
        }
    }

    fun finished(ev: CardToolFinished) {
        dialog = null
        if (ev.ok) {
            showMessage(ctx.getString(R.string.tool_done, actionText(ctx, ev.action)) + summarize(ctx, ev))
            if (ev.action == "format") {
                ev.result?.get("new_device_id")?.jsonPrimitive?.contentOrNull?.let { selected = it }
            }
        } else {
            showMessage(ev.error?.message ?: ctx.getString(R.string.tool_failed, actionText(ctx, ev.action)))
        }
        reload++
    }

    if (device == null || id == null) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Filled.SdCard, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.tools_no_card), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.tools_no_card_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val busy = live.state in PiState.BUSY_CARD || (live.state in PiState.UPLOADING && live.currentDeviceId == id)

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (live.devices.size > 1) {
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(live.devices, key = { it.id }) { d ->
                        FilterChip(selected = d.id == id, onClick = { selected = d.id }, label = { Text(d.displayName) })
                    }
                }
            }
        }
        item {
            Text(device.displayName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("${device.fs?.uppercase() ?: "-"} · ${formatBytes(device.size)}", style = MaterialTheme.typography.bodySmall)
        }
        live.cardTool?.takeIf { it.device_id == id }?.let { t ->
            item {
                SectionCard(container = MaterialTheme.colorScheme.tertiaryContainer) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        LoadingIndicator()
                        Text("${actionLabel(t.action)} · ${t.message ?: ""}")
                    }
                }
            }
        }

        // 갤러리
        item {
            SectionCard(stringResource(R.string.gallery)) {
                Text(stringResource(R.string.gallery_note), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { onGallery(id) }) {
                    Icon(Icons.Filled.PhotoLibrary, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.gallery_open), Modifier.padding(start = 8.dp))
                }
            }
        }

        // 백업 상태
        item {
            BackupSection(
                bs = backup, running = live.backupRunning[id]?.let { backupPhase(it.phase, it.files_done, it.files_total) },
                enabled = !busy,
                onRefresh = { scope.launch { repo.call { refreshBackupStatus(id) }.onFailure { showMessage(errorMessage(ctx, it)) } } },
                onIgnore = { ignoreAsk = it },
            )
        }

        // 원본 삭제
        item {
            SectionCard(stringResource(R.string.delete_originals)) {
                Text(stringResource(R.string.delete_originals_note), style = MaterialTheme.typography.bodyMedium)
                ConnectedChoice(mediaOptions(), deleteChoice, { deleteChoice = it })
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        dialog = DialogReq(
                            CardAction.DELETE_ORIGINALS,
                            buildJsonObject { put("media_types", JsonArray(deleteChoice.types.map { JsonPrimitive(it) })) },
                            ctx.getString(R.string.delete_originals_title), ctx.getString(R.string.delete_originals_confirm),
                        )
                    },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Icon(Icons.Filled.DeleteSweep, null)
                    Text(stringResource(R.string.delete_originals_button), Modifier.padding(start = 8.dp))
                }
            }
        }

        // 소니 이미지 DB
        item {
            SectionCard(stringResource(R.string.sony_db)) {
                val det = sony?.detection
                if (det == null) {
                    Text(stringResource(R.string.loading))
                } else {
                    det.groups.forEach { (_, g) ->
                        LabelValue(g.label, if (g.present) stringResource(R.string.sony_present_n, g.file_count) else stringResource(R.string.sony_absent))
                    }
                    if (det.profile_status == "provisional") {
                        Text(stringResource(R.string.sony_provisional), style = MaterialTheme.typography.bodySmall)
                    }
                }
                val last = backups?.backups?.maxByOrNull { it.created_at ?: 0.0 }
                LabelValue(stringResource(R.string.sony_last_backup), last?.let { formatTime(it.created_at) } ?: stringResource(R.string.none))
                Row(
                    Modifier.fillMaxWidth().toggleable(includeVideoDb, role = Role.Switch) { includeVideoDb = it },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.sony_include_video), Modifier.weight(1f))
                    Switch(includeVideoDb, null)
                }
                if (includeVideoDb) Text(stringResource(R.string.sony_include_video_warn), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(enabled = !busy && !sonyBusy, onClick = {
                        sonyBusy = true
                        scope.launch {
                            repo.call { sonyBackupNow(id) }
                                .onSuccess { showMessage(ctx.getString(R.string.sony_backed_up)); reload++ }
                                .onFailure { showMessage(errorMessage(ctx, it)) }
                            sonyBusy = false
                        }
                    }) {
                        Icon(Icons.Filled.Save, null)
                        Text(stringResource(R.string.sony_backup_now), Modifier.padding(start = 6.dp))
                    }
                    OutlinedButton(
                        enabled = !busy && det?.present == true,
                        onClick = {
                            dialog = DialogReq(
                                CardAction.SONY_DELETE, buildJsonObject { put("include_video_db", includeVideoDb) },
                                ctx.getString(R.string.sony_delete_title), ctx.getString(R.string.sony_delete_confirm),
                            )
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text(stringResource(R.string.sony_delete)) }
                }
                Text(stringResource(R.string.sony_note), style = MaterialTheme.typography.bodySmall)

                val bl = backups
                if (bl != null && (bl.backups.isNotEmpty() || bl.other_cards.isNotEmpty())) {
                    HorizontalDivider()
                    Text(stringResource(R.string.sony_backups_this), style = MaterialTheme.typography.titleSmall)
                    if (bl.backups.isEmpty()) Text(stringResource(R.string.none), style = MaterialTheme.typography.bodySmall)
                    bl.backups.forEach { b -> BackupRow(b, enabled = !busy) { restore(b, ctx) { dialog = it } } }
                    if (bl.other_cards.isNotEmpty()) {
                        Text(stringResource(R.string.sony_backups_other), style = MaterialTheme.typography.titleSmall)
                        bl.other_cards.forEach { b -> BackupRow(b, enabled = !busy) { restore(b, ctx) { dialog = it } } }
                    }
                }
            }
        }

        // 포맷
        item {
            SectionCard(stringResource(R.string.format)) {
                ConnectedChoice(
                    listOf(
                        FsChoice.AUTO to stringResource(R.string.fs_auto),
                        FsChoice.EXFAT to "exFAT",
                        FsChoice.FAT32 to "FAT32",
                    ),
                    fs, { fs = it },
                )
                OutlinedTextField(label, { label = it }, label = { Text(stringResource(R.string.format_label)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.format_note), style = MaterialTheme.typography.bodySmall)
                backup?.takeIf { it.computed && it.missing > 0 }?.let { b ->
                    Text(
                        stringResource(R.string.format_needs_backup, b.missing),
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                    )
                }
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        dialog = DialogReq(
                            CardAction.FORMAT,
                            buildJsonObject { put("fs", fs.value); if (label.isNotBlank()) put("label", label.trim()) },
                            ctx.getString(R.string.format_title), ctx.getString(R.string.format_confirm),
                        )
                    },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Icon(Icons.Filled.SdCardAlert, null)
                    Text(stringResource(R.string.format_button), Modifier.padding(start = 8.dp))
                }
            }
        }

        // 안전 제거
        item {
            OutlinedButton(
                enabled = !busy && device.mounted,
                onClick = {
                    scope.launch {
                        repo.call { eject(id) }
                            .onSuccess {
                                val miss = backup?.takeIf { it.computed }?.missing ?: 0
                                showMessage(
                                    if (miss > 0) ctx.getString(R.string.ejected_missing, miss) else ctx.getString(R.string.ejected_msg),
                                )
                            }
                            .onFailure { showMessage(errorMessage(ctx, it)) }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Eject, null)
                Text(stringResource(if (device.mounted) R.string.eject else R.string.ejected), Modifier.padding(start = 8.dp))
            }
        }
    }

    ignoreAsk?.let { paths ->
        AlertDialog(
            onDismissRequest = { ignoreAsk = null },
            title = { Text(stringResource(R.string.ignore_title)) },
            text = { Text(paths.joinToString("\n") + "\n\n" + stringResource(R.string.ignore_text)) },
            confirmButton = {
                TextButton(onClick = {
                    ignoreAsk = null
                    val devId = id ?: return@TextButton
                    scope.launch {
                        repo.call {
                            val cur = settings().values["backup_ignore_globs"]
                                ?.let { el -> runCatching { el.jsonArray.map { it.jsonPrimitive.content } }.getOrNull() }.orEmpty()
                            val next = (cur + paths).distinct()
                            patchSettings(JsonObject(mapOf("backup_ignore_globs" to JsonArray(next.map { JsonPrimitive(it) }))))
                            refreshBackupStatus(devId)
                        }.onSuccess { showMessage(ctx.getString(R.string.ignore_done)) }
                            .onFailure { showMessage(errorMessage(ctx, it)) }
                    }
                }) { Text(stringResource(R.string.ignore_button)) }
            },
            dismissButton = { TextButton(onClick = { ignoreAsk = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    dialog?.let { d ->
        ConfirmActionDialog(
            action = d.action, deviceId = id, body = d.body, title = d.title, confirmLabel = d.confirm,
            onDismiss = { dialog = null },
            onFinished = ::finished,
            onGoUpload = { dialog = null; onGoUpload(id) },
        ) { prep ->
            when (d.action) {
                CardAction.FORMAT -> prep.format?.let {
                    LabelValue(stringResource(R.string.format_result_fs), it.fs.uppercase())
                    LabelValue(stringResource(R.string.format_label), it.label)
                }
                CardAction.DELETE_ORIGINALS -> {
                    Text(
                        stringResource(R.string.delete_count, prep.delete_count ?: 0, formatBytes(prep.delete_bytes ?: 0),
                            prep.backup_status?.missing ?: 0),
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    )
                    Text(stringResource(R.string.delete_originals_note), style = MaterialTheme.typography.bodySmall)
                }
                CardAction.DELETE_MEDIA -> {}
                CardAction.SONY_DELETE -> {
                    val names = prep.delete_groups.map { g -> sony?.detection?.groups?.get(g)?.label ?: g }
                    Text(stringResource(R.string.sony_delete_groups, names.joinToString(", ")), fontWeight = FontWeight.SemiBold)
                }
                CardAction.SONY_RESTORE -> {
                    prep.backup?.let { b ->
                        LabelValue(stringResource(R.string.backup), "${b.label ?: b.device_id} · ${formatTime(b.created_at)}")
                    }
                    if (prep.same_card == false) {
                        Text(stringResource(R.string.restore_other_card_warn), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

private fun restore(b: SonyBackup, ctx: android.content.Context, open: (DialogReq) -> Unit) {
    open(
        DialogReq(
            CardAction.SONY_RESTORE, buildJsonObject { put("backup_id", b.id) },
            ctx.getString(R.string.restore_title), ctx.getString(R.string.restore_confirm),
        ),
    )
}

private fun actionText(ctx: android.content.Context, server: String): String = ctx.getString(
    when (server) {
        "format" -> R.string.action_format
        "delete_originals" -> R.string.action_delete_originals
        "sonydb_delete" -> R.string.action_sonydb_delete
        "sonydb_restore" -> R.string.action_sonydb_restore
        else -> R.string.action_generic
    },
)

private fun summarize(ctx: android.content.Context, ev: CardToolFinished): String {
    val r = ev.result ?: return ""
    val deleted = r["deleted"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
    val freed = r["freed_bytes"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
    return if (ev.action == "delete_originals" && deleted != null) " " + ctx.getString(R.string.deleted_n, deleted, formatBytes(freed ?: 0)) else ""
}

@Composable
private fun BackupRow(b: SonyBackup, enabled: Boolean, onRestore: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text("${b.label ?: b.device_id} · ${formatTime(b.created_at)}", style = MaterialTheme.typography.bodyMedium)
            Text(
                listOfNotNull(formatBytes(b.size), b.reason?.let { reasonLabel(it) }, if (!b.available) stringResource(R.string.backup_unavailable) else null)
                    .joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        TextButton(enabled = enabled && b.available, onClick = onRestore) {
            Icon(Icons.Filled.Restore, null)
            Text(stringResource(R.string.restore), Modifier.padding(start = 4.dp))
        }
    }
}

@Composable
private fun reasonLabel(r: String) = when (r) {
    "manual" -> stringResource(R.string.reason_manual)
    "before_format" -> stringResource(R.string.reason_before_format)
    "before_delete" -> stringResource(R.string.reason_before_delete)
    "before_restore" -> stringResource(R.string.reason_before_restore)
    "after_delete_originals" -> stringResource(R.string.reason_after_delete_originals)
    else -> r
}

@Composable
private fun BackupSection(
    bs: BackupStatus?,
    running: String?,
    enabled: Boolean,
    onRefresh: () -> Unit,
    onIgnore: (List<String>) -> Unit,
) {
    // 설정에서 뺀 파일만 없으면 경고색을 쓰지 않는다
    val warn = bs != null && bs.computed && bs.missing - excludedMissing(bs) > 0
    SectionCard(
        stringResource(R.string.backup_status),
        container = if (warn) toneContainer(Tone.WARN).first else MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        when {
            bs == null -> Text(stringResource(R.string.loading))
            !bs.computed -> Text(stringResource(R.string.backup_not_computed))
            else -> {
                Text(stringResource(R.string.backed_of_total, bs.total, bs.backed_up), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (bs.missing > 0) {
                    // "22개 · 3.0 GB · 영상 19, 기타 3"
                    val one = bs.missing_by_type.size == 1
                    val kinds = bs.missing_by_type.entries.sortedByDescending { it.value.count }
                        .map { (k, v) -> kindLabel(k) to v.count }
                        .joinToString(", ") { (name, n) -> if (one) name else "$name $n" }
                    LabelValue(
                        stringResource(R.string.not_backed_up),
                        stringResource(R.string.n_files, bs.missing) + " · " + formatBytes(bs.missing_bytes) +
                            if (kinds.isNotEmpty()) " · $kinds" else "",
                    )
                }
                val ex = excludedMissing(bs)
                if (ex > 0) {
                    // 왜 업로드 미리보기에 없는지 + 그 자리에서 무시하기
                    val paths = bs.missing_excluded_sample
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (ex >= bs.missing) stringResource(R.string.missing_all_excluded) else stringResource(R.string.missing_some_excluded, ex),
                            Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                        )
                        if (paths.isNotEmpty() && paths.size == bs.missing_excluded) {
                            FilledTonalButton(enabled = enabled, onClick = { onIgnore(paths) }) { Text(stringResource(R.string.ignore_button)) }
                        }
                    }
                    if (paths.size != bs.missing_excluded) {
                        Text(stringResource(R.string.ignore_hint), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (bs.ignored > 0) {
                    LabelValue(stringResource(R.string.ignored_files), stringResource(R.string.n_files, bs.ignored) + " · " + formatBytes(bs.ignored_bytes))
                }
                LabelValue(
                    stringResource(R.string.checked_at),
                    formatTime(bs.checked_at) + if (bs.stale) " · " + stringResource(R.string.backup_stale) else "",
                )
                ExpandableList(stringResource(R.string.unbacked_sample), bs.missing_sample)
            }
        }
        if (running != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LoadingIndicator()
                Text(running)
            }
        } else {
            FilledTonalButton(enabled = enabled, onClick = onRefresh) {
                Icon(Icons.Filled.Refresh, null)
                Text(stringResource(R.string.backup_refresh), Modifier.padding(start = 6.dp))
            }
        }
    }
}
