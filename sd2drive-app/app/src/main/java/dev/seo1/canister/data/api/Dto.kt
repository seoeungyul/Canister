@file:Suppress("PropertyName")

package dev.seo1.canister.data.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Pi API(docs/API.md, sd2drive_spec.md §9)와 1:1 DTO.
 * 서버가 필드를 더해도 깨지지 않도록 모든 필드에 기본값을 두고 모르는 키는 무시한다.
 */
val ApiJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
    isLenient = true
}

@Serializable
data class Health(val name: String = "", val version: String = "", val hostname: String = "")

@Serializable
data class ErrorEnvelope(val error: ErrorBody? = null)

@Serializable
data class ErrorBody(
    val code: String = "",
    val message: String = "",
    val reasons: List<String> = emptyList(),
    val fields: Map<String, String> = emptyMap(),
    val job_id: String? = null,
)

@Serializable
data class Issue(
    val code: String = "",
    val message: String = "",
    val at: Double? = null,
    val device_id: String? = null,
    val job_id: String? = null,
    val will_retry: Boolean? = null,
)

@Serializable
data class Current(val device_id: String? = null, val job_id: String? = null)

@Serializable
data class TypeProgress(
    val done: Int = 0,
    val total: Int = 0,
    val bytes_done: Long = 0,
    val bytes_total: Long = 0,
)

@Serializable
data class Progress(
    val job_id: String = "",
    val phase: String = "uploading",
    val files_total: Int = 0,
    val files_done: Int = 0,
    val bytes_total: Long = 0,
    val bytes_done: Long = 0,
    val speed_bps: Double = 0.0,
    val eta_sec: Long? = null,
    val by_type: Map<String, TypeProgress> = emptyMap(),
    val current_file: String? = null,
    val retry_in_sec: Long? = null,
    val retry: Int? = null,
) {
    val fraction: Float
        get() = when {
            bytes_total > 0 -> (bytes_done.toDouble() / bytes_total).toFloat().coerceIn(0f, 1f)
            files_total > 0 -> (files_done.toFloat() / files_total).coerceIn(0f, 1f)
            else -> 0f
        }
}

@Serializable
data class Usage(val total: Long = 0, val used: Long = 0, val free: Long = 0)

@Serializable
data class JobRef(
    val id: String = "",
    val status: String = "",
    val started_at: Double? = null,
    val finished_at: Double? = null,
)

@Serializable
data class CountBytes(val count: Int = 0, val bytes: Long = 0)

@Serializable
data class BackupStatus(
    val scope: String = "all",
    val device_id: String? = null,
    val computed: Boolean = true,
    val total: Int = 0,
    val total_bytes: Long = 0,
    val backed_up: Int = 0,
    val missing: Int = 0,
    val missing_bytes: Long = 0,
    val missing_by_type: Map<String, CountBytes> = emptyMap(),
    val missing_sample: List<String> = emptyList(),
    /** 없는 파일 중 업로드 설정에서 빠져 업로드 미리보기에 나오지 않는 것 */
    val missing_excluded: Int = 0,
    val missing_excluded_bytes: Long = 0,
    val missing_excluded_sample: List<String> = emptyList(),
    val ignored: Int = 0,
    val ignored_bytes: Long = 0,
    val ignored_sample: List<String> = emptyList(),
    val checked_at: Double? = null,
    val duration_sec: Double? = null,
    val hashed_files: Int = 0,
    val last_job: JobRef? = null,
    val stale: Boolean = false,
)

@Serializable
data class Device(
    val id: String = "",
    val devnode: String = "",
    val disk: String? = null,
    val devtype: String? = null,
    val fs: String? = null,
    val label: String? = null,
    val size: Long = 0,
    val disk_size: Long = 0,
    val bus: String? = null,
    val removable: Boolean = false,
    val model: String? = null,
    val fake: Boolean = false,
    val mounted: Boolean = false,
    val ejected: Boolean = false,
    val mount_error: String? = null,
    val usage: Usage? = null,
    val cameras: List<String> = emptyList(),
    val sony_db_present: Boolean = false,
    val backup_status: BackupStatus? = null,
    val planned_job_id: String? = null,
    /** 계획대로라면 올릴 파일 수 (계획이 없으면 null) */
    val planned_upload_files: Int? = null,
    val last_job: JobRef? = null,
    val inserted_at: Double? = null,
) {
    val displayName: String get() = label?.takeIf { it.isNotBlank() } ?: id
}

