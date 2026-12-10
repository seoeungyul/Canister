# sd2drive HTTP API v1

> APK는 이 문서를 기준으로 개발한다. **서버 엔드포인트를 바꾸면 이 문서도 반드시 같이 고친다.**
> 명세: `sd2drive_spec.md` §9.

## 공통

- 기본 주소: `http://<pi>:8765/api/v1` (포트는 `/etc/sd2drive/server.json`)
- mDNS: `_sd2drive._tcp` (TXT `name`, `version`, `api=v1`)
- 인증: `Authorization: Bearer <token>`. `GET /health`만 예외. 틀리면 `401 unauthorized` → 앱은 다시 페어링.
  - 토큰을 `sudo sd2drive-pair --rotate`로 바꾸면 재시작 없이 바로 반영된다.
- 요청·응답은 JSON (UTF-8). 시각은 모두 **Unix 초(float)**.
- 오류 응답:
  ```json
  { "error": { "code": "device_busy", "message": "다른 작업이 진행 중입니다. 끝난 뒤 다시 시도하세요." } }
  ```
  `message`는 사용자에게 그대로 보여줄 수 있는 한국어다. 코드별로 필드가 더 붙을 수 있다(`fields`, `reasons`, `job_id`).

### 오류 코드

| HTTP | code | 의미 |
|---|---|---|
| 400 | `bad_request` | 본문·파라미터 형식 오류 |
| 400 | `invalid_settings` | 설정 값 오류. `fields: {키: 메시지}` |
| 401 | `unauthorized` | 토큰 오류 → 다시 페어링 |
| 403 | `unsafe_target` | 안전 가드 거부. `reasons: [...]` (`not_usb`, `not_removable`, `boot_media`, `mmcblk`, `not_ours`, `busy`, `bad_devnode`) |
| 404 | `device_not_found` / `job_not_found` / `backup_not_found` / `no_plan` / `http_404` | |
| 409 | `device_busy` | 다른 카드 작업이 진행 중 (카드 I/O는 한 번에 하나) |
| 409 | `invalid_token` / `token_mismatch` / `state_changed` | 확인 토큰 문제 → prepare 다시 |
| 410 | `token_expired` | 확인 토큰 60초 만료 → prepare 다시 |
| 409 | `job_active` / `job_finished` / `nothing_to_retry` / `device_not_present` | 작업 상태 문제 |
| 410 | `backup_missing` | 소니 DB 백업 파일이 Pi에 없음 |
| 500 | `mount_failed` / `plan_failed` / `format_failed` / `internal` | |
| 503 | `drive_auth` / `drive_quota` / `offline` / `drive_not_configured` / `rclone_error` / `rclone_missing` | Drive/rclone 문제 |

작업(job)과 `error` 이벤트에 들어가는 오류 코드: `device_removed`, `mount_failed`, `plan_failed`, `drive_auth`, `drive_quota`, `drive_not_configured`, `offline`, `rclone_error`, `file_errors`, `interrupted`.

---

## 1. 상태 / 실시간

### `GET /health` (인증 없음)
```json
{ "name": "sd2drive", "version": "0.1.0", "hostname": "raspberrypi" }
```

### `GET /status`
```json
{
  "state": "uploading",
  "current": { "device_id": "ABCD-1234", "job_id": "j_20261209_153012" },
  "progress": { ...progress 이벤트와 같음... },
  "devices": [ ...GET /devices 의 항목... ],
  "drive_issue": { "code": "drive_auth", "message": "...", "at": 1765262400.1 },
  "last_error": { "code": "offline", "message": "...", "at": 1765262400.1 },
  "queue": 0
}
```
- `state`: `idle` · `detected` · `mounting` · `planning` · `awaiting_start` · `uploading` · `verifying` · `finishing` · `done` · `cancelled` · `error` · `checking_backup` · `preparing` · `formatting` · `deleting_originals` · `sonydb_backup` · `sonydb_delete` · `sonydb_restore`
- `drive_issue`: Drive 인증/용량/미설정 문제가 있으면 객체, 없으면 `null` (홈 배너용).
- `done`/`error`는 다음 작업이나 카드 제거 때까지 유지된다. 에러 확인은 `POST /system/ack-error`.

