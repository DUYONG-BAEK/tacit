TacitQ 품질검사 지원 시스템 소스 (2026-12-21 기준)
(주)스네일, 대외비

[구성]
HMD(RealWear Navigator 520) 카메라 영상을 모바일(Android)이 받아 AI 판정 서버로 보내고,
서버가 프레임마다 돌려주는 판정을 HMD 화면(BLE)과 폰 화면에 실시간으로 표시합니다.
제품 단위 판정·기록·사진 저장은 AI 서버가 하고, 폰은 결과를 보여 주고 작업자 피드백을 서버로 보냅니다.
 - HMD에서 모바일: MJPEG 4:3 1440x1080 품질 80 초당 10장 (HTTP, 폰 핫스팟. 2026-12-03 전 초당 8장(2026-12-02~), 960x720 초당 10장(2026-11-16~), 1440x1080 초당 10장(2026-11-10~), 1920x1440 품질 90 초당 12장). 화각은 HMD 기본 카메라 앱과 같게(줌 최소)
 - 모바일에서 AI 서버: HMD JPEG 를 그대로 WebSocket 으로 → 엣지 서버 프록시, 개발 서버 192.168.1.11:8000/ws
   AI 서버 주소는 프록시 주소 하나(포트 8000) — 영상·이력·통계 모두 이 주소. 스테이션 ST-02
   HMD 프레임을 받는 대로 보냄(앞 장이 나가는 중이면 버림)
   서버 규격: server/API.md (searching / inspect / product_end, 피드백·이력·요약·통계 API)
   폰 상태(2026-12-23): 폰이 /ws 로 HMD 정보(HELLO)·연결·HMD 화면·설정을 글자 메시지로 함께 보낸다(5초마다·바뀔 때).
   서버는 웹 화면에 넘기고 HMD 고유 값(hmd_id)을 검사 기록에 남긴다. 폰·HMD 는 한 쌍만 쓰므로 새 연결 우선 —
   다른 폰이 붙으면 앞 폰은 close 4409 로 닫히고 검사를 마감한다. 피드백은 어디서 바꾸든 폰·웹에 바로 반영
 - 웹(2026-12-23 계획, web/PLAN.md): 앱과 동시에 쓰는 보기 화면 — 실시간(영상·판정·HMD 상태) · 이력 · 통계.
   AI 서버의 /watch(실시간)와 조회 API 를 쓴다. 엣지 서버에 따로 띄우는 compose(:80)
 - 모바일에서 HMD: BLE 쪽지 규격 2 (화면 지시 SHOW, 살아 있음 PING, 진행 안내 HINT, 실시간 결함 LIVE, 직전 검사 결과 RESULT,
   HMD → 폰: 수신 확인 ACK, HELLO(쪽지 규격 번호·HMD 앱 버전·영상 주소·카메라 상태·배터리·HMD 이름·고유 값 — 폰이 30초마다 다시 읽음))
   규격 번호가 다르면(한쪽 앱만 업데이트) 폰이 알림 창으로 알린다. 규격표: 설계서 3장 "BLE 쪽지 규격"
   M-07 "HMD 표시 점검" 버튼: 안내 글자·결함 원·직전 결과 칸·예외 띠가 HMD 에 보이는지 확인 (검사 중, 제품을 내려놓고 — 직전 결과 칸 점검 때 HMD 부저·합격음도 난다)
 - HMD 알림음(2026-12-03, 5가지): 불합격 부저 · 합격 짧은 "띵"(검사 1건마다) ·
   검사 중 "삐빅"(2026-12-04 — 서버 판정이 오는 동안 이어짐, 조용하면 제품이 안 잡힘) ·
   시작·복구 올라가는 음 · 멈춤(교대 마감 · 폰 끊김) 내려가는 음. 경보 볼륨으로 난다 — HMD 버튼 2개로 볼륨 조절(2026-12-14). 설계서 3장 "HMD 알림음"
 - 판정 모델(서버, 2026-12-14~): LD(검수장면 판정) → PD(제품 탐지) → QI(불량 탐지).
   LD 가 검수 장면이 아니라고 보면 검사하지 않고(searching), PD 가 제품을 찾은 프레임만 QI 로 결함을 찾는다.
   결함이 하나라도 있으면 그 프레임은 결함 프레임(NG)
 - 판정(서버): 한 건 = 면 검사 1건 — PD가 잡은 면(가장 큰 상자의 라벨)이 연속 8장이면 판정해 결과(product_end)를 보냄.
   그 8장 중 결함 프레임이 2장 이상이면 불합격. 제품을 계속 비추면 다음 검사를 바로 시작(결과가 약 0.8초마다).
   8장 전에 다른 면이 잡히거나 제품이 안 보이면 그 검사는 미완료(기록만).
   2026-12-03 전에는 연속 5장 중 1장, 2026-11-23 전에는 제품 단위(5장 중 2장 · 내리고 1초 뒤 끝)
 - 불합격 사진(2026-12-03): 그 검사의 결함 프레임을 전부(최대 8장) 가로로 보임 — M-07 최근 검사 카드 · M-05 이력 목록.
   사진마다 결함 상자·이름이 그려져 있어 서로 다른 곳의 결함이 다 보인다. HMD 는 결과 한 줄만
 - 모드(M-01): 수동 = 제품마다 폰에서 맞음·틀림·확인필요, 자동 = 피드백 건너뜀. 이력(M-05)에서 언제든 바꿀 수 있음
 - LD·PD·QI 임곗값은 AI 서버가 정합니다 (server/detect/detect.py LD_CONF 0.5, PD_CONF·QI_CONF 0.25 —
   PD·QI 는 2026-12-03 0.25 → 0.3, 2026-12-14 0.3 → 0.4, 2026-12-15 0.4 → 0.25: 검증한 값이 없어 Ultralytics 기본값을 쓴다)
   앱은 서버 판정을 그대로 씁니다
   (바꾸려면 서버 관리자에게 요청)