@Serializable
data class DeviceList(val devices: List<Device> = emptyList())

@Serializable
data class Status(
    val state: String = "idle",
    val current: Current? = null,
    val progress: Progress? = null,
    val devices: List<Device> = emptyList(),
    val drive_issue: Issue? = null,
    val last_error: Issue? = null,
    val queue: Int = 0,
)

@Serializable
data class PlanType(
    val count: Int = 0,
    val bytes: Long = 0,
    val upload_count: Int = 0,
    val upload_bytes: Long = 0,
    val exists: Int = 0,
)

@Serializable
data class Folder(val path: String = "", val counts: Map<String, Int> = emptyMap(), val bytes: Long = 0)

@Serializable
data class PlanSummary(
    val files: Int = 0,
    val bytes: Long = 0,
    val upload_files: Int = 0,
    val upload_bytes: Long = 0,
    val exists: Int = 0,
    val renamed: Int = 0,
    val skipped_conflict: Int = 0,
    val excluded: Map<String, Int> = emptyMap(),
    val by_type: Map<String, PlanType> = emptyMap(),
    val folders: List<Folder> = emptyList(),
    val cameras: List<String> = emptyList(),
    val drive_checked: Boolean = true,
)

@Serializable
data class Plan(
    val device_id: String = "",
    val job_id: String = "",
    val status: String = "",
    val overrides: JsonObject? = null,
    val created_at: Double? = null,
    val summary: PlanSummary = PlanSummary(),
)

@Serializable
data class Job(
    val id: String = "",
    val device_id: String = "",
    val card_label: String? = null,
    val status: String = "",
    val created_at: Double? = null,
    val started_at: Double? = null,
    val finished_at: Double? = null,
    val duration_sec: Double? = null,
    val retry_of: String? = null,
    val attempts: Int = 1,
    val error: Issue? = null,
    val files_total: Int = 0,
    val files_done: Int = 0,
    val bytes_total: Long = 0,
    val bytes_done: Long = 0,
    val counts: Map<String, Int> = emptyMap(),
    val by_type: Map<String, TypeProgress> = emptyMap(),
    val summary: PlanSummary? = null,
)

@Serializable
data class JobList(val jobs: List<Job> = emptyList(), val total: Int = 0, val limit: Int = 50, val offset: Int = 0)

@Serializable
data class JobFile(
    val id: Long = 0,
    val src: String = "",
    val kind: String = "",
    val size: Long = 0,
    val mtime: Double? = null,
    val dest: String? = null,
    val status: String = "",
    val error: String? = null,
)

@Serializable
data class JobFiles(
    val job_id: String = "",
    val total: Int = 0,
    val limit: Int = 100,
    val offset: Int = 0,
    val files: List<JobFile> = emptyList(),
)

@Serializable
data class SonyGroup(
    val label: String = "",
    val present: Boolean = false,
    val delete: String = "never",
    val file_count: Int = 0,
    val bytes: Long = 0,
    val last_modified: Double? = null,
)

@Serializable
data class SonyDetection(
    val present: Boolean = false,
    val profile_status: String? = null,
    val groups: Map<String, SonyGroup> = emptyMap(),
)

@Serializable
data class SonyBackup(
    val id: String = "",
    val device_id: String = "",
    val label: String? = null,
    val created_at: Double? = null,
    val size: Long = 0,
    val groups: Map<String, CountBytesFiles> = emptyMap(),
    val reason: String? = null,
    val drive_path: String? = null,
    val available: Boolean = true,
)

@Serializable
data class CountBytesFiles(val file_count: Int = 0, val bytes: Long = 0)

