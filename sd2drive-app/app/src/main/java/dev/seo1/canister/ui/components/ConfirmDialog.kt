package dev.seo1.canister.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.seo1.canister.R
import dev.seo1.canister.data.api.ApiException
import dev.seo1.canister.data.api.CardAction
import dev.seo1.canister.data.api.CardToolFinished
import dev.seo1.canister.data.api.Prepare
import dev.seo1.canister.data.repo.Conn
import dev.seo1.canister.data.repo.PiEvent
import dev.seo1.canister.data.repo.PiRepository
import dev.seo1.canister.container
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

const val CONFIRM_DELAY_MS = 1_500

private sealed interface Step {
    data object Loading : Step
    data class Ready(val prep: Prepare, val receivedAt: Long) : Step
    data class Failed(val error: Throwable) : Step
    data object Running : Step
}

/**
 * 파괴적 작업 공통 두 번 확인 다이얼로그 (앱 명세 §5).
 * 화면의 버튼(1번째) → 이 다이얼로그가 뜨며 prepare → 확인 버튼(2번째, 1.5초 뒤 활성) → confirm → 진행 → 끝.
 */
@Composable
fun ConfirmActionDialog(
    action: CardAction,
    deviceId: String,
    body: JsonObject,
    title: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onFinished: (CardToolFinished) -> Unit,
    onGoUpload: (() -> Unit)? = null,
    repo: PiRepository = LocalContext.current.container.repo,
    extra: @Composable (Prepare) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<Step>(Step.Loading) }
    var attempt by remember { mutableIntStateOf(0) }
    var confirmError by remember { mutableStateOf<Throwable?>(null) }
    val live by repo.live.collectAsState()

    // prepare (처음, 그리고 토큰 만료 등으로 다시)
    LaunchedEffect(attempt) {
        // 토큰 자동 갱신은 화면을 흔들지 않게 조용히 (이미 Ready면 Loading으로 바꾸지 않는다)
        if (step !is Step.Ready) step = Step.Loading
        repo.call { prepare(action, deviceId, body) }
            .onSuccess { step = Step.Ready(it, System.currentTimeMillis()) }
            .onFailure { step = Step.Failed(it) }
    }

    // 60초 토큰: 만료 직전에 자동으로 다시 prepare
    val ready = step as? Step.Ready
    LaunchedEffect(ready?.receivedAt) {
        val r = ready ?: return@LaunchedEffect
        if (!r.prep.allowed || r.prep.confirm_token == null) return@LaunchedEffect
        delay((r.prep.expires_in.coerceAtLeast(5) - 3) * 1000L)
        if (step === r) attempt++
    }

    // 실행 중 응답이 너무 오래 없거나 연결이 끊기면 창을 닫을 수 있게 한다 (작업은 Pi에서 계속된다)
    var stuck by remember { mutableStateOf(false) }
    LaunchedEffect(step is Step.Running) {
        stuck = false
        if (step is Step.Running) {
            delay(90_000)
            stuck = true
        }
    }
    val canClose = step !is Step.Running || stuck || live.conn == Conn.OFFLINE

    // 실행 중: 결과 이벤트 기다리기
    LaunchedEffect(step is Step.Running) {
        if (step !is Step.Running) return@LaunchedEffect
        repo.events.collect { ev ->
            if (ev is PiEvent.ToolFinished && ev.ev.device_id == deviceId && ev.ev.action == action.server) {
                onFinished(ev.ev)
            }
        }
    }

    // 1.5초 지연 진행 (버튼 안 표시)
    val armed = remember { Animatable(0f) }
    LaunchedEffect(ready?.receivedAt) {
        // 한 번 활성화된 버튼은 토큰을 새로 받아도 다시 끄지 않는다
        if (armed.value >= 1f && ready?.prep?.allowed == true) return@LaunchedEffect
        armed.snapTo(0f)
        if (ready != null && ready.prep.allowed) {
            armed.animateTo(1f, tween(CONFIRM_DELAY_MS, easing = LinearEasing))
        }
    }

    val prep = ready?.prep
    val missing = prep?.backup_status?.missing ?: 0
    val warn = prep != null && (missing > 0 || !prep.allowed)
    val container = if (warn) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val onContainer = if (warn) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface

    AlertDialog(
        onDismissRequest = { if (canClose) onDismiss() },
        containerColor = container,
        titleContentColor = onContainer,
        textContentColor = onContainer,
        icon = if (warn) ({ Icon(Icons.Filled.Warning, null) }) else null,
        title = { Text(title) },
        text = {
            Column(
                Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (val s = step) {
                    Step.Loading -> {
                        val b = live.backupRunning[deviceId]
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            LoadingIndicator(Modifier.size(40.dp))
                            Column {
                                Text(stringResource(R.string.confirm_checking))
                                if (b != null) {
                                    Text(backupPhase(b.phase, b.files_done, b.files_total), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }

                    is Step.Failed -> Text(errorText(s.error))
                    Step.Running -> {
                        val p = live.cardTool
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            LoadingIndicator(Modifier.size(40.dp))
                            Column {
                                Text(stringResource(R.string.confirm_running, actionLabel(action.server)))
                                if (p?.message != null) Text(p.message, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (canClose) Text(stringResource(R.string.confirm_stuck), style = MaterialTheme.typography.bodyMedium)
                    }

                    is Step.Ready -> PrepareBody(s.prep, onContainer, extra)
                }
                confirmError?.let { Text(errorText(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (step is Step.Ready && prep != null) {
                if (!prep.allowed) {
                    if (prep.blocked_reason == "unbacked_files" && onGoUpload != null) {
                        Button(onClick = onGoUpload) { Text(stringResource(R.string.confirm_upload_first)) }
                    }
                } else {
                    val enabled = armed.value >= 1f
                    Button(
                        enabled = enabled,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        onClick = {
                            val token = prep.confirm_token ?: return@Button
                            confirmError = null
                            scope.launch {
                                step = Step.Running
                                repo.call { confirm(action, deviceId, token) }
                                    .onFailure { e ->
                                        if ((e as? ApiException)?.isTokenProblem == true) {
                                            attempt++
                                        } else {
                                            confirmError = e
                                            step = Step.Failed(e)
                                        }
                                    }
                            }
                        },
                    ) {
                        // 활성화까지 남은 시간을 버튼 안에 표시
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(confirmLabel, fontWeight = FontWeight.Bold)
                            if (!enabled) {
                                LinearProgressIndicator(
                                    progress = { armed.value },
                                    modifier = Modifier.padding(top = 4.dp).size(width = 56.dp, height = 3.dp),
                                    drawStopIndicator = {},
                                )
                            }
                        }
                    }
                }
            } else if (step is Step.Failed) {
                TextButton(onClick = { confirmError = null; attempt++ }) { Text(stringResource(R.string.retry)) }
            }
        },
        dismissButton = {
            if (step !is Step.Running) TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            else if (canClose) TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
fun backupPhase(phase: String?, done: Int?, total: Int?): String {
    val name = when (phase) {
        "scanning" -> stringResource(R.string.backup_phase_scanning)
        "drive" -> stringResource(R.string.backup_phase_drive)
        "comparing" -> stringResource(R.string.backup_phase_comparing)
        else -> stringResource(R.string.backup_phase_working)
    }
    return if (done != null && total != null && total > 0) "$name ($done / $total)" else name
}

@Composable
private fun PrepareBody(prep: Prepare, onContainer: Color, extra: @Composable (Prepare) -> Unit) {
    val bs = prep.backup_status
    val missing = bs?.missing ?: 0
    if (missing > 0) {
        Text(
            stringResource(R.string.confirm_unbacked_big, missing),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
    }
    if (!prep.allowed) {
        Text(
            when (prep.blocked_reason) {
                "unbacked_files" -> stringResource(R.string.blocked_unbacked)
                "nothing_to_delete" -> stringResource(R.string.blocked_nothing)
                else -> prep.blocked_reason ?: ""
            },
            fontWeight = FontWeight.SemiBold,
        )
    }
    prep.device?.let { d ->
        LabelValue(stringResource(R.string.card), d.label ?: d.id)
        LabelValue(stringResource(R.string.capacity_fs), "${formatBytes(d.size)} · ${d.fs ?: "-"}")
    }
    prep.last_job?.let { j ->
        LabelValue(stringResource(R.string.last_upload), "${formatTime(j.finished_at ?: j.started_at)} · ${jobStatusLabel(j.status)}")
    }
    HorizontalDivider(color = onContainer.copy(alpha = 0.2f))
    if (bs != null) {
        Text(stringResource(R.string.drive_backup), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.backed_of_total, bs.total, bs.backed_up))
        if (missing > 0) {
            Text(stringResource(R.string.unbacked_n_bytes, missing, formatBytes(bs.missing_bytes)))
            bs.missing_by_type.forEach { (k, v) ->
                Text("· ${kindLabel(k)} ${v.count} (${formatBytes(v.bytes)})", style = MaterialTheme.typography.bodySmall)
            }
            ExpandableList(stringResource(R.string.unbacked_sample), bs.missing_sample)
        }
        if (bs.ignored > 0) {
            Text(stringResource(R.string.ignored_n, bs.ignored, formatBytes(bs.ignored_bytes)), style = MaterialTheme.typography.bodySmall)
        }
    }
    prep.sony_db?.let { s ->
        HorizontalDivider(color = onContainer.copy(alpha = 0.2f))
        Text(stringResource(R.string.sony_db_backup), style = MaterialTheme.typography.titleSmall)
        Text(
            if (s.last_backup_at != null) stringResource(R.string.sony_backup_last, formatTime(s.last_backup_at))
            else stringResource(R.string.sony_backup_none),
        )
        if (s.present && s.auto_backup) Text(stringResource(R.string.sony_auto_backup))
    }
    extra(prep)
    if (prep.notes.isNotEmpty()) {
        HorizontalDivider(color = onContainer.copy(alpha = 0.2f))
        prep.notes.forEach { Text("· $it", style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
fun ExpandableList(title: String, items: List<String>) {
    if (items.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) {
        Text(if (open) stringResource(R.string.hide_x, title) else stringResource(R.string.show_x, title, items.size))
    }
    AnimatedVisibility(open) {
        Column(Modifier.padding(start = 8.dp)) {
            items.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** prepare 없는 두 번 확인 (재부팅/종료). 확인 버튼은 1.5초 뒤에 켜진다. */
@Composable
fun DelayedConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val armed = remember { Animatable(0f) }
    LaunchedEffect(Unit) { armed.animateTo(1f, tween(CONFIRM_DELAY_MS, easing = LinearEasing)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Warning, null) },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(text)
                if (armed.value < 1f) LinearProgressIndicator(progress = { armed.value }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(
                enabled = armed.value >= 1f,
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
