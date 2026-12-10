package dev.seo1.canister.data.repo

import dev.seo1.canister.data.api.SelectFinished
import dev.seo1.canister.data.api.SelectProgress
import dev.seo1.canister.data.api.ApiException
import dev.seo1.canister.data.api.ApiJson
import dev.seo1.canister.data.api.BackupStatusEvent
import dev.seo1.canister.data.api.CardToolFinished
import dev.seo1.canister.data.api.CardToolProgress
import dev.seo1.canister.data.api.Device
import dev.seo1.canister.data.api.DeviceRemoved
import dev.seo1.canister.data.api.HttpBackend
import dev.seo1.canister.data.api.Issue
import dev.seo1.canister.data.api.Job
import dev.seo1.canister.data.api.PiBackend
import dev.seo1.canister.data.api.PiState
import dev.seo1.canister.data.api.PlanReady
import dev.seo1.canister.data.api.Progress
import dev.seo1.canister.data.api.SseEvent
import dev.seo1.canister.data.api.StateEvent
import dev.seo1.canister.data.api.Status
import dev.seo1.canister.data.demo.DemoBackend
import dev.seo1.canister.data.store.PiStore
import dev.seo1.canister.data.store.PiTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job as CoJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer

enum class Conn { NONE, CONNECTING, LIVE, POLLING, OFFLINE, AUTH_FAILED }

/** 앱 전체가 보는 Pi 의 현재 모습. SSE 로 갱신된다. */
data class Live(
    val conn: Conn = Conn.NONE,
    val state: String = "idle",
    val currentDeviceId: String? = null,
    val currentJobId: String? = null,
    val progress: Progress? = null,
    val devices: List<Device> = emptyList(),
    val driveIssue: Issue? = null,
    val lastError: Issue? = null,
    val queue: Int = 0,
    val backupRunning: Map<String, BackupStatusEvent> = emptyMap(),
    val cardTool: CardToolProgress? = null,
    val select: SelectProgress? = null,
    val lastJob: Job? = null,
    val settingsVersion: Int = 0,
    val syncedAt: Long = 0,
) {
    val uploading get() = state in PiState.UPLOADING || state == "awaiting_start" && progress != null
    fun device(id: String?) = devices.firstOrNull { it.id == id }
}

/** 화면에서 다룰 이벤트 (끝난 작업, 카드 도구 결과 등). */
sealed interface PiEvent {
    data class JobFinished(val job: Job) : PiEvent
    data class PlanReadyEv(val plan: PlanReady) : PiEvent
    data class Backup(val ev: BackupStatusEvent) : PiEvent
    data class ToolProgress(val ev: CardToolProgress) : PiEvent
    data class ToolFinished(val ev: CardToolFinished) : PiEvent
    data class SelectDone(val ev: SelectFinished) : PiEvent
    data class Error(val issue: Issue) : PiEvent
    data class DeviceGone(val ev: DeviceRemoved) : PiEvent
}

private val DRIVE_CODES = setOf("drive_auth", "drive_quota", "drive_not_configured")

