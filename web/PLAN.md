# TacitQ 웹 화면 — 계획서

> **대외비 — 외부 공개 금지**
> 2026-12-23 작성 · 이 폴더에는 아직 계획서만 있다 (코드 없음)

모바일 앱과 **같이 쓰는** 웹 화면이다. 앱을 대신하지 않는다. HMD와 BLE로 연결하고 검사를 시작·마감하는 일은 지금처럼 폰 앱만 한다. 웹은 그 결과와 상태를 사무실 PC 등에서 실시간으로 보고, 이력·통계를 조회하고, 피드백을 넣는다.

---

## 1. 전제

| 항목 | 내용 |
|---|---|
| 장비 | 폰 1대 + HMD 1대가 한 쌍. 동시에 두 쌍을 쓰지 않는다 (예비 장비는 충전된 것으로 바꿔 낄 뿐, 메인·예비 구분 없음) |
| 서버 | 엣지 서버 1대. AI 서버(`server/`, compose 이름 `edge`, :8000)와 웹(`web/`, 따로 띄우는 compose, :80)이 같은 호스트에 있다 |
| 네트워크 | 사내망 전용. 1차는 로그인·HTTPS 없음 (§8) |
| 웹이 하는 일 | 보기(실시간·이력·통계) + 피드백 입력. 검사 시작·마감·HMD 표시 점검 같은 조작은 하지 않는다 |
| 기술 | React + Vite + TypeScript. 빌드 결과(정적 파일)를 nginx가 :80에서 내보낸다 |

## 2. 이미 된 것 — 서버·앱 (2026-12-23)

웹이 쓸 데이터를 서버가 내도록 서버와 앱을 먼저 고쳤다. 규격은 `server/API.md`.

| 무엇 | 어디 | 규격 |
|---|---|---|
| 폰이 `/ws`로 폰 상태를 보냄 — HMD HELLO(이름·고유 값·배터리·카메라·쪽지 규격·앱 버전)·BLE·영상 연결·HMD 화면(안내·예외 띠·직전 결과)·설정·알림. 바뀌면 0.5초 안, 아니면 5초마다 | 앱 `ai/PhoneStatus.kt`·`AiDirectLink` | API.md §5.3 |
| 웹 화면용 WebSocket `/watch` — 지금 폰·폰 상태·`/ws` 메시지·서버가 처리한 프레임(JPEG)·피드백 변경 | 서버 `detect/live.py`·`main.py`, 프록시 `nginx.conf` | API.md §5.4 |
| 새 연결 우선 — 다른 폰이 붙으면 앞 폰을 close 4409로 닫음. 앱은 알리고 검사를 마감 | 서버 `main.py`, 앱 `AiServer.REPLACED` | API.md §5.2 |
| 검사 기록에 HMD 고유 값 — `products.hmd_id` (`GET /products`·`/products/{id}`에 나온다) | 서버 `common/db.py` | API.md §4.5 |
| 피드백 동기화 — 어디서 바꾸든 저장되면 지금 폰(`feedback` 메시지)과 웹(`/watch`)에 바로 | 서버 `dashboard/main.py` → `detect /internal/feedback` | API.md §3.6 |

배포 순서: **서버 먼저, 앱 나중** (`server/DEPLOY.md` §5.1). 웹은 서버 뒤라면 언제든.

## 3. 구조

```
브라우저 ──:80──▶ [web compose] web (nginx)
                    ├─ /            정적 파일 (React 빌드, SPA — 모르는 경로는 index.html)
                    ├─ /api/*       ─┐ 앞의 /api 를 떼고
                    └─ /api/watch   ─┴─▶ host.docker.internal:8000 ─▶ [edge compose] proxy ─▶ detect · dashboard
폰 앱 ──:8000/ws──▶ [edge compose] proxy ─▶ detect   (지금 그대로)
```