### `GET /events` — SSE
`text/event-stream`. 각 메시지: `id`, `event`, `data`(JSON). 15초마다 `: ping` 주석. 접속 직후 `state`(+ 진행 중이면 `progress`)를 한 번 보낸다.
재연결 후에는 `GET /status`로 전체 동기화할 것.

| event | data |
|---|---|
| `state` | `{ state, current }` |
| `device_added` / `device_updated` | 디바이스 객체 (§2) |
| `device_removed` | `{ id, devnode, reason? }` (`reason: "formatted"`면 포맷으로 사라진 것) |
| `plan_ready` | `{ device_id, job_id, summary }` |
| `job_queued` | `{ job_id, device_id }` |
| `progress` | 아래 예 (1초 간격). 네트워크 대기 중이면 `phase: "waiting_network"`, `retry_in_sec`, `retry` |
| `job_finished` | 작업 객체 (§3) |
| `backup_status` | 진행 중 `{ device_id, running: true, phase: "scanning"\|"drive"\|"comparing", ... }`, 끝 `{ device_id, running: false, result }`, 실패 `{ device_id, running: false, error, message }` |
| `card_tool_progress` | `{ action, device_id, phase, message, total? }` |
| `card_tool_finished` | `{ action, device_id, ok, result, error }` |
| `sony_db_cleaned` | `{ device_id, updated, partial, reason }` (설정 `sony_db_cleanup_orphans` 가 켜져 있을 때 업로드 뒤) |
| `error` | `{ code, message, at, device_id?, job_id?, will_retry? }` |
| `log` | `{ time, level, logger, message }` (INFO 이상) |
| `settings_changed` | `{ changed: [키...] \| "all" }` |

`progress` 예:
```json
{ "job_id": "j_20261209_153012", "phase": "uploading",
  "files_total": 812, "files_done": 240,
  "bytes_total": 15032385536, "bytes_done": 4402341888,
  "speed_bps": 3145728, "eta_sec": 3378,
  "by_type": { "photo": {"done": 230, "total": 790, "bytes_done": 0, "bytes_total": 0},
               "video": {"done": 10, "total": 22, "bytes_done": 0, "bytes_total": 0} },
  "current_file": "2026/12/SONY ILCE-7M2/C0012.MP4" }
```
`by_type` 키: `photo`, `video`(사이드카·AVCHD 관리 파일 포함), `other`.

---

## 2. 디바이스 (카드)

`{id}` = 카드 파일시스템 UUID. **포맷하면 바뀐다** (이력은 계보로 이어짐, §5).
볼륨 일련번호가 0 이라 UUID 가 없는 exFAT 카드(일부 카메라가 이렇게 포맷함)는 `X-` + 8자리 지문이다: 부트 섹터 배치 정보와 루트에서 가장 먼저 만들어진 항목 3개의 이름·생성 시각으로 만들어서, 사진이 늘거나 줄어도 바뀌지 않는다.

### `GET /devices`
```json
{ "devices": [ {
  "id": "ABCD-1234", "devnode": "/dev/sda1", "disk": "/dev/sda", "devtype": "partition",
  "fs": "exfat", "label": "SONY_A7M2", "size": 127865454592, "disk_size": 127865454592,
  "bus": "usb", "removable": true, "model": "Card Reader", "serial": "...", "fake": false,
  "mounted": true, "ejected": false, "mount_error": null,
  "usage": { "total": 127865454592, "used": 15032385536, "free": 112833069056 },
  "cameras": ["SONY ILCE-7M2", "SONY ILCE-5100"],
  "sony_db_present": true,
  "backup_status": { "total": 812, "backed_up": 810, "missing": 2, "missing_bytes": 52428800,
                     "checked_at": 1765262400.1, "stale": false },
  "planned_job_id": null,
  "last_job": { "id": "j_...", "status": "done", "finished_at": 1765262400.1 },
  "inserted_at": 1765262000.0 } ] }
```
- `cameras`: 마지막 계획에서 사진 EXIF로 본 카메라 폴더 이름.
- `backup_status`: 캐시. 없으면 `null`.

