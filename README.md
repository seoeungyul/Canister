# sd2drive — SD 카드를 꽂으면 Google Drive로

> 프로젝트 이름은 아직 정하는 중이다. 정해지기 전까지는 `sd2drive`라고 부른다.

카메라 SD 카드를 라즈베리파이의 카드 리더에 꽂으면 사진과 영상을 **`연도/월/카메라` 폴더로 정리해서 Google Drive에 올린다.**
진행 상황 확인과 조작은 같은 와이파이에 있는 Android 앱으로 한다. Pi에는 화면도 키보드도 없다.

```
 카메라 SD 카드 ──▶ USB 카드 리더 ──▶ Raspberry Pi 3B+ (sd2drive 서비스) ──rclone──▶ Google Drive
                                              ▲
                                              │ HTTP API + 실시간 이벤트(SSE), 같은 와이파이
                                              ▼
                                   Android 앱 (폰 / 책상 위 거치 화면)
```

## 이렇게 쓴다

1. 카드를 리더에 꽂는다. Pi가 감지해서 **읽기 전용**으로 마운트하고, 무엇을 어디에 올릴지 계획을 세운다.
2. 앱에서 **업로드 미리보기**로 올릴 개수, 용량, 폴더, Drive에 이미 있는 파일을 확인하고 [업로드 시작]을 누른다.
   설정에서 자동 시작을 켜 두면 이 단계를 건너뛴다.
3. 업로드하는 동안 앱 화면과 알림에 진행률, 속도, 남은 시간이 나온다. 앱을 닫아도 업로드는 Pi에서 계속된다.
4. 끝나면 카드별로 **Drive 백업 상태**(몇 개가 백업됐는지)가 표시된다.
5. 필요할 때만 카드 도구를 쓴다. **백업이 확인된 원본 삭제**, **포맷**, **소니 이미지 DB 백업/삭제/되돌리기**가 있다.
   모두 "확인 → 한 번 더 확인"의 두 단계를 거쳐야 실행된다.

## Drive에 올라가는 모습 (설정 예시)

| 무엇 | 위치 |
|---|---|
| 사진·영상 원본 (ARW, JPG, MP4, XML 사이드카 등) | `Photo/1차정리/2026/12/SONY ILCE-7M2/` |
| RAW 빠른 확인용 JPG (RAW에 들어 있는 미리보기를 추출) | `Photo/jpg/2026/12/SONY ILCE-7M2/` |
| 소니 이미지 DB 백업 | `Photo/sd2drive/` |

- 폴더 규칙은 [epc](https://github.com/seoeungyul/epc)를 따른다. 촬영 날짜는 EXIF, 파일명, 수정 시각 순서로 찾고, 날짜가 없으면 `_날짜없음`에 넣는다.
- 같은 내용(md5)의 파일이 이미 있으면 건너뛰고, 이름만 같고 내용이 다르면 `_1`을 붙인다.
- Drive에서 ARW를 열면 느리기 때문에 RAW마다 미리보기 JPG를 따로 올린다. 화질 손실 없이 추출만 하고, EXIF 날짜와 카메라 정보를 담는다.

## 안전 원칙

- 업로드는 카드에 **아무것도 쓰지 않는다** (읽기 전용 마운트).
- 카드에 쓰는 작업은 포맷, 원본 삭제, 소니 DB 삭제, 소니 DB 되돌리기 네 가지뿐이다. 어떤 설정으로도 자동 실행되지 않고, 반드시 앱에서 두 번 확인해야 한다.
- 포맷은 카드의 **모든 파일**이 Drive에 같은 md5로 있을 때만 허용된다. 백업되지 않은 파일이 있으면 앱은 확인 버튼 대신 [먼저 업로드하기]만 보여 준다.
- 원본 삭제는 Drive 백업이 확인된 파일만 지운다.
- 부팅 디스크나 USB가 아닌 장치(`mmcblk*` 등)는 어떤 경우에도 건드리지 않는다.
- 소니 DB는 삭제, 되돌리기, 포맷 전에 항상 자동으로 백업한다(Pi 로컬 + Drive).

## 구성

| 폴더 | 무엇 | 기술 |
|---|---|---|
| [`sd2drive/`](sd2drive/) | Pi 서비스. 카드 감지, 분류, 업로드, 카드 도구, HTTP API | Python 3.13, aiohttp, rclone, SQLite, systemd, mDNS |
| [`sd2drive-app/`](sd2drive-app/) | Android 대시보드 앱 | Kotlin, Jetpack Compose, Material 3 Expressive, OkHttp |
| [`sd2drive_spec.md`](sd2drive_spec.md) | Pi 쪽 명세 | |
| [`sd2drive_app_spec.md`](sd2drive_app_spec.md) | 앱 명세 | |
| [`sd2drive/docs/API.md`](sd2drive/docs/API.md) | Pi와 앱 사이의 API 계약 | |

### 앱 화면

- **홈**: 지금 상태, 업로드 진행(물결 진행바, 속도, 남은 시간, 종류별 진행), 꽂힌 카드와 백업 상태
- **업로드 미리보기**: 사진·영상·둘 다 선택, 요약과 폴더별 개수
- **이력**: 지난 업로드와 파일별 결과, 실패 재시도
- **카드 도구**: 백업 상태, 원본 삭제, 소니 DB, 포맷, 꺼내기
- **설정**: Pi 설정(서버가 주는 스키마로 화면을 그림), Drive 연결, 시스템(온도, 전원, 로그, 재시작), 앱 설정
- **대시보드 모드**: 거치해 둔 화면용 전체 화면. 꺼지지 않는 검은 화면에 큰 글씨로 진행률, 카드, Pi 온도를 보여 준다.

## 시작하기

준비물: Raspberry Pi(3B+에서 개발·검증), USB 카드 리더, Google 계정, Android 8.0 이상 기기.

1. **Pi에 설치**
   ```sh
   git clone --recursive https://github.com/seoeungyul/sd2drive
   cd sd2drive/sd2drive
   sudo ./install.sh          # 다시 실행하면 업데이트
   ```
   자세한 내용(Drive 연결, 파일 위치, 설정): [`sd2drive/README.md`](sd2drive/README.md)
2. **앱 설치**: [`sd2drive-app/README.md`](sd2drive-app/README.md)를 보고 빌드한다. 서명 키는 직접 만든다.
3. **연결**: Pi에서 `sudo sd2drive-pair`로 QR을 띄우고, 앱에서 [QR 스캔]을 누른다.
4. **Drive 연결**: 앱의 설정 → Drive에서 `rclone authorize "drive"` 결과를 붙여 넣는다.

## 알려진 한계

- 개발과 실사용은 소니 카메라(ILCE-7M2, ILCE-5100, ILCE-5000) 카드 위주로 했다. 다른 회사 카메라 폴더 구조는 덜 검증됐다.
- 소니 이미지 DB 감지 규칙은 아직 임시다.
- 본인 Google Cloud OAuth client를 Testing 상태로 두면 Drive 토큰이 7일마다 만료된다. 오래 쓰려면 Production으로 바꾼다.
- 볼륨 일련번호가 0인 exFAT 카드(일부 카메라가 이렇게 포맷함)는 카드 구조로 만든 지문을 ID로 쓴다.
- Pi 3B+는 업로드 중에 60°C 근처까지 올라 클럭이 조금 내려갈 수 있다. 방열판을 권한다.

## 라이선스

[GPL-3.0](LICENSE). 폴더 규칙에 쓰는 [epc](https://github.com/seoeungyul/epc)는 MIT 라이선스이고, 서브모듈로 들어 있다.