- 웹 nginx는 AI 서버 내부 컨테이너(detect·dashboard)에 직접 붙지 않고 **호스트의 :8000(AI 서버의 유일한 입구)** 으로 넘긴다. 두 compose가 서로의 서비스 이름·네트워크를 몰라도 되고, AI 쪽 경로 표는 `server/proxy/nginx.conf` 하나로 남는다.
  - compose에 `extra_hosts: ["host.docker.internal:host-gateway"]` (Docker 20.10+).
  - 호스트 방화벽이 도커 브리지(172.x)에서 호스트 :8000으로 오는 것을 막고 있으면 열어야 한다 (`server/DEPLOY.md` §7 확인).
- 브라우저는 :80 하나에만 붙는다 → CORS 설정이 필요 없다. 화면 코드는 API 주소를 상대 경로(`/api/...`, `ws(s)://<지금 호스트>/api/watch`)로만 쓴다.
- `/internal/*`은 AI 쪽 프록시가 막으므로 웹에서도 닿지 않는다.

## 4. 폴더 (만들 것)

```
web/
├── PLAN.md            이 문서
├── README.md          실행·배포·개발 방법
├── compose.yaml       name: web · 서비스 web · ports 80:80 · extra_hosts · restart unless-stopped · 로그 크기 제한(edge와 같게)
├── Dockerfile         1단계 node:22-alpine 에서 npm ci && npm run build → 2단계 nginx:1.27-alpine 에 dist/ 와 nginx.conf
├── nginx.conf         정적 파일 · /api/ 넘기기 · /api/watch WebSocket
├── .dockerignore      node_modules, dist
├── package.json · package-lock.json · tsconfig.json · vite.config.ts · index.html
└── src/
    ├── main.tsx · App.tsx      라우팅: /live · /history · /stats (기본 /live)
    ├── api/
    │   ├── types.ts            서버 응답 타입 (API.md 그대로 — Product, Frame, Summary, Stats, Classes, PhoneStatus, Watch 메시지)
    │   ├── http.ts             GET /products · /products/{id} · /frames · /summary · /stats · /classes · /storage, PUT 피드백
    │   └── watch.ts            /watch 연결·재연결(1→2→4→5초)·메시지 해석, frame 메타 + 바이너리 짝 맞추기
    ├── live/                   실시간 화면 (§5.1)
    ├── history/                이력 화면 (§5.2)
    ├── stats/                  통계 화면 (§5.3)
    └── common/                 조건(기간·시각·스테이션·면) · 결함 사진 줄 · 피드백 버튼 · 이름표
```

초안 (구현할 때 확정):

```yaml
# web/compose.yaml
name: web
services:
  web:
    build: .
    container_name: web
    ports:
      - "80:80"
    extra_hosts:
      - "host.docker.internal:host-gateway"
    restart: unless-stopped
    logging:
      driver: json-file
      options: { max-size: 50m, max-file: "3" }
```

```nginx
# web/nginx.conf
server {
    listen 80;
    root /usr/share/nginx/html;

    location / { try_files $uri /index.html; }            # SPA

    location = /api/watch {                               # 실시간 — WebSocket
        proxy_pass http://host.docker.internal:8000/watch;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_read_timeout 1h;
        proxy_send_timeout 1h;
    }

    location /api/ {                                      # 조회·피드백 — 앞의 /api 를 뗀다
        proxy_pass http://host.docker.internal:8000/;
    }
}
```

## 5. 화면

앱 화면과 같은 내용을 넓은 화면에 맞게 배치한다. 앱의 숨긴 화면(M-02~M-04·M-06)과 통신 로그 창은 만들지 않는다.

### 5.1 실시간 (`/live`) — 앱 M-07 + M-01 "검사 중 상태"

