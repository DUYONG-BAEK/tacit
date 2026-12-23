# 품질검사 지원 APP — 모바일 모듈

> **대외비 — 외부 공개 금지**
> 제조암묵지기반 AI모델개발사업 (RS-2026-25590666) · ㈜스네일 · 2026-12-21 기준

HMD(RealWear Navigator 520) 영상을 받아 AI 판정 서버로 보내고, 서버가 돌려주는 프레임 판정·제품 판정을
HMD(BLE)와 폰 화면에 표시하며, 작업자 피드백을 서버로 보내는 안드로이드 앱이다. 판정·기록은 서버가 한다.
Kotlin · Jetpack Compose. 폰에는 검사 기록을 남기지 않는다(2026-12-04 Room 삭제 — 기록은 서버). 설계·작업 기록은 `doc/`(설계서 1~3장, 작업일지 마지막 항목).

## 동작 요약 (AI 서버 2026-11-06 규격 — 제품 단위 판정은 서버)

```
HMD ─MJPEG─▶ HmdVideoSource ─▶ AiDirectLink ─WebSocket(JPEG)─▶ 엣지 서버 프록시(:8000/ws) ─▶ detect
                                     ◀─ 메시지: searching · inspect(프레임 판정·결함 상자·면) · product_end(면 검사 판정)
AiFlow ─┬─ 진행 안내 → BLE HINT · 결함 프레임 → BLE LIVE → HMD 판정 글자·결함 원 (0.5초 유지)
        ├─ product_end → BLE RESULT(HMD 직전 결과 칸, 다음 결과까지) · M-07 결과 카드(수동: 맞음·틀림·확인필요 → PUT /products/{id}/feedback) · 불합격 진동
        ├─ M-05: 서버 이력(GET /products · GET /summary 요약) · 프레임 사진 · 피드백 수정
        └─ M-08: 통계(GET /stats — 면별 · 결함 종류 · 추이 · 작업자 확인, 조건은 M-05와 같이)
```

| 규칙 | 값 (위치) |
|---|---|
| 판정 임곗값 | PD·QI 임곗값은 서버가 정한다. 앱은 서버 판정(`decision`)을 그대로 쓰고 `threshold` 를 하드코딩하지 않는다 |
| 면 검사 · 판정 | 같은 면 연속 8장 = 검사 1건, 그중 결함 프레임이 2장 이상이면 불합격 — **서버**가 정한다 (`server/detect/stream.py`, 2026-12-03. 전에는 5장 중 1장) |
| 불합격 사진 | 그 검사의 결함 프레임 전부(서버 `defect_seqs`, 최대 8장)를 가로로 — M-07 최근 검사 카드 · M-05 이력 목록 (`ui/screen/DefectStrip.kt`, 2026-12-03). 화면에 보이는 사진만 받고 작게 풀어 캐시(24MB). 누르면 원본 전체 화면 |
| 결함 표시 유지 | 0.5초 (`Profile.markHoldMs`) |
| 모드 | 수동(폰에서 피드백) / 자동(피드백 건너뜀) — M-01, 연결 때 서버로 (`DevSettings.feedbackMode`) |
| 영상 | HMD 프레임(4:3 1440×1080)을 JPEG 그대로 받는 대로 송출 — 앞 장이 나가는 중이면 버림, HMD 송출 초당 10장이 상한 (`AiDirectLink`) |
| 서버 주소 | 엣지 서버 프록시 주소 하나(포트 8000, `AiServer.PORT`). 영상 `/ws`, 이력·통계 등 HTTP 도 같은 주소 — 프록시가 경로로 나눈다 (`server/proxy/nginx.conf`) |
| HMD 쪽지 규격 | 2 (`hmd/HmdProtocol.kt` = HMD `protocol/Wire.kt` PROTOCOL). 연결마다 HELLO 로 비교, 다르면 알림 창 · 견본 시험 `ProtocolSamplesTest` |
| 재연결 | 1 → 2 → 4 → 5초, 시도 마감 10초 (`ai/Reconnect.kt`) |
| 폰 상태 (2026-12-23) | `/ws` 글자 메시지 `{"type":"status"}` — HMD HELLO(고유 값·배터리·카메라·규격)·연결·HMD 화면·설정·알림. 바뀌면 0.5초 안, 아니면 5초마다, 연결 직후 (`ai/PhoneStatus.kt` · `AiDirectLink`). 서버가 웹 화면에 넘기고 HMD 고유 값을 검사 기록(`products.hmd_id`)에 남긴다 — `server/API.md` §5.3 |
| 새 연결 우선 (2026-12-23) | 다른 폰이 서버에 붙으면 서버가 이 폰을 close 4409 로 닫는다 → 다시 연결하지 않고 알림 창 + 검사 마감(`AiServer.REPLACED`) |
| 피드백 동기화 (2026-12-23) | 웹·이력 등 다른 곳에서 피드백이 바뀌면 서버가 `{"state":"feedback"}` 을 보낸다 → M-07 최근 검사 카드에 반영(`InspectionService.applyFeedback`) |
| 판정 | 서버 `product_end.decision` 그대로 (PASS 합격 · FAIL 불합격, 원판정 `ai_decision` 따로) |

