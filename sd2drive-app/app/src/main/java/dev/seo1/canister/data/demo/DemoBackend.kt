package dev.seo1.canister.data.demo

import dev.seo1.canister.data.api.ExifEditItem
import dev.seo1.canister.data.api.ExifEditResult
import dev.seo1.canister.data.api.ExifEdits
import dev.seo1.canister.data.api.SelectFinished
import dev.seo1.canister.data.api.SelectProgress
import dev.seo1.canister.data.api.SelectStarted
import dev.seo1.canister.data.api.ExifTag
import dev.seo1.canister.data.api.ExifGroup
import dev.seo1.canister.data.api.ExifSummary
import dev.seo1.canister.data.api.ExifInfo
import dev.seo1.canister.data.api.MediaList
import dev.seo1.canister.data.api.MediaItem
import dev.seo1.canister.data.api.ApiException
import dev.seo1.canister.data.api.ApiJson
import dev.seo1.canister.data.api.BackupStatus
import dev.seo1.canister.data.api.BackupStatusEvent
import dev.seo1.canister.data.api.CardAction
import dev.seo1.canister.data.api.CardToolFinished
import dev.seo1.canister.data.api.CardToolProgress
import dev.seo1.canister.data.api.CountBytes
import dev.seo1.canister.data.api.CountBytesFiles
import dev.seo1.canister.data.api.Current
import dev.seo1.canister.data.api.Device
import dev.seo1.canister.data.api.DeviceList
import dev.seo1.canister.data.api.DriveInfo
import dev.seo1.canister.data.api.DriveTest
import dev.seo1.canister.data.api.FormatInfo
import dev.seo1.canister.data.api.Folder
import dev.seo1.canister.data.api.Health
import dev.seo1.canister.data.api.Job
import dev.seo1.canister.data.api.JobFile
import dev.seo1.canister.data.api.JobFiles
import dev.seo1.canister.data.api.JobList
import dev.seo1.canister.data.api.JobRef
import dev.seo1.canister.data.api.LogLine
import dev.seo1.canister.data.api.Logs
import dev.seo1.canister.data.api.Memory
import dev.seo1.canister.data.api.Option
import dev.seo1.canister.data.api.PiBackend
import dev.seo1.canister.data.api.Plan
import dev.seo1.canister.data.api.PlanSummary
import dev.seo1.canister.data.api.PlanType
import dev.seo1.canister.data.api.PrepDevice
import dev.seo1.canister.data.api.PrepSony
import dev.seo1.canister.data.api.Prepare
import dev.seo1.canister.data.api.Progress
import dev.seo1.canister.data.api.Quota
import dev.seo1.canister.data.api.SchemaItem
import dev.seo1.canister.data.api.Settings
import dev.seo1.canister.data.api.SettingsGroup
import dev.seo1.canister.data.api.SonyBackup
import dev.seo1.canister.data.api.SonyBackups
import dev.seo1.canister.data.api.SonyDb
import dev.seo1.canister.data.api.SonyDetection
import dev.seo1.canister.data.api.SonyGroup
import dev.seo1.canister.data.api.SseEvent
import dev.seo1.canister.data.api.StateEvent
import dev.seo1.canister.data.api.Started
import dev.seo1.canister.data.api.Status
import dev.seo1.canister.data.api.SystemInfo
import dev.seo1.canister.data.api.Throttled
import dev.seo1.canister.data.api.TypeProgress
import dev.seo1.canister.data.api.Usage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job as CoJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 데모 모드 (디버그 빌드에서만 노출). Pi 없이 시나리오를 재생한다:
 * 카드 감지 → 계획(미백업 경고) → 업로드 진행 → 완료, 카드 도구, 설정 화면.
 */
class DemoBackend(private val scope: CoroutineScope) : PiBackend {
    private val bus = MutableSharedFlow<SseEvent>(extraBufferCapacity = 256)
    private var state = "idle"
    private var current: Current? = null
    private var progress: Progress? = null
    private val devices = mutableListOf<Device>()
    private val jobs = mutableListOf<Job>()
    private var uploadJob: CoJob? = null
    private var tokenSeq = 0
    private var values: JsonObject = buildJsonObject {
        put("drive_root", "Photo/1차정리")
        put("auto_start", false)
        put("media_types", JsonArray(listOf(JsonPrimitive("photo"), JsonPrimitive("video"))))
        put("conflict_policy", "rename")
        put("retry_max", 10)
        put("rclone_bwlimit", null as String?)
        put("raw_preview", true)
    }

