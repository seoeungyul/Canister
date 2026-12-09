# sd2drive — SD 카드 → Google Drive 업로드 브릿지 (Raspberry Pi 3B+)

> Claude Code에게 구현을 맡기기 위한 명세서. (Pi 쪽)
> 대시보드 APK는 별도 프로젝트이며 `sd2drive_app_spec.md`에 명세가 있다. **이 문서의 §9 API가 두 프로젝트의 계약**이다.
> 프로젝트 이름 `sd2drive`는 임시 이름.

---

## 1. 한 줄 요약

USB 카드리더에 SD 카드를 꽂으면 Pi가 사진·영상을 **epc 규칙(`연도/월/카메라`)으로 정리된 경로로 Google Drive에 업로드**한다.
카드 포맷과 소니 이미지 DB 관리(백업/삭제/되돌리기)도 할 수 있다.
Pi는 실행만 담당하고, **정책·설정·조작은 모두 대시보드 APK가 HTTP API로 관리**한다.

## 2. 역할 분담 (중요)

| 구분 | Pi (이 프로젝트) | APK (별도 프로젝트) |
|---|---|---|
| SD 감지/마운트/언마운트 | ✅ | 명령만 내림 |
| 폴더 구조 계산 (epc + 영상 처리) | ✅ | 패턴만 설정 |
| rclone으로 Drive 업로드 | ✅ | 시작/중지 명령 |
| 포맷, 소니 DB 백업/삭제/되돌리기 | ✅ 실행 | 두 번 확인 UI |
| 백업 상태 계산 (카드 ↔ Drive 대조) | ✅ | 표시 |
| 상태·진행률·로그·이력 제공 | ✅ (API) | 표시 |
| 중복 정책, 필터, 원본 삭제, 알림, 오프라인 대응 등 **판단** | ❌ 설정값대로 실행만 | ✅ 결정 |

- Pi에는 UI가 없다. 판단 로직을 하드코딩하지 말고 **전부 설정값으로 노출**할 것.
- 설정 기본값은 항상 **가장 안전한 쪽**(원본 삭제 안 함, 덮어쓰기 안 함).
- 파괴적 작업(포맷, 원본 삭제, DB 삭제/복원)은 API 레벨에서도 **2단계(prepare → confirm)** 로만 실행 가능 (§9.5).
  **어떤 설정값으로도 파괴적 작업이 자동 실행되게 만들 수 없다.** (예전 초안의 `after_upload = delete` 설정은 제거하고, 원본 삭제는 별도 카드 도구 §7.4로 옮김)

## 3. 환경 / 제약

- 하드웨어: Raspberry Pi 3B+ (RAM 1GB), USB 카드리더
- OS: Debian 계열, **armhf (32bit)**. Raspberry Pi OS 32-bit(Bookworm 또는 Trixie)로 가정. 버전에 의존하는 코드 금지.
- 언어: Python 3 (OS 기본 버전, 3.9+ 보장)
- 실행: systemd 서비스, 헤드리스
- 네트워크: 같은 LAN 안에서만 API 접근 (외부 접근은 범위 밖)
- 대상 카메라: **Sony a5100 (ILCE-5100), Sony a7 II (ILCE-7M2)**. 두 대가 카드를 같이 쓸 수 있다. 다른 카메라 카드도 일반 업로드는 동작해야 함.

### armhf 주의사항 (반드시 지킬 것)
- Python 의존성은 **가능한 한 apt 패키지**로: `python3-aiohttp`, `python3-pyudev`, `python3-pil`. pip는 PEP 668 문제와 armhf 소스 빌드 위험이 있음.
- **FastAPI / pydantic v2 사용 금지** (pydantic-core Rust 빌드 문제). 웹 서버는 **aiohttp**.
- 메모리 1GB: 파일 목록을 통째로 메모리에 올리지 말 것. 제너레이터 + SQLite 사용. rclone 병렬도도 낮게.

## 4. 외부 구성 요소

### 4.1 epc (사진 폴더 구조)
- 저장소: https://github.com/seoeungyul/epc (Python CLI, 단일 파일 `epc.py`, Pillow 필요). **git submodule** `vendor/epc`로 포함.
- 동작: EXIF로 `연도/월/카메라` 폴더를 결정
  - 기본 패턴 `%Y/%m/{camera}` → 예: `2026/06/SONY ILCE-7M2` (EXIF Make `SONY` + Model `ILCE-7M2`, `clean_camera()` 규칙)
  - 날짜 없음 `_날짜없음/카메라명/`, 카메라 없음 `_카메라없음`
  - 날짜 탐색 순서: EXIF → RAW TIFF 태그 → 파일명 → mtime
  - 지원 확장자: `.jpg .jpeg .png .webp .arw .nef .dng .cr2 .srw`
- **사용 방식**: epc는 로컬 → 로컬로 이동/복사하는 CLI다. 이 프로젝트에서는 **"이 파일은 어느 상대경로로 가야 하나"를 계산하는 부분만** 사용한다.
  1. `epc.py`를 먼저 읽고, 파일 1개 → 상대경로를 계산하는 함수가 있으면 import해서 사용.
  2. 분리가 안 되어 있으면 **epc 저장소에 `plan(src_path, pattern, ...) -> relative_dest_path` 같은 순수 함수를 추가하는 리팩터링을 제안**할 것 (저장소 주인 = 이 프로젝트 주인). CLI 동작은 바꾸지 않는다.
  3. 최후 수단: `epc --dry-run` 출력 파싱.
