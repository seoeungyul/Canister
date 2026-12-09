# sd2drive 대시보드 앱 (Android)

라즈베리파이의 sd2drive(SD → Google Drive 업로드 브릿지)를 같은 와이파이에서 보고, 설정하고, 조작하는 앱.
명세: [`../sd2drive_app_spec.md`](../sd2drive_app_spec.md), API 계약: [`../sd2drive/docs/API.md`](../sd2drive/docs/API.md).

## 빌드

요구: JDK 17+ (Android Studio 내장 JBR 가능), Android SDK (compileSdk 37).

```sh
./gradlew :app:testDebugUnitTest      # 단위 테스트 (DTO 파싱, 오류 코드, SSE, 사설망 검사, QR 파싱, 설정 입력 검증)
./gradlew :app:assembleDebug          # 디버그 (applicationId 뒤에 .debug, 데모 모드 있음)
./gradlew :app:assembleRelease        # 서명된 release APK → app/build/outputs/apk/release/app-release.apk
```

### release 서명 키

`keystore.properties`(저장소에 넣지 않음)가 있으면 release 빌드에 서명한다.

```properties
storeFile=/절대/경로/sd2drive-release.jks
storePassword=...
keyAlias=sd2drive
keyPassword=...
```

새 키 만들기:

```sh
keytool -genkeypair -keystore sd2drive-release.jks -storetype PKCS12 -alias sd2drive \
  -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=sd2drive"
```

**키를 잃어버리면 같은 앱으로 업데이트 설치를 할 수 없다** (지우고 새로 설치해야 함). 키 파일과 비밀번호를 따로 백업해 둘 것.
`keystore.properties`가 없으면 release APK는 서명되지 않은 채로 만들어진다.

### 설치

```sh
adb install -r app/build/outputs/apk/release/app-release.apk
```
또는 APK 파일을 폰으로 옮겨 "출처를 알 수 없는 앱" 허용 후 설치.

## 처음 연결

1. Pi에서 `sudo sd2drive-pair` → QR 출력
2. 앱 → [QR 스캔] (Google 코드 스캐너, 카메라 권한 불필요). 다른 QR 앱으로 찍어도 `sd2drive://pair?...` 링크로 열린다.
3. 또는 "같은 네트워크에서 찾은 Pi"(mDNS `_sd2drive._tcp`)에서 선택 후 토큰 입력, 또는 IP·포트·토큰 직접 입력.

토큰은 Android Keystore(AES-256-GCM) 키로 암호화해서 DataStore에 저장한다. 401이 오면 다시 페어링 화면으로 간다.

## 구조

```
app/src/main/java/dev/seo1/canister/
├─ data/
│  ├─ api/          PiBackend(인터페이스), HttpBackend(OkHttp + kotlinx.serialization + okhttp-sse), DTO, 사설망 검사
│  ├─ demo/         DemoBackend: Pi 없이 시나리오 재생 (디버그 빌드에서만 노출)
│  ├─ discovery/    NsdManager 검색
│  ├─ store/        DataStore + Keystore 토큰 암호화
│  └─ repo/         PiRepository: SSE(지수 백오프 1s→30s, 실패 반복 시 5초 폴링) + /status 동기화 → StateFlow
├─ ui/
│  ├─ theme/        MaterialExpressiveTheme, Dynamic color(12+) / 고정 팔레트, MotionScheme.expressive()
│  ├─ components/   두 번 확인 다이얼로그(ConfirmActionDialog), 연결형 버튼 그룹, 포맷 함수 등
│  ├─ pairing/ home/ preview/ history/ cardtools/ settings/
├─ service/         UploadService: 업로드 중에만 도는 dataSync 포그라운드 서비스 + 진행/결과 알림
└─ Sd2DriveApp.kt   손으로 만든 의존성 묶음(AppContainer), 앱 전면/후면 감지
```

## 명세와 다르게 한 것

- **DI는 Hilt 대신 손으로 만든 `AppContainer`**, **네트워크는 Retrofit 없이 OkHttp + kotlinx.serialization 직접**.
  AGP 9(내장 Kotlin) 환경에서 Hilt/KSP 플러그인 호환 위험을 피하고, 화면 수가 적어 프레임워크 이득이 작아서다.
  API 호출은 `PiBackend` 인터페이스 하나로 모여 있어 나중에 Retrofit으로 바꾸기 쉽다.
- **평문 HTTP 제한 방식**: `network_security_config`는 IP 대역을 적을 수 없어서, 플랫폼 단계에서는 평문을 허용하고
  앱의 모든 요청이 지나가는 `PrivateNetworkInterceptor`가 사설 IPv4(10/8, 172.16/12, 192.168/16, 100.64/10)·링크 로컬·
  IPv6 ULA·`*.local`·localhost 이외로 가는 평문 요청을 거부한다. 앱은 Pi 말고는 HTTP 요청을 하지 않는다.
  페어링 때도 같은 검사를 한다.
- Material 3 Expressive의 실험 API opt-in은 `app/build.gradle.kts`의 `kotlin { compilerOptions { optIn } }` 한 곳에 모았다.

## 대시보드 모드

카드 리더 옆에 폰·태블릿을 세워 두고 볼 수 있는 전체 화면이다. 홈 화면 오른쪽 위 아이콘이나 설정 → 앱 → 대시보드에서 연다.
- 화면 꺼짐 방지, 시스템 바 숨김, 항상 검은 배경 (OLED 잔상을 줄이려고 1분마다 내용을 몇 dp씩 옮김)
- 큰 진행률·속도·남은 시간·종류별 진행, 카드별 백업 상태, Drive 문제, Pi 온도·메모리·부하·전원 부족 (시스템 정보는 30초마다 갱신)
- 가로로 두면 2단 배치. 읽기 전용이라 조작 버튼은 없고, 화면을 누르면 닫기 버튼이 나온다 (뒤로 가기로도 닫힘)
- "앱을 열면 대시보드로 시작" 옵션 있음

## 데모 모드

디버그 빌드의 페어링 화면(또는 설정 → 앱)에서 [데모 모드]. 카드 감지 → 업로드 미리보기(미백업 경고) → 업로드 진행/완료 알림,
카드 도구(원본 삭제·포맷 차단·소니 DB 되돌리기), 설정(모르는 타입 포함), 전원 부족 경고를 Pi 없이 볼 수 있다.