[폴더]
01_문서
 - 설계서.html: 1~4장이 지금 시스템(1 개요 · 2 구성 · 3 AI 서버 연동 · 4 H.265 보류),
   부록 A~G는 2026-10 E1(모의 엣지) 기록 (2026-11-09 재편 — 옛 9장 = 3장, 옛 8장 = 4장)
 - 작업일지.html: 단계별 작업과 시험 결과 (마지막 항목: 2026-12-21 서버 LD 추가 · 모델 교체 · 임곗값 · 판정 NG·OK 두 가지로)
 - 통신구성도.html · 통신구성도_요약.html · 통신구성도_예정.html: HMD · 모바일 · AI 서버 통신 구성도 (지금 · 요약 · 예정)
 - TacitQ_*.pptx: 10월 현황 자료 (11-03 규격 변경 전 내용)
 - 2611_TacitQ_*.pptx: 위 세 자료의 2026-11-11 기준 갱신판 (만드는 스크립트: 02_소스/TacitQualityMobile/doc/ppt/2611_*_만들기.py)
 - 2611_월례회의_스네일_품질검사지원앱.pptx: 11월 월례회의 스네일 발표 5장 (2026-11-12)
 - 2612_월례회의_스네일_품질검사지원앱.pptx: 12월 월례회의(2026-12-17) 스네일 발표 5장, 2026-12-08 코드 기준
   (만드는 스크립트: 02_소스/TacitQualityMobile/doc/ppt/2612_월례회의_만들기.py, 화면 재현: img_src/2612_화면재현.html)
   두 html 은 02_소스/TacitQualityMobile/doc 의 build.py 로 만든 사본입니다 (sections/*.html 을 고친 뒤 build)

web (웹 화면 — 2026-12-23 지금은 계획서 web/PLAN.md 만. React + Vite + TypeScript, 따로 띄우는 docker compose, nginx :80)

server (엣지 서버 — docker compose 로 컨테이너 4개. 구성·배포는 DEPLOY.md(업데이트 §5.1), 앱 연동 규격은 API.md)
 - proxy/: 리버스 프록시 설정(nginx) — 앱이 들어오는 유일한 입구 :8000, 경로별로 detect·dashboard 에 넘김
 - detect/: 판정 서버 (LD·PD·QI, /ws, /predict, 면 검사 판정, 사진 저장, GPU, 지금 폰·웹 화면 /watch — live.py)
 - dashboard/: 조회 서버 (피드백·이력·요약·통계·사진·디스크 API)
 - common/: detect·dashboard 공용 코드 (DB, 로그, 이미지, 모델 파일명)
 - anomaly/, agent/: 이상탐지 · LLM 에이전트 (추가 예정, 지금은 빈 폴더)
 - tools/: 모델 교체 전 확인(check_models.py) · AI팀 검증 코드와 서버 측정 기록(ai_validate.md)
 - models/: LD·PD·QI 모델(.pt)과 학습 기록(.json) — 쓰는 파일은 common/model_files.py 의 LD_MODEL·PD_MODEL·QI_MODEL

02_소스
 - TacitQualityMobile: 모바일 앱 (Kotlin, Jetpack Compose)
     AI 서버 연동: app/src/main/java/kr/co/snail/tacitq/mobile/ai/
     검사 서비스: service/InspectionService.kt, 상태 기계: core/StateMachine.kt, 통신 로그: log/CommLog.kt
 - TacitQualityHmd: HMD 앱 (Kotlin, CameraX, BLE GATT 서버)
     화면: hud/, BLE: link/BleServer.kt · 대기 서비스 link/LinkService.kt, 카메라: MainActivity.kt, 설치: HMD_설치.bat

[Git — 최신 코드 받기 (Windows PowerShell)]
최신 코드는 main 에 있습니다. 작업은 브랜치에서 하고 PR 로 main 에 합칩니다
(예전 작업 브랜치 claude/zealous-dirac-xntfgb 는 원격에 없습니다).

1. 브랜치 바꾸기 (처음 한 번만)
   cd C:\dev\tacit
   git fetch origin
   git switch main
   (git switch 가 없는 옛 Git 이면: git checkout main)
   사본 폴더 만들기 (Android Studio 로 여는 폴더 — 아직 없을 때만)
   Copy-Item -Recurse "C:\dev\tacit\02_소스\TacitQualityMobile" C:\dev\TacitQualityMobile
   Copy-Item -Recurse "C:\dev\tacit\02_소스\TacitQualityHmd" C:\dev\TacitQualityHmd
   - 사본 폴더가 이미 있으면 Copy-Item 은 그 안에 한 겹 더 만듭니다(C:\dev\TacitQualityMobile\TacitQualityMobile).
     이미 있으면 이 단계는 건너뛰고 3번 robocopy 로 덮어쓰세요.

2. 최신 코드 받기 (매번)
   cd C:\dev\tacit
   git pull
   - "Fast-forward"와 바뀐 파일 목록이 나오면 성공입니다.
   - "Already up to date."가 나오면 받을 것이 없다는 뜻입니다. push 가 됐는지, 브랜치가 맞는지 확인하세요:
     git branch --show-current      (main 이 나와야 함)
     git log --oneline -1           (가장 최근 커밋 한 줄)
   - 브랜치를 직접 지정해 받을 때: git pull origin main

3. 사본 폴더에 덮어쓰기 (Android Studio 로 여는 폴더)
   robocopy "C:\dev\tacit\02_소스\TacitQualityMobile" C:\dev\TacitQualityMobile /MIR /XD build .gradle .idea /XF local.properties keystore.properties
   robocopy "C:\dev\tacit\02_소스\TacitQualityHmd" C:\dev\TacitQualityHmd /MIR /XD build .gradle .idea /XF local.properties keystore.properties
   - /MIR 는 사본을 원본과 똑같이 맞춥니다(사본에만 있는 파일은 지워짐). 사본에서 고친 것은 먼저 원본으로 옮기세요.
   - /XD /XF 로 빌드 결과·IDE 설정·로컬 설정 파일은 그대로 둡니다.
   - robocopy 는 종료 코드 0~7 이 정상입니다(1 = 파일을 복사함).

4. Android Studio 에서 두 앱을 다시 빌드·설치합니다 (모바일·HMD 둘 다).

[빌드]
 - Android Studio로 TacitQualityMobile, TacitQualityHmd 폴더를 각각 열어 빌드합니다.
 - 릴리스 서명 키는 포함하지 않았습니다 (keystore.properties.sample 참고).
 - HMD 에는 TacitQ HMD 앱을 하나만 둡니다. 디버그(kr.co.snail.tacitq.hmd.debug)와 릴리스(kr.co.snail.tacitq.hmd)가
   같이 깔리면 BLE 광고·카메라를 서로 다툽니다.
     adb shell pm list packages tacitq
     adb uninstall kr.co.snail.tacitq.hmd

[사용 순서]
 1. HMD 전원을 켭니다 (품질검사 앱의 대기 서비스가 뒤에서 자동으로 켜짐 — HMD 에서 앱을 실행할 필요 없음).
 2. 폰 핫스팟을 켜고, 폰은 사무실 Wi-Fi 에도 연결합니다.
 3. 폰 앱 검사 메뉴에서 스테이션을 확인하고, '시작 전 확인'(입력값 · 폰 블루투스 · AI 서버 응답)이 모두 통과하면
    검사 시작을 누릅니다. 하단 탭은 검사 · 영상 · 이력 · 통계 4개입니다(통계 2026-12-08, 수거·관리 탭은 2026-11-11 숨김).
    HMD 앱이 자동으로 화면에 나타나고(꺼진 화면도 깨움), 폰은 영상 메뉴(M-07)로 이동합니다.
    M-07 에는 HMD 와 같은 화면(판정 글자·결함 원)이 보입니다.
 - 새 HMD 는 처음 1회 설치·권한이 필요합니다 — HMD 를 USB 로 꽂고 C:\dev\TacitQualityHmd\HMD_설치.bat 실행
   (설치 + 카메라 권한 + 다른 앱 위에 표시 + 대기 시작. Android Studio 로 깔았으면 HMD_설치.bat grant).
   권한은 업데이트해도 남습니다. 앱을 지우고 새로 깔았을 때만 다시 합니다.
   (카메라 권한이 없으면 폰은 HMD 영상 서버에 붙지만 프레임이 0장입니다 — 2026-11-05 실제 원인.
    다른 앱 위에 표시가 없으면 폰이 HMD 화면을 띄우지 못합니다 — HMD 상태줄에 경고)

[연결이 안 될 때 — 통신 로그]
 - 폰 앱 상단 바 오른쪽 "로그" 버튼 → 모바일 ↔ AI 서버 / 모바일 ↔ HMD 탭
 - 5초마다 "HMD 영상 n장 받음 · 서버로 n장 보냄 · 서버 메시지 수"가 남고, HMD 는 카메라 상태
   (정상 / 꺼짐 — 앱이 화면 뒤 / 카메라 열기 대기 / 시작 실패 등)를 알려 줍니다.
   HMD 영상이 없는 동안은 끊긴 순간 한 줄, 그 뒤 1분마다 "HMD 영상 없음 n분째" 한 줄만 남습니다
   (창에는 탭마다 최근 1000줄 — 시험한 때의 줄이 밀려나지 않게).
 - "복사" 버튼으로 로그를 복사해 전달할 수 있습니다. 맨 위에 앱 빌드 시각이 붙어, 폰에 어떤 빌드가 깔렸는지 압니다.
 - 로그는 폰 앱 폴더에 날짜별 파일로도 남습니다(최근 7일). 앱이 죽었다 다시 떠도 직전 로그와
   "앱 시작" 줄이 창에 보이고, 비정상 종료면 그 원인(빨간 줄)도 남습니다.
   "공유 (파일)" 버튼으로 파일을 카톡·메일로 보냅니다. "화면 지우기"는 창만 비우고 파일은 남깁니다.