## 구조

```
app/src/main/java/kr/co/snail/tacitq/mobile/
├── ai/                          AI 서버 연동
│   ├── AiMessages.kt            규격 메시지 해석 (searching · inspect · product_end · 제품·프레임·저장소 응답)
│   ├── AiFlow.kt                LIVE · 안내 · 검사 결과 넘기기 (순수)
│   ├── Feedback.kt              피드백 값(맞음·틀림·확인필요·미입력·없음) · 모드
│   ├── Reconnect.kt             재연결 정책 (순수)
│   ├── AiLink.kt                AI 서버 연결 모양 (구현: AiDirectLink)
│   ├── AiDirectLink.kt          서버 /ws 에 JPEG 그대로 (WebSocket · ping 5초)
│   ├── AiServer.kt              포트 · /ws 주소 · 주소 실수 문구 (순수)
│   ├── LinkLog.kt               통신 로그 5초 요약
│   ├── LatencyMeter.kt          구간 지연 (순수)
│   ├── AiResultsApi.kt          GET /results/{id} · 오버레이 · 피드백 · 이력 · 요약 · 통계 · 프레임 사진 · 저장소
│   ├── PhoneStatus.kt           폰 상태 메시지 (웹 화면용 — HMD 정보·연결·HMD 화면·설정, 2026-12-23)
│   └── DefectCrop.kt · DefectLoader.kt   결함 확대 영역 · 이미지 불러오기
├── core/                        상태기계 (안드로이드 모름) — Event · Effect · Sampler · Screens · State · StateMachine
├── hmd/
│   ├── GattBleLink.kt           BLE 클라이언트 (SHOW·PING·HINT·LIVE·RESULT 쓰기, ACK 받기, HELLO 읽기 — 30초마다), 가장 가까운 HMD 연결
│   ├── HmdHello.kt              HELLO 해석 (쪽지 규격 · 앱 버전 · 영상 주소 · 카메라 상태 · 배터리 · 충전 · HMD 이름·고유 값)
│   ├── HmdProtocol.kt           쪽지 규격 번호 비교
│   ├── HmdRenderer.kt           SHOW 순번 · ACK 200ms
│   ├── ShowWire.kt              SHOW · PING · HINT · LIVE · RESULT · ACK 쪽지 (규격표: 설계서 3장)
│   └── HudMirror.kt             M-07 HMD 화면 따라 그리기 (HMD Screens·LiveHold 와 같은 규칙)
├── relay/                       HMD 영상 수신(HmdVideoSource·MjpegReader) · 연결 설정(DevSettings) · 옛 모의 엣지(StreamRelay — 앱에서는 안 씀)
├── service/                     InspectionService(포그라운드 서비스, 부품 연결) · InspectionEngine(이벤트 한 줄 세우기)
├── log/CommLog.kt               통신 로그 (모바일 ↔ AI 서버 / 모바일 ↔ HMD) — 메모리 + 날짜별 파일
├── ui/
│   ├── AppShell.kt              상단 바("로그" 버튼) · 본문 · 하단 탭(검사 · 영상 · 이력 · 통계)
│   └── screen/                  M-01 검사 준비 · M-07 영상 · M-05 이력 · M-08 통계 · HistoryScope(두 탭 조건) · ProductViews · DefectViewer · CommLogView · M-02~M-06(탭에서 숨김)
├── model/ · data/               코드 정의 · 화면 예시 데이터
└── vm/AppViewModel.kt
```

## 화면