- 카메라 이름 표기(예: `ILCE-7M2` 앞에 `SONY`를 붙일지)는 **epc 규칙을 그대로 따르고**, 영상(§6.4)도 같은 함수로 이름을 만들어서 사진과 영상이 **같은 폴더**에 들어가게 할 것.
  - 주의: XAVC S XML의 제조사는 `Sony`, 사진 EXIF는 `SONY`라 그대로 쓰면 `Sony ILCE-7M2` / `SONY ILCE-7M2` 두 폴더가 생긴다. 영상 카메라 이름은 ① 같은 카드에서 **같은 모델의 사진이 쓴 이름**을 우선 재사용하고, ② 없으면 제조사 표기 정규화 표(`Sony → SONY`, 데이터 파일)를 거쳐 `clean_camera()`를 적용한다. 이를 위해 planner는 **사진을 먼저, 영상을 나중에** 계획한다.
- 확인 결과(구현 시점): `epc.py`에는 `resolve_meta(path, allow_mtime, trust_all) -> (dt, origin, camera)`와 `clean_camera()`가 이미 분리돼 있어 import해서 사용한다. 패턴 적용(`dt.strftime(pattern).replace("{camera}", ...)`)만 `main()` 안에 있으므로, epc에 `plan_subdir()`를 추가하는 제안 패치를 `docs/epc-plan-subdir.patch`로 둔다. 그 전까지는 sd2drive가 같은 규칙을 그대로 구현한다.

### 4.2 rclone (Drive 업로드)
- Drive API를 직접 짜지 말고 **rclone** 사용 (재시도, 이어올리기, md5 검증, 속도 제한 내장).
- apt 버전은 오래됐을 수 있으므로 **공식 설치 스크립트**로 설치 (armhf = `linux-arm-v7`).
- 설정: `/etc/sd2drive/rclone.conf`, remote 기본 이름 `gdrive`. 항상 `--config`로 명시.
- 3B+ 기본 옵션: `--transfers 2 --checkers 4 --drive-chunk-size 8M --buffer-size 8M`
- README에 **본인 Google Cloud OAuth client ID 사용 권장**을 적을 것 (공용 client ID는 rate limit이 빡빡함).
- 최초 인증: 다른 PC에서 `rclone authorize "drive"` → 나온 토큰 JSON을 APK에서 붙여넣기 → `PUT /drive/token`. SSH로 `rclone config` 하는 방법도 README에 안내.

## 5. 아키텍처

단일 Python 프로세스(asyncio) + systemd 서비스.

```
[pyudev 모니터 스레드] ──이벤트──▶ [asyncio 이벤트 큐]
                                         │
                       [JobManager (상태 머신, 순차 작업 큐)]
            ┌──────────┬──────────┬─────────┴──┬────────────┬─────────────┐
       [Mounter]  [Planner]  [Uploader]  [BackupStatus] [CardTools]  [SonyDB]
                  (epc+영상)  (rclone)    (카드↔Drive)   (포맷)      (백업/삭제/복원)
                                         │
                              [SQLite: 작업/파일/백업 이력]
                                         │
              [aiohttp API 서버] ◀── REST + SSE ──▶ APK
                                         │
                                   [LED 표시(선택)]
```

### 디렉터리 구조 (제안)
```
sd2drive/
├─ sd2drive/
│  ├─ __main__.py       # 진입점
│  ├─ config.py         # 설정 로드/검증/저장, 기본값, 스키마
│  ├─ detector.py       # pyudev: USB 블록 디바이스 삽입/제거
│  ├─ mounter.py        # mount/umount/remount, 파일시스템 판별
│  ├─ safety.py         # 부팅 디스크 보호 등 파괴적 작업 가드
│  ├─ media.py          # 파일 분류: 사진/영상/기타
│  ├─ planner.py        # 원본 → Drive 상대경로 계획 (epc + 영상 메타데이터)
│  ├─ video_meta.py     # XAVC S XML 사이드카 파싱, AVCHD 처리
│  ├─ uploader.py       # rclone 실행, JSON 로그 파싱 → 진행률
│  ├─ backup_status.py  # 카드 파일 ↔ Drive 대조
│  ├─ cardtools.py      # 포맷
│  ├─ sonydb.py         # 소니 이미지 DB 탐지/백업/삭제/복원
│  ├─ confirm.py        # 파괴적 작업용 prepare/confirm 토큰
│  ├─ jobs.py           # 상태 머신, 작업 큐, SQLite
│  ├─ events.py         # 이벤트 버스 → SSE
│  ├─ api.py            # aiohttp 라우트, 토큰 인증
│  ├─ system.py         # 온도, 스로틀링, 디스크, IP, 재부팅
│  └─ led.py            # ACT LED (선택)
├─ vendor/epc/          # git submodule
├─ systemd/sd2drive.service
├─ avahi/sd2drive.service
├─ install.sh
├─ docs/API.md
├─ tests/
└─ README.md
```

## 6. 동작 흐름