### `POST /devices/{id}/plan`
본문(선택): `{ "overrides": { "media_types": ["video"] } }` — 바꿀 수 있는 키는 `GET /settings`의 `overridable`.
계획을 새로 세운다(기존 미시작 계획은 대체). 카드 읽기가 끝날 때까지 기다렸다가 응답한다. 다른 작업 중이면 409.
```json
{ "device_id": "ABCD-1234", "job_id": "j_20261209_153012", "status": "planned",
  "overrides": { "media_types": ["video"] }, "created_at": 1765262400.1,
  "summary": {
    "files": 812, "bytes": 15032385536,
    "upload_files": 790, "upload_bytes": 14000000000,
    "exists": 20, "renamed": 2, "skipped_conflict": 0,
    "excluded": { "media_types": 0, "other_files": 3, "video_sidecar": 0, "exclude_globs": 0,
                  "include_extensions": 0, "orphan_sidecar": 0 },
    "by_type": { "photo": { "count": 790, "bytes": 0, "upload_count": 780, "upload_bytes": 0, "exists": 10 },
                 "video": { "count": 22, "bytes": 0, "upload_count": 10, "upload_bytes": 0, "exists": 10 } },
    "folders": [ { "path": "2026/12/SONY ILCE-7M2", "counts": { "photo": 120, "video": 4, "sidecar": 4 },
                   "bytes": 0 } ],
    "cameras": ["SONY ILCE-7M2"],
    "drive_checked": true } }
```
- `exists`: Drive에 같은 내용이 이미 있어 건너뛸 개수. `drive_checked: false`면 오프라인이라 아직 대조 전(업로드 시작 때 대조).
- `renamed`: 이름 충돌로 `_1` 등이 붙을 개수.

### `GET /devices/{id}/plan`
마지막 계획(미시작 계획이 있으면 그것, 없으면 최근 작업)의 같은 형식. 없으면 404 `no_plan`.

### `GET /devices/{id}/backup-status`
캐시된 결과. 계산한 적 없으면 `{ "device_id", "scope": "all", "computed": false, "stale": true }`.
```json
{ "scope": "all", "device_id": "ABCD-1234", "computed": true,
  "total": 812, "total_bytes": 15032385536, "backed_up": 810, "missing": 2, "missing_bytes": 52428800,
  "missing_by_type": { "other": { "count": 2, "bytes": 52428800 } },
  "missing_sample": ["notes.txt"], "checked_at": 1765262400.1, "duration_sec": 12.3,
  "hashed_files": 0, "last_job": { "id": "...", "status": "done", "finished_at": 1765262400.1 },
  "stale": false }
```
- **scope는 항상 `all`**: system(카메라 관리 파일)을 뺀 카드의 **모든** 파일이 대상. 업로드 설정과 무관하다.
  업로드 설정에서 빠진 종류(예: `other`)는 계속 미백업으로 남는다 → `missing_by_type`으로 안내.
- `stale: true`: 카드가 다시 꽂혔거나 그 뒤 업로드가 있었음 → 다시 확인 권장.

### `POST /devices/{id}/backup-status/refresh` → `202 { "started": true, "device_id" }`
진행·결과는 SSE `backup_status`. 다른 작업 중이면 409.

### `POST /devices/{id}/eject` → 디바이스 객체
언마운트(`mounted: false, ejected: true`). 카드를 뽑기 전까지 목록에 남는다. 이후 카드 도구·업로드를 요청하면 자동으로 다시 마운트한다.

