package dev.seo1.canister.ui.settings

import dev.seo1.canister.ui.components.SwitchRow
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.seo1.canister.BuildConfig
import dev.seo1.canister.R
import dev.seo1.canister.container
import dev.seo1.canister.data.api.DriveInfo
import dev.seo1.canister.data.api.LogLine
import dev.seo1.canister.data.api.SystemInfo
import dev.seo1.canister.ui.components.CenterLoading
import dev.seo1.canister.ui.components.ConnectedChoice
import dev.seo1.canister.ui.components.DelayedConfirmDialog
import dev.seo1.canister.ui.components.ErrorBox
import dev.seo1.canister.ui.components.LabelValue
import dev.seo1.canister.ui.components.SectionCard
import dev.seo1.canister.ui.components.UsageBar
import dev.seo1.canister.ui.components.errorMessage
import dev.seo1.canister.ui.components.errorText
import dev.seo1.canister.ui.components.formatBytes
import dev.seo1.canister.ui.components.formatDuration
import dev.seo1.canister.ui.components.formatTimeFull
import kotlinx.coroutines.launch

@Composable
fun SettingsHomeScreen(onPi: () -> Unit, onDrive: () -> Unit, onSystem: () -> Unit, onApp: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
        item { NavRow(Icons.Filled.Tune, stringResource(R.string.set_pi), stringResource(R.string.set_pi_sub), onPi) }
        item { NavRow(Icons.Filled.Cloud, stringResource(R.string.set_drive), stringResource(R.string.set_drive_sub), onDrive) }
        item { NavRow(Icons.Filled.Memory, stringResource(R.string.set_system), stringResource(R.string.set_system_sub), onSystem) }
        item { NavRow(Icons.Filled.PhoneAndroid, stringResource(R.string.set_app), stringResource(R.string.set_app_sub), onApp) }
    }
}

@Composable
private fun NavRow(icon: ImageVector, title: String, sub: String, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) },
        supportingContent = { Text(sub) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
    ) { Text(title) }
}