| 영역 | 데이터 | 비고 |
|---|---|---|
| 영상 | `/watch` `frame` + 바이너리 JPEG → `<canvas>` | 서버가 처리한 프레임만 온다 — 폰 화면(초당 10장)보다 적을 수 있다 |
| 결함 상자 | 같은 `seq`의 `inspect.detections` (`frame_size` 기준 좌표) | 결함 원은 마지막 NG 뒤 0.5초 유지, `searching`이면 바로 지움 (앱 `Profile.markHoldMs`, API.md §3.4). 폰 설정 `settings.live_marks`가 꺼져 있으면 HMD처럼 글자만 |
| HMD 화면 따라 그리기 | `status.hud`(화면·안내·예외 띠·직전 결과) + `inspect` | 앱 `hmd/HudMirror.kt`·HMD `hud/LiveHold.kt`와 **같은 규칙**을 TS로 옮긴다 — 큰 글자 우선순위 LIVE > 안내, 직전 결과 문구 `상면 ✓ 정상`·`상면 ✕ 칩찍힘`, 색 팔레트(Tone). 세 곳 중 하나를 바꾸면 나머지도 고친다 |
| 최근 검사 카드 5건 | `hello.recent` + `message`(`product_end`) + `feedback` | 불합격이면 결함 프레임 사진 줄(`/api/products/{id}/frames/{seq}.jpg?overlay=1`, `defect_seqs`), 합격이면 대표 프레임(`best_seq`). 수동 모드 검사는 맞음·틀림·확인필요 → `PUT /api/products/{id}/feedback` (`source: "live"`, `device: "web"`) |
| 장비 상태 | `status.hmd`·`status.phone`·`status.settings` | HMD 이름·고유 값 끝 6자리·BLE·영상·카메라·배터리(15% 미만이고 충전 중 아니면 빨강)·쪽지 규격(불일치 빨강)·앱 버전(폰·HMD)·스테이션·모드 |
| 연결 | `phone` · `/watch` 연결 상태 · `status.link` | "폰 연결 안 됨"(phone null) · "웹 ↔ 서버 끊김 — 다시 연결 중" · 초당 장수(`link.received`를 두 번 받아 뺌) · 상태가 15초 넘게 안 오면 "폰 상태 늦음" |
| 알림 | `status.alerts` | 폰에서 확인을 기다리는 알림 창 문구를 띠로 (웹에서 닫지 않는다) |

### 5.2 이력 (`/history`) — 앱 M-05

- 조건: 기간(오늘·어제·7일·30일·전체·날짜 지정) · 하루짜리면 2시간 단위 시각 · 스테이션(ST-02·전체) · 면 · 결함 종류(`GET /api/classes`) · 미입력·확인필요·불합격 · 판정 없는 검사 포함. 조건은 URL 쿼리에 남겨 주소를 공유하면 같은 목록이 열리게.
- 위에 요약(`GET /api/summary`), 목록(`GET /api/products`, 더 보기 = `before`), 제품 ID로 바로 열기.
- 목록 칸에 `hmd_id` 끝 6자리 (어느 HMD로 검사했는지).
- 상세: 프레임 사진 넘겨 보기(`/frames`, 결함 상자 켜기·끄기) · 결함 확대 · 피드백 바꾸기(`source: "history"`) · 변경 기록.
- 날짜·시각은 서버 시간대(KST) 그대로 보인다 — 브라우저 시간대로 바꾸지 않는다.

### 5.3 통계 (`/stats`) — 앱 M-08

- `GET /api/stats` 하나. 조건은 이력과 같게(기간·시각·스테이션·면).
- 요약 칸 · 면별 건수·불합격률 · 결함 종류 많은 순(누르면 그 종류로 이력) · 추이 막대(하루 2시간·7일/30일 하루·전체 한 달, `bucket`) + 표로 보기 · 작업자 확인 · 스테이션별.
- 차트 라이브러리는 구현 때 정한다 (막대 몇 개라 직접 SVG로 그려도 된다 — 의존성을 늘리지 않는 쪽을 먼저 본다).

### 5.4 공통

- 상단: 화면 탭 3개 · 서버 디스크 여유(`GET /api/storage`, 5분마다) · `/watch` 연결 표시.
- 피드백 충돌: 폰과 웹이 같은 검사를 동시에 바꾸면 나중 값이 남는다. 변경 기록에 `device`(`web` / 폰 기기 이름)가 남는다.