class PiRepository(
    private val store: PiStore,
    private val scope: CoroutineScope,
) {
    private val _target = MutableStateFlow<PiTarget?>(null)
    val target: StateFlow<PiTarget?> = _target.asStateFlow()

    private val _ready = MutableStateFlow(false)
    /** 저장된 Pi 를 다 불러왔는지 (시작 화면 깜빡임 방지). */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val _live = MutableStateFlow(Live())
    val live: StateFlow<Live> = _live.asStateFlow()

    private val _events = MutableSharedFlow<PiEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<PiEvent> = _events.asSharedFlow()

    @Volatile
    var backend: PiBackend? = null
        private set

    private var loop: CoJob? = null
    private var foreground = false
    private var holdBackground = false

    /** 시작 시 저장된 Pi 를 불러온다. */
    suspend fun init() {
        val t = store.selected()
        setTarget(t)
        _ready.value = true
    }

    fun setTarget(t: PiTarget?) {
        backend?.close()
        _target.value = t
        backend = when {
            t == null -> null
            t.demo -> DemoBackend(scope)
            else -> HttpBackend(t.baseUrl, t.token)
        }
        _live.value = Live(conn = if (t == null) Conn.NONE else Conn.CONNECTING)
        restart()
    }

    fun startDemo(name: String) = setTarget(PiTarget("demo", name, "demo.local", 8765, "demo", demo = true))

    fun setForeground(fg: Boolean) {
        foreground = fg
        reconcile()
    }

    /** 업로드 진행 알림 서비스가 백그라운드에서도 연결을 유지할 때. */
    fun setHoldBackground(hold: Boolean) {
        holdBackground = hold
        reconcile()
    }

    private fun reconcile() {
        val want = backend != null && (foreground || holdBackground)
        if (want && loop?.isActive != true) restart()
        if (!want) {
            loop?.cancel()
            loop = null
        }
    }

    /** 연결을 처음부터 다시 (다시 시도 버튼 등). */
    fun restart() {
        loop?.cancel()
        loop = null
        val b = backend ?: return
        if (!(foreground || holdBackground)) return
        loop = scope.launch { runLoop(b) }
    }

    private suspend fun runLoop(b: PiBackend) {
        var backoffMs = 1_000L
        var sseFails = 0
        while (true) {
            var statusOk = false
            try {
                applyStatus(b.status())
                statusOk = true
                if (sseFails >= 3) {
                    // SSE 가 계속 안 되면 5초 폴링 (1분 뒤 SSE 다시 시도)
                    setConn(Conn.POLLING)
                    repeat(12) {
                        delay(5_000)
                        applyStatus(b.status())
                    }
                    sseFails = 0
                    continue
                }
                b.events().collect { ev ->
                    if (_live.value.conn != Conn.LIVE) setConn(Conn.LIVE)
                    backoffMs = 1_000L
                    sseFails = 0
                    apply(ev)
                }
                sseFails++
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (e.isAuth) {
                    setConn(Conn.AUTH_FAILED)
                    return
                }
                if (!statusOk) setConn(Conn.OFFLINE) else sseFails++
            } catch (e: Exception) {
                if (!statusOk) setConn(Conn.OFFLINE) else sseFails++
            }
            if (_live.value.conn == Conn.LIVE) setConn(Conn.CONNECTING)
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        }
    }

    private fun setConn(c: Conn) = _live.update { it.copy(conn = c) }

    fun applyStatus(s: Status) = _live.update {
        it.copy(
            state = s.state,
            currentDeviceId = s.current?.device_id,
            currentJobId = s.current?.job_id,
            progress = s.progress ?: if (s.state in PiState.UPLOADING) it.progress else null,
            devices = s.devices,
            driveIssue = s.drive_issue,
            lastError = s.last_error,
            queue = s.queue,
            syncedAt = System.currentTimeMillis(),
            conn = if (it.conn == Conn.OFFLINE || it.conn == Conn.NONE) Conn.CONNECTING else it.conn,
        )
    }

    private fun <T> parse(ser: KSerializer<T>, data: String): T? =
        runCatching { ApiJson.decodeFromString(ser, data) }.getOrNull()

    fun apply(ev: SseEvent) {
        when (ev.event) {
            "state" -> parse(StateEvent.serializer(), ev.data)?.let { s ->
                _live.update {
                    it.copy(
                        state = s.state,
                        currentDeviceId = s.current?.device_id,
                        currentJobId = s.current?.job_id,
                        progress = if (s.state in PiState.UPLOADING || s.state == "awaiting_start") it.progress else null,
                        lastError = if (s.state == "error") it.lastError else if (s.state == "idle") null else it.lastError,
                    )
                }
            }

            "device_added", "device_updated" -> parse(Device.serializer(), ev.data)?.let { d ->
                _live.update { l ->
                    val list = l.devices.toMutableList()
                    val i = list.indexOfFirst { it.id == d.id }
                    if (i >= 0) list[i] = d else list.add(d)
                    l.copy(devices = list)
                }
            }

            "device_removed" -> parse(DeviceRemoved.serializer(), ev.data)?.let { r ->
                _live.update { l -> l.copy(devices = l.devices.filterNot { it.id == r.id }) }
                _events.tryEmit(PiEvent.DeviceGone(r))
            }

            "progress" -> parse(Progress.serializer(), ev.data)?.let { p ->
                _live.update { it.copy(progress = p, currentJobId = p.job_id) }
            }

            "job_finished" -> parse(Job.serializer(), ev.data)?.let { j ->
                _live.update { it.copy(lastJob = j, progress = null) }
                _events.tryEmit(PiEvent.JobFinished(j))
            }

            "plan_ready" -> parse(PlanReady.serializer(), ev.data)?.let { pr ->
                // 기기 정보는 계획보다 먼저 오므로, 올릴 파일 수는 여기서 채워 넣는다 ("시작 대기" vs "백업 완료" 판단에 쓰임)
                _live.update { l ->
                    l.copy(devices = l.devices.map {
                        if (it.id == pr.device_id) it.copy(planned_job_id = pr.job_id, planned_upload_files = pr.summary.upload_files.takeIf { pr.summary.drive_checked }) else it
                    })
                }
                _events.tryEmit(PiEvent.PlanReadyEv(pr))
            }

            "backup_status" -> parse(BackupStatusEvent.serializer(), ev.data)?.let { b ->
                _live.update { l ->
                    val running = if (b.running) l.backupRunning + (b.device_id to b) else l.backupRunning - b.device_id
                    val devices = if (!b.running && b.result != null) {
                        l.devices.map { if (it.id == b.device_id) it.copy(backup_status = b.result) else it }
                    } else l.devices
                    l.copy(backupRunning = running, devices = devices)
                }
                _events.tryEmit(PiEvent.Backup(b))
            }

            "card_tool_progress" -> parse(CardToolProgress.serializer(), ev.data)?.let { p ->
                _live.update { it.copy(cardTool = p) }
                _events.tryEmit(PiEvent.ToolProgress(p))
            }

            "card_tool_finished" -> parse(CardToolFinished.serializer(), ev.data)?.let { f ->
                _live.update { it.copy(cardTool = null) }
                _events.tryEmit(PiEvent.ToolFinished(f))
            }

            "select_progress" -> parse(SelectProgress.serializer(), ev.data)?.let { p ->
                _live.update { it.copy(select = p) }
            }

            "select_finished" -> parse(SelectFinished.serializer(), ev.data)?.let { f ->
                _live.update { it.copy(select = null) }
                _events.tryEmit(PiEvent.SelectDone(f))
            }

            "error" -> parse(Issue.serializer(), ev.data)?.let { e ->
                _live.update {
                    it.copy(lastError = e, driveIssue = if (e.code in DRIVE_CODES) e else it.driveIssue)
                }
                _events.tryEmit(PiEvent.Error(e))
            }

            "settings_changed" -> _live.update { it.copy(settingsVersion = it.settingsVersion + 1) }
        }
    }

    /** 화면의 API 호출 공통: 401 이면 다시 페어링 상태로. */
    suspend fun <T> call(block: suspend PiBackend.() -> T): Result<T> {
        val b = backend ?: return Result.failure(ApiException(0, ApiException.CONNECTION, "", null))
        return try {
            Result.success(b.block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (e.isAuth) setConn(Conn.AUTH_FAILED)
            Result.failure(e)
        } catch (e: Exception) {
            // 응답 해석 실패 등 예상 밖 오류: 원인을 남기고, 화면에는 알 수 없는 오류로
            android.util.Log.w("sd2drive", "API 호출 실패", e)
            Result.failure(e)
        }
    }

    suspend fun refreshStatus() {
        call { status() }.onSuccess { applyStatus(it) }
    }

    fun clearLastError() = _live.update { it.copy(lastError = null, state = if (it.state == "error") "idle" else it.state) }
}