---

### 갤러리 / 셀렉

카드는 읽기만 한다. EXIF 수정은 Pi 의 임시 사본에만 하고 그 사본을 올린다.

#### `GET /devices/{id}/media` → `{ device_id, total, items: [{ path, name, kind: photo|video, size, mtime, raw }] }`
최근 것부터. 마운트가 안 돼 있으면 마운트한다 (다른 작업 중이면 `409 device_busy`).

#### `GET /devices/{id}/media/thumb?path=&size=240` → `image/jpeg`
size 는 240 / 480 / 1280 / 2560 중 가까운 것. RAW 는 내장 미리보기, JPG 는 1280 이하면 파일에 든 작은 사본(MPF, 소니는 1616px)으로, 소니 영상은 THMBNL 썸네일로 만든다. 만들 수 없으면 `404 no_thumb`.
동시에 3개까지 만든다. 차례를 기다리는 사이 앱이 요청을 끊으면(스크롤로 지나감) 만들지 않는다.
Pi 에 캐시한다 (`/var/lib/sd2drive/thumbs`, 300 MB 를 넘으면 오래된 것부터 지움).

#### `GET /devices/{id}/media/file?path=` → 원본 파일
`Range` 를 받는다 (영상 스트리밍·탐색). Content-Type 은 확장자로 정한다 (mp4·mov·mts·jpg).

#### `GET /devices/{id}/media/exif?path=` → `{ summary: [{key,label,value}], groups: [{group, tags:[{name,value}]}], editable: {태그: 값}, editable_labels }`
exiftool 이 없으면 `501 exiftool_missing`.

#### `GET /devices/{id}/exif-edits` → `{ device_id, items: [{ path, edit, uploaded }] }`
#### `POST /devices/{id}/exif-edits` `{ files: [경로], exif: {shift_sec?, strip_gps?, set?} }` → `{ device_id, files, edit }`
업로드 때 적용하는 EXIF 보정 (날짜가 틀어진 사진 고치기 등). **카드 파일은 바꾸지 않는다.**
- `exif` 형식은 select-export 와 같다. 빈 객체 `{}` 면 보정을 지운다. 같은 파일에 다시 저장하면 바꿔 쓴다(더하지 않음). 사진만.
- 보정은 (경로, 크기, 수정 시각) 에 묶인다. 카드 파일이 바뀌면 적용되지 않고 목록에도 나오지 않는다.
- 계획: 보정한 촬영 시각으로 날짜 폴더를 정한다. 저장하면 세워 둔 계획은 지우고(시작할 때 새로) 백업 상태는 `stale`.
- 업로드: staging 에 사본을 만들어 exiftool 로 고친 뒤 올린다(수정 시각은 원본+1초). 같은 보정 결과가 이미 있으면 건너뛴다.
- 이미 올린 파일: 같은 이름의 Drive 파일이 이 카드 파일의 원본이나 예전 보정 결과면 덮어쓴다. 날짜가 바뀌어 다른 폴더로 가면, 업로드가 끝난 뒤 예전 폴더의 사본(원본·예전 보정 결과와 md5 가 같을 때만)을 지운다.
- 보정을 지우고 다시 올리면 원본으로 되돌린다.
- 백업 상태: 원본이나 (예전) 보정 결과 중 하나가 Drive 에 있으면 백업된 것으로 친다.
- 업로드 중(`queued`/`running` 작업이 있을 때)에는 `409 device_busy`. 이벤트: `exif_edits_changed { device_id, files }`.

