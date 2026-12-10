package dev.seo1.canister.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import dev.seo1.canister.R
import dev.seo1.canister.data.api.BackupStatus
import dev.seo1.canister.data.api.Device
import dev.seo1.canister.data.api.PiState
import dev.seo1.canister.data.api.Progress
import dev.seo1.canister.data.repo.Conn
import dev.seo1.canister.data.repo.Live

/*
 * "지금 무슨 일이고, 카드를 빼도 되나"에 대한 하나의 답. 대시보드와 홈이 같이 쓴다.
 *
 * 원칙: 확실할 때만 "카드 빼도 돼요"라고 말한다. 연결이 끊겼거나 다시 잡는 중이거나, 백업 상태가 오래됐거나,
 * 업로드 진행 정보가 아직 안 왔으면 확신하지 않고 "확인 중"(NEUTRAL)으로 내린다.
 */

enum class Tone { NEUTRAL, PROGRESS, SAFE, WARN, ERROR }

enum class StepState { TODO, ACTIVE, DONE, PROBLEM }

data class AnswerStep(val label: Int, val value: String?, val state: StepState)

data class Answer(
    val tone: Tone,
    val icon: ImageVector?,          // null 이면 LoadingIndicator
    val status: String,              // 작은 윗줄: 지금 상태
    val headline: String,            // 큰 답
    val detail: String?,             // 답 아래 한 줄
    val fill: Float,                 // 대시보드 바탕이 차오르는 정도 0..1
    val steps: List<AnswerStep> = emptyList(),
    val progress: Progress? = null,
    val device: Device? = null,
    val action: String? = null,      // 사람이 할 일 한 줄 (대시보드는 읽기 전용이라 버튼 대신 안내)
)