    private val gb = 1L shl 30
    private val device = Device(
        id = "DEMO-0001", devnode = "/dev/sda1", disk = "/dev/sda", devtype = "partition", fs = "exfat",
        label = "SONY_A7M2", size = 128 * gb, disk_size = 128 * gb, bus = "usb", removable = true,
        model = "Card Reader", mounted = true, usage = Usage(128 * gb, 14 * gb, 114 * gb),
        cameras = listOf("SONY ILCE-7M2", "SONY ILCE-5100"), sony_db_present = true,
        backup_status = BackupStatus(total = 812, total_bytes = 14 * gb, backed_up = 790, missing = 22, missing_bytes = 3 * gb,
            missing_excluded = 3, missing_excluded_bytes = 4096, missing_excluded_sample = listOf("PRIVATE/SONY/LOG.TXT"),
            missing_by_type = mapOf("video" to CountBytes(19, 3 * gb), "other" to CountBytes(3, 4096)),
            checked_at = now(), stale = false),
        inserted_at = now(),
    )

    private val summary = PlanSummary(
        files = 812, bytes = 14 * gb, upload_files = 790, upload_bytes = 13 * gb, exists = 20, renamed = 2,
        excluded = mapOf("other_files" to 3),
        by_type = mapOf(
            "photo" to PlanType(790, 11 * gb, 780, 10 * gb, 10),
            "video" to PlanType(22, 3 * gb, 10, 3 * gb, 10),
        ),
        folders = listOf(
            Folder("Photo/1차정리/2026/12/SONY ILCE-7M2", mapOf("photo" to 600, "video" to 18, "sidecar" to 18)),
            Folder("Photo/1차정리/2026/11/SONY ILCE-5100", mapOf("photo" to 190, "video" to 4)),
        ),
        cameras = listOf("SONY ILCE-7M2", "SONY ILCE-5100"),
    )

    init {
        jobs += Job(id = "j_demo_old", device_id = device.id, card_label = "SONY_A5100", status = "partial",
            created_at = now() - 86400, started_at = now() - 86400, finished_at = now() - 86000, duration_sec = 400.0,
            files_total = 120, files_done = 118, bytes_total = 2 * gb, bytes_done = 2 * gb - 1000,
            counts = mapOf("done" to 118, "failed" to 2),
            by_type = mapOf("photo" to TypeProgress(118, 120)))
        scope.launch {
            delay(2_000)
            setState("detected", device.id, null)
            devices += device
            send("device_added", Device.serializer(), device)
            delay(1_000)
            setState("awaiting_start", device.id, "j_demo_1")
        }
    }

    private fun now() = System.currentTimeMillis() / 1000.0

    private fun <T> send(event: String, ser: KSerializer<T>, value: T) {
        bus.tryEmit(SseEvent(event, ApiJson.encodeToString(ser, value)))
    }

    private fun setState(s: String, deviceId: String?, jobId: String?) {
        state = s
        current = if (deviceId == null) null else Current(deviceId, jobId)
        send("state", StateEvent.serializer(), StateEvent(s, current))
    }

    override suspend fun health() = Health("sd2drive", "0.1.0-demo", "demo-pi")
    override suspend fun status() = Status(state, current, progress, devices.toList(), null, null, 0)
    override suspend fun devices() = DeviceList(devices.toList())
    override suspend fun plan(deviceId: String, overrides: JsonObject?): Plan {
        delay(800)
        val types = overrides?.get("media_types")?.jsonArray?.map { it.jsonPrimitive.content } ?: listOf("photo", "video")
        val s = summary.copy(
            by_type = summary.by_type.filterKeys { it in types },
            upload_files = summary.by_type.filterKeys { it in types }.values.sumOf { it.upload_count },
            upload_bytes = summary.by_type.filterKeys { it in types }.values.sumOf { it.upload_bytes },
        )
        return Plan(deviceId, "j_demo_1", "planned", overrides, now(), s)
    }

    override suspend fun getPlan(deviceId: String) = plan(deviceId, null)
    override suspend fun backupStatus(deviceId: String) = device.backup_status!!.copy(device_id = deviceId, missing_sample = listOf(
        "PRIVATE/M4ROOT/CLIP/C0012.MP4", "PRIVATE/M4ROOT/CLIP/C0013.MP4", "notes.txt"))