#### `POST /devices/{id}/select-export` → `202 { started, device_id, dest, files }`
```json
{ "files": ["DCIM/100MSDCF/DSC00001.ARW"], "folder": "2026-12 제주",
  "exif": { "shift_sec": 32400, "strip_gps": true, "set": { "Artist": "seo" } } }
```
- 보낼 곳: 설정 `select_drive_dir` (비우면 `drive_root/Select`). `select_ask_folder` 가 켜져 있을 때만 `folder` 를 하위 폴더로 쓴다.
- EXIF 수정이 없으면: 이미 Drive 에 올린 원본이 있으면 Drive 안에서 복사, 없으면 카드에서 올린다. 같은 이름·같은 내용이 이미 있으면 건너뛴다.
- EXIF 수정이 있으면: 카드 → Pi 임시 사본 → exiftool → 업로드. 바꿀 수 있는 필드: Artist, Copyright, ImageDescription, UserComment, Rating(0~5), DateTimeOriginal(`YYYY:MM:DD HH:MM:SS`, 모든 날짜에 적용).
- 같은 이름이 다른 내용으로 있으면 `_1`, `_2` … 를 붙인다.
- 업로드 때 적용할 보정(아래 `exif-edits`)은 셀렉 내보내기에 쓰지 않는다. 보내기 시트의 `exif` 만 쓴다.
- 상태는 `exporting`. 이벤트: `select_progress { device_id, done, total, current }`, `select_finished { device_id, ok, dest, total, copied, uploaded, exists, failed, errors: [{path, message}] }`.

## 3. 작업 (Job)

작업 `status`: `planned`(미리보기, 이력에 안 나옴) · `queued` · `running` · `done` · `partial`(일부 실패) · `failed` · `cancelled` · `interrupted`(재시작으로 중단) · `error`.
파일 `status`: `pending` · `done` · `exists`(이미 Drive에 같은 내용) · `skipped`(충돌 정책 skip) · `failed`.

작업 객체:
```json
{ "id": "j_20261209_153012", "device_id": "ABCD-1234", "card_label": "SONY_A7M2",
  "status": "done", "created_at": 0, "started_at": 0, "finished_at": 0, "duration_sec": 312.5,
  "overrides": {}, "retry_of": null, "attempts": 1,
  "error": null,
  "files_total": 812, "files_done": 812, "bytes_total": 15032385536, "bytes_done": 15032385536,
  "counts": { "done": 790, "exists": 22 },
  "by_type": { "photo": { "done": 790, "total": 790, "bytes_done": 0, "bytes_total": 0 } },
  "summary": { ...계획 요약... } }
```
`files_done`은 `done + exists + skipped`.

### `POST /jobs` → `202` 작업 객체
`{ "device_id": "ABCD-1234", "overrides": { "media_types": ["video"] } }`
미시작 계획이 있고 `overrides`가 같으면 그 계획을 그대로 시작한다. 다르면 새로 계획한 뒤 시작한다.
같은 카드가 이미 대기/업로드 중이면 409 `device_busy`(+`job_id`). **업로드는 카드에 절대 쓰지 않는다.**

### `GET /jobs?limit=50&offset=0&status=&device_id=`
`{ "jobs": [...], "total": 12, "limit": 50, "offset": 0 }`. 최신순. `device_id`를 주면 포맷 전 계보까지 포함한다.

### `GET /jobs/{id}`
작업 객체.

### `GET /jobs/{id}/files?status=failed&type=video&limit=100&offset=0`
`type`: `photo` | `video`(사이드카·AVCHD 포함) | `other` | `preview`.
```json
{ "job_id": "...", "total": 2, "limit": 100, "offset": 0,
  "files": [ { "id": 17, "src": "PRIVATE/M4ROOT/CLIP/C0012.MP4", "kind": "video", "size": 1, "mtime": 0,
               "dest": "Photo/1차정리/2026/12/SONY ILCE-7M2/C0012.MP4", "status": "failed", "error": "..." } ] }
```
`dest`는 **Drive 최상위 기준 전체 경로**다. `kind`는 `photo | video | sidecar | other | avchd_meta | preview`. `preview`는 RAW에서 꺼낸 확인용 JPG(설정 `raw_preview`)로, `raw_preview_drive_dir`(비우면 `<drive_root>/_preview`) 아래 원본과 같은 연도/월/카메라 구조에 올라간다. 원본을 다 올린 뒤 200장씩 만들어 올리며, 업로드 이력과 백업 상태에는 넣지 않는다. 미리보기가 없는 RAW는 `skipped`.