@Serializable
data class SonyDb(
    val device_id: String = "",
    val mounted: Boolean = false,
    val detection: SonyDetection? = null,
    val backups: List<SonyBackup> = emptyList(),
    val notes: List<String> = emptyList(),
)

@Serializable
data class SonyBackups(
    val device_id: String? = null,
    val lineage: List<String> = emptyList(),
    val backups: List<SonyBackup> = emptyList(),
    val other_cards: List<SonyBackup> = emptyList(),
)

@Serializable
data class PrepDevice(
    val id: String = "",
    val label: String? = null,
    val fs: String? = null,
    val size: Long = 0,
    val devnode: String? = null,
)

@Serializable
data class PrepSony(val present: Boolean = false, val last_backup_at: Double? = null, val auto_backup: Boolean = false)

@Serializable
data class FormatInfo(val fs: String = "", val label: String = "")

@Serializable
data class Prepare(
    val action: String = "",
    val confirm_token: String? = null,
    val expires_in: Int = 60,
    val device: PrepDevice? = null,
    val last_job: JobRef? = null,
    val backup_status: BackupStatus? = null,
    val sony_db: PrepSony? = null,
    val allowed: Boolean = false,
    val blocked_reason: String? = null,
    val notes: List<String> = emptyList(),
    val format: FormatInfo? = null,
    val delete_count: Int? = null,
    val delete_bytes: Long? = null,
    val delete_not_uploaded: Int? = null,
    val media_types: List<String> = emptyList(),
    val delete_groups: List<String> = emptyList(),
    val backup: SonyBackup? = null,
    val same_card: Boolean? = null,
)

@Serializable
data class Started(val started: Boolean = false, val action: String? = null, val device_id: String? = null)

@Serializable
data class Option(val value: JsonElement? = null, val label: String = "")

@Serializable
data class SchemaItem(
    val key: String = "",
    val group: String = "misc",
    val type: String = "string",
    val default: JsonElement? = null,
    val label: String = "",
    val description: String = "",
    val options: List<Option> = emptyList(),
    val item_options: List<Option> = emptyList(),
    val item_pattern: String? = null,
    val min: Long? = null,
    val max: Long? = null,
    val pattern: String? = null,
    val nullable: Boolean = false,
    val min_items: Int? = null,
)

@Serializable
data class SettingsGroup(val id: String = "", val label: String = "")

@Serializable
data class Settings(
    val values: JsonObject = JsonObject(emptyMap()),
    val schema: List<SchemaItem> = emptyList(),
    val groups: List<SettingsGroup> = emptyList(),
    val overridable: List<String> = emptyList(),
)

@Serializable
data class Quota(val total: Long? = null, val used: Long? = null, val trashed: Long? = null, val other: Long? = null, val free: Long? = null)

@Serializable
data class DriveInfo(
    val remote: String = "",
    val root: String = "",
    val configured: Boolean = false,
    val custom_client_id: Boolean = false,
    val rclone: String? = null,
    val ok: Boolean = false,
    val auth_valid: Boolean? = null,
    val quota: Quota? = null,
    val error: Issue? = null,
)

@Serializable
data class DriveTest(val ok: Boolean = false, val path: String? = null, val files_at_root: Int? = null, val error: Issue? = null)

@Serializable
data class Throttled(
    val raw: String? = null,
    val flags: List<String> = emptyList(),
    val under_voltage_now: Boolean = false,
    val under_voltage_ever: Boolean = false,
)

@Serializable
data class Memory(val total: Long = 0, val available: Long = 0, val swap_total: Long = 0, val swap_free: Long = 0)

@Serializable
data class SystemInfo(
    val name: String = "",
    val version: String = "",
    val hostname: String = "",
    val uptime_sec: Double = 0.0,
    val service_uptime_sec: Double = 0.0,
    val cpu_temp_c: Double? = null,
    val throttled: Throttled? = null,
    val memory: Memory? = null,
    val disk: Map<String, Usage> = emptyMap(),
    val ip: List<String> = emptyList(),
    val rclone: String? = null,
    val load: List<Double> = emptyList(),
)

@Serializable
data class LogLine(val time: Double = 0.0, val level: String = "", val logger: String = "", val message: String = "")