### 6.1 감지
- `pyudev`로 `subsystem=block`, `ID_BUS=usb` 이벤트 감지. 파티션(`DEVTYPE=partition`)이 기본이지만, 파티션 테이블 없이 통째로 포맷된 카드(`disk`에 바로 FS)도 처리.
- 파일시스템: `vfat`, `exfat` 필수 (`exfatprogs`). `ntfs`/`ext4`는 있으면 좋음.
- 카드 식별: `ID_FS_UUID` (+ 라벨, 크기) → API의 `device_id`. UUID 가 없는 exFAT(볼륨 일련번호 0)는 `fsid.py` 지문 `X-XXXXXXXX` (부트 섹터 배치 + 루트의 가장 오래된 항목 3개의 이름·생성 시각). 그 밖에 UUID 가 없으면 `<리더 일련번호|nouuid>-<노드>`.
- 카드리더만 있고 카드가 없는 상태, 카드 교체(media change)도 처리.
- 서비스 시작 시 이미 꽂혀 있는 카드도 스캔.

### 6.2 마운트
- 기본 **읽기 전용**: `mount -o ro,noatime,nodev,nosuid,noexec` → `/media/sd2drive/<uuid>`
- 쓰기가 필요한 작업(원본 삭제, 소니 DB 삭제/복원)만 해당 작업 동안 rw로 remount, 끝나면 `sync` 후 ro로 복귀.
- 서비스는 root로 실행. systemd 하드닝은 마운트를 막지 않는 범위에서만.

### 6.3 미디어 분류 (`media.py`)
| 분류 | 판정 기준 |
|---|---|
| `photo` | epc 지원 확장자 (`DCIM/` 아래가 일반적) |
| `video` | `.mp4 .mov .mts .m2ts` (XAVC S: `PRIVATE/M4ROOT/CLIP/`, AVCHD: `PRIVATE/AVCHD/BDMV/STREAM/`) |
| `sidecar` | XAVC S 영상과 짝인 `*M01.XML` (`CLIP/` 안) |
| `system` | 카메라 관리 파일: `AVF_INFO/`, `PRIVATE/SONY/`, `M4ROOT`의 관리 파일, AVCHD 관리 파일, `System Volume Information`, `.Trashes` 등 → **업로드 대상 아님** |
| `other` | 그 외 |

설정 `media_types`(기본 `["photo","video"]`)로 무엇을 올릴지 정하고, 작업마다 APK가 override 할 수 있다.

### 6.4 계획 (Planner)
- SD 전체를 재귀 탐색 (`os.scandir`, 제너레이터). `system` 분류는 건너뜀.
- **사진**: epc로 상대경로 계산.
- **영상** (epc가 지원하지 않으므로 sd2drive가 직접 처리, epc와 **같은 폴더 규칙** 사용):
  - XAVC S (MP4): 같은 이름의 `*M01.XML` 사이드카에서 촬영 시각(`CreationDate`)과 카메라 모델(`Device` 요소의 `modelName` 등)을 읽어 epc 패턴에 적용. XML이 없거나 깨졌으면 → mtime + `_카메라없음`.
  - AVCHD (MTS/M2TS): mtime으로 날짜, 카메라는 `_카메라없음`.
    - `avchd_mode = streams_only`(기본): `.MTS` 파일만 정리된 폴더로 업로드.
    - `avchd_mode = full_structure`: `PRIVATE/AVCHD` 구조를 통째로 `drive_root/_AVCHD/<카드라벨>_<uuid>/` 아래에 원래 구조 그대로 업로드. (업로드 날짜를 경로에 넣으면 다른 날 재시도할 때 같은 내용이 중복 업로드되므로 넣지 않는다. 카드를 포맷하면 uuid가 바뀌어 자연스럽게 새 폴더가 된다.)
  - 사이드카 XML: `video_sidecar = true`(기본)면 MP4 옆에 같이 업로드.
  - 첨부할 XML 필드명은 추측하지 말고, **실제 a5100/a7 II 카드의 XML을 열어 확인한 뒤** 파서를 작성할 것 (§13 실카드 조사).
- **기타 파일**: `other_files = upload_unsorted`면 `_기타/%Y/%m/`(mtime 기준), `skip`이면 제외.
- 결과는 SQLite `job_files`에 저장 (원본 경로, 분류, 크기, mtime, 목적지 경로).
- 요약(사진/영상/기타 각각의 개수·용량, 폴더별 개수)을 API로 제공.

### 6.5 업로드 (Uploader)
**로컬 디스크를 거의 쓰지 않는 방식** (Pi의 SD 용량이 작을 수 있으므로):

1. `/var/lib/sd2drive/staging/<job_id>/`에 **최종 Drive 경로 그대로 심볼릭 링크 트리** 생성 (링크 대상 = SD 원본 파일).
2. `rclone copy --copy-links <staging> gdrive:<drive_root> --use-json-log --stats 1s -v ...` 실행. 원본 mtime 유지.
3. JSON 로그/stats를 파싱해서 진행률 이벤트 발행. 파일 단위 성공/실패는 `job_files`에 기록.
4. 끝나면 staging 삭제.

**이름 충돌 정책** (`conflict_policy`):
- `rename`(기본): 링크 트리 생성 전에 대상 폴더를 `rclone lsjson --hash`로 조회.
  - 같은 이름 + 같은 md5 → 이미 올라간 파일이므로 스킵 (업로드 완료로 기록)
  - 같은 이름 + 다른 내용 → `_1`, `_2` 접미사 (epc와 같은 규칙)
  - **성능**: 3B+는 이더넷과 USB가 USB 2.0 버스 하나를 같이 쓴다. 카드 쪽 md5는 **크기가 같은 후보가 있을 때만** 계산하고(크기가 다르면 다른 파일), 계산한 md5는 SQLite 캐시(원본 경로 + 크기 + mtime → md5)에 저장해 재사용한다.