// ---------------------------------------------------------------- Drive
@Composable
fun DriveScreen(showMessage: (String) -> Unit) {
    val repo = LocalContext.current.container.repo
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<DriveInfo?>(null) }
    var error by remember { mutableStateOf<Throwable?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var testing by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf("") }
    var clientSecret by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        repo.call { drive() }.onSuccess { info = it; error = null }.onFailure { error = it }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            val d = info
            when {
                d == null && error != null -> ErrorBox(errorText(error), { reload++ })
                d == null -> CenterLoading(Modifier.heightIn(max = 200.dp))
                else -> SectionCard(
                    stringResource(R.string.drive_status),
                    container = if (d.ok) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.errorContainer,
                ) {
                    Text(
                        stringResource(if (d.ok && d.auth_valid != false) R.string.drive_ok else R.string.drive_not_ok),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                    )
                    d.error?.let { Text(it.message) }
                    LabelValue(stringResource(R.string.drive_remote), d.remote)
                    LabelValue(stringResource(R.string.drive_root), d.root)
                    LabelValue(stringResource(R.string.drive_client), stringResource(if (d.custom_client_id) R.string.drive_client_own else R.string.drive_client_rclone))
                    d.rclone?.let { LabelValue("rclone", it) }
                    d.quota?.let { q ->
                        val total = q.total
                        if (total != null && total > 0) {
                            UsageBar(q.used ?: 0, total)
                            Text(stringResource(R.string.drive_quota, formatBytes(q.used), formatBytes(total), formatBytes(q.free)),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    FilledTonalButton(enabled = !testing, onClick = {
                        testing = true
                        scope.launch {
                            repo.call { driveTest() }
                                .onSuccess {
                                    showMessage(if (it.ok) ctx.getString(R.string.drive_test_ok, it.path ?: "") else it.error?.message ?: ctx.getString(R.string.drive_not_ok))
                                }
                                .onFailure { showMessage(errorMessage(ctx, it)) }
                            testing = false
                            reload++
                        }
                    }) { Text(stringResource(R.string.drive_test)) }
                }
            }
        }
        item {
            SectionCard(stringResource(R.string.drive_token_title)) {
                Text(stringResource(R.string.drive_token_howto), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    token, { token = it }, label = { Text(stringResource(R.string.drive_token_paste)) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
                OutlinedTextField(clientId, { clientId = it }, label = { Text(stringResource(R.string.drive_client_id)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(clientSecret, { clientSecret = it }, label = { Text(stringResource(R.string.drive_client_secret)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                Text(stringResource(R.string.drive_client_hint), style = MaterialTheme.typography.bodySmall)
                Button(enabled = token.isNotBlank() && !saving, onClick = {
                    saving = true
                    scope.launch {
                        repo.call { putDriveToken(token.trim(), clientId.trim(), clientSecret.trim()) }
                            .onSuccess {
                                info = it
                                token = ""
                                clientSecret = ""
                                showMessage(ctx.getString(R.string.drive_token_saved))
                            }
                            .onFailure { showMessage(errorMessage(ctx, it)) }
                        saving = false
                    }
                }) { Text(stringResource(R.string.drive_token_save)) }
            }
        }
    }
}

// ---------------------------------------------------------------- 시스템
@Composable
fun SystemScreen(onLogs: () -> Unit, showMessage: (String) -> Unit) {
    val repo = LocalContext.current.container.repo
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<SystemInfo?>(null) }
    var error by remember { mutableStateOf<Throwable?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(reload) {
        repo.call { system() }.onSuccess { info = it; error = null }.onFailure { error = it }
    }

    fun run(kind: String) = scope.launch {
        val r = when (kind) {
            "reboot" -> repo.call { reboot() }
            "shutdown" -> repo.call { shutdown() }
            else -> repo.call { restartService() }
        }
        r.onSuccess { showMessage(ctx.getString(R.string.sys_cmd_sent)) }.onFailure { showMessage(errorMessage(ctx, it)) }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val s = info
        when {
            s == null && error != null -> item { ErrorBox(errorText(error), { reload++ }) }
            s == null -> item { CenterLoading(Modifier.heightIn(max = 200.dp)) }
            else -> {
                val t = s.throttled
                if (t != null && (t.under_voltage_now || t.under_voltage_ever)) {
                    item {
                        SectionCard(container = MaterialTheme.colorScheme.errorContainer) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.onErrorContainer)
                                Text(
                                    stringResource(if (t.under_voltage_now) R.string.sys_undervoltage_now else R.string.sys_undervoltage_ever),
                                    style = if (t.under_voltage_now) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                            Text(stringResource(R.string.sys_undervoltage_hint), color = MaterialTheme.colorScheme.onErrorContainer)
                        }
                    }
                }
                item {
                    SectionCard(s.hostname) {
                        LabelValue(stringResource(R.string.sys_version), s.version)
                        LabelValue(stringResource(R.string.sys_uptime), formatDuration(s.uptime_sec.toLong()))
                        LabelValue(stringResource(R.string.sys_service_uptime), formatDuration(s.service_uptime_sec.toLong()))
                        s.cpu_temp_c?.let { LabelValue(stringResource(R.string.sys_temp), "%.1f°C".format(it)) }
                        if (t != null && t.flags.isNotEmpty()) LabelValue(stringResource(R.string.sys_throttle), t.flags.joinToString(", "))
                        s.memory?.let { m -> LabelValue(stringResource(R.string.sys_memory), "${formatBytes(m.total - m.available)} / ${formatBytes(m.total)}") }
                        s.disk.forEach { (k, u) -> LabelValue(stringResource(R.string.sys_disk, k), "${formatBytes(u.used)} / ${formatBytes(u.total)}") }
                        LabelValue("IP", s.ip.joinToString(", "))
                        s.rclone?.let { LabelValue("rclone", it) }
                        if (s.load.isNotEmpty()) LabelValue(stringResource(R.string.sys_load), s.load.joinToString(" ") { "%.2f".format(it) })
                    }
                }
            }
        }
        item {
            SectionCard {
                FilledTonalButton(onClick = onLogs, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.AutoMirrored.Filled.Article, null)
                    Text(stringResource(R.string.sys_logs), Modifier.padding(start = 8.dp))
                }
                OutlinedButton(onClick = { confirm = "restart" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sys_restart_service)) }
                OutlinedButton(onClick = { confirm = "reboot" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sys_reboot)) }
                OutlinedButton(onClick = { confirm = "shutdown" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.sys_shutdown)) }
            }
        }
    }

    confirm?.let { kind ->
        DelayedConfirmDialog(
            title = stringResource(
                when (kind) { "reboot" -> R.string.sys_reboot; "restart" -> R.string.sys_restart_title; else -> R.string.sys_shutdown },
            ),
            text = stringResource(
                when (kind) { "reboot" -> R.string.sys_reboot_text; "restart" -> R.string.sys_restart_text; else -> R.string.sys_shutdown_text },
            ),
            confirmLabel = stringResource(
                when (kind) { "reboot" -> R.string.sys_reboot; "restart" -> R.string.sys_restart_service; else -> R.string.sys_shutdown },
            ),
            onDismiss = { confirm = null },
            onConfirm = { confirm = null; run(kind) },
        )
    }
}

// ---------------------------------------------------------------- 로그
@Composable
fun LogsScreen(showMessage: (String) -> Unit) {
    val repo = LocalContext.current.container.repo
    val ctx = LocalContext.current
    var level by remember { mutableStateOf("info") }
    var lines by remember { mutableStateOf<List<LogLine>?>(null) }
    var error by remember { mutableStateOf<Throwable?>(null) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(level, reload) {
        repo.call { logs(300, level) }.onSuccess { lines = it.lines; error = null }.onFailure { error = it }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            ConnectedChoice(
                listOf("debug" to "DEBUG", "info" to "INFO", "warning" to "WARN", "error" to "ERROR"),
                level, { level = it }, modifier = Modifier.weight(1f),
            )
            IconButton(onClick = {
                val text = lines.orEmpty().joinToString("\n") { "${formatTimeFull(it.time)} ${it.level} ${it.logger}: ${it.message}" }
                copy(ctx, text)
                showMessage(ctx.getString(R.string.copied))
            }) { Icon(Icons.Filled.ContentCopy, stringResource(R.string.copy)) }
        }
        when {
            lines == null && error != null -> ErrorBox(errorText(error), { reload++ })
            lines == null -> CenterLoading()
            else -> SelectionContainer {
                LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                    items(lines!!.reversed()) { l ->
                        Text(
                            "${formatTimeFull(l.time)} ${l.level.padEnd(7)} ${l.message}",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            color = when (l.level.uppercase()) {
                                "ERROR", "CRITICAL" -> MaterialTheme.colorScheme.error
                                "WARNING" -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

private fun copy(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("sd2drive log", text))
}

// ---------------------------------------------------------------- 앱
@Composable
fun AppSettingsScreen(onRepair: () -> Unit, onDashboard: () -> Unit) {
    val c = LocalContext.current.container
    val pis by c.store.pis.collectAsState(initial = emptyList())
    val selected by c.store.selectedId.collectAsState(initial = null)
    val notifyProgress by c.store.notifyProgress.collectAsState(initial = true)
    val notifyDone by c.store.notifyDone.collectAsState(initial = true)
    val dashOnStart by c.store.dashboardOnStart.collectAsState(initial = false)
    val scope = rememberCoroutineScope()
    var removeId by remember { mutableStateOf<String?>(null) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            SectionCard(stringResource(R.string.app_pis)) {
                pis.forEach { p ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = p.id == selected, onClick = {
                            scope.launch {
                                c.store.select(p.id)
                                c.repo.setTarget(c.store.toTarget(p))
                            }
                        })
                        Column(Modifier.weight(1f)) {
                            Text(p.name)
                            Text("${p.host}:${p.port}", style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton(onClick = { removeId = p.id }) { Icon(Icons.Filled.Delete, stringResource(R.string.remove)) }
                    }
                    HorizontalDivider()
                }
                FilledTonalButton(onClick = onRepair) { Text(stringResource(R.string.app_repair)) }
            }
        }
        item {
            SectionCard(stringResource(R.string.app_notifications)) {
                SwitchRow(notifyProgress, { v -> scope.launch { c.store.setNotifyProgress(v) } }) {
                    Text(stringResource(R.string.app_notify_progress), Modifier.weight(1f))
                }
                SwitchRow(notifyDone, { v -> scope.launch { c.store.setNotifyDone(v) } }) {
                    Text(stringResource(R.string.app_notify_done), Modifier.weight(1f))
                }
            }
        }
        item {
            SectionCard(stringResource(R.string.dash_title)) {
                Text(stringResource(R.string.dash_desc), style = MaterialTheme.typography.bodySmall)
                SwitchRow(dashOnStart, { v -> scope.launch { c.store.setDashboardOnStart(v) } }) {
                    Text(stringResource(R.string.dash_on_start), Modifier.weight(1f))
                }
                OutlinedButton(onClick = onDashboard) { Text(stringResource(R.string.dash_open)) }
            }
        }
        item {
            SectionCard(stringResource(R.string.app_info)) {
                LabelValue(stringResource(R.string.app_version), BuildConfig.VERSION_NAME + if (BuildConfig.DEBUG) " (debug)" else "")
                if (BuildConfig.DEBUG) {
                    val demoName = stringResource(R.string.demo_pi_name)
                    OutlinedButton(onClick = { c.repo.startDemo(demoName) }) { Text(stringResource(R.string.pair_demo)) }
                }
            }
        }
    }

    removeId?.let { id ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { removeId = null },
            title = { Text(stringResource(R.string.app_remove_pi)) },
            text = { Text(stringResource(R.string.app_remove_pi_text)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    removeId = null
                    scope.launch {
                        c.store.remove(id)
                        c.repo.setTarget(c.store.selected())
                    }
                }) { Text(stringResource(R.string.remove)) }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { removeId = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