@Composable
fun answerFor(live: Live): Answer {
    val s = live.state
    val p = live.progress
    val device = live.devices.firstOrNull { it.id == live.currentDeviceId } ?: live.devices.firstOrNull()

    when (live.conn) {
        Conn.OFFLINE -> return Answer(
            Tone.ERROR, Icons.Filled.WifiOff, stringResource(R.string.dash_offline),
            stringResource(R.string.dash_offline_head), stringResource(R.string.dash_offline_detail), 0f,
        )
        Conn.AUTH_FAILED -> return Answer(
            Tone.ERROR, Icons.Filled.Error, stringResource(R.string.dash_offline),
            stringResource(R.string.dash_reconnect_head), stringResource(R.string.pair_auth_failed), 0f,
        )
        Conn.NONE, Conn.CONNECTING -> return Answer(
            Tone.NEUTRAL, null,
            stringResource(if (live.syncedAt == 0L) R.string.conn_connecting else R.string.conn_reconnecting),
            stringResource(R.string.dash_unsure), stringResource(R.string.dash_unsure_conn), 0f,
        )
        Conn.LIVE, Conn.POLLING -> Unit
    }
    if (s == "error") {
        return Answer(
            Tone.ERROR, Icons.Filled.Error, stateLabel(s), stringResource(R.string.dash_need_check),
            live.lastError?.message ?: stringResource(R.string.dash_error_detail), 0f, device = device,
            action = stringResource(R.string.dash_action_error),
        )
    }
    if (s in PiState.BUSY_CARD) {
        val t = live.cardTool
        return Answer(
            Tone.PROGRESS, null, stateLabel(s), t?.action?.let { actionLabel(it) } ?: stringResource(R.string.dash_working),
            t?.message, 0f, device = device,
        )
    }
    if (s in setOf("detected", "mounting", "planning")) {
        return Answer(Tone.PROGRESS, null, stateLabel(s), stringResource(R.string.dash_preparing), device?.displayName, 0f, device = device)
    }
    // 계획은 섰지만 올릴 게 하나도 없으면 "시작 대기"가 아니다: 아래 백업 상태로 답한다
    val nothingToUpload = s == "awaiting_start" && p == null && device?.planned_upload_files == 0
    if (s == "awaiting_start" && !nothingToUpload) {
        return Answer(
            Tone.NEUTRAL, Icons.Filled.SdCard, stateLabel(s), stringResource(R.string.dash_wait_start),
            p?.let { stringResource(R.string.dash_planned, it.files_total, formatBytes(it.bytes_total)) }
                ?: stringResource(R.string.dash_wait_start_detail),
            0f, steps = uploadSteps(p).ifEmpty { waitSteps(device, live) }, device = device,
        )
    }
    if (s in PiState.UPLOADING) {
        if (p == null) {
            // 업로드가 막 시작됐거나 끝나는 순간: 진행 정보가 오기 전에는 이전 백업 상태로 판단하지 않는다
            return Answer(Tone.PROGRESS, null, stateLabel(s), stringResource(R.string.dash_unsure), device?.displayName, 0f, device = device)
        }
        val headline = when {
            p.phase == "waiting_network" -> stringResource(R.string.dash_net_wait)
            p.phase == "previews" || s != "uploading" -> stringResource(R.string.dash_finishing)
            p.eta_sec != null -> stringResource(R.string.dash_eta, formatDuration(p.eta_sec))
            else -> stringResource(R.string.state_uploading)
        }
        val (od, ot) = originals(p)
        return Answer(
            if (p.phase == "waiting_network") Tone.WARN else Tone.PROGRESS,
            Icons.Filled.CloudUpload, stateLabel(s), headline,
            stringResource(R.string.dash_pct_files, (p.fraction * 100).toInt(), od, ot),
            p.fraction, steps = uploadSteps(p), progress = p, device = device,
        )
    }

    // 업로드가 없을 때: 카드가 있으면 "빼도 되나"가 답이다
    if (device != null) {
        val bs = device.backup_status
        val job = live.lastJob?.takeIf { it.device_id == device.id }
        val checking = live.backupRunning.containsKey(device.id)
        val steps = if (job != null) doneSteps(job.files_done, job.files_total, bs?.let { it.backed_up to it.total }, checking, bs?.missing ?: 0) else emptyList()
        return when {
            checking -> Answer(Tone.NEUTRAL, null, device.displayName, stringResource(R.string.dash_checking), null, 0f, steps, device = device)
            // 방금 세운 계획이 Drive와 맞춰 보고 "올릴 게 없다"고 했으면, 예전 백업 확인 결과를 기다리지 않는다
            nothingToUpload && (bs == null || !bs.computed || bs.stale) -> Answer(
                Tone.SAFE, Icons.Filled.CheckCircle, device.displayName, stringResource(R.string.dash_done),
                stringResource(R.string.dash_done_plan), 1f, steps, device = device,
            )
            bs != null && bs.computed && bs.stale -> Answer(
                Tone.NEUTRAL, Icons.Filled.HourglassTop, device.displayName, stringResource(R.string.dash_stale),
                stringResource(R.string.backup_stale), 0f, steps, device = device,
                action = stringResource(R.string.dash_action_recheck),
            )
            bs != null && bs.computed && bs.missing == 0 -> Answer(
                Tone.SAFE, Icons.Filled.CheckCircle, device.displayName, stringResource(R.string.dash_safe),
                stringResource(R.string.dash_safe_detail, bs.total) +
                    if (bs.ignored > 0) " · " + stringResource(R.string.dash_ignored, bs.ignored) else "",
                1f, steps, device = device,
            )
            bs != null && bs.computed && excludedMissing(bs) >= bs.missing -> Answer(
                Tone.SAFE, Icons.Filled.CheckCircle, device.displayName, stringResource(R.string.dash_done),
                stringResource(R.string.dash_safe_detail, bs.total - bs.missing),
                1f, steps, device = device,
            )
            bs != null && bs.computed -> Answer(
                Tone.WARN, Icons.Filled.WarningAmber, device.displayName, stringResource(R.string.dash_unsafe),
                missingDetail(bs), 0f, steps, device = device, action = missingAction(bs),
            )
            else -> Answer(
                Tone.NEUTRAL, Icons.Filled.SdCard, device.displayName, stringResource(R.string.dash_not_checked), null, 0f, steps,
                device = device, action = stringResource(R.string.dash_action_recheck),
            )
        }
    }
    return Answer(
        Tone.NEUTRAL, Icons.Filled.HourglassTop, stateLabel(s), stringResource(R.string.dash_insert),
        live.lastJob?.let { stringResource(R.string.dash_last, it.card_label ?: it.device_id, it.files_done) }, 0f,
    )
}

/** "Drive에 없는 파일 22개 (3.0 GB) · 영상 20, 기타 2" */
@Composable
private fun missingDetail(bs: BackupStatus): String {
    val base = stringResource(R.string.dash_unsafe_detail, bs.missing, formatBytes(bs.missing_bytes))
    if (bs.missing_by_type.isEmpty()) return base
    val kinds = bs.missing_by_type.entries.sortedByDescending { it.value.count }
        .map { (k, v) -> kindLabel(k) to v.count }
        .joinToString(", ") { (name, n) -> "$name $n" }
    return "$base · $kinds"
}

/**
 * 없는 파일 중 업로드 설정에서 빠진 수. 이 파일들은 업로드 미리보기에 나오지 않으므로
 * "미리보기로 올려 주세요"라고 하면 안 된다. (예전 Pi 는 값을 안 주므로 기타 파일만 있을 때로 짐작)
 */
fun excludedMissing(bs: BackupStatus): Int = when {
    bs.missing_excluded > 0 -> bs.missing_excluded.coerceAtMost(bs.missing)
    bs.missing_by_type.isNotEmpty() && bs.missing_by_type.keys == setOf("other") -> bs.missing
    else -> 0
}