- `skip`: `--ignore-existing`
- `overwrite`: rclone 기본 비교 후 덮어씀

**검증**: Drive 업로드 시 rclone이 md5를 자동 비교함. `verify_after_upload = true`면 `rclone check --one-way` 추가 실행.

**업로드 작업은 카드에 절대 쓰지 않는다.** 원본 삭제는 업로드와 분리된 카드 도구(§7.4)이며 prepare → confirm으로만 실행된다.

### 6.6 종료
- 결과를 SQLite에 기록 (성공/스킵/실패 개수, 소요 시간, 에러).
- `auto_eject = true`면 `sync` → `umount`. 완료 이벤트 발행.

### 6.7 예외 상황
| 상황 | 처리 |
|---|---|
| 업로드 중 카드 제거 | rclone 종료, `error: device_removed`, staging 정리 |
| 네트워크 끊김 | `offline_policy`: `retry`(간격·횟수) 또는 `fail` |
| 전원 꺼짐/재시작 | 시작 시 `running`이던 작업을 `interrupted`로. `auto_resume = true`면 같은 카드가 다시 꽂힐 때 재시도 (이미 올라간 파일은 rclone이 건너뜀) |
| 카드 여러 장 / 파티션 여러 개 | 큐에 넣고 **하나씩** 처리 |
| 마운트 실패 | `error: mount_failed`, 커널 메시지 일부를 로그에 기록 |
| Drive 용량 부족 / 인증 만료 | `drive_quota`, `drive_auth` 에러 코드로 구분 |
| 작업 중에 포맷/DB 작업 요청 | 409 `device_busy` |

### 6.8 상태 머신
```
idle → detected → mounting → planning → (awaiting_start) → uploading → verifying → finishing → done
                                                                  ↘ error / cancelled / interrupted
카드 도구 작업: idle(카드 있음) → formatting | deleting_originals | sonydb_backup | sonydb_delete | sonydb_restore → idle
```
- `auto_start = false`면 `awaiting_start`에서 APK의 `POST /jobs`를 기다림.

## 7. 카드 도구

### 7.0 안전 가드 (`safety.py`) — 최우선
파괴적 작업(포맷, 원본 삭제, DB 삭제/복원) 전에 **모두** 통과해야 함. 하나라도 실패하면 403 `unsafe_target`.
- 대상 디바이스가 `ID_BUS=usb`이고 removable일 것
- 대상이 **루트 파일시스템(`/`)이나 `/boot`가 있는 디스크의 일부가 아닐 것** (`lsblk -no PKNAME`로 부모 디스크 비교). `mmcblk0`은 무조건 거부.
- 대상이 sd2drive가 마운트한 카드일 것 (`device_id` 일치)
- 진행 중인 작업이 없을 것
- 이 가드는 **단위 테스트로 반드시 검증**.

### 7.1 포맷 (`cardtools.py`)
- 파일시스템: 용량 **32GB 초과 → exFAT, 이하 → FAT32** (SD 규격: SDXC=exFAT, SDHC=FAT32). APK에서 지정 가능.
- 파티션: MBR 1개 파티션, 4MiB 정렬. `mkfs.exfat` / `mkfs.vfat -F 32`
- 볼륨 라벨: 기존 라벨 유지 (요청에서 지정 가능)
- **조건** (`format_requires_backup = true`, 기본): 그 카드에 **미백업 파일이 0개**일 때만 허용 (§7.3, **scope=all**). 설정으로 풀 수 있음.
- **카드 계보**: 포맷하면 파일시스템 UUID(= `device_id`)가 바뀐다. 포맷 직후 새 UUID를 읽어 SQLite `device_lineage`에 `이전 id → 새 id`를 기록하고, 소니 DB 백업 목록·작업 이력 조회는 계보 전체를 포함한다. (카메라에서 포맷한 경우는 추적할 수 없으므로, 되돌리기는 **다른 카드의 백업도 선택 가능**하게 하고 prepare 응답에 `same_card: false` 경고를 넣는다.)
- 포맷 전에 소니 DB를 자동 백업 (`sony_db_backup_before_destructive = true`, 끌 수 없음).
- 응답과 이벤트에 안내 문구 포함: "카메라에서 한 번 더 포맷하는 것을 권장" (소니는 카메라 안에서 포맷하는 것을 권장함).

### 7.2 소니 이미지 DB (`sonydb.py`)
배경: 소니 카메라는 카드에 숨김 관리 파일(이미지 DB)을 둔다. PC에서 파일을 지우거나 바꾸면 DB가 어긋나서 카메라에서 재생이 안 될 수 있다. DB가 없으면 카메라가 "Image database file not found. Create?"라고 묻고 다시 만든다. 카메라 메뉴의 **Recover Image DB**는 이미지를 지우지 않고 DB를 고친다.

**Pi가 할 수 있는 것과 없는 것**
| 기능 | 가능 여부 | 방식 |
|---|---|---|
| 탐지 | ✅ | 알려진 경로 존재 여부와 크기, 수정 시각 |
| 백업 | ✅ | 관리 파일들을 tar.gz로 보관 |
| 삭제 | ✅ | 관리 파일 삭제 → 카메라가 새로 만들도록 유도 |
| 되돌리기 | ✅ | 백업본을 카드에 다시 씀 |
| 생성/수리 | ❌ | 소니 독자 포맷. **카메라에서 Recover Image DB를 쓰라고 안내만** |