### `POST /jobs/{id}/cancel` → 작업 객체
대기 중이면 바로 `cancelled`, 업로드 중이면 rclone을 멈추고 `job_finished`(cancelled).

### `POST /jobs/{id}/retry` → `202` 새 작업 객체
끝난 작업의 `failed`·`pending` 파일만 새 작업(`retry_of`)으로 다시 올린다. 카드(계보 포함)가 꽂혀 있어야 한다(아니면 409 `device_not_present`).

---

## 4. 소니 이미지 DB

원본 삭제 때 DB 처리는 설정 `sony_db_after_delete`: `update`(지운 파일 항목만 DB(AVF_INFO)에서 뺌, 이미 없는 파일의 `?` 항목도 함께,
못 고치면 그대로 두고 Recover Image DB 안내) / `delete`(백업 후 DB 삭제) / `keep`. 어느 쪽이든 먼저 백업한다.
항목 빼기는 `sd2drive/sonyidb.py` (idb/sonyidb.py 사본) 로 한다. 결과의 `sony_db_updated` 는 뺀 항목 수.

### `GET /devices/{id}/sony-db`
```json
{ "device_id": "ABCD-1234", "mounted": true,
  "detection": { "present": true, "profile_status": "provisional",
    "groups": {
      "still_db": { "label": "사진 DB", "present": true, "delete": "default", "file_count": 3,
                    "bytes": 4096, "last_modified": 0, "files": [ { "path": "AVF_INFO/AVIN0001.BNP", "size": 0, "mtime": 0 } ] },
      "video_db": { "label": "영상 관리 파일", "delete": "option", ... },
      "settings": { "label": "카메라 설정", "delete": "never", ... } } },
  "backups": [ ...백업 객체... ],
  "notes": ["DB를 새로 만들거나 수리하려면 카메라에서 MENU → Recover Image DB 를 사용하세요."] }
```
`delete`: `default`(삭제 대상) · `option`(`include_video_db`일 때만) · `never`(삭제 금지, 백업에는 포함).

백업 객체:
```json
{ "id": "ABCD-1234__20261209-153012", "device_id": "ABCD-1234", "label": "SONY_A7M2",
  "created_at": 0, "size": 20480, "groups": { "still_db": { "file_count": 3, "bytes": 0 } },
  "reason": "manual", "drive_path": "Photo/sd2drive/SONY_A7M2_ABCD-1234/20261209-153012.tar.gz",
  "available": true }
```
`drive_path`는 **Drive 최상위 기준 전체 경로**다(설정 `sonydb_backup_drive_dir`, 비우면 `<drive_root>/_sonydb_backup`). Drive 업로드에 실패했거나 꺼져 있으면 `null`.
`reason`: `manual` · `before_format` · `before_delete` · `before_restore` · `after_delete_originals`.

### `POST /devices/{id}/sony-db/backup` → `201` 백업 객체

### `GET /sony-db/backups?device_id=`
- `device_id`가 있으면 `{ "device_id", "lineage": [...], "backups": [이 카드+포맷 전 계보], "other_cards": [다른 카드] }`
- 없으면 `{ "backups": [전체] }`

삭제/되돌리기는 §5의 prepare → confirm.

---

## 5. 파괴적 작업: prepare → confirm

카드에 쓰는 API는 **포맷, 원본 삭제, 고른 파일 삭제, 소니 DB 삭제, 소니 DB 되돌리기** 다섯 가지뿐이고, 모두 이 두 단계로만 실행된다.

