package dev.seo1.canister.data.api

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** 파괴적 카드 작업 (prepare → confirm). path 는 /devices/{id}/ 뒤, server 는 이벤트의 action 이름. */
enum class CardAction(val path: String, val server: String) {
    FORMAT("format", "format"),
    DELETE_ORIGINALS("delete-originals", "delete_originals"),
    SONY_DELETE("sony-db/delete", "sonydb_delete"),
    SONY_RESTORE("sony-db/restore", "sonydb_restore"),
    DELETE_MEDIA("media/delete", "delete_media");

    companion object {
        fun fromServer(name: String?): CardAction? = entries.firstOrNull { it.server == name }
    }
}

/** API 오류. message 는 서버가 보낸 한국어라 그대로 보여줄 수 있다. */
class ApiException(
    val http: Int,
    val code: String,
    override val message: String,
    val body: ErrorBody? = null,
) : Exception(message) {
    val isAuth get() = http == 401 || code == "unauthorized"
    val isConnection get() = http == 0
    val isTokenProblem get() = code in setOf("invalid_token", "token_mismatch", "state_changed", "token_expired")

    companion object {
        const val CONNECTION = "connection"
    }
}

/** SSE 메시지. data 는 이벤트별 JSON 그대로. */
data class SseEvent(val event: String, val data: String, val id: String? = null)

/**
 * Pi 와 이야기하는 모든 길. 실제 HTTP 구현([HttpBackend])과 디버그 빌드의 데모 구현([DemoBackend])이 있다.
 */
interface PiBackend {
    suspend fun health(): Health
    suspend fun status(): Status
    suspend fun devices(): DeviceList
    suspend fun plan(deviceId: String, overrides: JsonObject?): Plan
    suspend fun getPlan(deviceId: String): Plan
    suspend fun backupStatus(deviceId: String): BackupStatus
    suspend fun refreshBackupStatus(deviceId: String)
    suspend fun eject(deviceId: String): Device
    suspend fun media(deviceId: String): MediaList
    /** 썸네일 JPEG. 만들 수 없는 파일(영상 등)이면 null */
    suspend fun thumb(deviceId: String, path: String, size: Int): ByteArray?
    suspend fun exif(deviceId: String, path: String): ExifInfo
    /** 원본 파일을 스트리밍할 주소와 OkHttp 클라이언트(인증 헤더 포함). 데모에서는 null */
    fun mediaSource(deviceId: String, path: String): MediaSource? = null
    /** 원본 파일 전체 (사진 원본 보기용) */
    suspend fun original(deviceId: String, path: String): ByteArray?
    suspend fun selectExport(deviceId: String, body: JsonObject): SelectStarted
    /** 업로드 때 적용할 EXIF 보정 (카드 원본은 그대로) */
    suspend fun exifEdits(deviceId: String): ExifEdits
    /** body: {files, exif} — exif 가 비면 보정을 지운다 */
    suspend fun setExifEdits(deviceId: String, body: JsonObject): ExifEditResult
    suspend fun startJob(deviceId: String, overrides: JsonObject?): Job
    suspend fun jobs(limit: Int = 50, offset: Int = 0, deviceId: String? = null): JobList
    suspend fun job(id: String): Job
    suspend fun jobFiles(id: String, status: String?, type: String?, limit: Int = 100, offset: Int = 0): JobFiles
    suspend fun cancelJob(id: String): Job
    suspend fun retryJob(id: String): Job
    suspend fun sonyDb(deviceId: String): SonyDb
    suspend fun sonyBackupNow(deviceId: String): SonyBackup
    suspend fun sonyBackups(deviceId: String): SonyBackups
    suspend fun prepare(action: CardAction, deviceId: String, body: JsonObject): Prepare
    suspend fun confirm(action: CardAction, deviceId: String, token: String): Started
    suspend fun settings(): Settings
    suspend fun patchSettings(patch: JsonObject): Settings
    suspend fun resetSettings(): Settings
    suspend fun drive(): DriveInfo
    suspend fun putDriveToken(token: String, clientId: String?, clientSecret: String?): DriveInfo
    suspend fun driveTest(): DriveTest
    suspend fun system(): SystemInfo
    suspend fun logs(lines: Int, level: String): Logs
    suspend fun ackError()
    suspend fun restartService()
    suspend fun reboot()
    suspend fun shutdown()

    /** SSE 구독. 연결이 끊기면 예외로 끝나거나 정상 종료한다 (재연결은 리포지토리가 한다). */
    fun events(): Flow<SseEvent>

    fun close() {}
}

/** 원본 스트리밍: url 에 client 로 요청하면 인증이 붙는다. */
class MediaSource(val url: String, val client: okhttp3.OkHttpClient)
