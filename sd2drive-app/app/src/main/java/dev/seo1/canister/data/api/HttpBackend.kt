package dev.seo1.canister.data.api

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val JSON = "application/json; charset=utf-8".toMediaType()

fun baseClient(): OkHttpClient = OkHttpClient.Builder()
    .addInterceptor(PrivateNetworkInterceptor())
    .connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .build()

/** 실제 Pi. baseUrl 예: http://192.168.0.84:8765 */
class HttpBackend(
    baseUrl: String,
    private val token: String,
    client: OkHttpClient = baseClient(),
) : PiBackend {
    private val api: HttpUrl = "${baseUrl.trimEnd('/')}/api/v1/".toHttpUrl()
    private val http = client
    // 계획·prepare 는 카드를 읽고 Drive 와 대조하므로 오래 걸릴 수 있다
    private val slow = client.newBuilder().readTimeout(10, TimeUnit.MINUTES).build()
    // SSE: 서버가 15초마다 ping 을 보내므로 45초 동안 아무것도 없으면 끊긴 것으로 본다
    private val sse = client.newBuilder().readTimeout(45, TimeUnit.SECONDS).build()

    private fun url(path: String, query: Map<String, Any?> = emptyMap()): HttpUrl {
        val b = api.newBuilder()
        path.trimStart('/').split('/').forEach { b.addPathSegment(it) }
        query.forEach { (k, v) -> if (v != null) b.addQueryParameter(k, v.toString()) }
        return b.build()
    }

    private fun request(method: String, path: String, body: JsonObject? = null, query: Map<String, Any?> = emptyMap()): Request {
        val rb = when {
            body != null -> body.toString().toRequestBody(JSON)
            method == "GET" -> null
            else -> "{}".toRequestBody(JSON)
        }
        return Request.Builder().url(url(path, query))
            .header("Authorization", "Bearer $token")
            .method(method, rb)
            .build()
    }

    /** 본문까지 OkHttp 스레드에서 다 읽는다 (재개된 코루틴은 메인 스레드일 수 있다). */
    private suspend fun execute(client: OkHttpClient, req: Request): String {
        val call = client.newCall(req)
        val (code, text) = suspendCancellableCoroutine<Pair<Int, String>> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(ApiException(0, ApiException.CONNECTION, e.message ?: "", null))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val body = response.use { it.body.string() }
                        cont.resume(response.code to body)
                    } catch (e: IOException) {
                        cont.resumeWithException(ApiException(0, ApiException.CONNECTION, e.message ?: "", null))
                    }
                }
            })
        }
        if (code !in 200..299) throw parseError(code, text)
        return text
    }

    private suspend inline fun <reified T> call(
        method: String, path: String, body: JsonObject? = null,
        query: Map<String, Any?> = emptyMap(), slowCall: Boolean = false,
    ): T {
        val text = execute(if (slowCall) slow else http, request(method, path, body, query))
        return ApiJson.decodeFromString(serializer<T>(), text.ifBlank { "{}" })
    }

    override suspend fun health(): Health {
        val req = Request.Builder().url(url("health")).get().build()
        return ApiJson.decodeFromString(Health.serializer(), execute(http, req))
    }

    override suspend fun status(): Status = call("GET", "status")
    override suspend fun devices(): DeviceList = call("GET", "devices")
    override suspend fun plan(deviceId: String, overrides: JsonObject?): Plan =
        call("POST", "devices/$deviceId/plan", overridesBody(overrides), slowCall = true)

    override suspend fun getPlan(deviceId: String): Plan = call("GET", "devices/$deviceId/plan")
    override suspend fun backupStatus(deviceId: String): BackupStatus = call("GET", "devices/$deviceId/backup-status")
    override suspend fun refreshBackupStatus(deviceId: String) {
        call<JsonObject>("POST", "devices/$deviceId/backup-status/refresh")
    }

    override suspend fun eject(deviceId: String): Device = call("POST", "devices/$deviceId/eject", slowCall = true)
    override suspend fun media(deviceId: String): MediaList = call("GET", "devices/$deviceId/media", slowCall = true)
    override suspend fun exif(deviceId: String, path: String): ExifInfo =
        call("GET", "devices/$deviceId/media/exif", query = mapOf("path" to path), slowCall = true)
    override suspend fun selectExport(deviceId: String, body: JsonObject): SelectStarted =
        call("POST", "devices/$deviceId/select-export", body, slowCall = true)
    override suspend fun exifEdits(deviceId: String): ExifEdits = call("GET", "devices/$deviceId/exif-edits", slowCall = true)
    override suspend fun setExifEdits(deviceId: String, body: JsonObject): ExifEditResult =
        call("POST", "devices/$deviceId/exif-edits", body, slowCall = true)

    // 원본 스트리밍: 인증 헤더를 붙이는 클라이언트 (영상은 길게 읽으므로 읽기 제한을 넉넉히)
    private val media = client.newBuilder()
        .readTimeout(2, TimeUnit.MINUTES)
        .addInterceptor { ch -> ch.proceed(ch.request().newBuilder().header("Authorization", "Bearer $token").build()) }
        .build()

    override fun mediaSource(deviceId: String, path: String) =
        MediaSource(url("devices/$deviceId/media/file", mapOf("path" to path)).toString(), media)

    override suspend fun original(deviceId: String, path: String): ByteArray? =
        bytes(request("GET", "devices/$deviceId/media/file", query = mapOf("path" to path)))

    override suspend fun thumb(deviceId: String, path: String, size: Int): ByteArray? =
        bytes(request("GET", "devices/$deviceId/media/thumb", query = mapOf("path" to path, "size" to size)))

    /** 바이너리 응답. 404 면 null */
    private suspend fun bytes(req: Request): ByteArray? {
        val call = slow.newCall(req)
        val (code, bytes) = suspendCancellableCoroutine<Pair<Int, ByteArray>> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(ApiException(0, ApiException.CONNECTION, e.message ?: "", null))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val b = response.use { it.body.bytes() }
                        cont.resume(response.code to b)
                    } catch (e: IOException) {
                        cont.resumeWithException(ApiException(0, ApiException.CONNECTION, e.message ?: "", null))
                    }
                }
            })
        }
        if (code == 404) return null
        if (code !in 200..299) throw parseError(code, bytes.decodeToString())
        return bytes
    }
    override suspend fun startJob(deviceId: String, overrides: JsonObject?): Job =
        call("POST", "jobs", buildJsonObject {
            put("device_id", deviceId)
            if (overrides != null) put("overrides", overrides)
        }, slowCall = true)

    override suspend fun jobs(limit: Int, offset: Int, deviceId: String?): JobList =
        call("GET", "jobs", query = mapOf("limit" to limit, "offset" to offset, "device_id" to deviceId))

    override suspend fun job(id: String): Job = call("GET", "jobs/$id")
    override suspend fun jobFiles(id: String, status: String?, type: String?, limit: Int, offset: Int): JobFiles =
        call("GET", "jobs/$id/files", query = mapOf("status" to status, "type" to type, "limit" to limit, "offset" to offset))

    override suspend fun cancelJob(id: String): Job = call("POST", "jobs/$id/cancel")
    override suspend fun retryJob(id: String): Job = call("POST", "jobs/$id/retry", slowCall = true)
    override suspend fun sonyDb(deviceId: String): SonyDb = call("GET", "devices/$deviceId/sony-db", slowCall = true)
    override suspend fun sonyBackupNow(deviceId: String): SonyBackup = call("POST", "devices/$deviceId/sony-db/backup", slowCall = true)
    override suspend fun sonyBackups(deviceId: String): SonyBackups = call("GET", "sony-db/backups", query = mapOf("device_id" to deviceId))
    override suspend fun prepare(action: CardAction, deviceId: String, body: JsonObject): Prepare =
        call("POST", "devices/$deviceId/${action.path}/prepare", body, slowCall = true)

    override suspend fun confirm(action: CardAction, deviceId: String, token: String): Started =
        call("POST", "devices/$deviceId/${action.path}", buildJsonObject { put("confirm_token", token) }, slowCall = true)

    override suspend fun settings(): Settings = call("GET", "settings")
    override suspend fun patchSettings(patch: JsonObject): Settings = call("PATCH", "settings", patch)
    override suspend fun resetSettings(): Settings = call("POST", "settings/reset")
    override suspend fun drive(): DriveInfo = call("GET", "drive", slowCall = true)
    override suspend fun putDriveToken(token: String, clientId: String?, clientSecret: String?): DriveInfo =
        call("PUT", "drive/token", buildJsonObject {
            put("token", token)
            if (!clientId.isNullOrBlank()) put("client_id", clientId)
            if (!clientSecret.isNullOrBlank()) put("client_secret", clientSecret)
        }, slowCall = true)

    override suspend fun driveTest(): DriveTest = call("POST", "drive/test", slowCall = true)
    override suspend fun system(): SystemInfo = call("GET", "system")
    override suspend fun logs(lines: Int, level: String): Logs = call("GET", "logs", query = mapOf("lines" to lines, "level" to level))
    override suspend fun ackError() { call<JsonObject>("POST", "system/ack-error") }
    override suspend fun restartService() { call<JsonObject>("POST", "system/restart-service") }
    override suspend fun reboot() { call<JsonObject>("POST", "system/reboot") }
    override suspend fun shutdown() { call<JsonObject>("POST", "system/shutdown") }

    override fun events(): Flow<SseEvent> = callbackFlow {
        val req = Request.Builder().url(url("events"))
            .header("Authorization", "Bearer $token")
            .header("Accept", "text/event-stream")
            .build()
        val source = EventSources.createFactory(sse).newEventSource(req, object : EventSourceListener() {
            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                trySend(SseEvent(type ?: "message", data, id))
            }

            override fun onClosed(eventSource: EventSource) {
                close()
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                val err = if (response != null && !response.isSuccessful) {
                    parseError(response.code, runCatching { response.body.string() }.getOrDefault(""))
                } else {
                    ApiException(0, ApiException.CONNECTION, t?.message ?: "", null)
                }
                close(err)
            }
        })
        awaitClose { source.cancel() }
    }

    override fun close() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun overridesBody(overrides: JsonObject?) =
        if (overrides == null) JsonObject(emptyMap()) else buildJsonObject { put("overrides", overrides) }

    companion object {
        fun parseError(http: Int, text: String): ApiException {
            val body = runCatching { ApiJson.decodeFromString(ErrorEnvelope.serializer(), text).error }.getOrNull()
            return ApiException(
                http = http,
                code = body?.code?.ifBlank { null } ?: "http_$http",
                message = body?.message?.ifBlank { null } ?: "HTTP $http",
                body = body,
            )
        }
    }
}