    override suspend fun refreshBackupStatus(deviceId: String) {
        scope.launch {
            for (phase in listOf("scanning", "drive", "comparing")) {
                send("backup_status", BackupStatusEvent.serializer(), BackupStatusEvent(deviceId, true, phase))
                delay(900)
            }
            send("backup_status", BackupStatusEvent.serializer(),
                BackupStatusEvent(deviceId, false, result = backupStatus(deviceId)))
        }
    }

    // ---- 갤러리 (데모): 색만 다른 가짜 사진
    private val demoMedia: List<MediaItem> by lazy {
        val base = now()
        (1..60).flatMap { n ->
            val t = base - n * 1800.0 - (n / 12) * 86400.0
            val stem = "DSC%05d".format(1000 + n)
            when {
                n % 9 == 0 -> listOf(MediaItem("PRIVATE/M4ROOT/CLIP/C%04d.MP4".format(n), "C%04d.MP4".format(n), "video", 180L * 1024 * 1024, t))
                n % 3 == 0 -> listOf(
                    MediaItem("DCIM/100MSDCF/$stem.JPG", "$stem.JPG", "photo", 8L * 1024 * 1024, t),
                    MediaItem("DCIM/100MSDCF/$stem.ARW", "$stem.ARW", "photo", 24L * 1024 * 1024, t, raw = true),
                )
                else -> listOf(MediaItem("DCIM/100MSDCF/$stem.JPG", "$stem.JPG", "photo", 8L * 1024 * 1024, t))
            }
        }
    }

    override suspend fun media(deviceId: String) = MediaList(deviceId, demoMedia.size, demoMedia)