**대상 경로** (a5100 / a7 II 기준 *예상*, §13 실카드 조사로 확정할 것):
| 그룹 | 경로 | 삭제 기본값 |
|---|---|---|
| `still_db` (사진 DB) | `AVF_INFO/` (예: `AVIN0001.BNP/.INP/.INT`, `PRV*.BIN`) | 삭제 대상 |
| `video_db` (영상 관리) | `PRIVATE/M4ROOT/` 안의 관리 파일 (`MEDIAPRO.XML`, `STATUS.BIN` 등), **`CLIP/` 영상 파일은 절대 제외** | `delete_video_db = false` (옵션, 기본 끔) |
| `settings` | `PRIVATE/SONY/` (카메라 설정 저장 가능성) | **삭제 금지**. 백업에는 포함 |

- 경로 목록은 코드에 하드코딩하지 말고 `sonydb_profiles.json` 같은 데이터 파일로 분리해서, 나중에 카메라가 늘어나도 데이터만 고치면 되게 할 것.
- **백업**: `/var/lib/sd2drive/sonydb-backups/<device_id>/<timestamp>.tar.gz` (세 그룹 모두 포함). `sonydb_backup_to_drive = true`(기본)면 `<sonydb_backup_drive_dir 또는 drive_root/_sonydb_backup>/<카드라벨>_<uuid>/`에도 업로드. 카드마다 최근 `sonydb_backup_keep`(기본 10)개만 유지.
- **삭제**: 항상 백업 먼저 → 대상 그룹 삭제 → `sync`. 응답에 "카메라에 넣으면 DB 생성을 물어봄, '확인' 선택" 안내.
- **되돌리기**: 선택한 백업의 그룹을 카드에 덮어씀. 되돌리기 전에도 현재 상태를 자동 백업.
- 두 카메라가 카드를 같이 쓰면 DB가 꼬이기 쉬움 → 이 기능의 주 용도.

### 7.3 백업 상태 (`backup_status.py`)
"이 카드의 파일이 Drive에 다 올라가 있나?"를 계산한다. 포맷 확인 창과 카드 상세 화면에서 사용.
- **대상(scope)은 항상 `all`**: `system` 분류를 뺀 **카드의 모든 파일**(사진, 영상, 사이드카, 기타). 업로드 설정(`media_types`, `include_extensions`, `exclude_globs`, `other_files`, `video_sidecar`)과 **무관**하다.
  - 이유: 설정 기준으로 세면 `media_types=["photo"]`일 때 영상이 하나도 안 올라가 있어도 "미백업 0개"가 되어 포맷·원본 삭제가 허용되는 구멍이 생긴다.
  - 그 결과 업로드 대상이 아닌 파일(예: `other_files=skip`의 기타 파일)은 계속 "미백업"으로 남는다. 응답의 `missing_by_type`과 `missing_sample`로 이유를 보여주고, 사용자는 그 종류를 업로드하거나 `format_requires_backup`을 끌 수 있다.
- 방법: 파일마다 **후보 Drive 경로**를 만든다 = ① 현재 패턴으로 계산한 경로(모든 종류를 올린다고 가정) ∪ ② SQLite 업로드 이력에 기록된 실제 업로드 경로(`_1` rename 포함). 후보 폴더를 `rclone lsjson --hash`로 폴더 단위로 묶어 조회하고, **후보 중 하나라도 같은 크기 + 같은 md5**면 백업됨.
  - 카드 쪽 md5는 크기가 같은 후보가 있을 때만 계산하고, SQLite 캐시(원본 경로 + 크기 + mtime → md5)를 재사용한다.
- 결과: `{ scope: "all", total, backed_up, missing, missing_bytes, missing_by_type, missing_sample[≤20], checked_at, last_job, stale }`
- 결과는 카드별로 캐시하고 `stale` 여부를 표시. 포맷·원본 삭제 prepare 때는 **항상 새로 계산**.

### 7.4 원본 삭제 (`cardtools.py`)
업로드가 끝난 카드에서 **Drive 백업이 확인된 파일만** 지운다. 업로드 작업과 분리된 수동 카드 도구다.
- prepare에서 백업 상태(scope=all)를 새로 계산하고, 삭제 대상 = `backed_up` 판정을 받은 파일 목록. 이 목록(경로+크기+mtime)을 토큰에 묶어 두고, confirm 시점에 다시 확인해 달라진 파일은 건너뛴다.
- 대상 종류는 요청에서 고른다: `media_types`(기본 `["photo","video"]`). 영상을 지우면 짝인 사이드카 XML도 같이 지운다(사이드카도 백업돼 있을 때만).
- 미백업 파일은 **절대** 지우지 않는다. 미백업 파일이 남아 있어도 삭제 자체는 허용(백업된 것만 지움)하지만 prepare 응답에 개수를 보여준다.
- 삭제 뒤 `sony_db_after_delete = delete`(기본)면 소니 DB를 백업 후 삭제해서 카메라가 DB를 새로 만들게 한다(§7.2). `keep`이면 그대로 두고 "카메라에서 Recover Image DB를 실행하세요" 안내.
- rw remount → 삭제(파일만, 폴더는 남김 — `DCIM/100MSDCF` 같은 카메라 폴더 구조를 건드리지 않기 위해) → `sync` → ro 복귀.

