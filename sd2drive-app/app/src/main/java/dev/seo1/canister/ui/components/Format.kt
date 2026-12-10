package dev.seo1.canister.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.seo1.canister.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

fun formatBytes(b: Long?): String {
    if (b == null) return "-"
    val v = b.toDouble()
    return when {
        v >= 1L shl 40 -> "%.1f TB".format(Locale.ROOT, v / (1L shl 40))
        v >= 1L shl 30 -> "%.1f GB".format(Locale.ROOT, v / (1L shl 30))
        v >= 1L shl 20 -> "%.1f MB".format(Locale.ROOT, v / (1L shl 20))
        v >= 1L shl 10 -> "%.0f KB".format(Locale.ROOT, v / (1L shl 10))
        else -> "$b B"
    }
}

fun formatSpeed(bps: Double): String = formatBytes(bps.toLong()) + "/s"

@Composable
fun formatDuration(sec: Long?): String {
    if (sec == null || sec < 0) return stringResource(R.string.unknown)
    val h = sec / 3600
    val m = (sec % 3600) / 60
    return when {
        h > 0 -> stringResource(R.string.dur_hm, h, m)
        m > 0 -> stringResource(R.string.dur_m, m)
        else -> stringResource(R.string.dur_s, sec)
    }
}

@Composable
fun formatTime(epochSec: Double?): String {
    if (epochSec == null || epochSec <= 0) return stringResource(R.string.dash)
    val pattern = stringResource(R.string.datetime_pattern)
    return DateTimeFormatter.ofPattern(pattern, Locale.KOREAN)
        .format(Instant.ofEpochMilli((epochSec * 1000).toLong()).atZone(ZoneId.systemDefault()))
}

fun formatTimeFull(epochSec: Double): String =
    DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT)
        .format(Instant.ofEpochMilli((epochSec * 1000).toLong()).atZone(ZoneId.systemDefault()))

@Composable
fun stateLabel(state: String): String = stringResource(
    when (state) {
        "idle" -> R.string.state_idle
        "detected" -> R.string.state_detected
        "mounting" -> R.string.state_mounting
        "planning" -> R.string.state_planning
        "awaiting_start" -> R.string.state_awaiting_start
        "uploading" -> R.string.state_uploading
        "verifying" -> R.string.state_verifying
        "finishing" -> R.string.state_finishing
        "done" -> R.string.state_done
        "cancelled" -> R.string.state_cancelled
        "error" -> R.string.state_error
        "checking_backup" -> R.string.state_checking_backup
        "preparing" -> R.string.state_preparing
        "formatting" -> R.string.state_formatting
        "deleting_originals" -> R.string.state_deleting_originals
        "sonydb_backup" -> R.string.state_sonydb_backup
        "sonydb_delete" -> R.string.state_sonydb_delete
        "sonydb_restore" -> R.string.state_sonydb_restore
        "exporting" -> R.string.state_exporting
        else -> R.string.state_unknown
    },
)

@Composable
fun kindLabel(kind: String): String = when (kind) {
    "photo" -> stringResource(R.string.kind_photo)
    "video" -> stringResource(R.string.kind_video)
    "sidecar" -> stringResource(R.string.kind_sidecar)
    "other" -> stringResource(R.string.kind_other)
    "avchd_meta" -> stringResource(R.string.kind_avchd_meta)
    "preview" -> stringResource(R.string.kind_preview)
    else -> kind
}

@Composable
fun jobStatusLabel(status: String): String = when (status) {
    "planned" -> stringResource(R.string.job_planned)
    "queued" -> stringResource(R.string.job_queued)
    "running" -> stringResource(R.string.job_running)
    "done" -> stringResource(R.string.job_done)
    "partial" -> stringResource(R.string.job_partial)
    "failed" -> stringResource(R.string.job_failed)
    "cancelled" -> stringResource(R.string.job_cancelled)
    "interrupted" -> stringResource(R.string.job_interrupted)
    "error" -> stringResource(R.string.job_error)
    else -> status
}

@Composable
fun fileStatusLabel(status: String): String = when (status) {
    "pending" -> stringResource(R.string.file_pending)
    "done" -> stringResource(R.string.file_done)
    "exists" -> stringResource(R.string.file_exists)
    "skipped" -> stringResource(R.string.file_skipped)
    "failed" -> stringResource(R.string.file_failed)
    else -> status
}

@Composable
fun actionLabel(server: String?): String = when (server) {
    "format" -> stringResource(R.string.action_format)
    "delete_originals" -> stringResource(R.string.action_delete_originals)
    "sonydb_delete" -> stringResource(R.string.action_sonydb_delete)
    "sonydb_restore" -> stringResource(R.string.action_sonydb_restore)
    "sonydb_backup" -> stringResource(R.string.action_sonydb_backup)
    "delete_media" -> stringResource(R.string.action_delete_media)
    else -> server ?: ""
}