    override suspend fun thumb(deviceId: String, path: String, size: Int): ByteArray? {
        if (path.endsWith(".MP4")) return null
        delay(80)
        val w = size.coerceAtMost(480)
        val h = w * 2 / 3
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val hue = (path.hashCode().toLong() and 0xffff) % 360
        val c = android.graphics.Canvas(bmp)
        val top = android.graphics.Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.35f, 0.95f))
        val bottom = android.graphics.Color.HSVToColor(floatArrayOf(((hue + 40) % 360).toFloat(), 0.6f, 0.55f))
        c.drawPaint(android.graphics.Paint().apply {
            shader = android.graphics.LinearGradient(0f, 0f, 0f, h.toFloat(), top, bottom, android.graphics.Shader.TileMode.CLAMP)
        })
        return java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }

    override suspend fun original(deviceId: String, path: String) = thumb(deviceId, path, 1600)

    override suspend fun exif(deviceId: String, path: String) = ExifInfo(
        summary = listOf(
            ExifSummary("DateTimeOriginal", "촬영 시각", "2026:12:01 10:00:00"),
            ExifSummary("Model", "카메라", "ILCE-7M2"),
            ExifSummary("LensModel", "렌즈", "FE 28-70mm F3.5-5.6 OSS"),
            ExifSummary("FocalLength", "초점 거리", "35.0 mm"),
            ExifSummary("ExposureTime", "셔터", "1/250"),
            ExifSummary("FNumber", "조리개", "5.6"),
            ExifSummary("ISO", "ISO", "200"),
            ExifSummary("GPSPosition", "위치", "33 deg 27' 0.00\" N, 126 deg 33' 0.00\" E"),
        ),
        groups = listOf(ExifGroup("IFD0", listOf(ExifTag("Make", "SONY"), ExifTag("Model", "ILCE-7M2")))),
        editable = mapOf("Artist" to "", "Copyright" to "", "ImageDescription" to "", "UserComment" to "", "Rating" to "0",
            "DateTimeOriginal" to "2026:12:01 10:00:00"),
        editable_labels = mapOf("Artist" to "작가", "Copyright" to "저작권", "ImageDescription" to "설명",
            "UserComment" to "메모", "Rating" to "별점", "DateTimeOriginal" to "촬영 시각"),
    )

    private val demoEdits = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()

    override suspend fun exifEdits(deviceId: String) =
        ExifEdits(deviceId, demoEdits.map { (p, e) -> ExifEditItem(p, e) }.sortedBy { it.path })

    override suspend fun setExifEdits(deviceId: String, body: JsonObject): ExifEditResult {
        delay(300)
        val files = body["files"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        val e = body["exif"] as? JsonObject ?: JsonObject(emptyMap())
        files.forEach { if (e.isEmpty()) demoEdits.remove(it) else demoEdits[it] = e }
        return ExifEditResult(deviceId, files.size, e)
    }

    override suspend fun selectExport(deviceId: String, body: JsonObject): SelectStarted {
        val files = body["files"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        scope.launch {
            setState("exporting", deviceId, null)
            files.forEachIndexed { i, f ->
                send("select_progress", SelectProgress.serializer(), SelectProgress(deviceId, i, files.size, f.substringAfterLast('/')))
                delay(300)
            }
            send("select_finished", SelectFinished.serializer(),
                SelectFinished(deviceId, true, "Photo/1차정리/Select", files.size, copied = files.size))
            setState("awaiting_start", deviceId, null)
        }
        return SelectStarted(true, deviceId, "Photo/1차정리/Select", files.size)
    }

    override suspend fun eject(deviceId: String) = device.copy(mounted = false, ejected = true).also {
        devices.replaceAll { d -> if (d.id == deviceId) it else d }
        send("device_updated", Device.serializer(), it)
    }

    override suspend fun startJob(deviceId: String, overrides: JsonObject?): Job {
        if (uploadJob?.isActive == true) throw ApiException(409, "device_busy", "다른 작업이 진행 중입니다. 끝난 뒤 다시 시도하세요.")
        val id = "j_demo_${jobs.size + 1}"
        val job = Job(id = id, device_id = deviceId, card_label = device.label, status = "queued", created_at = now(),
            files_total = 790, bytes_total = 13 * gb)
        uploadJob = scope.launch { runUpload(job) }
        return job
    }

    private suspend fun runUpload(job: Job) {
        setState("uploading", job.device_id, job.id)
        val steps = 60
        for (i in 0..steps) {
            val f = i / steps.toFloat()
            val p = Progress(job.id, "uploading", 790, (790 * f).toInt(), 13 * gb, (13 * gb * f).toLong(),
                speed_bps = 3.2 * (1 shl 20), eta_sec = ((steps - i) * 55L),
                by_type = mapOf("photo" to TypeProgress((780 * f).toInt(), 780), "video" to TypeProgress((10 * f).toInt(), 10)),
                current_file = "Photo/1차정리/2026/12/SONY ILCE-7M2/DSC0%04d.ARW".format(i * 13))
            progress = p
            send("progress", Progress.serializer(), p)
            delay(500)
        }
        progress = null
        val done = job.copy(status = "done", started_at = job.created_at, finished_at = now(), duration_sec = 30.0,
            files_done = 790, bytes_done = 13 * gb, counts = mapOf("done" to 770, "exists" to 20),
            by_type = mapOf("photo" to TypeProgress(780, 780), "video" to TypeProgress(10, 10)), summary = summary)
        jobs.add(0, done)
        send("job_finished", Job.serializer(), done)
        setState("done", job.device_id, job.id)
    }

    override suspend fun jobs(limit: Int, offset: Int, deviceId: String?) = JobList(jobs.drop(offset).take(limit), jobs.size, limit, offset)
    override suspend fun job(id: String) = jobs.firstOrNull { it.id == id } ?: throw ApiException(404, "job_not_found", "작업을 찾을 수 없습니다.")
    override suspend fun jobFiles(id: String, status: String?, type: String?, limit: Int, offset: Int): JobFiles {
        val files = listOf(
            JobFile(1, "DCIM/100MSDCF/DSC01234.ARW", "photo", 25_000_000, now(), "Photo/1차정리/2026/11/SONY ILCE-5100/DSC01234.ARW", "failed", "Drive 업로드 실패: 연결이 끊어졌습니다"),
            JobFile(2, "DCIM/100MSDCF/DSC01235.ARW", "photo", 25_000_000, now(), "Photo/1차정리/2026/11/SONY ILCE-5100/DSC01235.ARW", "failed", "Drive 업로드 실패: 연결이 끊어졌습니다"),
            JobFile(3, "DCIM/100MSDCF/DSC01236.ARW", "photo", 25_000_000, now(), "Photo/1차정리/2026/11/SONY ILCE-5100/DSC01236.ARW", "done", null),
        ).filter { status == null || it.status == status }
        return JobFiles(id, files.size, limit, offset, files)
    }

    override suspend fun cancelJob(id: String): Job {
        uploadJob?.cancel()
        progress = null
        val j = Job(id = id, device_id = device.id, card_label = device.label, status = "cancelled", finished_at = now())
        jobs.add(0, j)
        send("job_finished", Job.serializer(), j)
        setState("cancelled", device.id, id)
        return j
    }

    override suspend fun retryJob(id: String) = startJob(device.id, null)

    private val backups = listOf(
        SonyBackup("DEMO-0001__20261201-101010", "DEMO-0001", "SONY_A7M2", now() - 9 * 86400, 20480,
            mapOf("still_db" to CountBytesFiles(3, 4096)), "manual", "Photo/sd2drive/SONY_A7M2_DEMO-0001/20261201-101010.tar.gz"),
    )
    private val otherBackups = listOf(
        SonyBackup("OTHER-1__20261111-090000", "OTHER-1", "SONY_A5100", now() - 29 * 86400, 18000,
            mapOf("still_db" to CountBytesFiles(3, 4096)), "before_format", null),
    )

    override suspend fun sonyDb(deviceId: String) = SonyDb(deviceId, true, SonyDetection(true, "provisional", mapOf(
        "still_db" to SonyGroup("사진 DB", true, "default", 3, 4096, now()),
        "video_db" to SonyGroup("영상 관리 파일", true, "option", 12, 81920, now()),
        "settings" to SonyGroup("카메라 설정", false, "never"),
    )), backups, listOf("DB를 새로 만들거나 수리하려면 카메라에서 MENU → Recover Image DB 를 사용하세요."))

    override suspend fun sonyBackupNow(deviceId: String): SonyBackup {
        delay(700)
        return backups.first().copy(id = "DEMO-0001__now", created_at = now())
    }

    override suspend fun sonyBackups(deviceId: String) = SonyBackups(deviceId, listOf(deviceId), backups, otherBackups)

    override suspend fun prepare(action: CardAction, deviceId: String, body: JsonObject): Prepare {
        if (action == CardAction.FORMAT || action == CardAction.DELETE_ORIGINALS) refreshBackupStatus(deviceId)
        delay(if (action == CardAction.FORMAT || action == CardAction.DELETE_ORIGINALS) 3_000 else 600)
        val bs = backupStatus(deviceId)
        val base = Prepare(
            action = action.server, confirm_token = "c_demo_${++tokenSeq}", expires_in = 60,
            device = PrepDevice(device.id, device.label, device.fs, device.size, device.devnode),
            last_job = JobRef("j_demo_old", "partial", now() - 86400, now() - 86000),
            backup_status = bs, sony_db = PrepSony(true, now() - 9 * 86400, true), allowed = true,
        )
        return when (action) {
            CardAction.FORMAT -> base.copy(allowed = false, blocked_reason = "unbacked_files", confirm_token = null,
                format = FormatInfo("exfat", device.label ?: ""), notes = listOf("카메라에서 한 번 더 포맷하는 것을 권장합니다."))
            CardAction.DELETE_ORIGINALS -> base.copy(delete_count = 790, delete_bytes = 11 * gb,
                media_types = listOf("photo", "video"), notes = listOf("미백업 22개는 남깁니다."))
            CardAction.SONY_DELETE -> base.copy(delete_groups = listOf("still_db"))
            CardAction.DELETE_MEDIA -> {
                val n = body["files"]?.jsonArray?.size ?: 0
                base.copy(delete_count = n, delete_bytes = n * 24_000_000L, delete_not_uploaded = 1,
                    notes = listOf("이 중 1개는 이 Pi로 Drive에 올린 기록이 없어요. 지우면 되돌릴 수 없습니다."))
            }
            CardAction.SONY_RESTORE -> {
                val id = body["backup_id"]?.jsonPrimitive?.content
                val b = (backups + otherBackups).firstOrNull { it.id == id } ?: backups.first()
                base.copy(backup = b, same_card = b.device_id == deviceId)
            }
        }
    }

    override suspend fun confirm(action: CardAction, deviceId: String, token: String): Started {
        scope.launch {
            setState("preparing", deviceId, null)
            for (phase in listOf("backup", "running", "finishing")) {
                send("card_tool_progress", CardToolProgress.serializer(), CardToolProgress(action.server, deviceId, phase, phase))
                delay(1_000)
            }
            send("card_tool_finished", CardToolFinished.serializer(), CardToolFinished(action.server, deviceId, true,
                buildJsonObject { put("deleted", 790); put("freed_bytes", 11 * gb) }))
            setState("idle", null, null)
        }
        return Started(true, action.server, deviceId)
    }

    private val schema = listOf(
        SchemaItem("drive_root", "drive", "string", JsonPrimitive("RPi-Uploads"), "Drive 최상위 폴더", "업로드할 Drive 폴더", pattern = "^.{1,200}$"),
        SchemaItem("auto_start", "upload", "bool", JsonPrimitive(true), "카드를 꽂으면 바로 업로드", ""),
        SchemaItem("media_types", "target", "list", null, "업로드할 종류", "사진, 영상 중 무엇을 올릴지",
            item_options = listOf(Option(JsonPrimitive("photo"), "사진"), Option(JsonPrimitive("video"), "영상")), min_items = 1),
        SchemaItem("raw_preview", "target", "bool", JsonPrimitive(false), "RAW 확인용 JPG 같이 올리기", ""),
        SchemaItem("conflict_policy", "upload", "enum", JsonPrimitive("rename"), "이름이 겹칠 때", "",
            options = listOf(Option(JsonPrimitive("rename"), "이름 바꿔 올림(_1)"), Option(JsonPrimitive("skip"), "건너뜀"), Option(JsonPrimitive("overwrite"), "덮어씀"))),
        SchemaItem("rclone_bwlimit", "upload", "string", null, "속도 제한", "예: 2M (비우면 제한 없음)", nullable = true, pattern = "^\\d+(\\.\\d+)?[BKMGbkmg]?$"),
        SchemaItem("retry_max", "network", "int", JsonPrimitive(10), "재시도 횟수", "", min = 0, max = 1000),
        SchemaItem("future_key", "misc", "map", null, "새 기능(모르는 타입)", "앱이 모르는 타입은 읽기 전용으로 보입니다"),
    )

    override suspend fun settings() = Settings(values, schema, listOf(
        SettingsGroup("drive", "Drive"), SettingsGroup("target", "대상"), SettingsGroup("upload", "업로드"),
        SettingsGroup("network", "네트워크"), SettingsGroup("misc", "기타")), listOf("media_types", "conflict_policy"))

    override suspend fun patchSettings(patch: JsonObject): Settings {
        patch["retry_max"]?.jsonPrimitive?.content?.toLongOrNull()?.let {
            if (it > 1000) throw ApiException(400, "invalid_settings", "설정 값이 올바르지 않습니다: 재시도 횟수는 0~1000 사이여야 합니다")
        }
        values = JsonObject(values + patch)
        return settings()
    }

    override suspend fun resetSettings() = settings()
    override suspend fun drive() = DriveInfo("gdrive", "Photo/1차정리", true, true, "rclone v1.76.0", true, true,
        Quota(2_199_023_255_552, 1_266_000_000_000, 0, 0, 933_000_000_000))

    override suspend fun putDriveToken(token: String, clientId: String?, clientSecret: String?) = drive()
    override suspend fun driveTest() = DriveTest(true, "gdrive:Photo/1차정리", 3)
    override suspend fun system() = SystemInfo("sd2drive", "0.1.0-demo", "demo-pi", 86400.0, 3600.0, 61.2,
        Throttled("0x50005", listOf("under_voltage", "throttled"), true, true), Memory(964_726_784, 600_000_000, 0, 0),
        mapOf("root" to Usage(30_912_249_856, 22_165_061_632, 7_452_356_608)), listOf("192.168.0.84"), "rclone v1.76.0", listOf(0.3, 0.2, 0.1))

    override suspend fun logs(lines: Int, level: String) = Logs(listOf(
        LogLine(now() - 30, "INFO", "sd2drive.jobs", "카드 감지: SONY_A7M2 (DEMO-0001)"),
        LogLine(now() - 20, "WARNING", "sd2drive.rclone", "느린 업로드: 0.4MB/s"),
        LogLine(now() - 10, "ERROR", "sd2drive.uploader", "Drive 업로드 실패: 연결이 끊어졌습니다"),
    ))

    override suspend fun ackError() = setState("idle", null, null)
    override suspend fun restartService() {}
    override suspend fun reboot() {}
    override suspend fun shutdown() {}

    override fun events(): Flow<SseEvent> = flow {
        emit(SseEvent("state", ApiJson.encodeToString(StateEvent.serializer(), StateEvent(state, current))))
        emitAll(bus)
    }
}