## 8. 설정 (모두 API로 조회/수정)

저장: `/var/lib/sd2drive/settings.json`. 잘못된 값은 400. 변경은 다음 작업부터 적용.
`GET /settings`는 값과 함께 **스키마(타입, 허용값, 기본값, 한국어 라벨/설명, 그룹)** 를 반환해서 APK가 설정 화면을 자동으로 그릴 수 있게 할 것.

| 그룹 | 키 | 기본값 | 설명 |
|---|---|---|---|
| Drive | `drive_remote` | `"gdrive"` | rclone remote 이름 |
| Drive | `drive_root` | `"RPi-Uploads"` | Drive 최상위 폴더 |
| 정리 | `epc_pattern` | `"%Y/%m/{camera}"` | 폴더 패턴 (사진·영상 공통) |
| 정리 | `epc_unknown_dir` | `"_날짜없음"` | |
| 정리 | `epc_mtime_fallback` | `true` | |
| 대상 | `media_types` | `["photo","video"]` | 업로드할 종류 |
| 대상 | `video_sidecar` | `true` | XAVC S XML 같이 업로드 |
| 대상 | `avchd_mode` | `"streams_only"` | `streams_only` / `full_structure` |
| 대상 | `other_files` | `"skip"` | `skip` / `upload_unsorted` |
| 대상 | `raw_preview` | `false` | RAW(ARW/NEF/DNG/CR2/SRW)에 든 카메라 미리보기 JPEG를 꺼내 확인용으로 함께 올림 (재인코딩 없음, 원본 EXIF의 시각·카메라·회전 보존). 업로드 이력·백업 상태에는 포함하지 않음 |
| 대상 | `raw_preview_drive_dir` | `null` | Drive 최상위 기준. 그 아래 원본과 같은 연도/월/카메라 구조. `null`이면 `<drive_root>/_preview` |
| 대상 | `include_extensions` | `null` | null = 전부 |
| 대상 | `exclude_globs` | `[]` | |
| 업로드 | `conflict_policy` | `"rename"` | `rename` / `skip` / `overwrite` |
| 업로드 | `auto_start` | `true` | 카드를 꽂으면 바로 업로드 |
| 업로드 | `auto_eject` | `true` | 완료 후 언마운트 |
| 업로드 | `verify_after_upload` | `false` | 업로드 후 `rclone check --one-way` |
| 업로드 | `rclone_transfers` | `2` | |
| 업로드 | `rclone_bwlimit` | `null` | 예: `"2M"` |
| 원본 | `sony_db_after_delete` | `"delete"` | 원본 삭제(§7.4) 후 DB: `delete` / `keep` |
| 네트워크 | `offline_policy` | `"retry"` | `retry` / `fail` |
| 네트워크 | `retry_max` | `10` | |
| 네트워크 | `retry_interval_sec` | `60` | |
| 네트워크 | `auto_resume` | `true` | |
| 카드 도구 | `format_requires_backup` | `true` | 미백업 파일이 있으면 포맷 거부 |
| 카드 도구 | `delete_video_db` | `false` | 소니 DB 삭제 시 영상 관리 파일도 |
| 카드 도구 | `sonydb_backup_to_drive` | `true` | |
| 카드 도구 | `sonydb_backup_drive_dir` | `null` | Drive 최상위 기준 백업 폴더. `null`이면 `<drive_root>/_sonydb_backup` (사진 폴더와 분리하고 싶을 때, 예: `Photo/sd2drive`) |
| 카드 도구 | `sonydb_backup_keep` | `10` | |
| 기타 | `led_enabled` | `true` | |

## 9. HTTP API

- 바인딩 `0.0.0.0:8765` (포트는 `/etc/sd2drive/server.json`)
- 프리픽스 `/api/v1`
- 인증: `Authorization: Bearer <token>`. `/health`만 예외.
- 응답 JSON. 에러는 `{ "error": { "code": "...", "message": "한국어 메시지" } }`
- mDNS: avahi로 `_sd2drive._tcp` 광고 (TXT: `name`, `version`, `api=v1`)
- **엔드포인트를 바꾸면 `docs/API.md`도 반드시 갱신.** APK는 이 문서를 기준으로 개발한다.

### 9.1 상태 / 실시간
| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/health` | 살아있는지 확인 (인증 없음, `{name, version}`) |
| GET | `/status` | 상태 머신 단계, 꽂힌 카드, 진행 중인 작업과 진행률 |
| GET | `/events` | **SSE**: `state`, `device_added`, `device_removed`, `plan_ready`, `progress`(1초), `job_finished`, `backup_status`, `card_tool_progress`, `card_tool_finished`, `error`, `log` |

`progress` 예:
```json
{ "job_id": "j_20261209_153012", "files_total": 812, "files_done": 240,
  "bytes_total": 15032385536, "bytes_done": 4402341888,
  "speed_bps": 3145728, "eta_sec": 3378,
  "by_type": { "photo": {"done": 230, "total": 790}, "video": {"done": 10, "total": 22} },
  "current_file": "2026/12/SONY ILCE-7M2/C0012.MP4" }