## 6. 작업 순서와 확인

| 단계 | 할 일 | 확인 |
|---|---|---|
| 1 | 뼈대 — Vite 프로젝트, `compose.yaml`·`Dockerfile`·`nginx.conf`, 탭 3개 빈 화면, `/api/storage` 표시 | 엣지 서버에서 `cd web && docker compose up -d --build` → 브라우저 `http://<서버>/` 가 뜨고 디스크 여유가 보인다 · `curl -sf http://<서버>/api/storage` |
| 2 | 이력 | 같은 조건에서 앱 M-05와 건수·요약·목록이 같다 · 웹에서 바꾼 피드백이 앱 M-05 다시 조회에 보인다 |
| 3 | 통계 | 같은 조건에서 앱 M-08과 숫자가 같다 |
| 4 | 실시간 — `/watch` 연결·재연결, 영상 + 결함 상자, 장비 상태, 최근 검사 카드 | 폰 M-07과 웹을 나란히 — 같은 판정·결함 위치·HMD 배터리·직전 결과가 보인다 · 웹에서 피드백 → 폰 카드가 바뀌고, 폰에서 → 웹 카드가 바뀐다 · 폰 검사 마감 → 웹 "폰 연결 안 됨" · 예비 폰으로 검사 시작 → 앞 폰 4409 알림, 웹은 새 폰 상태로 |
| 5 | HMD 화면 따라 그리기 (HudMirror 규칙 옮기기) | 앱 `HudMirrorTest`의 경우를 TS 단위 시험으로 옮겨 같은 결과 |
| 6 | 문서 — `web/README.md`, 루트 `README.txt`, `server/DEPLOY.md`(웹 compose 위치·방화벽) | 새 사람이 README만 보고 띄울 수 있다 |

- 단위 시험: Vitest — `/watch` 메시지 해석·frame 짝 맞추기·HudMirror 규칙·조건 → 쿼리 문자열.
- 개발 중에는 `npm run dev`(Vite)의 `server.proxy`로 `/api` → `http://<엣지 서버>:8000`을 넘긴다 (nginx와 같은 경로 규칙).

## 7. 부하

- `/watch` 영상은 서버가 처리한 프레임(1440×1080 JPEG, 장당 대략 200KB로 어림 — 실측 아님)을 브라우저마다 보낸다. 초당 10장이면 브라우저 하나에 약 2MB/s. 사무실에서 몇 대 띄우는 정도는 괜찮지만, 많이 띄우면 서버에서 웹용 초당 장수를 낮추는 설정을 더한다 (지금 서버에는 없다 — 느린 브라우저가 최신 1장만 받는 것뿐).
- 판정에는 영향이 없다 — 서버는 웹에 보낼 프레임을 최신 1장만 두고, 메시지가 300개 넘게 밀린 웹은 끊는다.

## 8. 정해야 할 것

| 항목 | 지금 생각 |
|---|---|
| 인증 | 1차는 없음(사내망). 현장 실시간 영상이 나가므로 사내망 밖에서 열 수 있게 되면 먼저 정한다 — nginx Basic 인증이 가장 가볍다 |
| HTTPS | 1차는 없음. 넣으면 `/api/watch`는 `wss://`가 된다 (화면 코드는 지금 페이지의 프로토콜을 따르게 짠다) |
| 피드백 `device` 값 | `web` 고정 또는 브라우저마다 이름(로컬 저장) — 변경 기록에서 누가 바꿨는지 구분이 필요하면 후자 |
| 웹용 초당 장수 제한 | 필요해지면 서버 `live.py`에 더한다 (§7) |
| 폰 통신 로그 | 1차는 넣지 않는다 (폰 상태의 `alerts`만). 필요하면 폰 상태에 5초 요약 줄을 더하는 것부터 |
