# sd2drive

Raspberry Pi 3B+에 USB 카드리더로 SD 카드를 꽂으면 사진·영상을 **`연도/월/카메라` 폴더로 정리해서 Google Drive에 올리는** 헤드리스 서비스입니다.
카드 포맷, 백업이 확인된 원본 삭제, 소니 이미지 DB 백업/삭제/되돌리기도 합니다. 조작은 모두 대시보드 앱(APK)이 HTTP API로 합니다.

- 명세: `../sd2drive_spec.md` (Pi), `../sd2drive_app_spec.md` (APK)
- API 문서(APK와의 계약): [`docs/API.md`](docs/API.md)
- 폴더 규칙: [epc](https://github.com/seoeungyul/epc) (`vendor/epc` submodule)

```
SD 카드                                  Google Drive (RPi-Uploads/)
DCIM/100MSDCF/DSC00001.ARW      →       2026/12/SONY ILCE-7M2/DSC00001.ARW
PRIVATE/M4ROOT/CLIP/C0001.MP4   →       2026/12/SONY ILCE-7M2/C0001.MP4
PRIVATE/M4ROOT/CLIP/C0001M01.XML →      2026/12/SONY ILCE-7M2/C0001M01.XML
PRIVATE/AVCHD/BDMV/STREAM/00000.MTS →   2026/10/_카메라없음/00000.MTS
```

## 안전 원칙

- 카드는 기본 **읽기 전용**으로 마운트합니다. 업로드는 카드에 아무것도 쓰지 않습니다.
- 카드에 쓰는 작업은 **포맷 / 원본 삭제 / 소니 DB 삭제 / 소니 DB 되돌리기** 네 가지뿐이고, 모두 API에서 `prepare → confirm` 두 단계로만 실행됩니다. 어떤 설정값으로도 자동 실행되지 않습니다.
- 파괴적 작업 전에 안전 가드를 통과해야 합니다. USB 이동식 장치여야 하고, 부팅/루트 디스크는 거부하며(`mmcblk*`는 무조건 거부), sd2drive가 마운트한 카드여야 합니다.
- 포맷은 기본적으로 카드의 **모든 파일**(업로드 설정과 무관)이 Drive에 같은 md5로 있을 때만 허용됩니다.
- 원본 삭제는 Drive 백업이 확인된 파일만 지웁니다.
- 소니 DB는 삭제·되돌리기·포맷 전에 항상 자동 백업합니다(`/var/lib/sd2drive/sonydb-backups/`, Drive의 `_sonydb_backup/`).

## 설치 (Pi)

Raspberry Pi OS 32-bit(Bookworm/Trixie), armhf 기준입니다.

```sh
git clone --recursive https://github.com/seoeungyul/Canister
cd Canister/sd2drive
sudo ./install.sh          # 다시 실행하면 업데이트
```

`install.sh`가 하는 일은 다음과 같습니다.
- apt 패키지 설치(`python3-aiohttp python3-pyudev python3-pil exfatprogs dosfstools avahi-daemon qrencode` 등)
- rclone 공식 설치
- `/opt/sd2drive`에 코드 배치
- 토큰 생성, systemd/avahi 등록
- 끝에 **페어링 QR** 출력

pip은 쓰지 않습니다(PEP 668, armhf 소스 빌드 문제). FastAPI/pydantic도 쓰지 않습니다.

### Google Drive 연결

**본인 Google Cloud OAuth client ID를 쓰기를 권장합니다.** rclone 공용 client ID는 rate limit이 빡빡해서 대량 업로드가 느려집니다.
([rclone 문서: Making your own client_id](https://rclone.org/drive/#making-your-own-client-id))

둘 중 하나로 연결합니다.

1. **앱으로**: 브라우저가 있는 PC에서
   ```sh
   rclone authorize "drive"                                   # 공용 client ID
   rclone authorize "drive" "<client_id>" "<client_secret>"   # 본인 client ID (권장)
   ```
   출력된 JSON을 앱의 **설정 → Drive → 토큰 등록**에 붙여넣습니다(본인 client ID를 썼다면 client id/secret도 입력). 앱은 `PUT /api/v1/drive/token`을 호출합니다.
2. **SSH로**:
   ```sh
   sudo rclone config --config /etc/sd2drive/rclone.conf   # remote 이름: gdrive, 종류: drive
   ```

### 페어링

```sh
sudo sd2drive-pair            # QR 다시 보기
sudo sd2drive-pair --rotate   # 토큰 재발급 (기존 앱 연결 끊김, 서비스 재시작 불필요)
```
QR 내용: `sd2drive://pair?name=<호스트>&host=<IP>&port=8765&token=<토큰>`

### 파일 위치

| 경로 | 용도 |
|---|---|
| `/opt/sd2drive/` | 코드 |
| `/etc/sd2drive/rclone.conf` · `token` · `server.json` | rclone 설정(600) · API 토큰(600) · 포트 |
| `/var/lib/sd2drive/settings.json` | 앱에서 바꾸는 설정 |
| `/var/lib/sd2drive/sd2drive.db` | SQLite (작업·파일·캐시·이력) |
| `/var/lib/sd2drive/staging/` | 업로드용 심볼릭 링크 트리 (끝나면 삭제) |
| `/var/lib/sd2drive/sonydb-backups/` | 소니 DB 백업 |
| `/media/sd2drive/<uuid>/` | 마운트 지점 |
| 로그 | `journalctl -u sd2drive -f` |

## 개발 (Pi 없이)

가짜 카드 모드에서는 폴더 하나를 카드리더로 보고, 그 하위 폴더 하나를 꽂힌 카드 하나로 취급합니다.

```sh
pip install aiohttp pillow                        # 개발 PC 에서만
git submodule update --init

export SD2DRIVE_ETC=./dev/etc SD2DRIVE_VAR=./dev/var
mkdir -p dev/etc && printf '[gdrive]\ntype = alias\nremote = %s/dev/drive\n' "$PWD" > dev/etc/rclone.conf
python -m sd2drive --fake-cards ./dev/cards --port 8765 -v
# 다른 터미널: 카드 꽂기 = 폴더 만들기
mkdir -p dev/cards/A7M2/DCIM/100MSDCF && cp 사진.ARW dev/cards/A7M2/DCIM/100MSDCF/
TOKEN=$(cat dev/etc/token)
curl -H "Authorization: Bearer $TOKEN" localhost:8765/api/v1/status
```
- Drive 대신 rclone `alias`/`local` remote를 씁니다.
- 카드 메타데이터는 `dev/cards/<이름>.card.json`(`{"uuid","label","fs","size"}`)로 바꿀 수 있습니다.
- 가짜 모드의 포맷은 그 폴더를 비우고 uuid를 바꿉니다.
- 실제 장치 테스트는 FAT/exFAT 이미지를 loop 디바이스로 붙여서 합니다. loop 디바이스는 `ID_BUS=usb`가 아니므로 안전 가드에서 `not_usb`로 거부되는 것이 정상입니다. 포맷 경로는 USB 카드리더 실기로 확인하세요.

### 테스트

```sh
cd tests
python -m unittest -v                     # 단위 + E2E
SD2DRIVE_RCLONE=/path/to/rclone python -m unittest test_e2e   # rclone 위치 지정
```
- 단위 테스트: 안전 가드, planner(사진/영상/충돌), XML 사이드카, 설정 검증, rclone 로그 파서, prepare/confirm 토큰, 소니 DB
- E2E(실제 rclone, local remote): 자동 업로드 → 재삽입 시 건너뜀 → 이름 충돌 `_1` → 포맷 거부(미백업) → 원본 삭제 → DB 되돌리기 → 포맷 + 계보, 업로드 중 카드 제거, 취소 후 재시도, 중단 작업 이어하기

## 실카드 조사 (구현 초반에 꼭 할 것 — 명세 §14)

`sd2drive/sonydb_profiles.json`의 경로와 `video_meta.py`의 XML 필드는 **a5100 / a7 II 기준 예상치**입니다(`"status": "provisional"`).
각 카메라에서 **카메라로 포맷한 카드**에 JPG+RAW, XAVC S, AVCHD를 찍은 뒤 덤프하세요.

```sh
cd /media/sd2drive/<uuid>
find . -printf '%P\t%s\t%TY-%Tm-%Td %TH:%TM:%TS\n' | sort > ~/a7m2-tree.tsv
cat PRIVATE/M4ROOT/CLIP/*M01.XML | head -n 40 > ~/a7m2-xml.txt
```
덤프 결과는 다음에 씁니다.
- `tests/fixtures/<카메라>/`에 같은 구조로 넣습니다(큰 파일은 빈 파일, XML은 실물).
- `sonydb_profiles.json`의 `system_paths`, `media_exceptions`, `sony_db.groups`를 확정하고 `"status": "confirmed"`로 바꿉니다.
- XML의 `CreationDate`, `Device@manufacturer/modelName` 위치가 다르면 `video_meta.py`를 고칩니다.

## 실기 체크리스트

- [ ] vfat 카드 / exfat 카드 업로드
- [ ] 업로드 중 카드 제거 → `device_removed`, staging 정리
- [ ] 업로드 중 와이파이 끊김 → 재시도 후 이어서 완료
- [ ] 업로드 중 재부팅 → 같은 카드 다시 꽂으면 이어서 업로드(`auto_resume`)
- [ ] 같은 카드 다시 꽂기 → 전부 "이미 있음"으로 건너뜀
- [ ] RAW 수천 장 카드에서 메모리 사용량(`GET /system`) 확인
- [ ] 포맷 후 a5100 / a7 II 두 카메라에서 인식 (카메라에서 한 번 더 포맷 권장)
- [ ] 소니 DB 삭제 후 카메라가 "Image database file not found. Create?"를 묻고 재생성
- [ ] DB 되돌리기 후 카메라에서 재생 확인
- [ ] 원본 삭제 후 카메라 재생 확인
- [ ] **부팅 SD(`mmcblk0`)나 USB 부팅 디스크를 포맷 대상으로 요청 → 403 `unsafe_target`**
- [ ] 전원 부족(`throttled.under_voltage_now`) 경고 표시
- [ ] 서비스 재시작 후에도 `mount`/`findmnt`에서 카드 마운트가 보임