```

### 9.2 디바이스 (카드)
| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/devices` | 꽂힌 카드 목록 (uuid, 라벨, fs, 용량, 사용량, 감지된 카메라 모델, 소니 DB 존재 여부) |
| POST | `/devices/{id}/plan` | 계획 재계산 (`overrides`로 `media_types` 등 일시 변경 가능) → 요약 |
| GET | `/devices/{id}/plan` | 마지막 계획 요약 (사진/영상/기타 개수·용량, 폴더별 개수) |
| GET | `/devices/{id}/backup-status` | 백업 상태 (캐시, `stale` 표시) |
| POST | `/devices/{id}/backup-status/refresh` | 다시 계산 (진행은 SSE `backup_status`) |
| POST | `/devices/{id}/eject` | 안전 제거 |

### 9.3 작업 (Job)
| 메서드 | 경로 | 설명 |
|---|---|---|
| POST | `/jobs` | 업로드 시작 `{ "device_id", "overrides": { "media_types": ["video"], ... } }` |
| GET | `/jobs?limit=&offset=&status=` | 이력 |
| GET | `/jobs/{id}` | 상세 |
| GET | `/jobs/{id}/files?status=failed&type=video&limit=&offset=` | 파일별 결과 |
| POST | `/jobs/{id}/cancel` | 취소 |
| POST | `/jobs/{id}/retry` | 실패 파일만 재시도 (업로드만 함. 카드에 쓰지 않으므로 prepare 불필요) |

### 9.4 소니 DB
| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/devices/{id}/sony-db` | 탐지 결과 (그룹별 파일, 크기, 수정 시각) + 이 카드의 백업 목록 |
| POST | `/devices/{id}/sony-db/backup` | 지금 백업 |
| POST | `/devices/{id}/sony-db/delete/prepare` | §9.5 |
| POST | `/devices/{id}/sony-db/delete` | §9.5, body `{ confirm_token, include_video_db? }` |
| POST | `/devices/{id}/sony-db/restore/prepare` | §9.5, body `{ backup_id }`. 다른 카드의 백업이면 응답에 `same_card: false` |
| POST | `/devices/{id}/sony-db/restore` | §9.5 |
| GET | `/sony-db/backups?device_id=` | 백업 목록 (카드가 없어도 조회 가능, 포맷 계보 포함, `device_id` 생략 시 전체) |

### 9.5 파괴적 작업: prepare → confirm
APK의 "두 번 누르기"와 짝을 이루는 API 구조. 포맷, 원본 삭제, 소니 DB 삭제/복원에 사용. **카드에 쓰는 API는 이 네 가지뿐**이다.

1. `POST .../prepare` → 서버가 안전 가드(§7.0)를 확인하고 **백업 상태를 새로 계산** (시간이 걸리면 SSE로 진행 상황 전송) → 응답:
```json
{ "confirm_token": "c_8f2a…", "expires_in": 60,
  "device": { "id": "…", "label": "SONY_A7M2", "fs": "exfat", "size": 128000000000 },
  "last_job": { "id": "…", "finished_at": "…", "status": "done" },
  "backup_status": { "total": 812, "backed_up": 810, "missing": 2, "missing_bytes": 52428800, "missing_sample": ["DCIM/100MSDCF/DSC01299.ARW"] },
  "sony_db": { "present": true, "last_backup_at": "…" },
  "allowed": false, "blocked_reason": "unbacked_files",
  "notes": ["카메라에서 한 번 더 포맷하는 것을 권장합니다."] }
```
2. `POST .../{action}` with `confirm_token` → 토큰은 **1회용, 60초 유효, 같은 디바이스·같은 작업에만** 사용 가능. 그 사이에 카드가 바뀌었거나 상태가 달라졌으면 409.

| 메서드 | 경로 |
|---|---|
| POST | `/devices/{id}/format/prepare` (body: `{ fs?, label? }`) |
| POST | `/devices/{id}/format` (body: `{ confirm_token }`) |
| POST | `/devices/{id}/delete-originals/prepare` (body: `{ media_types? }`) → 위 응답 + `delete_count`, `delete_bytes` |
| POST | `/devices/{id}/delete-originals` (body: `{ confirm_token }`) |

원본 삭제 prepare는 미백업 파일이 있어도 `allowed: true`다(백업된 것만 지우므로). 이때 `notes`에 "미백업 N개는 지우지 않고 남깁니다"를 넣는다.

### 9.6 설정
| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/settings` | 값 + 스키마 |
| PATCH | `/settings` | 일부 수정 |
| POST | `/settings/reset` | 초기화 |

### 9.7 Drive
| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/drive` | 연결 상태, 용량(`rclone about --json`), 인증 유효 여부 |
| PUT | `/drive/token` | `rclone authorize` 토큰 JSON 등록/갱신 |
| POST | `/drive/test` | `drive_root` 접근 테스트 |

### 9.8 시스템
| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/system` | 버전, 업타임, CPU 온도, 스로틀링(`vcgencmd get_throttled`), 메모리, 디스크, IP |
| GET | `/logs?lines=200&level=` | 최근 로그 |
| POST | `/system/ack-error` | 에러 확인 (LED 에러 표시 해제, `error` 상태 → 대기) |
| POST | `/system/restart-service` | |
| POST | `/system/reboot` | |
| POST | `/system/shutdown` | |

### 9.9 페어링 (QR)
- `install.sh` 마지막과 `sudo sd2drive-pair` 명령에서 **터미널에 QR 코드 출력** (`qrencode -t ansiutf8`).
- QR 내용: `sd2drive://pair?name=<호스트명>&host=<IP>&port=8765&token=<토큰>`
- `sudo sd2drive-pair --rotate`: 토큰 재발급 (기존 APK 연결 끊김).