| 작업 | prepare | confirm |
|---|---|---|
| 포맷 | `POST /devices/{id}/format/prepare` `{ fs?: "auto"\|"exfat"\|"fat32", label? }` | `POST /devices/{id}/format` |
| 원본 삭제 | `POST /devices/{id}/delete-originals/prepare` `{ media_types?: ["photo","video"] }` | `POST /devices/{id}/delete-originals` |
| 고른 파일 삭제 (갤러리) | `POST /devices/{id}/media/delete/prepare` `{ files: [경로] }` | `POST /devices/{id}/media/delete` |
| 소니 DB 삭제 | `POST /devices/{id}/sony-db/delete/prepare` `{ include_video_db?: bool }` | `POST /devices/{id}/sony-db/delete` |
| 소니 DB 되돌리기 | `POST /devices/{id}/sony-db/restore/prepare` `{ backup_id }` | `POST /devices/{id}/sony-db/restore` |

confirm 본문: `{ "confirm_token": "c_..." }` → `202 { "started": true, "action", "device_id" }`. 진행은 SSE `card_tool_progress`, 결과는 `card_tool_finished`.

### prepare 응답
```json
{ "action": "format",
  "confirm_token": "c_8f2a…", "expires_in": 60,
  "device": { "id": "ABCD-1234", "label": "SONY_A7M2", "fs": "exfat", "size": 128000000000, "devnode": "/dev/sda1" },
  "last_job": { "id": "…", "status": "done", "started_at": 0, "finished_at": 0 },
  "backup_status": { ...§2 backup-status 형식... },
  "sony_db": { "present": true, "last_backup_at": 0, "auto_backup": true },
  "allowed": false, "blocked_reason": "unbacked_files",
  "notes": ["카메라에서 한 번 더 포맷하는 것을 권장합니다."] }
```
작업별 추가 필드:
- 포맷: `"format": { "fs": "exfat", "label": "SONY_A7M2" }` (`auto`는 32GiB 초과 exFAT, 이하 FAT32. 라벨은 FS 규칙에 맞게 정리됨)
- 원본 삭제: `delete_count`, `delete_bytes`, `media_types`
- 고른 파일 삭제: `delete_count`, `delete_bytes`, `delete_not_uploaded`(이 Pi 로 올린 기록이 없는 개수). `backup_status` 는 `null`. 백업 여부와 상관없이 지운다(안 올린 파일은 `notes` 로 알림). 카메라 관리 파일은 400. 소니 DB 는 `sony_db_after_delete` 설정대로(원본 삭제와 같음). 상태 이름은 `deleting_originals`.
- 소니 DB 삭제: `delete_groups: ["still_db"]`, `sony_db.groups`
- 되돌리기: `backup`(백업 객체), `same_card`(false면 다른 카드의 백업 → 경고 표시)

규칙:
- prepare는 안전 가드를 먼저 확인한다(실패 시 403 `unsafe_target`).
- **포맷·원본 삭제의 prepare는 백업 상태를 항상 새로 계산**한다(수 초~수십 초, SSE `backup_status`로 진행). 소니 DB 삭제·되돌리기는 캐시된 백업 상태를 보여준다(이미지 파일은 건드리지 않으므로).
- `allowed: false`면 토큰은 즉시 무효다. `blocked_reason`: `unbacked_files`(포맷, `format_requires_backup`) · `nothing_to_delete`.
- 원본 삭제는 미백업 파일이 있어도 `allowed: true`다(Drive 백업이 확인된 파일만 지움). `notes`에 남기는 개수가 들어간다.
- 토큰: 1회용(실패해도 소모), 60초, 같은 카드·같은 작업만. 그 사이 카드가 바뀌면(재삽입 포함) 409 `state_changed`.
- confirm 직전에도 안전 가드를 다시 확인한다.