@Composable
private fun missingAction(bs: BackupStatus): String {
    val ex = excludedMissing(bs)
    val up = bs.missing - ex
    return when {
        up <= 0 -> stringResource(R.string.dash_action_excluded)
        ex > 0 -> stringResource(R.string.dash_action_upload_some, up, ex)
        else -> stringResource(R.string.dash_action_upload)
    }
}

/** 확인용 JPG 를 뺀 원본 진행 (done, total) */
fun originals(p: Progress): Pair<Int, Int> {
    val o = p.by_type.filterKeys { it != "preview" }.values
    return if (o.isEmpty()) p.files_done to p.files_total else o.sumOf { it.done } to o.sumOf { it.total }
}

private fun uploadSteps(p: Progress?): List<AnswerStep> {
    if (p == null) return emptyList()
    val (od, ot) = originals(p)
    val pv = p.by_type["preview"]
    val origDone = ot > 0 && od >= ot
    val list = mutableListOf(AnswerStep(R.string.dash_step_originals, "$od / $ot", if (origDone) StepState.DONE else StepState.ACTIVE))
    if (pv != null && pv.total > 0) {
        val st = when {
            pv.done >= pv.total -> StepState.DONE
            origDone -> StepState.ACTIVE
            else -> StepState.TODO
        }
        list += AnswerStep(R.string.dash_step_previews, "${pv.done} / ${pv.total}", st)
    }
    list += AnswerStep(R.string.dash_step_backup, null, StepState.TODO)
    return list
}

/** 시작 전: 올릴 것과 지금 백업 상태 */
private fun waitSteps(d: Device?, live: Live): List<AnswerStep> {
    val bs = d?.backup_status
    return listOf(
        AnswerStep(R.string.dash_step_originals, null, StepState.TODO),
        AnswerStep(
            R.string.dash_step_backup,
            bs?.takeIf { it.computed }?.let { "${it.backed_up} / ${it.total}" },
            when {
                d != null && live.backupRunning.containsKey(d.id) -> StepState.ACTIVE
                bs == null || !bs.computed || bs.stale -> StepState.TODO
                bs.missing > 0 -> StepState.PROBLEM
                else -> StepState.DONE
            },
        ),
    )
}

private fun doneSteps(done: Int, total: Int, backup: Pair<Int, Int>?, checking: Boolean, missing: Int): List<AnswerStep> = listOf(
    AnswerStep(R.string.dash_step_originals, "$done / $total", if (done >= total) StepState.DONE else StepState.PROBLEM),
    AnswerStep(
        R.string.dash_step_backup,
        backup?.let { "${it.first} / ${it.second}" },
        when {
            checking -> StepState.ACTIVE
            backup == null -> StepState.TODO
            missing > 0 -> StepState.PROBLEM
            else -> StepState.DONE
        },
    ),
)

// ───────────────────────── 색 ─────────────────────────

/** 대시보드(항상 어두운 화면)의 바탕 채움색과 강조색 */
data class ToneColors(val fill: Color, val accent: Color)

val SafeAccentDark = Color(0xFF9BE3AE)
val WarnAccentDark = Color(0xFFFFCF6B)

@Composable
fun toneColors(t: Tone): ToneColors {
    val cs = MaterialTheme.colorScheme
    return when (t) {
        Tone.PROGRESS -> ToneColors(cs.primaryContainer, cs.primary)
        Tone.SAFE -> ToneColors(Color(0xFF1C4A2C), SafeAccentDark)
        Tone.WARN -> ToneColors(Color(0xFF4D3A0B), WarnAccentDark)
        Tone.ERROR -> ToneColors(cs.errorContainer, cs.error)
        Tone.NEUTRAL -> ToneColors(cs.surfaceContainerHighest, cs.onSurfaceVariant)
    }
}

/** 폰 화면(밝거나 어두운 테마) 카드에 쓰는 바탕색과 글자색. 대시보드와 같은 뜻의 색을 쓴다. */
@Composable
fun toneContainer(t: Tone): Pair<Color, Color> {
    val cs = MaterialTheme.colorScheme
    val dark = cs.surface.luminance() < 0.5f
    return when (t) {
        Tone.PROGRESS -> cs.primaryContainer to cs.onPrimaryContainer
        Tone.SAFE -> if (dark) Color(0xFF1C4A2C) to Color(0xFFB7F1C5) else Color(0xFFC4EED0) to Color(0xFF00210E)
        Tone.WARN -> if (dark) Color(0xFF4D3A0B) to Color(0xFFFFDEA6) else Color(0xFFFFDEA6) to Color(0xFF271900)
        Tone.ERROR -> cs.errorContainer to cs.onErrorContainer
        Tone.NEUTRAL -> cs.surfaceContainerHigh to cs.onSurface
    }
}