## 10. 파일 위치

| 경로 | 용도 |
|---|---|
| `/opt/sd2drive/` | 코드 |
| `/etc/sd2drive/rclone.conf` | rclone 설정 (600) |
| `/etc/sd2drive/token` | API 토큰 (600) |
| `/etc/sd2drive/server.json` | 포트 등 |
| `/var/lib/sd2drive/settings.json` | API로 관리하는 설정 |
| `/var/lib/sd2drive/sd2drive.db` | SQLite |
| `/var/lib/sd2drive/staging/` | 심볼릭 링크 트리 |
| `/var/lib/sd2drive/sonydb-backups/` | 소니 DB 백업 |
| `/media/sd2drive/<uuid>/` | 마운트 지점 |
| 로그 | journald (`journalctl -u sd2drive`) |

## 11. systemd

```ini
[Unit]
Description=sd2drive - SD card to Google Drive bridge
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory=/opt/sd2drive
ExecStart=/usr/bin/python3 -m sd2drive
Restart=on-failure
RestartSec=5
Environment=PYTHONUNBUFFERED=1
StateDirectory=sd2drive
ConfigurationDirectory=sd2drive
NoNewPrivileges=yes

[Install]
WantedBy=multi-user.target
```

- `PrivateTmp`, `ProtectHome`, `ProtectSystem` 등 **마운트 네임스페이스를 만드는 옵션은 쓰지 않는다.** 이 옵션이 있으면 서비스가 마운트한 카드가 호스트의 `mount`/`lsblk`/`findmnt`에서 보이지 않아 실기 점검·디버깅이 헷갈리고, 서비스 재시작 시 마운트가 네임스페이스와 함께 사라진다.

## 12. LED (선택, `led_enabled`)

ACT LED (`/sys/class/leds/ACT` 또는 `led0`):
- 대기: 원래 trigger
- 업로드 중: 느리게 깜빡임
- 포맷/DB 작업 중: 두 번씩 깜빡임
- 완료: 3초 켜짐
- 에러: 빠르게 깜빡임 (APK에서 확인할 때까지)
- 종료할 때 원래 trigger로 복구.

## 13. install.sh

1. apt: `python3 python3-aiohttp python3-pyudev python3-pil exfatprogs dosfstools parted avahi-daemon qrencode git`
2. rclone 공식 설치 스크립트
3. `/opt/sd2drive` 배치 + `git submodule update --init`
4. 토큰 생성, 디렉터리 권한
5. systemd/avahi 등록, `enable --now`
6. `sd2drive-pair` 명령 설치, 마지막에 **QR 출력** + rclone 인증 방법 안내
- 멱등성 (다시 실행 = 업데이트)

## 14. 테스트 / 개발

- Pi 없이 개발 가능하게:
  - 감지기 인터페이스 분리 + 가짜 감지기
  - FAT/exFAT 이미지를 loop 디바이스로 사용 (포맷 테스트도 loop로)
  - rclone remote를 `local` 타입으로 바꿔 Drive 없이 테스트
  - 소니 카드 구조를 흉내 낸 **픽스처 디렉터리**
- 단위 테스트: 안전 가드, planner(사진/영상/충돌 rename), XML 사이드카 파서, 설정 검증, rclone 로그 파서, prepare/confirm 토큰, 상태 머신
- **실카드 조사 (구현 초반에 진행)**: a5100, a7 II에서 각각 **카메라로 포맷한 카드**에 사진(JPG+ARW), XAVC S, AVCHD를 찍은 뒤 숨김 포함 전체 트리(`find`, 크기, 수정 시각)를 덤프 → `sonydb_profiles.json`과 XML 파서를 이 결과로 확정. 덤프 결과는 `tests/fixtures/`에 (용량 큰 파일은 빈 파일로) 저장.
- 실기 체크리스트 (README에 포함): vfat/exfat, 업로드 중 카드 제거, 와이파이 끊김, 재부팅, 같은 카드 다시 꽂기(스킵), 수천 장 RAW 메모리 사용량, 포맷 후 두 카메라에서 인식, DB 삭제 후 카메라 재생성 확인, DB 되돌리기 후 카메라 재생 확인, **부팅 SD를 포맷 대상으로 요청했을 때 거부되는지**

## 15. 구현 순서

1. 뼈대, 설정(+스키마), epc submodule + `epc.py` 분석
2. **실카드 조사** (§14) → 프로필/픽스처
3. media 분류 + planner(사진→영상) + 테스트
4. uploader (`local` remote 먼저) + 진행률
5. detector + mounter (loop 디바이스)
6. jobs 상태 머신 + SQLite
7. aiohttp API + SSE + 인증 + `docs/API.md`
8. safety 가드 + 백업 상태(scope=all) + prepare/confirm
9. 소니 DB (탐지/백업/삭제/되돌리기) → 원본 삭제 → 포맷(+카드 계보)
10. systemd, avahi, install.sh, QR 페어링
11. LED, system 엔드포인트
12. 실기 체크리스트

## 16. 범위 밖

- 대시보드 APK (→ `sd2drive_app_spec.md`)
- 외부망 접근
- 소니 DB **생성/수리** (카메라의 Recover Image DB 사용)
- Drive에 올라간 뒤의 정리·편집
- 다른 클라우드 (rclone 기반이라 나중에 확장은 쉬움)