| 화면 | 내용 |
|---|---|
| M-01 검사 | 스테이션 · 시작 전 확인(입력값 · 폰 블루투스 · AI 서버 응답 — 하나라도 안 되면 시작 막힘) · 검사 중 상태(HMD 연결·영상·카메라·배터리 · 쪽지 규격 · 앱 버전(폰 · HMD), AI 서버) · AI 서버 주소 · 모드(수동/자동) · HMD 결함 원 · 검사 시작/마감 |
| M-07 영상 | HMD 영상 + HMD 와 같은 글자·결함 원·직전 검사 결과 · 최근 검사 카드 5건(수동: 맞음·틀림·확인필요) · 최근 결함 프레임 확대 · 연결 상태(앱 버전 포함) · HMD 표시 점검. 검사 전에도 항목은 다 보이고 값은 "검사 시작 후 표시" |
| M-05 이력 | 서버 제품 기록(최신 순, 더 보기) · 조건: 기간(오늘·어제·7일·30일·전체·날짜 지정 — 직접 입력) · 하루짜리 기간은 2시간 단위 시각 · 스테이션(이 스테이션·전체) · 면(상면·하면비닐·엣지) · 결함 종류(펼침 목록, 이름은 서버 `GET /classes`) · 미입력·확인필요·불합격 · 판정 없는 검사(끊김·진행 중) 포함 · 제품 ID로 바로 열기 · 제품 ID 복사 · 목록 제목 줄 "다시 조회"(지금 조건 그대로) · 위에 요약(건수 · 불합격률 · 확인 상태별, `GET /summary`) · 상세: 프레임 사진 넘겨 보기 · 결함 확대 · 피드백 바꾸기 · 변경 기록 |
| M-08 통계 | 2026-12-08. 면 검사 1건 기준(`GET /stats`) · 조건은 M-05와 같이(기간 · 시각 · 스테이션 · 면) · 요약 칸(검사 · 불합격률 · 판정 없음) · 면별 건수·불합격률 · 결함 종류 많은 순(누르면 그 종류로 M-05) · 추이(하루 2시간 · 7일·30일 하루 · 전체 한 달, 막대를 누르면 값 · 표로 보기) · 작업자 확인(틀림 비율 · 미입력 · 확인필요) · 스테이션별 |
| (숨김) M-03·M-04 수거 · M-06 관리 | 샘플 데이터 화면 — 2026-11-11 탭에서 숨김(코드는 남김, `AppShell.TABS`) |
| 로그(상단 바) | 통신 로그 — 연결 과정 · 5초 요약(HMD 영상 받음 · **HMD 순번 빠짐**(HMD → 폰 유실, 2026-12-03) · 서버로 보냄 … · HMD 영상이 없으면 1분마다 한 줄) · HMD 카메라 상태. 창에는 탭마다 1000줄, 파일 `files/logs/comm-yyyyMMdd.log`(최근 7일 · 앱이 다시 뜨면 직전 줄을 되살림 · 비정상 종료 스택) — 복사 · 공유 (파일) · 화면 지우기. 화면 위·복사 맨 위에 앱 빌드 시각 |

## 빌드 · 시험

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
adb logcat -s TacitQ.AiDirect:V TacitQ.BLE:V TacitQ.HmdVideo:V TacitQ.Service:V
```

- 최신 코드 받기·사본 폴더 덮어쓰기는 저장소 맨 위 `README.txt`의 [Git] 참고.
- 릴리즈 빌드 전에 `keystore.properties.sample` → `keystore.properties` 복사 후 키스토어를 만들고,
  실기기에서 릴리즈 빌드를 1회 구동해 R8 난독화 문제를 확인한다.

## 아직 하지 않은 것

| 항목 | 내용 |
|---|---|
| 해상도별 검출률 비교 | 계획서 5단계 — 같은 4K 프레임을 1080p 로 줄여 서버에 보내 비교 |
| 지연 실측 | 계획서 6단계 — HMD → 폰 → 서버 → 폰 → HMD 구간별(0.3초 기준으로 결함 원 유지 여부 결정) |
| 사람 판정 절차 | 서버 규격에서 없어짐 — 제스처·라인 정지·HMD 화면 H-04~H-08 은 2026-12-02 삭제, 트레이·확인 타이머·H-02/H-03 코드는 호출만 끊어 둠 |
| 인증 | 로그인 세션 · 역할 기반 접근 제어 |