@Serializable
data class Logs(val lines: List<LogLine> = emptyList())

@Serializable
data class Ok(val ok: Boolean = false, val command: String? = null)

@Serializable
data class StateEvent(val state: String = "idle", val current: Current? = null)

@Serializable
data class DeviceRemoved(val id: String = "", val devnode: String? = null, val reason: String? = null)

@Serializable
data class PlanReady(val device_id: String = "", val job_id: String = "", val summary: PlanSummary = PlanSummary())

@Serializable
data class BackupStatusEvent(
    val device_id: String = "",
    val running: Boolean = false,
    val phase: String? = null,
    val files_done: Int? = null,
    val files_total: Int? = null,
    val result: BackupStatus? = null,
    val error: String? = null,
    val message: String? = null,
)

@Serializable
data class CardToolProgress(
    val action: String = "",
    val device_id: String = "",
    val phase: String? = null,
    val message: String? = null,
    val total: Int? = null,
)

@Serializable
data class CardToolFinished(
    val action: String = "",
    val device_id: String = "",
    val ok: Boolean = false,
    val result: JsonObject? = null,
    val error: ErrorBody? = null,
)

@Serializable
data class SettingsChanged(val changed: JsonElement? = null)

@Serializable
data class PairInfo(
    val name: String,
    val host: String,
    val port: Int,
    val token: String,
)

object JobStatus {
    const val DONE = "done"
    const val PARTIAL = "partial"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"
    const val ERROR = "error"
    const val INTERRUPTED = "interrupted"
    val FINISHED = setOf(DONE, PARTIAL, FAILED, CANCELLED, ERROR, INTERRUPTED)
}

object PiState {
    val UPLOADING = setOf("uploading", "verifying", "finishing")
    val BUSY_CARD = setOf(
        "checking_backup", "preparing", "formatting", "deleting_originals",
        "sonydb_backup", "sonydb_delete", "sonydb_restore", "exporting",
    )
}

// ---------------------------------------------------------------- 갤러리 / 셀렉
@Serializable
data class MediaItem(
    val path: String = "",
    val name: String = "",
    val kind: String = "photo",
    val size: Long = 0,
    val mtime: Double = 0.0,
    val raw: Boolean = false,
    /** 촬영 시각 (카메라 시계 그대로, 보정 반영). 모르면 null → mtime 으로 */
    val taken: String? = null,
)

@Serializable
data class MediaList(val device_id: String = "", val total: Int = 0, val items: List<MediaItem> = emptyList())

@Serializable
data class ExifEditItem(val path: String = "", val edit: JsonObject = JsonObject(emptyMap()), val uploaded: Boolean = false)

@Serializable
data class ExifEdits(val device_id: String = "", val items: List<ExifEditItem> = emptyList())

@Serializable
data class ExifEditResult(val device_id: String = "", val files: Int = 0, val edit: JsonObject? = null)

@Serializable
data class ExifSummary(val key: String = "", val label: String = "", val value: String = "")

@Serializable
data class ExifTag(val name: String = "", val value: String = "")

@Serializable
data class ExifGroup(val group: String = "", val tags: List<ExifTag> = emptyList())

@Serializable
data class ExifInfo(
    val summary: List<ExifSummary> = emptyList(),
    val groups: List<ExifGroup> = emptyList(),
    val editable: Map<String, String> = emptyMap(),
    val editable_labels: Map<String, String> = emptyMap(),
)

@Serializable
data class SelectStarted(val started: Boolean = false, val device_id: String = "", val dest: String = "", val files: Int = 0)

@Serializable
data class SelectProgress(val device_id: String = "", val done: Int = 0, val total: Int = 0, val current: String? = null)

@Serializable
data class SelectError(val path: String = "", val message: String = "")

@Serializable
data class SelectFinished(
    val device_id: String = "",
    val ok: Boolean = false,
    val dest: String = "",
    val total: Int = 0,
    val copied: Int = 0,
    val uploaded: Int = 0,
    val exists: Int = 0,
    val failed: Int = 0,
    val errors: List<SelectError> = emptyList(),
)