### card_tool_finished 결과
- 포맷: `{ old_device_id, new_device_id, fs, label, notes }` — 이어서 `device_removed(reason: formatted)`, 새 id로 `device_added`.
- 원본 삭제·고른 파일 삭제: `{ deleted, freed_bytes, skipped_count, skipped[], failed_count, failed[], sony_db: {deleted}|null, notes }`. 고른 파일 삭제 뒤에는 세워 둔 업로드 계획을 지운다.
- 소니 DB 삭제: `{ deleted, skipped, backup_id, groups, notes }`
- 되돌리기: `{ written, groups, backup_before_restore, notes }`

---

## 6. 설정

### `GET /settings`
```json
{ "values": { "drive_remote": "gdrive", ... },
  "schema": [ { "key": "conflict_policy", "group": "upload", "type": "enum", "default": "rename",
                "label": "이름이 겹칠 때", "description": "...",
                "options": [ { "value": "rename", "label": "이름 바꿔 올림(_1)" } ] } ],
  "groups": [ { "id": "drive", "label": "Drive" } ],
  "overridable": ["avchd_mode", "conflict_policy", ...] }
```
스키마 `type`: `bool` · `int`(`min`, `max`) · `string`(`pattern`, `nullable`) · `enum`(`options`) · `list`(`item_options` 고정 선택지 또는 `item_pattern` 자유 입력, `nullable`, `min_items`).
앱은 모르는 `type`을 읽기 전용 텍스트로 보여줘야 한다.

### `PATCH /settings` → `GET /settings`와 같은 형식
일부 키만. 잘못되면 400 `invalid_settings`(`fields`), 아무것도 바뀌지 않는다. 다음 작업부터 적용.

### `POST /settings/reset` → 기본값으로

---

## 7. Drive

### `GET /drive`
```json
{ "remote": "gdrive", "root": "RPi-Uploads", "configured": true, "custom_client_id": false,
  "rclone": "rclone v1.68.2", "ok": true, "auth_valid": true,
  "quota": { "total": 16106127360, "used": 1, "trashed": 0, "other": 0, "free": 1 } }
```
실패하면 `ok: false, error: { code, message }`.

### `PUT /drive/token`
```json
{ "token": "{\"access_token\":\"...\",\"token_type\":\"Bearer\",\"refresh_token\":\"...\",\"expiry\":\"...\"}",
  "client_id": "선택", "client_secret": "선택" }
```
`token`은 `rclone authorize "drive"` 출력 JSON(문자열 또는 객체). 저장 후 `GET /drive` 결과를 돌려준다.

### `POST /drive/test`
`drive_root`를 만들고(없으면) 목록을 읽어본다. `{ "ok": true, "path": "gdrive:RPi-Uploads", "files_at_root": 3 }` 또는 `{ ok: false, error }`.

---

## 8. 시스템

### `GET /system`
```json
{ "name": "sd2drive", "version": "0.1.0", "hostname": "raspberrypi",
  "uptime_sec": 86400, "service_uptime_sec": 3600, "cpu_temp_c": 51.5,
  "throttled": { "raw": "0x50005", "flags": ["under_voltage", "throttled", "under_voltage_occurred", "throttled_occurred"],
                 "under_voltage_now": true, "under_voltage_ever": true },
  "memory": { "total": 0, "available": 0, "swap_total": 0, "swap_free": 0 },
  "disk": { "root": { "total": 0, "used": 0, "free": 0 }, "var": { ... } },
  "ip": ["192.168.0.10"], "rclone": "rclone v1.68.2", "load": [0.1, 0.2, 0.3] }
```
`throttled.under_voltage_now`이면 "전원 부족" 경고를 크게.

### `GET /logs?lines=200&level=info` → `{ "lines": [ { time, level, logger, message } ] }`
### `POST /system/ack-error` → `{ "ok": true }` — 에러 확인 (LED 에러 표시 해제, `state: error` → 대기 상태)
### `POST /system/restart-service` · `/system/reboot` · `/system/shutdown` → `202 { ok, command }`
응답 후 약 1.5초 뒤 실행. 재부팅/종료는 카드 작업 중이면 409.
