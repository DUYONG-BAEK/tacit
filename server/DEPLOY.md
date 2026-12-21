# 엣지 서버 — 구성·배포·운영

LD(검수장면 판정) → PD(제품 탐지) → QI(불량 탐지) 세 YOLO 모델로 제품 불량을 판정하는 엣지 서버의 기준 문서다. 지금 구성만 적는다 — 바뀐 내력은 git 이력과 작업일지에 있다.

| 할 일 | 볼 곳 |
|---|---|
| 코드·설정값이 바뀌었다 (평소 업데이트) | **§5.1** |
| 새 서버에 처음 설치 | §5.2 ①~⑥ |
| 데이터까지 전부 지우고 다시 설치 | §5.3 |
| 옛 `a4-*` 컨테이너로 돌던 서버를 이 구성으로 옮기기 (한 번만) | §5.4 |
| 모델 파일 교체 | §6.1 (바꾸기 전 확인은 §6.5) |
| 프록시 설정 바꾸기 | §6.4 |

| 문서 | 내용 |
|---|---|
| `DEPLOY.md` (이 문서) | 구성, 판정 규칙, 기록, 배포·운영 절차 |
| `API.md` | 모바일 앱 연동 규격 (메시지·조회·연결) |
| `PLAN_*.md`, `tools/ai_validate.md` | 결정·검증 기록 (지난 기록 — 고치지 않는다) |

---

## 1. 구성

```
헤드마운트 카메라 → 앱 ── JPEG(WebSocket) · HTTP ──▶ proxy :8000 ─┬─ /ws, /predict, /docs ─────────────▶ detect (GPU)
                                                                   ├─ /results, /products, /summary,
                                                                   │  /stats, /classes, /storage ─────▶ dashboard
                                                                   └─ /health (프록시가 직접 답한다)
detect: 프레임마다 LD ─(검수장면)─▶ PD ─(제품 있음)─▶ QI ─▶ inspect (프레임마다) ─▶ 면 검사 (같은 면 연속 8장) ─▶ product_end
        제품 프레임은 전부 사진 저장, 결함 프레임은 1초에 1장 오버레이 ─▶ db 기록
dashboard: db·저장 파일을 읽어 이력·사진·요약·통계·디스크 사용량을 답한다. 피드백(PUT)도 받는다
```

앱은 주소 하나(`http://<서버>:8000`)만 쓴다. 외부에 여는 포트는 프록시의 8000 하나다. 나머지 컨테이너는 compose 내부 네트워크로만 서로 붙는다.

| 컨테이너 (compose 서비스) | 이미지 | 역할 | GPU |
|---|---|---|---|
| `proxy` | `nginx:1.27-alpine` + `proxy/nginx.conf` | 유일한 입구 :8000. 경로별로 detect·dashboard에 넘긴다 | — |
| `detect` | `edge-detect` (`detect/Dockerfile`) | LD·PD·QI 추론, 면 검사 판정, `/ws`, `/predict`, 사진·오버레이 저장, DB 기록, DB 스키마 생성 | 1장 (0번) |
| `dashboard` | `edge-dashboard` (`dashboard/Dockerfile`) | 조회 `/results*`·`/products*`·`/summary`·`/stats`·`/classes`·`/storage`, 피드백 기록 | — |
| `db` | `postgres:17` | 검사·프레임·결함 프레임·피드백 기록 (§4.3) | — |

- compose 프로젝트 이름은 `edge`다 (`compose.yaml`). 이미지 이름이 `edge-detect`·`edge-dashboard`가 된다.
- 모든 컨테이너는 `restart: unless-stopped` — 죽으면 Docker가 다시 띄우고, 서버를 재부팅하면 같이 뜬다.
- 프록시는 서비스 주소를 요청 때마다 Docker DNS로 찾는다. detect·dashboard를 다시 띄워도 프록시는 그대로 둔다. 그동안 그 경로는 `502`.
- `anomaly/`(이상탐지)·`agent/`(LLM 에이전트)는 빈 폴더다. 서비스를 더할 때는 경로 앞에 서비스 이름을 붙여(예: `/anomaly/…`) 프록시에 넣는다.

**모델** (서버는 추론만 한다. 학습은 서버 밖에서 하고 `.pt`만 가져온다)

| 모델 | 파일 (`common/model_files.py`) | 클래스 | 입력 |
|---|---|---|---|
| LD | `yolo_labelling_decision_model_20261210140747.pt` | 2: 0_검수장면, 1_기타장면 (분류) | 긴 변 448로 줄인 뒤 짧은 변을 224로 줄이고 가운데 224×224만 |
| PD | `yolo_product_detection_model_20261210185259.pt` | 3: 엣지, 상면, 하면비닐 | 프레임 전체를 640으로 줄여서 |
| QI | `yolo_quality_inspection_model_20261204190027.pt` | 18: 칩찍힘 … 크랙 | 제품 영역을 640 타일로 잘라서 |

- PD·QI는 YOLO11n, LD는 YOLO26n-cls(분류)다. 모두 Ultralytics 8.4.117로 학습했고 서버도 같은 버전을 쓴다 (`detect/requirements.txt`).
- LD의 입력(가운데 정사각형만)은 Ultralytics 분류 모델의 고정 전처리다 (Resize → CenterCrop, 모델 파일에 함께 저장됨). 그 앞에 프레임을 긴 변 448로 줄인다 — LD 데이터셋 그림이 긴 변 448이라서다 (`detect.LD_LONG_SIDE`, INTER_AREA).
- dashboard는 모델을 읽지 않는다. `GET /classes`는 모델 옆 `.json`(AI팀 학습 기록)의 `classNames`를 읽는다.
- **가모델이다.** 판정·결함 종류가 자주 틀린다.

---

## 2. 파일과 폴더

모든 경로는 **프로젝트 폴더(이하 `$PWD`, gpudev는 `/home/admin/odServer`)** 기준이고, 명령은 전부 이 폴더에서 실행한다. 프로젝트 폴더는 저장소의 `server/` 폴더다 — `git pull`로 코드를 받는다.

```
$PWD/
├── compose.yaml             컨테이너 4개의 정의 (포트·볼륨·GPU·DB 접속)
├── .env                     ← 사람이 만든다. DB_PASSWORD=… (git에 넣지 않는다, §5.2 ①)
├── .dockerignore            이미지 빌드에 보낼 폴더 (common·detect·dashboard 코드만)
├── DEPLOY.md · API.md       문서 (이미지에 안 들어감)
├── proxy/
│   └── nginx.conf           경로 → 서비스 표 (§6.4)
├── common/                  detect·dashboard가 함께 쓰는 코드 (빌드 때 각 이미지의 /app에 같이 복사된다)
│   ├── db.py                PostgreSQL: 스키마, 기록, 조회
│   ├── eventlog.py          로그 한 줄 (stdout + logs/<날짜>.jsonl)
│   ├── image.py             사진 읽기(EXIF 회전), 결함 상자 그리기
│   └── model_files.py       모델 파일명 (LD_MODEL·PD_MODEL·QI_MODEL)
├── detect/                  판정 서버 (이미지 edge-detect)
│   ├── Dockerfile · requirements.txt
│   ├── main.py              FastAPI: /ws, /predict. 사진·오버레이 저장, 로그, DB 기록
│   ├── detect.py            LD·PD·QI 호출 (PD 영역 타일 분할·NMS), 기준값
│   ├── stream.py            프레임 판정(judge), searching 전송 여부, 면 검사(Inspections)
│   ├── ws_stats.py          /ws 연결 통계 (ws_stats 5초 · ws_close 누적)
│   ├── stream_client.py     시험 클라이언트 (사진·영상을 /ws로)
│   └── conftest.py · test_stream.py · test_ws_stats.py   시험 (GPU·DB 없이)
├── dashboard/               조회 서버 (이미지 edge-dashboard)
│   ├── Dockerfile · requirements.txt
│   ├── main.py              FastAPI: /results*, /products*, /summary, /stats, /classes, /storage
│   ├── day_range.py         이력 조회 범위 — 날짜 + 시각(from_hour·to_hour) → 시작·끝 시각
│   └── conftest.py · test_day_range.py · test_summary.py · test_stats.py   시험 (summary·stats는 TEST_DATABASE_URL 필요)
├── anomaly/ · agent/        추가 예정 서비스 (지금은 빈 폴더)
├── tools/                   운영·검증 도구 (이미지에 안 들어감)
│   ├── check_models.py      모델 교체 전 확인 (§6.5). edge-detect 이미지 안에서 돌린다
│   ├── make_val.py          datasets/ld_val·pd_val 을 AI팀 val 목록(val_lists/)대로 다시 만들기. 서버에서 python3 로
│   ├── qi_val.py            QI val을 서버 코드로 재기. edge-detect 이미지 안에서 돌린다
│   ├── ld_validate.py · pd_validate.py · qi_validate.py   AI팀 검증 코드 (받은 그대로, 고치지 않는다)
│   ├── ai_validate.md       AI팀 검증 코드 기준 · 서버에서 잰 기록
│   └── val_lists/           AI팀 val 목록
├── models/                  LD·PD·QI .pt와 옆의 .json. 쓰는 것은 common/model_files.py의 세 파일 — 그 밖은 옛 모델
├── samples/                 ← 사람이 둔다 (시험용). 제품 사진 (.jpg)
├── videos/                  ← 사람이 둔다 (시험용). 제품을 찍은 영상 (.mp4/.mov)
├── datasets/                ← 사람이 둔다 (검증용, git에 없음). AI팀 학습 데이터셋
└── val_logs/                검증·모델 확인 출력 (git에 없음)
```

**실행하면 생기는 폴더** (호스트 볼륨, 컨테이너를 지워도 남는다)

```
logs/detect/<날짜>.jsonl          detect 이벤트 (§4.1)
logs/dashboard/<날짜>.jsonl       dashboard 이벤트 (§4.1)
product_frames/<날짜>/<session_id>/<seq>.jpg  제품이 보인 프레임 사진 전부 (§4.2)
results/<날짜>/<result_id>/overlay.jpg  결함 프레임 오버레이 (§4.2)
frames/                           옛 결함 프레임 원본. 지금 코드는 쓰지 않는다 (dashboard가 읽기만 한다)
db/                               PostgreSQL 데이터. 호스트에서 직접 건드리지 않는다
stream_out/                       시험 클라이언트 출력 (지워도 된다)
```

| 볼륨 | detect | dashboard |
|---|---|---|
| `models/` | 읽기 (모델) | 읽기 (`.json` 클래스 이름) |
| `product_frames/`, `results/` | 쓰기 | 읽기 |
| `frames/` | — | 읽기 |
| `logs/detect/` | 쓰기 (`/app/logs`) | 읽기 (용량만, `/app/detect_logs`) |
| `logs/dashboard/` | — | 쓰기 (`/app/logs`) |

---

## 3. 판정 규칙

### 3.1 게이트 — LD·PD (`main.process_frame`)

- 프레임마다 LD를 먼저 돌려 **검수장면 확률이 `LD_CONF`(0.5) 이상**이면 그 프레임을 PD로 넘긴다. 아니면(기타장면) PD·QI를 돌리지 않고 `searching` `{"reason": "not_inspect_scene"}` (바뀔 때만).
- PD는 **상자가 하나라도 있으면**(클래스·개수·크기·위치 무관) 그 프레임을 QI로 넘긴다. 없으면 `searching` `{"reason": "no_product"}` (바뀔 때만).
- 기타장면 프레임은 면 검사에서 제품 없음 프레임과 같다 — 한 장만 와도 진행 중이던 검사가 미완료로 끊긴다 (§3.4). LD 검증 놓침률(검수장면을 기타로 봄)은 4.7%다. 끊김이 잦으면 `incomplete` 수와 `ws_stats.not_scene`으로 보고 `LD_CONF`를 내린다.
- 읽을 수 없는 프레임(이미지 아님·잘림·해상도 초과)은 메시지 없이 건너뛰고 상태를 바꾸지 않는다 (`ws_close.skipped_frames`).
- 처리가 프레임 속도보다 느리면 가장 최근 프레임만 처리하고 나머지는 건너뛴다 (`seq`가 건너뛴다).

### 3.2 QI 추론 (`detect.inspect`)

- AI팀 QI 검증 코드(`tools/qi_validate.py`)와 같게 추론한다.
- PD 상자(conf > `QI_REGION_CONF` 0.25, 클래스 무관) 전부를 감싸는 영역을 640×640 타일(간격 512, 겹침 128)로 덮어 추론한다. 그런 상자가 없으면 프레임 전체. 끝 칸은 그림 안으로 당긴다. 1440×1080 전체면 3×2 = 6타일. 640보다 짧은 변은 타일 하나로 덮는다. `QI_REGION_CONF`는 `PD_CONF`(제품 판정)와 따로 둔다 — `PD_CONF`를 바꿔도 영역은 검증 코드와 같다.
- 타일의 상자를 프레임 좌표로 옮기고 **종류 무관 NMS(IoU 0.5, torchvision)** 로 겹친 타일의 중복을 정리한다.
- 검증 코드와 다른 점: PD 상자(conf > `PD_CONF`)가 없으면 QI를 돌리지 않는다 (`no_product`).
- 결함이 타일 경계에 걸치면 잘린 조각끼리 IoU가 낮아 상자가 2~4개 남을 수 있다. 판정(최대 conf)에는 영향이 없다.
- QI는 640 타일로 학습했다. 학습 데이터 원본은 4K라 1080p 프레임에서는 결함이 학습 때의 절반 크기로 보인다 — 운영 프레임으로 재학습할 때 맞춘다. 서버에서 잰 val 결과와 AI팀 검증 코드와의 차이는 `tools/ai_validate.md`.

### 3.3 판정 — 프레임 한 장 (`stream.judge`)

- QI 결함을 모두 판정에 쓴다. 영역(PD 상자들을 감싸는 사각형) 안의 배경, 타일이 영역 밖으로 나간 부분의 결함도 들어간다.
- **score** = 결함의 최대 conf. 결함이 없으면 0.
- **decision**: 결함이 하나라도 있으면 `NG`, 없으면 `OK` — 두 가지뿐이다.
- QI 추론 하한 = 기준값 `T = detect.QI_CONF`(§3.5). `T` 이하의 결함은 받지 않는다. 그래서 **OK ⇔ `detections == []`** 이고, NG면 `detections`가 1개 이상이다.
- `defect_label` = 가장 확실한 결함 이름(`detections[0].label`), OK면 `null`.
- 프레임 사이에서 상자를 합치지 않는다. 깜빡임은 앱이 표시를 약 0.5초 유지해 처리한다 (`API.md` §3.4). 프레임을 모아 한 건으로 판정하는 것은 §3.4의 면 검사가 한다.

### 3.4 흐름·저장 (`main.stream_endpoint`)

```
연결 → {"state": "searching"} (앱이 연결 확인으로 쓴다)
프레임마다: 디코딩 → LD → 기타장면: searching(not_inspect_scene)  (바뀔 때만)
                       → 검수장면: PD → 제품 없음: searching(no_product)  (바뀔 때만)
                                     → 제품 있음: QI → judge → inspect     (프레임마다)
                                       NG이고 마지막 저장 후 SAVE_INTERVAL_S(1초) 지남 → 오버레이 저장
```

- **면 검사** (`stream.Inspections`): 프레임의 면 = PD 상자 중 **가장 큰 상자**의 라벨(엣지·상면·하면비닐). 면이 잡히면 검사를 시작하고, **같은 면이 연속 `INSPECT_FRAMES`(8)장**이면 판정해 `product_end`(`end_reason` `done`)를 보낸다. 8장 전에 다른 면이 잡히면 하던 검사는 미완료(`incomplete`)로 두고 그 면으로 새로 시작, 면이 없는 프레임(LD 기타장면 포함)이 오면 미완료. 8장으로 끝난 뒤에도 같은 면이 오면 새 검사를 시작한다 (같은 면 16장 = 2건). 미완료·연결 끊김(`disconnect`)은 `products` 행에 기록만 하고 (`decision` NULL) 앱에는 보내지 않는다. 시간 규칙·타이머는 없다. 제품 경계는 알지 못한다 (추적기 없음).
- **판정**: 8장 중 결함(NG) 프레임이 `DEFECT_MIN_FRAMES`(2)장 이상이면 `FAIL`(`ai_decision` NG), 아니면 `PASS`(OK). `defect_label`은 점수가 가장 높은 결함 프레임의 것, `best_seq`(대표 프레임)는 FAIL이면 그 프레임, PASS면 마지막 프레임. `defect_seqs`는 결함 프레임 seq 전부(seq 순). `inspect`에는 `product_id`(검사 ID)·`face`·`count`(그 검사의 몇 번째 장)가 붙는다.
- **피드백 모드**: `/ws?mode=manual|auto`. 검사의 피드백 초기값이 수동이면 `NOT_ENTERED`(미입력), 자동이면 `NONE`(피드백 없음). 사람은 `PUT /products/{id}/feedback`(dashboard)으로 `CORRECT`·`WRONG`·`UNSURE`를 넣고 바꾼다 (누구나, 변경 기록 `feedback_log`).
- **저장**: 제품 프레임은 **전부** 사진(§4.2)과 `frames` 행을 남긴다. 결함 프레임(NG)은 그와 별도로 **연결마다 1초에 최대 1장** 오버레이와 `results` 행을 남기고, 그 프레임의 `inspect`에만 `result_id`·`overlay_url`이 붙는다 (나머지는 `null`).
- 순서: `inspect`를 **먼저 보내고** 사진·오버레이·DB 행은 뒤에서 쓴다. 기록은 연결마다 한 줄로 차례대로 한다 (`products` → `results` → `frames` 외래 키 순서). 그래서 `inspect`를 받자마자 오버레이를 요청하면 `404`일 수 있다 (앱은 0.5초 뒤 한 번 더).
- 연결이 끊겨도 남은 기록은 끝낸다 (최대 60초 기다림, 넘으면 `write_timeout`).
- **스테이션 검증**: `?station=`이 등록되지 않았거나 빈 값이면 close `4403`, DB 장애면 `4503`, `mode`가 manual·auto가 아니면 `4422`. `station`을 아예 빼면 검증하지 않는다 (시험용).

### 3.5 설정값

| 파일 | 이름 | 값 | 뜻 |
|---|---|---|---|
| `detect/detect.py` | `LD_CONF` | 0.5 | 검수장면 확률이 이 값 이상이면 PD로 넘긴다. 클래스가 2개라 0.5는 top1과 같다. 내리면 놓침(검수장면을 기타로 봄)이 줄고 오탐이 는다 |
| | `LD_CLASS`, `LD_IMGSZ`, `LD_LONG_SIDE` | `0_검수장면`, 224, 448 | LD 모델의 검수장면 클래스 이름, 학습 imgsz, 먼저 줄이는 긴 변 |
| | `QI_CONF` | 0.25 (Ultralytics predict 기본값) | 판정 기준값 T = QI 추론 하한. 모델 파일에 conf가 없고 근거 있는 값이 없어 기본값을 쓴다 |
| | `PD_CONF` | 0.25 (Ultralytics predict 기본값) | PD 상자로 인정하는 conf. 올리면 제품을 놓치는 프레임이 늘어 면 검사가 미완료로 끊기기 쉽다 (`incomplete` 수로 본다) |
| | `QI_REGION_CONF` | 0.25 | QI 영역을 정하는 PD 상자 conf (§3.2) |
| | `TILE`, `STEP` | 640, 512 | QI 타일 크기·간격 (§3.2) |
| | `NMS_IOU` | 0.5 | 타일 중복 정리 |
| | `DEVICE` | 0 | 컨테이너에 보이는 첫 GPU (`compose.yaml`의 `device_ids`가 어느 GPU를 보일지 정한다) |
| `common/model_files.py` | `LD_MODEL`, `PD_MODEL`, `QI_MODEL` | 파일명 | `models/` 안의 모델 파일 |
| `detect/stream.py` | `INSPECT_FRAMES` | 8 | 면 검사 1건 = 같은 면 연속 이 장수 |
| | `DEFECT_MIN_FRAMES` | 2 | 이 중 결함(NG) 프레임이 이 장수 이상이면 FAIL |
| `detect/main.py` | `SAVE_INTERVAL_S` | 1.0 | 결함 프레임(오버레이·`results`) 저장 간격 (연결마다) |
| | `FRAME_JPEG_QUALITY` | 90 | 받은 프레임이 JPEG가 아닐 때 사진 JPEG 품질 (앱은 JPEG를 보내므로 받은 바이트를 그대로 저장한다) |
| `dashboard/main.py` | `STORAGE_SCAN_S` | 300 | `/storage` 용량 계산 간격 |

- 설정값은 코드에 있다. **바꾸면 이미지를 다시 빌드하고 컨테이너를 새로 만든다** (§5.1). 연결마다 그때의 값이 DB `sessions.config`에 남는다 (§4.3).

### 3.6 `/predict` — 사진 한 장 확인용

- `POST /predict` (multipart `file`) → `products`(PD 상자), `detections`(QI 결함), `score`, `threshold`, `decision`, `defect_label`, `overlay_jpg`(base64). 좌표는 사진 픽셀(EXIF 회전 반영). `/ws`의 `inspect`와 같은 판정이다.
- 400: 이미지가 아님·잘린 파일·해상도 초과(Pillow 한도의 2배). 422: LD가 기타장면으로 봄(`"검수 장면이 아닙니다."`) · 제품을 찾지 못함(`"제품을 찾지 못했습니다."`). 프록시가 50MB까지 받는다.
- 운영 입구가 아니다. `result_id`·DB 기록이 없다. 배포 확인, 모델·기준값 바꾼 뒤 사진 확인에 쓴다.

---

## 4. 기록

### 4.1 로그 (`logs/detect/`, `logs/dashboard/`)

한 줄 = 한 이벤트(JSON). 같은 줄이 `docker compose logs <서비스>`에도 찍힌다. 날짜별 새 파일, 자동 삭제 없음. 파일에 못 써도 판정은 계속한다. `ts`는 `+09:00`으로 끝난다.

| event | 서비스 | 시점 | 필드 |
|---|---|---|---|
| `startup` | detect | 기동 (모델 로드·예열 끝) | checkpoint(`ld파일@수정시각\|pd파일@수정시각\|qi파일@수정시각`), ld_classes, pd_classes, qi_classes, ld_conf, pd_conf, qi_conf |
| `db_ready` | 둘 다 | DB 접속 끝 (detect는 스키마 확인까지) | — |
| `db_error` | detect | DB 호출 실패 (판정은 계속) | where(`station_exists`/`open_session`/`insert_result`/`insert_product`/`insert_frame`/`end_product`/`close_session`), error |
| `predict` | detect | `/predict` 요청마다 | req, client, filename, bytes, image_size, status(200/400/422), error(`unreadable_image`/`too_large`/`not_inspect_scene`/`product_not_found`), 200이면 products(개수), defects(결함 개수), score, decision, threshold, checkpoint, ms(decode/ld/pd/qi/encode — 돌린 단계까지) |
| `ws_rejected` | detect | `/ws` 스테이션 미등록 (4403)·잘못된 mode (4422) | station 또는 mode, reason(`unregistered`/`bad_mode`) |
| `ws_open` | detect | `/ws` 연결 | session, station, mode, peer(앱 IP — 프록시가 넘긴 X-Forwarded-For) |
| `inspect_saved` | detect | 결함 프레임을 저장한 뒤 (연결마다 1초에 최대 1건) | result_id, session, station, mode, seq, decision, defect_label, score, detections, products(개수), frame_size, threshold, checkpoint, file(사진 경로, 실패면 null), ms(decode/ld/pd/qi) |
| `frame_save_error` | detect | 제품 프레임 사진 저장 실패 (디스크 등) | session, seq, error |
| `result_save_error` | detect | 오버레이 저장 실패 | result_id, error |
| `product_end` | detect | 면 검사가 끝난 뒤 (DB 행을 채운 뒤). 미완료도 남는다 | session, station, mode, product_id, face, started_at, ended_at, end_reason(`done`/`incomplete`/`disconnect`), decision(미완료는 null), ai_decision, defect_label, frames, defect_frames, best_seq, defect_seqs, best_result_id, result_ids, threshold, feedback_mode, feedback |
| `write_error`, `write_timeout` | detect | 연결의 기록 줄에서 예외 · 끊긴 뒤 60초 안에 남은 기록을 못 끝냄 | error / pending |
| `ws_stats` | detect | 연결 중 5초마다 | session, station, mode, window_s, frames, kb_avg, mbps, gap_max_ms, broken, processed, not_scene, lagged, product_frames, decisions(OK/NG), ms_avg(decode/ld/pd/qi), rx_to_send_ms(avg/max), sent(searching/inspect/product_end), send_failed, total_frames, total_processed — 아래 |
| `ws_message` | detect | 앱에 보낸 메시지 중 OK `inspect`가 아닌 것 | session, station, mode, message(보낸 메시지 그대로 — `searching`, NG `inspect`, `product_end`) |
| `ws_close` | detect | 연결 종료 | session, station, mode, duration_s, frames, processed, not_scene, skipped_frames, product_frames, defect_frames, ms_avg(decode/ld/pd/qi), bytes, gap_max_ms, decisions, rx_to_send_ms, sent, send_failed, saved, products, done, incomplete, error, close — duration_s부터 close까지는 DB `sessions.stats`에도 같은 값 |
| `feedback` | dashboard | `PUT /products/{id}/feedback` 성공 | product_id, value, source(`live`/`history`), device |
| `storage_scan`, `storage_scan_error` | dashboard | `/storage` 용량 계산 (`STORAGE_SCAN_S`마다) | ms, data_bytes / error |

**`ws_close` 숫자** (연결 하나):

| 필드 | 뜻 |
|---|---|
| `frames` | 받은 프레임 수 (= 마지막 `seq`) |
| `processed` | 디코딩·LD까지 처리한 수 |
| `not_scene` | 그중 LD가 기타장면으로 봐 PD·QI를 돌리지 않은 수. PD를 돌린 수 = `processed − not_scene` |
| `skipped_frames` | **깨진 프레임**(이미지 아님·잘림·해상도 초과)으로 건너뛴 수. 처리가 밀려 건너뛴 수가 아니다 |
| `product_frames` | 제품이 보여 QI를 돌린 수 = 보낸 `inspect` 수 |
| `defect_frames` | 그중 NG 수 |
| `saved` | 결함 프레임(오버레이) 저장을 **시작한** 수 = `result_id`를 붙여 보낸 수. 저장 실패는 `result_save_error` 등으로 따로 남는다 |
| `products` | 이 연결에서 시작한 면 검사 수 = `done` + `incomplete` |
| `done`, `incomplete` | 완료한 검사 수(같은 면 8장, 앱에 결과를 보냄) · 끊긴 검사 수(8장 전에 다른 면·면 없음(LD 기타장면 포함)·연결 끊김). **미완료가 많으면** PD가 같은 면을 8장 연속 못 잡는 것 — 규칙 완화나 `PD_CONF`·`LD_CONF`를 검토한다 |
| `ms_avg` | 프레임 한 장 평균 ms. decode·ld는 `processed`로, pd는 PD를 돌린 수(`processed − not_scene`)로, qi는 `product_frames`로 나눈다. qi는 타일 하나가 아니라 **프레임 한 장** 기준이다 |
| `bytes` | 받은 바이트 (JPEG) |
| `gap_max_ms` | 프레임 도착 간격의 최대값. 네트워크가 막히면 커진다 (TCP라 손실 대신 멈칫으로 나타난다) |
| `decisions` | 보낸 `inspect`의 판정별 수 {OK, NG} — 합 = `product_frames`, NG = `defect_frames` |
| `rx_to_send_ms` | {avg, max} 프레임을 받은 때부터 그 프레임의 메시지를 보낸 때까지 — detect 안의 지연(처리가 밀린 대기 + 디코딩·LD·PD·QI) |
| `sent`, `send_failed` | 보낸 메시지 수 {searching, inspect, product_end} (연결 직후의 첫 `searching`은 빼고) · 보내기 실패 수 |
| `close` | 끊긴 이유 — `{"by": "client", "code", "reason"}` 앱이 닫음(1000 정상 종료, 1001 떠남, 1005·1006 닫는 코드 없이 끊김 — 네트워크 끊김·강제 종료) · `{"by": "send_failed", "error"}` 메시지를 보내다 실패 · `{"by": "server", "error"}` 처리 중 예외(`error`와 같다) |

**`ws_stats`** (5초마다): `ws_close`와 같은 이름의 **5초 증가분**이다. 더해 `kb_avg`(한 장 평균 KB), `mbps`(받은 속도), `lagged`(처리가 밀려 건너뛴 수 = frames − processed − broken, 처리 중인 장 때문에 ±1), `broken`(= skipped_frames), `total_frames`·`total_processed`(누적). 앱 통신 로그의 5초 요약과 같은 간격이라 같은 시각끼리 맞춰 본다 — 받은 수가 줄고 `gap_max_ms`가 크면 네트워크, 받은 수는 그대로인데 `lagged`·`rx_to_send_ms`가 크면 서버 처리, `send_failed`면 서버 → 앱 구간.

- **처리가 밀려 건너뛴 수** = `frames − processed − skipped_frames`. 실제 처리 속도(fps)는 `processed / duration_s`다. 단 `duration_s`에는 영상이 오지 않은 시간도 들어가므로, 비추는 동안의 속도는 `frames` 행·`inspect_saved`의 `seq` 간격으로 본다.
- 연결 사이에 합칠 때는 평균의 평균을 내지 않는다 — `ms_avg × 횟수`로 합계를 되살려 더한 뒤 나눈다.
- `/predict`의 `ms.ld`·`ms.pd`·`ms.qi`는 모델 락 대기를 포함한다. `/ws`의 `ms`도 같다 (다른 연결·`/predict`와 모델을 나눠 쓴다).
- `/ws`는 OK `inspect`를 한 줄씩 남기지 않는다(초당 10여 개 — 개수는 `ws_stats`·`ws_close`의 `decisions`). 메시지 흐름은 `ws_message`에서 본다.
- 프록시(nginx)의 접속 기록은 `docker compose logs proxy`에만 있다 (파일 없음).

### 4.2 프레임·결과 저장

- `product_frames/<날짜>/<session_id>/<seq 6자리>.jpg`: **제품이 보인 프레임 전부**. 앱이 보낸 JPEG 바이트를 그대로 쓴다. 경로는 `frames.file`·`results.frames_dir`에 남는다. 제품이 안 보인 프레임은 저장하지 않는다.
- 양: 1440×1080 JPEG 한 장 약 0.1~0.3MB면, 앱이 초당 10장을 보내고 제품을 계속 비출 때 스테이션 하나당 시간당 약 4~11GB (추정, PD가 놓친 프레임은 저장하지 않으므로 실제는 그보다 적다). 실제 양은 `GET /storage`에서 본다.
- `results/<날짜>/<result_id>/overlay.jpg`: 그 프레임 위에 결함 상자. 테두리와 글자는 상자 **바깥쪽**에 그린다 (결함이 수십 px로 작아 안쪽에 그리면 가린다).
- `result_id` = `direct_<세션 12자리>-<seq 6자리>`, `product_id` = `direct_<세션 12자리>-p<4자리>`. 앞의 `direct_`는 옛 기록과 이어지도록 남긴 고정 문자열이다 — 앱은 해석하지 않는다.
- 날짜·`ts`는 컨테이너 시간대(Dockerfile `TZ=Asia/Seoul`, `tzdata` 설치)를 따른다.
- **저장된 프레임은 라벨이 아니다.** 라벨은 검사의 피드백(`products.feedback`)이다: `CORRECT` → 판정 그대로, `WRONG` → 반대, 그 밖(`UNSURE`·`NOT_ENTERED`·`NONE`) → 학습에서 뺀다. 가모델의 오탐도 그대로 저장된다.
- **자동 삭제가 없다.** 디스크는 `GET /storage`나 `du -sh logs product_frames frames results db`로 지켜본다.

### 4.3 DB (`db`, PostgreSQL 17)

DB 이름·사용자는 `inspection`, 비밀번호는 `.env`의 `DB_PASSWORD`다. 스키마는 **detect가 기동 때** 없으면 만든다 (`common/db.py`의 `SCHEMA`, `CREATE … IF NOT EXISTS`·`ALTER … ADD COLUMN IF NOT EXISTS`). dashboard는 만들지 않는다. 판정 기록은 detect, 피드백 기록은 dashboard가 쓴다.

| 테이블 | 내용 |
|---|---|
| `stations` | 등록된 스테이션. SQL로 추가한다 (§5.2 ④) |
| `sessions` | `/ws` 연결 하나. `source`(지금은 항상 `direct`), `feedback_mode`(manual/auto), `config`(연결할 때의 판정 설정값·모델 — `main.CONFIG`: `checkpoint`, `ld_conf`, `pd_conf`, `qi_conf`, `inspect_frames`, `defect_min_frames` 등), `stats`(닫을 때의 연결 통계 — `ws_close` 로그와 같은 값, §4.1) |
| `products` | **면 검사 1건**: 시작 때 넣고 끝날 때 채운다. `face`, `decision`(PASS/FAIL, 미완료는 NULL), `ai_decision`(OK/NG), `defect_label`, `frames`, `defect_frames`, `best_seq`, `defect_seqs`, `best_result_id`, `result_ids`, `threshold`, `checkpoint`, `end_reason`(`done`/`incomplete`/`disconnect`), `feedback`(CORRECT/WRONG/UNSURE/NOT_ENTERED/NONE), `feedback_at`. `ended_at`이 NULL이면 진행 중이거나 서버가 기록 중 멈춘 검사다. `GET /products`는 기본으로 `decision`이 있는 행만 준다 |
| `frames` | **제품 프레임 하나**: (`session_id`, `seq`), `product_id`, `ts`, `decision`, `score`, `defect_label`, `products`(PD 상자), `detections`, `frame_size`, `file`(사진 경로), `result_id`. 스테이션 하나당 초당 약 10행 |
| `feedback_log` | 피드백 변경 한 줄: `product_id`, `before`, `after`, `source`(live/history), `device`, `changed_at` |
| `results` | **저장한 결함 프레임 하나** (1초에 1장): `status`(`done`), `decision`(NG), `defect_label`, `score`, `scores`(`[score]`), `threshold`, `detections`, `frame_size`, `checkpoint`, `frames_dir`(사진 경로), `overlay_path`, `attempt`(그 연결의 `seq`), `captured_at` = `result_at` |
| `decisions`, `alerts` | 옛 데이터 보존용 — 지금 코드는 쓰지 않는다. `sessions.client`, `products.faces`·`faces_seen`·`complete`도 옛 행에만 값이 있다 |

- 행은 파일(사진·오버레이)을 쓴 뒤에 넣는다. 그래서 조회에 행이 보이면 이미지도 있다.
- 기간을 길게 볼 때는 `checkpoint`(모델)와 `sessions.config`(설정값)로 나눠 본다. `config`가 NULL인 옛 세션도 있다.
- DB에 직접 들어가기: `docker exec -it db psql -U inspection -d inspection` (컨테이너 안 접속은 비밀번호를 묻지 않는다).

```bash
# 오늘 스테이션별 저장된 결함 프레임 수
docker exec db psql -U inspection -d inspection -c "
SELECT station_id, decision, count(*) FROM results
WHERE status = 'done' AND station_id IS NOT NULL AND captured_at >= current_date
GROUP BY station_id, decision ORDER BY station_id, decision;"

# 한 스테이션의 최근 결함 프레임 20건
docker exec db psql -U inspection -d inspection -c "
SELECT result_id, captured_at, decision, defect_label, round(score::numeric, 3) AS score, frames_dir
FROM results WHERE station_id = 'ST-02' ORDER BY captured_at DESC LIMIT 20;"

# 결함 종류별 개수 (NG)
docker exec db psql -U inspection -d inspection -c "
SELECT defect_label, count(*) FROM results
WHERE status = 'done' AND decision <> 'OK' GROUP BY defect_label ORDER BY count(*) DESC;"
```

- 저장은 1초에 1장으로 솎아낸 것이라, 위 개수는 "결함이 보인 프레임 수"가 아니다 (그건 `ws_close.defect_frames`, 또는 `frames`에서 `decision <> 'OK'`).

```bash
# 오늘 면 검사 판정·피드백 집계 (decision이 비어 있는 줄 = 미완료 검사)
docker exec db psql -U inspection -d inspection -c "
SELECT station_id, face, decision, feedback, count(*) FROM products
WHERE started_at >= current_date GROUP BY 1, 2, 3, 4 ORDER BY 1, 2, 3, 4;"

# 학습 라벨이 있는 검사 (맞음·틀림)와 그 사진 수
docker exec db psql -U inspection -d inspection -c "
SELECT p.product_id, p.decision, p.feedback, count(f.file) AS photos FROM products p
JOIN frames f USING (product_id) WHERE p.feedback IN ('CORRECT', 'WRONG')
GROUP BY 1, 2, 3 ORDER BY p.product_id DESC LIMIT 20;"

# 설정값별 건수 (면 검사 장수·결함 기준·LD/PD/QI 기준값이 바뀐 기간 나누기)
docker exec db psql -U inspection -d inspection -c "
SELECT s.config->>'inspect_frames' AS inspect, s.config->>'defect_min_frames' AS defect_min,
       s.config->>'ld_conf' AS ld_conf, s.config->>'pd_conf' AS pd_conf, s.config->>'qi_conf' AS qi_conf,
       min(p.started_at)::date AS first_day, count(*) FROM products p JOIN sessions s USING (session_id)
GROUP BY 1, 2, 3, 4, 5 ORDER BY first_day;"

# 최근 연결 10개의 통계 (받은 수·처리 수·밀림·제품 프레임·평균 ms)
docker exec db psql -U inspection -d inspection -c "
SELECT session_id, station_id, opened_at, stats->>'duration_s' AS sec, stats->>'frames' AS frames,
       stats->>'processed' AS processed, (stats->>'frames')::int - (stats->>'processed')::int - (stats->>'skipped_frames')::int AS lagged,
       stats->>'product_frames' AS product_frames, stats->'ms_avg' AS ms_avg, stats->>'error' AS error
FROM sessions WHERE stats IS NOT NULL ORDER BY opened_at DESC LIMIT 10;"
```

### 4.4 실기기 시험 뒤 DB 확인

앱(ST-02)으로 시험한 뒤 DB에 값이 맞게 들어갔는지 본다. 모두 조회만 한다. **연결 통계(`sessions.stats`)는 연결이 닫힐 때 기록된다** — 폰 앱에서 검사 마감을 누르거나 앱을 끈 뒤에 본다 (앱이 켜져 있으면 HMD를 꺼도 연결은 그대로다).

**① 연결(세션)** — `mode`는 앱 M-01에서 고른 값, `inspect`·`defect_min`·`pd_conf`·`qi_conf`는 설정값(`main.CONFIG`). `done`·`incomplete`는 완료·끊긴 면 검사 수 — 미완료가 완료보다 훨씬 많으면 PD가 같은 면을 8장 연속 못 잡는 것이다. 닫힌 연결은 `closed`와 통계가 차 있다. `ms_avg` 합이 약 100ms 미만이어야 초당 10장을 처리한다.

```bash
docker exec -i db psql -U inspection -d inspection <<'SQL'
SELECT session_id, feedback_mode AS mode,
       to_char(opened_at AT TIME ZONE 'Asia/Seoul', 'MM-DD HH24:MI:SS') AS opened,
       to_char(closed_at AT TIME ZONE 'Asia/Seoul', 'HH24:MI:SS') AS closed,
       config->>'inspect_frames' AS inspect, config->>'defect_min_frames' AS defect_min,
       config->>'pd_conf' AS pd_conf, config->>'qi_conf' AS qi_conf,
       stats->>'frames' AS recv, stats->>'processed' AS proc, stats->>'product_frames' AS pfr,
       stats->>'done' AS done, stats->>'incomplete' AS incomplete, stats->>'saved' AS saved, stats->'ms_avg' AS ms_avg, stats->>'error' AS error
FROM sessions WHERE station_id = 'ST-02' ORDER BY opened_at DESC LIMIT 10;
SQL
```

**② 면 검사 (최근 20건)** — 완료(`end` `done`)는 `frames` 8·`decision` 있음, 미완료(`incomplete`·`disconnect`)는 `frames` 1~7·`decision` 비어 있음. 한 면을 오래 비추면 같은 면 `done`이 여러 건 이어진다. `best_seq`는 앱 카드 사진의 프레임. `feedback`은 수동 모드면 누르기 전 `NOT_ENTERED`, 자동 모드면 `NONE`.

```bash
docker exec -i db psql -U inspection -d inspection <<'SQL'
SELECT product_id, to_char(started_at AT TIME ZONE 'Asia/Seoul', 'MM-DD HH24:MI:SS') AS started,
       round(extract(epoch FROM ended_at - started_at)::numeric, 1) AS sec, face, end_reason AS end,
       decision, ai_decision AS ai, defect_label AS label, frames, defect_frames AS dfr, best_seq,
       feedback_mode AS mode, feedback,
       to_char(feedback_at AT TIME ZONE 'Asia/Seoul', 'HH24:MI:SS') AS fb_at, jsonb_array_length(coalesce(result_ids, '[]')) AS saved
FROM products WHERE station_id = 'ST-02' ORDER BY started_at DESC LIMIT 20;
SQL
```

**③ 피드백 변경 기록** — 최근 검사 카드(M-07)에서 누른 것은 `source` live, 이력(M-05)에서 바꾼 것은 history. 같은 값을 다시 누르면 남지 않는다.

```bash
docker exec -i db psql -U inspection -d inspection <<'SQL'
SELECT l.product_id, to_char(l.changed_at AT TIME ZONE 'Asia/Seoul', 'MM-DD HH24:MI:SS') AS changed,
       l.before, l.after, l.source, l.device, p.feedback AS now
FROM feedback_log l JOIN products p USING (product_id)
WHERE p.station_id = 'ST-02' ORDER BY l.id DESC LIMIT 20;
SQL
```

**④ 일관성 검사 — 모두 0이어야 한다.** 01은 앱이 연결된 채 제품을 비추는 중이면 1이 될 수 있고, 19는 오류로 끝난 연결 수(①의 `error`를 본다).

```bash
docker exec -i db psql -U inspection -d inspection <<'SQL'
WITH p AS (SELECT * FROM products WHERE station_id = 'ST-02'),
f AS (SELECT product_id, count(*) AS n, count(*) FILTER (WHERE decision <> 'OK') AS nd,
             count(*) FILTER (WHERE file IS NULL) AS nofile,
             count(*) FILTER (WHERE result_id IS NOT NULL AND decision = 'OK') AS ok_with_result
      FROM frames GROUP BY product_id),
s AS (SELECT * FROM sessions WHERE station_id = 'ST-02' AND stats IS NOT NULL)
SELECT '01 끝나지 않은 검사 (ended_at 비어 있음)' AS 검사, count(*) AS 문제 FROM p WHERE ended_at IS NULL
UNION ALL SELECT '02 검사 프레임 수 ≠ frames 행 수', count(*) FROM p LEFT JOIN f USING (product_id)
  WHERE p.ended_at IS NOT NULL AND p.frames <> coalesce(f.n, 0)
UNION ALL SELECT '03 결함 프레임 수 ≠ frames 의 결함(OK 아님) 행 수', count(*) FROM p LEFT JOIN f USING (product_id)
  WHERE p.ended_at IS NOT NULL AND p.defect_frames <> coalesce(f.nd, 0)
UNION ALL SELECT '04 사진 경로 없는 프레임 (사진 저장 실패)', coalesce(sum(f.nofile), 0) FROM f JOIN p USING (product_id)
UNION ALL SELECT '05 OK 프레임에 result_id', coalesce(sum(f.ok_with_result), 0) FROM f JOIN p USING (product_id)
UNION ALL SELECT '06 판정 규칙 위반 (FAIL↔ai OK, PASS↔ai 결함)', count(*) FROM p
  WHERE (decision = 'FAIL' AND ai_decision = 'OK') OR (decision = 'PASS' AND ai_decision <> 'OK')
UNION ALL SELECT '07 결함 근거 없음 (FAIL 인데 결함 프레임이 설정 기준 미만)', count(*) FROM p JOIN sessions ss USING (session_id)
  WHERE p.decision = 'FAIL' AND p.defect_frames < coalesce((ss.config->>'defect_min_frames')::int, 2)
UNION ALL SELECT '08 best_result_id 가 result_ids 에 없음', count(*) FROM p
  WHERE best_result_id IS NOT NULL AND NOT (coalesce(result_ids, '[]') ? best_result_id)
UNION ALL SELECT '09 result_ids 중 results 에 없는 것', count(*) FROM p, jsonb_array_elements_text(coalesce(p.result_ids, '[]')) r(id)
  WHERE NOT EXISTS (SELECT 1 FROM results x WHERE x.result_id = r.id)
UNION ALL SELECT '10 완료 검사 장수 ≠ 설정 (done 인데 frames ≠ inspect_frames)', count(*) FROM p JOIN sessions ss USING (session_id)
  WHERE p.end_reason = 'done' AND p.frames <> (ss.config->>'inspect_frames')::int
UNION ALL SELECT '11 판정 유무 ≠ 끝난 이유 (done 인데 판정 없음 · 미완료인데 판정 있음)', count(*) FROM p
  WHERE p.face IS NOT NULL AND p.ended_at IS NOT NULL AND (p.decision IS NOT NULL) <> (p.end_reason = 'done')
UNION ALL SELECT '11b 대표 프레임이 그 검사의 frames 에 없음 (best_seq)', count(*) FROM p
  WHERE p.best_seq IS NOT NULL AND NOT EXISTS (SELECT 1 FROM frames x WHERE x.product_id = p.product_id AND x.seq = p.best_seq)
UNION ALL SELECT '12 피드백 초기값 틀림 (변경 기록 없는 검사)', count(*) FROM p
  WHERE NOT EXISTS (SELECT 1 FROM feedback_log l WHERE l.product_id = p.product_id)
    AND p.ended_at IS NOT NULL AND p.feedback <> CASE p.feedback_mode WHEN 'manual' THEN 'NOT_ENTERED' ELSE 'NONE' END
UNION ALL SELECT '13 피드백 값 ≠ 마지막 변경 기록', count(*) FROM p
  JOIN LATERAL (SELECT after FROM feedback_log l WHERE l.product_id = p.product_id ORDER BY l.id DESC LIMIT 1) last ON true
  WHERE p.feedback <> last.after
UNION ALL SELECT '14 연결 설정값 없음 (config 비어 있음)', count(*) FROM sessions WHERE station_id = 'ST-02' AND config IS NULL
UNION ALL SELECT '15 닫힌 연결인데 통계 없음 (stats 비어 있음)', count(*) FROM sessions
  WHERE station_id = 'ST-02' AND closed_at IS NOT NULL AND stats IS NULL
UNION ALL SELECT '16 통계 검사 수 ≠ products 행 수', count(*) FROM s
  WHERE (s.stats->>'products')::int <> (SELECT count(*) FROM products x WHERE x.session_id = s.session_id)
UNION ALL SELECT '16b 통계 완료 수 ≠ done 행 수', count(*) FROM s
  WHERE s.stats ? 'done' AND (s.stats->>'done')::int <> (SELECT count(*) FROM products x WHERE x.session_id = s.session_id AND x.end_reason = 'done')
UNION ALL SELECT '17 통계 제품 프레임 수 ≠ frames 행 수', count(*) FROM s
  WHERE (s.stats->>'product_frames')::int <> (SELECT count(*) FROM frames x WHERE x.session_id = s.session_id)
UNION ALL SELECT '17b 통계 결함 프레임 수 ≠ frames 의 결함(OK 아님) 행 수', count(*) FROM s
  WHERE (s.stats->>'defect_frames')::int <> (SELECT count(*) FROM frames x WHERE x.session_id = s.session_id AND x.decision <> 'OK')
UNION ALL SELECT '18 통계 저장 수 ≠ results 행 수', count(*) FROM s
  WHERE (s.stats->>'saved')::int <> (SELECT count(*) FROM results x WHERE x.session_id = s.session_id)
UNION ALL SELECT '19 연결 오류로 끝남 (stats.error)', count(*) FROM s WHERE s.stats->>'error' IS NOT NULL;
SQL
```

- 옛 기록이 섞인 스테이션이면 14·15 등이 옛 세션 때문에 0이 아닐 수 있다. 그때는 `p`·`s`에 `AND opened_at >= '<시험한 날>'`처럼 기간을 더해 본다.

**⑤ 사진·오버레이 파일 대 DB 행** — 연결마다 사진 장수 = DB 행 수, 오버레이 개수 = DB 행 수.

```bash
D=$(TZ=Asia/Seoul date +%F)   # 시험한 날이 오늘이 아니면 D=2026-12-21 처럼 직접 넣는다
for dir in product_frames/$D/*/; do
  s=$(basename "$dir")
  echo "$s  사진 $(ls "$dir" | wc -l)장 · DB $(docker exec db psql -U inspection -d inspection -tAc "SELECT count(*) FROM frames WHERE file LIKE '$D/$s/%'")행"
done
echo "오버레이 $(find results/$D -name overlay.jpg 2>/dev/null | wc -l)개 · DB $(docker exec db psql -U inspection -d inspection -tAc "SELECT count(*) FROM results WHERE overlay_path IS NOT NULL AND (captured_at AT TIME ZONE 'Asia/Seoul')::date = '$D'")행"
```

**⑥ 기록 오류 로그** — 0이어야 한다.

```bash
D=$(TZ=Asia/Seoul date +%F)   # ⑤와 같은 날짜
grep -cE '"event": "(db_error|frame_save_error|result_save_error|write_error|write_timeout)"' logs/detect/$D.jsonl
```

**⑦ 서버 도착 속도** — `frames.seq`는 받은 순번이라 연결마다 제품 프레임의 첫·끝 순번과 시각으로 도착 속도(`recv_fps`)를 잰다. 비추지 않은 시간이 섞이면 낮게 나오므로 계속 비춘 시험에서 본다. 앱이 HMD 송출 그대로 보내면 약 10. 아래 두 번째 표는 면별 완료·미완료 수.

```bash
docker exec -i db psql -U inspection -d inspection <<'SQL'
SELECT f.session_id, count(*) AS frames, max(seq) - min(seq) + 1 AS recv,
       round(((max(seq) - min(seq)) / nullif(extract(epoch FROM max(ts) - min(ts)), 0))::numeric, 1) AS recv_fps,
       round((count(*) / nullif(extract(epoch FROM max(ts) - min(ts)), 0))::numeric, 1) AS product_fps
FROM frames f JOIN sessions s USING (session_id) WHERE s.station_id = 'ST-02'
GROUP BY f.session_id HAVING count(*) >= 20 ORDER BY max(ts) DESC LIMIT 10;
SELECT face, count(*) FILTER (WHERE end_reason = 'done') AS done,
       count(*) FILTER (WHERE end_reason IN ('incomplete', 'disconnect')) AS incomplete,
       count(*) FILTER (WHERE decision = 'FAIL') AS fail
FROM products WHERE station_id = 'ST-02' AND face IS NOT NULL GROUP BY face ORDER BY face;
SQL
```

---

## 5. 배포

평소에는 **§5.1**만 쓴다 — 코드를 받아 이미지를 다시 빌드하고, 바뀐 컨테이너만 새로 만든다. 새 서버는 §5.2, 데이터까지 지우고 처음부터는 §5.3. 옛 `a4-*` 컨테이너가 돌던 서버는 먼저 §5.4를 한 번 한다.

**전제**

- 호스트: CUDA 13을 지원하는 NVIDIA 드라이버, NVIDIA Container Toolkit, Docker Compose v2 (`docker compose version` — `docker-compose`가 아니라 `docker compose`). 없으면 OS 패키지 `docker-compose-plugin`을 설치한다.
- 빌드에 pip(PyPI)와 apt 접근이 필요하다 (detect는 `mirror.kakao.com`을 쓴다 — gpudev DNS가 archive.ubuntu.com을 접속 안 되는 주소로 알려 주기 때문, `detect/Dockerfile`). `postgres:17`, `nginx:1.27-alpine`, `pytorch/pytorch:2.10.0-cuda13.0-cudnn9-devel`, `python:3.12-slim` 이미지를 받을 수 있어야 한다.
- 명령은 전부 프로젝트 폴더에서 실행한다 (`docker compose`가 그 폴더의 `compose.yaml`·`.env`를 읽는다).

### 5.1 코드·설정값이 바뀌었을 때 (업데이트)

코드는 **빌드할 때 이미지에 복사된다.** 파일을 바꿔도 다시 빌드하고 컨테이너를 새로 만들기 전에는 옛 코드로 돈다 (`docker compose restart`도 옛 이미지 그대로). 설정값(§3.5)도 코드라 같다.

- 되돌리려면 옛 코드를 받아(예: `git checkout <커밋>`) 같은 절차를 밟는다.
- DB·사진·로그는 그대로 둔다. 새 테이블·열은 detect가 기동 때 스스로 더한다 — 따로 마이그레이션하지 않는다.

```bash
# 1. 코드 받기 — 서비스는 계속 돈다
cd /home/admin/odServer   # 프로젝트 폴더 = 저장소의 server/ 폴더
git pull
git diff --stat ORIG_HEAD HEAD -- .   # 이번에 바뀐 파일
```

| 바뀐 곳 | 할 일 |
|---|---|
| `common/`, `detect/`, `dashboard/`, `compose.yaml` | 아래 2·3 |
| `proxy/nginx.conf` | §6.4 |
| 문서(`*.md`)·`tools/`만 | 1만 (다시 띄울 것 없음) |

```bash
# 2. 빌드 — 서비스는 계속 돈다. "BUILD OK" 가 안 나오면 여기서 멈춘다 (옛 컨테이너가 그대로 돈다)
ok=0; docker compose build && ok=1 && for s in detect dashboard; do
  diff <(docker run --rm --entrypoint sh edge-$s -c 'sha256sum *.py' | sort -k2) \
       <( (cd common && sha256sum *.py; cd ../$s && sha256sum *.py) | sort -k2 ) >/dev/null \
    || { echo "[멈춤] $s 이미지 안 코드가 지금 코드와 다르다"; ok=0; }
done; [ "$ok" = 1 ] && echo "BUILD OK — 이미지 안 코드 = 지금 코드"
```

```bash
# 3. 바뀐 컨테이너만 새로 만든다 — detect는 모델을 읽는 동안(수십 초) 판정이 끊긴다. 앱은 스스로 다시 연결한다
docker compose up -d
timeout 180 sh -c 'until curl -sf -o /dev/null localhost:8000/docs; do sleep 2; done' \
  && curl -sf -o /dev/null localhost:8000/storage && echo "detect·dashboard ready" \
  || docker compose logs --tail 30 detect dashboard
docker compose logs detect 2>&1 | grep -E '"event": "(startup|db_ready)"' | tail -n 2
#   기대: startup (pd_conf·qi_conf 등 지금 설정값) 다음 db_ready
docker compose ps
#   기대: proxy, detect, dashboard, db 모두 Up (db 는 healthy)
docker image prune -f   # 태그가 떨어진 옛 이미지 정리
```

- `docker compose up -d`는 이미지나 `compose.yaml` 설정이 바뀐 컨테이너만 새로 만든다. dashboard만 바뀌었으면 판정은 끊기지 않는다.
- `--no-cache`는 쓰지 않는다. Dockerfile이 패키지(apt·pip)를 먼저 깔고 코드(`*.py`)를 마지막에 복사하므로, 코드만 바뀌면 패키지 층은 캐시를 쓴다. `Dockerfile`·`requirements.txt`가 바뀌면 바뀐 층부터 알아서 다시 만든다.
- 서버와 함께 바뀐 앱(모바일·HMD)은 따로 새로 설치한다. 동작 확인이 필요하면 §5.2 ⑥에서 필요한 부분만 돌린다.

### 5.2 처음 설치 (①~⑥)

단계마다 블록을 붙여 넣고 `기대`가 나오면 다음으로 간다. 확인이 실패하면 `[멈춤]` 줄이 찍힌다.

| 단계 | 하는 일 |
|---|---|
| ① 준비 | 코드 받기, `.env`(DB 비밀번호), 모델 확인 |
| ② 빌드 | 이미지 캐시 없이 빌드, 이미지 안 코드 확인 |
| ③ 띄우기 | 컨테이너 4개 기동, 기동 확인 |
| ④ 스테이션 등록 | ST-01, ST-02 |
| ⑤ 설치 확인 | 테이블·마운트·경로 확인 |
| ⑥ 동작 확인 | 사진·예외·`/ws`·저장·조회·속도 시험 |

### ① 준비

```bash
# 처음이면 저장소를 받는다 — 그 server/ 폴더가 프로젝트 폴더다. 경로는 서버에 맞게 바꾼다
#   git clone <저장소 주소> /home/admin/tacit && ln -s /home/admin/tacit/server /home/admin/odServer
cd /home/admin/odServer
git pull
read -rsp "새 DB 비밀번호 (영문·숫자): " P < /dev/tty; echo
[[ "$P" =~ ^[A-Za-z0-9]+$ ]] && printf 'DB_PASSWORD=%s\n' "$P" > .env && chmod 600 .env && unset P && echo ".env OK" \
  || echo "[멈춤] 비밀번호가 비었거나 영문·숫자가 아닌 문자가 있다 — @ : / 등은 DB 접속 주소를 깨뜨린다. 다시"
#   모델 — 파일명은 common/model_files.py. 없으면: cp <모델 위치>/<파일명>.pt <파일명>.json models/
for m in $(grep -o 'yolo_[a-z_]*_[0-9]*\.pt' common/model_files.py); do
  ls -l "models/$m" "models/${m%.pt}.json" || echo "[멈춤] models/$m 또는 .json 없음"
done
docker compose config --quiet && echo "compose OK"
```

- `.env`는 `DB_PASSWORD=…` 한 줄이다. git에 들어가지 않는다 (저장소 `.gitignore`). 비밀번호는 이 파일에만 있다 — 잃어버리면 DB에 붙을 수 없으니 따로 보관한다.
- `.env`가 없거나 `DB_PASSWORD`가 비면 `docker compose`가 `server/.env 에 DB_PASSWORD 가 없다`로 멈춘다.
- ⑥ 시험에 쓸 자료: `samples/`에 제품 사진 몇 장(.jpg), `videos/`에 제품을 찍은 영상.

### ② 빌드

```bash
docker compose build --no-cache
for s in detect dashboard; do
  diff <(docker run --rm --entrypoint sh edge-$s -c 'sha256sum *.py' | sort -k2) \
       <( (cd common && sha256sum *.py; cd ../$s && sha256sum *.py) | sort -k2 ) >/dev/null \
    && echo "$s BUILD OK" || echo "[멈춤] $s 빌드 실패 또는 이미지 안 코드가 다르다"
done
```

- detect 빌드 로그에 `Downloading torch-`가 없어야 한다 (베이스 이미지의 torch를 쓴다). `libGL` ImportError면 Dockerfile의 libgl1 설치가 빠진 것.

### ③ 띄우기

```bash
docker compose up -d
#   db 가 healthy 가 된 뒤 detect·dashboard 가 뜬다. detect 는 모델을 읽고 예열한 뒤 요청을 받는다
timeout 180 sh -c 'until curl -sf -o /dev/null localhost:8000/docs; do sleep 2; done' && echo "detect ready" \
  || { docker compose logs --tail 30 detect; echo "[멈춤] detect 가 3분 안에 뜨지 않았다 (GPU·모델·DB 확인)"; }
curl -sf localhost:8000/health && curl -sf -o /dev/null localhost:8000/storage && echo "proxy·dashboard ready"
docker compose logs detect 2>&1 | grep -E '"event": "(startup|db_ready)"' | tail -n 2
#   기대: startup (checkpoint "yolo_labelling_decision_model_…pt@…|yolo_product_detection_model_…pt@…|yolo_quality_inspection_model_…pt@…",
#         ld_classes 2개, pd_classes 3개, qi_classes 18개, ld_conf 0.5, pd_conf 0.25, qi_conf 0.25) 다음 db_ready
```

- detect는 기동 때 LD·PD·QI를 한 번씩 돌린다(예열). LD 모델에 `detect.LD_CLASS`(`0_검수장면`)가 없으면 여기서 `KeyError`로 멈춘다. **GPU가 안 보이면 여기서 기동이 멈추고** 로그에 CUDA 장치 오류가 남는다 — CPU로 조용히 돌지 않게 했다. 멈추면 `restart`가 계속 다시 띄우므로 `docker compose logs detect`로 원인을 본다.
- `FileNotFoundError: models/…pt`면 ①의 모델 파일을 확인한다. 테이블은 detect가 기동하며 만든다 — `/docs`가 열리면 테이블이 있다.
- `startup`만 반복되고 `db_ready`가 없으면 DB 접속 실패다 (`.env` 비밀번호와 DB를 만들 때의 비밀번호가 다르면 이렇다 — §8).

### ④ 스테이션 등록

```bash
#   ST-01: 서버 시험용 (⑥이 쓴다). ST-02: 모바일 앱용 (API.md §2.1)
docker exec db psql -U inspection -d inspection -c "INSERT INTO stations (station_id, name) VALUES ('ST-01', '1번 스테이션'), ('ST-02', '2번 스테이션');"
docker exec db psql -U inspection -d inspection -tAc "SELECT string_agg(station_id, ' ' ORDER BY station_id) FROM stations"
#   기대: ST-01 ST-02
```

### ⑤ 설치 확인

```bash
docker exec db psql -U inspection -d inspection -tAc "SELECT string_agg(table_name, ' ' ORDER BY table_name) FROM information_schema.tables WHERE table_schema = 'public'"
#   기대: alerts decisions feedback_log frames products results sessions stations
docker inspect detect --format '{{range .Mounts}}{{.Destination}} {{end}}'
#   기대: /app/models /app/logs /app/product_frames /app/results (순서는 다를 수 있다)
docker inspect dashboard --format '{{range .Mounts}}{{.Destination}} {{end}}'
#   기대: /app/models /app/logs /app/detect_logs /app/product_frames /app/results /app/frames
for p in health docs storage classes "products?station=ST-02&limit=1" summary stats; do
  printf '%-30s %s\n' "/$p" "$(curl -s -o /dev/null -w '%{http_code}' "localhost:8000/$p")"
done
curl -s -o /dev/null -w "/nope                          %{http_code}\n" localhost:8000/nope
#   기대: 모두 200, /nope 만 404
docker compose ps
#   기대: proxy, detect, dashboard, db 모두 Up (db 는 healthy)
docker image prune -f
```

- 방화벽은 §7.

### ⑥ 동작 확인

모두 프록시(`localhost:8000`)를 거친다 — 앱과 같은 길이다.

**사진 1장, 속도**

```bash
D=$(TZ=Asia/Seoul date +%F)
#   파일명에 공백이 있을 수 있어 $IMG 는 항상 따옴표로 감싼다
IMG=$(ls samples/*.jpg | head -1); echo "$IMG"
curl -s -F "file=@$IMG" localhost:8000/predict | python3 -c "
import sys, json; r = json.load(sys.stdin)
print(len(r['products']), r['decision'], r['defect_label'], [(d['label'], round(d['conf'], 2)) for d in r['detections']], round(r['score'], 3), r['threshold'])"
#   기대: 제품 상자 개수 ≥ 1, decision, defect_label, 결함 목록, 점수, 0.25 (가모델이라 결함 결과 자체는 맞지 않을 수 있다)
#   KeyError가 나면 422다 — LD가 기타장면으로 봤거나 PD가 제품을 못 찾은 것이니 다른 사진으로 바꾼다
for i in 1 2 3; do curl -s -o /dev/null -F "file=@$IMG" localhost:8000/predict; done
grep '"event": "predict"' logs/detect/$D.jsonl | tail -n 3 | python3 -c "
import sys, json
for l in sys.stdin: r = json.loads(l); print(r['image_size'], r['ms'])"
#   ms.ld = LD 시간(큰 프레임을 줄이는 시간 포함, 1080p 약 6ms · 4K 약 18ms), ms.pd = PD 시간,
#   ms.qi = 사진 1장 QI 시간 (타일 수에 비례).
#   /ws는 프레임마다 decode + ld + pd + qi를 차례로 한다 — 합이 약 100ms를 넘으면 앱이 보내는 초당 10장을 처리하지 못한다
```

**예외·동시 요청**

```bash
head -c $(( $(stat -c%s "$IMG") / 2 )) "$IMG" > trunc.jpg
curl -s -o /dev/null -w "%{http_code}\n" -F file=@trunc.jpg localhost:8000/predict
#   기대: 400
docker exec detect python -c "from PIL import Image; Image.new('1', (14000, 14000)).save('/tmp/bomb.png'); Image.new('RGB', (1920, 1080)).save('/tmp/black.jpg')"
docker cp detect:/tmp/bomb.png bomb.png; docker cp detect:/tmp/black.jpg black.jpg
curl -s -w " %{http_code}\n" -F file=@bomb.png localhost:8000/predict
#   기대: {"detail":"이미지 해상도가 너무 큽니다."} 400
curl -s -w " %{http_code}\n" -F file=@black.jpg localhost:8000/predict
#   기대: {"detail":"검수 장면이 아닙니다."} 422 (LD가 검은 화면을 기타장면으로 본다)
for i in 1 2 3 4 5; do curl -s -o /dev/null -w "%{http_code} %{time_total}s\n" -F "file=@$IMG" localhost:8000/predict & done; wait
#   기대: 5건 모두 200
# /ws 깨진 프레임: 이미지 아님 → 해상도 초과 → 검은 화면 (프록시 경유)
docker exec -i detect python - <<'EOF'
import asyncio, io, websockets
from PIL import Image
buf = io.BytesIO(); Image.new("1", (14000, 14000)).save(buf, "PNG"); bomb = buf.getvalue()
buf = io.BytesIO(); Image.new("RGB", (640, 480)).save(buf, "JPEG"); black = buf.getvalue()
async def main():
    async with websockets.connect("ws://proxy:8000/ws") as ws:
        print(await ws.recv())
        for frame in (b"not an image", bomb, black):
            await ws.send(frame); await asyncio.sleep(0.5)
        print(await asyncio.wait_for(ws.recv(), 10))
asyncio.run(main())
EOF
#   기대: {"state": "searching"} 다음 {"state": "searching", "reason": "not_inspect_scene"}
# 스테이션 검증
docker exec -i detect python - <<'EOF'
import asyncio, websockets
async def main():
    for q in ("?station=NOPE", "?station=", "?station=ST-01&mode=bad", "", "?station=ST-01"):
        try:
            async with websockets.connect("ws://proxy:8000/ws" + q) as ws:
                print(repr(q), await ws.recv())
        except websockets.ConnectionClosed as e:
            print(repr(q), "closed", e.rcvd.code if e.rcvd else None)
asyncio.run(main())
EOF
#   기대: '?station=NOPE' closed 4403 / '?station=' closed 4403 / '…mode=bad' closed 4422 / '' {"state": "searching"} / '?station=ST-01' {"state": "searching"}
tail -n 20 logs/detect/$D.jsonl
#   기대: predict 400(unreadable_image, too_large)·422(not_inspect_scene)·200(decision 포함), ws_open → ws_close(skipped_frames 2), ws_rejected ×3. ts가 +09:00
```

**`/ws` 연속 프레임, 저장, 조회**

```bash
# 사진마다 10장(제품 비춤) + 검은 프레임 30장(치움)을 10fps로 보낸다
docker run --rm --network host -v $PWD/samples:/samples:ro -v $PWD/stream_out/photos:/out \
  edge-detect sh -c 'ls /samples/*.jpg | head -3 | tr "\n" "\0" | xargs -0 python stream_client.py --out /out'
#   기대: searching → inspect … → searching (not_inspect_scene) → … 사진마다. 같은 사진 10장이라 inspect가 같은 판정.
#         사진 10장 중 8장째에 product_end. NG 사진은 1초에 1장꼴로 result_id. OK는 "inspect OK ×N" 한 줄.
#         끝에 "요약: inspect N (OK a / NG c), 저장 m". 오버레이는 stream_out/photos/NNN_<decision>_<result_id>.jpg
grep inspect_saved logs/detect/$D.jsonl | tail -n 3
ls product_frames/$D/ results/$D/
#   기대: product_frames/$D/<session_id>/ 에 제품 프레임 사진, 저장마다 results/$D/<result_id>/overlay.jpg
grep '"event": "ws_close"' logs/detect/$D.jsonl | tail -n 1
#   기대: product_frames = 요약의 inspect 수, saved = 요약의 저장 수, error null
RID=$(grep inspect_saved logs/detect/$D.jsonl | tail -n 1 | python3 -c "import sys,json; print(json.loads(sys.stdin.read())['result_id'])"); echo $RID
curl -s localhost:8000/results/$RID; echo
#   기대: "status": "done", "scores": [score], detections·frame_size·overlay_url 있음, "alert": null
curl -s -o /dev/null -w "%{http_code} %{content_type}\n" localhost:8000/results/$RID/overlay
curl -s -o /dev/null -w "%{http_code}\n" localhost:8000/results/nope
#   기대: 200 image/jpeg / 404
PID=$(docker exec db psql -U inspection -d inspection -tAc "SELECT product_id FROM products WHERE decision IS NOT NULL ORDER BY started_at DESC LIMIT 1"); echo $PID
curl -s "localhost:8000/products/$PID" | python3 -c "import sys,json; p=json.load(sys.stdin); print(p['face'], p['decision'], p['frames'], p['best_seq'])"
curl -s -o /dev/null -w "%{http_code} %{content_type}\n" "localhost:8000/products/$PID/frames/$(curl -s "localhost:8000/products/$PID" | python3 -c 'import sys,json; print(json.load(sys.stdin)["best_seq"])').jpg?overlay=1"
#   기대: 면 · PASS/FAIL · 8 · 대표 seq / 200 image/jpeg
#   오버레이를 열어 작은 결함이 빨간 테두리·글자에 가려지지 않았는지 눈으로 본다 (테두리·글자는 상자 바깥)
#   결함 사진이 없어 저장이 하나도 없으면 RID가 비어 있다 — 결함이 나오는 사진을 samples/에 넣는다
```

**처리 속도**

```bash
docker run --rm --network host -v $PWD/videos:/videos:ro edge-detect sh -c 'python stream_client.py /videos/*'
grep '"event": "ws_close"' logs/detect/$D.jsonl | tail -n 1 | python3 -c "
import sys, json; c = json.loads(sys.stdin.read())
print('fps', round(c['processed'] / c['duration_s'], 1), '밀림', c['frames'] - c['processed'] - c['skipped_frames'], 'ms_avg', c['ms_avg'])"
#   기록: 영상 해상도별 fps·밀림·ms_avg.
#   ms_avg.decode + ld + pd + qi가 약 100ms를 넘으면 제품을 비추는 동안 초당 10장을 처리하지 못한다
#   inspect가 한 번도 안 나오면 PD가 영상에서 제품을 못 찾는 것이다
```

**확인이 끝나면** 시험 파일을 지운다.

```bash
rm -f trunc.jpg bomb.png black.jpg
```

- 시험 결과(`stream_out/`)도 필요 없으면 지운다.
- ST-01 결과는 DB·`product_frames/`·`results/`에 남는다. 앱(ST-02) 기록과는 `station_id`로 나뉜다.

### 5.3 전부 지우고 다시 설치 — 한 번에 (데이터 영구 삭제)

아래 블록 **전체를 한 번에 붙여 넣는다.** 하나의 `bash -euo pipefail`로 돌아 **오류나 `[멈춤]`이 나면 그 자리에서 멈춘다.** 빌드에서 멈추면 아무것도 지우지 않은 채 옛 서비스가 그대로 돈다. 지우기 전 10초 동안 Ctrl+C면 전체가 취소된다.

- 준비: `.env`(DB 비밀번호 — 새 DB가 이 값으로 만들어진다. 바꾸려면 먼저 고친다), 모델은 `models/`에. 코드는 블록 안의 `git pull`이 받는다.
- **지우는 것**: 컨테이너 4개, `db/`(DB 전체 — 기록·스테이션), `product_frames/`, `results/`, `frames/`, `logs/`, `stream_out/`. **남는 것**: `.env`, `models/`, `samples/`, `videos/`, 그 밖의 파일, 기반 이미지와 빌드 캐시. 데이터를 남기려면 먼저 §6.3 DB 덤프.
- 끝에 `REDEPLOY OK`가 나오면 §5.2 ⑥으로 확인한다.

```bash
cd /home/admin/odServer && bash -euo pipefail <<'REDEPLOY'
stop() { echo "[멈춤] $*"; exit 1; }
git pull
grep -qE '^DB_PASSWORD=[A-Za-z0-9]+$' .env || stop ".env 에 DB_PASSWORD(영문·숫자)가 없다 — §5.2 ①"
for m in $(grep -o 'yolo_[a-z_]*_[0-9]*\.pt' common/model_files.py); do
  [ -f "models/$m" ] && [ -f "models/${m%.pt}.json" ] || stop "models/$m 또는 .json 없음"
done
docker compose build --no-cache
for s in detect dashboard; do
  diff <(docker run --rm --entrypoint sh edge-$s -c 'sha256sum *.py' | sort -k2) \
       <( (cd common && sha256sum *.py; cd ../$s && sha256sum *.py) | sort -k2 ) >/dev/null \
    || stop "$s 이미지 안 코드가 다르다 — 옛 서비스는 그대로 돈다"
done
echo "BUILD OK"
docker compose ps
du -sh db product_frames results frames logs stream_out 2>/dev/null || true
echo "10초 뒤 위 컨테이너와 데이터를 지운다 (Ctrl+C 로 취소)"; sleep 10
docker compose down
rm -rf db product_frames results frames logs stream_out
docker compose up -d
timeout 180 sh -c 'until curl -sf -o /dev/null localhost:8000/docs; do sleep 2; done' \
  || { docker compose logs --tail 30 detect; stop "detect 가 3분 안에 뜨지 않았다"; }
curl -sf -o /dev/null localhost:8000/storage || stop "dashboard 응답 없음"
docker exec db psql -U inspection -d inspection -c "INSERT INTO stations (station_id, name) VALUES ('ST-01', '1번 스테이션'), ('ST-02', '2번 스테이션');"
docker compose ps
docker image prune -f
echo "REDEPLOY OK"
REDEPLOY
```

### 5.4 옛 `a4-*` 컨테이너에서 옮기기 (한 번만)

`a4-api`·`a4-gateway`·`a4-db`(네트워크 `a4-net`)로 돌던 서버를 이 구성으로 옮긴다. **데이터(DB·사진·로그)는 그대로 가져간다.** DB는 이름만 바꾼다: 사용자·DB `a4` → `inspection`, 비밀번호는 옛 값 그대로. 판정이 몇 분 끊긴다. 이 서버에서 한 번 하면 다시 할 일이 없다.

```bash
cd /home/admin/odServer
git pull
# 1. 옛 DB 비밀번호를 .env 로 옮긴다 (a4-db 를 지우기 전에)
P=$(docker inspect a4-db --format '{{range .Config.Env}}{{println .}}{{end}}' | sed -n 's/^POSTGRES_PASSWORD=//p')
[ -n "$P" ] && printf 'DB_PASSWORD=%s\n' "$P" > .env && chmod 600 .env && unset P && echo ".env OK" || echo "[멈춤] 비밀번호를 못 읽었다"
# 2. 새 이미지 빌드 (옛 서비스는 계속 돈다) — §5.2 ② 와 같다
docker compose build
```

```bash
# 3. 옛 컨테이너·네트워크·이미지 지우기 — 여기서부터 판정이 끊긴다. 데이터 폴더는 건드리지 않는다
docker rm -f a4-gateway a4-api a4-api-1 a4-db 2>/dev/null || true
docker network rm a4-net 2>/dev/null || true
docker image rm a4-api a4-gateway 2>/dev/null || true
# 4. DB 이름 바꾸기 — 임시 컨테이너로. 자기 자신은 이름을 못 바꾸므로 임시 관리자 계정을 잠깐 만든다
docker run -d --name db-rename -v $PWD/db:/var/lib/postgresql/data postgres:17
until docker exec db-rename pg_isready -q; do sleep 1; done
docker exec db-rename psql -U a4 -d postgres -c "CREATE ROLE rename_tmp SUPERUSER LOGIN"
docker exec db-rename psql -U rename_tmp -d postgres -c "ALTER ROLE a4 RENAME TO inspection" -c "ALTER DATABASE a4 RENAME TO inspection"
docker exec db-rename psql -U inspection -d postgres -c "DROP ROLE rename_tmp"
docker exec db-rename psql -U inspection -d inspection -tAc "SELECT current_user, current_database(), (SELECT count(*) FROM products)"
#   기대: inspection|inspection|<옛 검사 수>
docker rm -f db-rename
# 5. 로그 폴더 이름 바꾸기 (게이트웨이 로그는 더 쓰지 않는다 — 필요 없으면 지운다)
mv logs/a4-api logs/detect
```

```bash
# 6. 새 구성 띄우기 — §5.2 ③·⑤ 로 확인한다 (스테이션은 옛 DB에 있으므로 ④ 는 건너뛴다)
docker compose up -d
timeout 180 sh -c 'until curl -sf -o /dev/null localhost:8000/docs; do sleep 2; done' && echo "detect ready"
docker exec db psql -U inspection -d inspection -tAc "SELECT string_agg(station_id, ' ' ORDER BY station_id) FROM stations"
#   기대: ST-01 ST-02 (옛 값 그대로)
```

- 비밀번호는 바뀌지 않는다 (PostgreSQL 17은 SCRAM 방식이라 사용자 이름을 바꿔도 비밀번호가 남는다). `startup`만 반복되고 `db_ready`가 없으면 `.env`의 값이 옛 비밀번호와 다른 것이다.
- **방화벽**: 게이트웨이가 쓰던 TCP 8080과 UDP 51000-51100 규칙은 더 필요 없다 — §7의 "되돌리기"로 지운다. 공유기 포트포워딩도 TCP 8000 하나로 바꾼다.
- **앱**: AI 서버 주소의 포트를 8000으로 바꾼다 (`http://<서버 IP>:8000`). 8080으로 저장된 폰은 연결이 `주소 확인`으로 실패한다.
- 옮긴 뒤 이 절은 다시 쓰지 않는다.

### 5.5 시험 (코드를 고친 뒤)

GPU·이미지 없이 개발 PC에서 돌린다 (Python 3.12, `pip install pytest 'psycopg[binary,pool]'` — 시험은 모델·torch를 쓰지 않는다).

```bash
cd server/detect && python -m pytest -q
cd server/dashboard && python -m pytest -q
#   test_summary.py·test_stats.py 는 시험용 PostgreSQL이 있어야 돈다 (없으면 건너뜀):
#   TEST_DATABASE_URL="postgresql://<사용자>@<호스트>:<포트>/<시험용 DB>" python -m pytest -q
```

- `conftest.py`가 `common/`을 import 경로에 넣는다. 이미지 안에서는 `common/*.py`가 `/app`에 같이 복사되어 그대로 import된다.

---

## 6. 운영

### 6.1 모델 교체

- **파일명이 같으면**: `models/`의 파일을 덮어쓰고 `docker compose restart detect`. 모델은 기동 시 한 번만 읽는다. `startup`의 checkpoint(파일 수정 시각 포함)가 바뀌었는지 확인한다.
- **파일명이 다르면**: `common/model_files.py`의 `LD_MODEL`·`PD_MODEL`·`QI_MODEL`을 고치고 §5.1. 옆의 `.json`도 함께 둔다 (dashboard `GET /classes`가 읽는다).
- QI·PD의 클래스 이름은 모델에서 읽는다. 클래스가 바뀌면 `defect_label`·`face`도 따라 바뀐다 — 앱은 `GET /classes`로 이름을 받는다.
- LD의 클래스 이름이 바뀌면 `detect.LD_CLASS`도 맞춘다 — 없으면 기동 예열에서 멈춘다.
- 모델을 바꾸면 기준값(`LD_CONF`·`PD_CONF`·`QI_CONF`)도 다시 본다. DB는 결과마다 `checkpoint`가 남아 모델별로 나눠 볼 수 있다.

### 6.2 기준값 바꾸기

`detect/detect.py`의 `QI_CONF` 등(§3.5)을 고치고 §5.1. QI 추론 하한도 같은 값이라 함께 움직인다. 바꾼 뒤 §5.2 ⑥의 `/predict`로 사진 몇 장의 `score`를 본다.

### 6.3 백업·디스크

- DB: `docker exec db pg_dump -U inspection inspection > inspection_$(TZ=Asia/Seoul date +%F).sql`. `db/`를 직접 복사하지 않는다.
- 되살리기(빈 DB에): `docker exec -i db psql -U inspection -d inspection < inspection_<날짜>.sql`.
- 디스크: `GET /storage` 또는 `du -sh logs product_frames frames results db`. 자동 삭제가 없다 (§4.2).
- `.env`(DB 비밀번호)도 백업과 함께 따로 보관한다.

### 6.4 프록시 설정 바꾸기

경로 → 서비스 표는 `proxy/nginx.conf` 하나다. 이 파일은 이미지가 아니라 볼륨으로 붙으므로 빌드하지 않는다. **적용 전에 반드시 문법을 확인한다** — 틀린 설정으로 다시 띄우면 프록시가 뜨지 않아 모든 기능이 멈춘다.

```bash
# 1. 새 설정 문법 확인 (서비스는 계속 돈다)
docker run --rm -v $PWD/proxy/nginx.conf:/etc/nginx/conf.d/default.conf:ro nginx:1.27-alpine nginx -t
#   기대: "syntax is ok" · "test is successful". 아니면 여기서 멈추고 고친다
# 2. 적용 — 연결이 잠깐 끊기고 앱은 스스로 다시 연결한다
docker compose restart proxy
curl -sf localhost:8000/health && curl -sf -o /dev/null localhost:8000/docs && curl -sf -o /dev/null localhost:8000/storage && echo "proxy OK"
```

- `nginx -s reload`가 아니라 `restart`를 쓴다 — `git pull`은 파일을 새로 만들어 바꾸므로, 떠 있는 컨테이너에는 옛 파일이 붙어 있다.
- `/ws`는 `location` 안에서 헤더를 다시 적는다 (Upgrade·Connection과 함께 Host·X-Forwarded-For도). nginx는 `location`에 `proxy_set_header`가 하나라도 있으면 위의 것을 물려받지 않는다.
- 새 서비스를 더할 때: `compose.yaml`에 서비스, `nginx.conf`에 `set $<이름> http://<이름>:8000;`과 `location /<이름>/ { proxy_pass $<이름>; }`. 경로는 서비스 이름으로 시작하게 해 기존 경로와 겹치지 않게 한다.

### 6.5 새 모델 확인 (`tools/check_models.py`)

새 `.pt`로 바꾸기 **전에**, 지금 코드(`detect.py`·`stream.py`)에 그대로 맞는지와 판정이 얼마나 달라지는지 본다. 서버 코드는 고치지 않고 `edge-detect` 이미지 안에서 돈다. 이미지의 `/app/detect.py`를 그대로 import하므로 **비교 기준(지금 모델·`LD_CONF`·`PD_CONF`·`QI_CONF`)은 지금 이미지의 값**이다 — `common/model_files.py`·`detect.py`를 고쳐 재빌드하기 전에 돌린다.

| 확인 | 결과 |
|---|---|
| 로드, task가 LD는 `classify`(`detect.scene_prob`가 `result.probs`를 쓴다), PD·QI는 `detect`(`detect._boxes`가 `result.boxes`를 쓴다) | 아니면 FAIL |
| `scene_prob`·`find_products`·`inspect` 실행 (빈 640×640, 1920×1080, 1080×1920) | 실패면 FAIL |
| 학습한 ultralytics 버전 = 설치 버전 (`detect/requirements.txt`) | 다르면 WARN |
| 학습 imgsz = `LD_IMGSZ` / `PD_IMGSZ` / `TILE` | 다르면 WARN |
| LD에 `detect.LD_CLASS`(`0_검수장면`)가 있는가 | 없으면 FAIL |
| QI 클래스 이름이 지금 모델과 같은가 | 다르면 WARN (`defect_label` 값이 바뀐다) |
| 옆의 `.json`(AI팀 학습 기록) | 내용만 출력한다. 판정에 쓰지 않는다 |
| `--samples`: 프레임마다 지금 조합 대비 판정(LD → PD → QI → `stream.judge`) | 교차표·일치율·바뀐 프레임. LD가 기타장면으로 본 프레임은 `NOT_SCENE` |

FAIL이 하나라도 있으면 종료 코드 1이다.

```bash
# 0. 새 모델을 models/ 에 둔다 (파일명이 달라 지금 서비스에 영향 없음)
ls -l tools/check_models.py models/

# 1. 코드 호환 + 샘플 판정 비교 (예: 후보 PD 2개·QI 2개)
docker run --rm --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/tools/check_models.py:/app/check_models.py:ro \
  -v $PWD/videos:/data/videos:ro \
  -v $PWD/samples:/data/samples:ro \
  edge-detect python check_models.py \
    --pd models/<후보 PD 1>.pt models/<후보 PD 2>.pt \
    --qi models/<후보 QI 1>.pt models/<후보 QI 2>.pt \
    --samples /data/videos /data/samples --max-samples 5000 \
  2>&1 | tee check_models_$(TZ=Asia/Seoul date +%Y%m%d_%H%M).log
echo "exit ${PIPESTATUS[0]}"
#   기대: 맨 끝 "== 요약 … 결과: 코드상 교체 가능", exit 0. FAIL이 있으면 "교체 불가", exit 1
#   그 위 "== 조합별 요약"에 조합마다 NOT_SCENE/NO_PRODUCT/OK/NG 개수와 기준과의 일치율

# 2. 임곗값 비교 — 값을 여러 개 주면 모델 × LD_CONF × PD_CONF × QI_CONF 모든 조합 (기본: 지금 이미지의 값 하나)
docker run --rm --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/tools/check_models.py:/app/check_models.py:ro \
  -v $PWD/videos:/data/videos:ro \
  -v $PWD/samples:/data/samples:ro \
  edge-detect python check_models.py \
    --samples /data/videos /data/samples --max-samples 5000 \
    --pd-conf 0.25 0.4 \
    --qi-conf 0.25 0.3 0.35 0.4 0.45 0.5 \
    --show-diffs 0 \
  2>&1 | tee conf_sweep_$(TZ=Asia/Seoul date +%Y%m%d_%H%M).log
#   기대: 끝의 "== 조합별 요약"에 조합마다 한 줄

# 3. 판정이 바뀐 프레임의 비교 이미지 — 볼 모델·값만 넣는다
docker run --rm --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/tools/check_models.py:/app/check_models.py:ro \
  -v $PWD/videos:/data/videos:ro \
  -v $PWD/samples:/data/samples:ro \
  -v $PWD/model_diff:/out \
  edge-detect python check_models.py \
    --qi models/<후보 QI>.pt \
    --samples /data/videos /data/samples --max-samples 5000 \
    --diff-out /out \
  2>&1 | tee model_diff_$(TZ=Asia/Seoul date +%Y%m%d_%H%M).log
ls model_diff/
#   기대: 조합마다 폴더 하나 (기준과 판정이 같은 조합은 폴더가 없다)

# 4. LD가 판정을 얼마나 바꾸는가 — --ld-conf 0 은 LD 없이(모든 프레임을 검수장면으로)
docker run --rm --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/tools/check_models.py:/app/check_models.py:ro \
  -v $PWD/videos:/data/videos:ro \
  -v $PWD/samples:/data/samples:ro \
  -v $PWD/model_diff:/out \
  edge-detect python check_models.py \
    --samples /data/videos /data/samples --max-samples 5000 \
    --ld-conf 0 0.5 \
    --diff-out /out \
  2>&1 | tee ld_effect_$(TZ=Asia/Seoul date +%Y%m%d_%H%M).log
#   기대: "LD …@0 + …" 조합이 LD 없는 판정. 기준(LD 0.5)과 다른 프레임은 기준 쪽이 NOT_SCENE인 것뿐이다
#         (LD가 기타장면으로 본 프레임). 그 프레임이 실제 검수 장면이면 LD 놓침 — 비교 이미지로 본다
```

- `--ld`·`--pd`·`--qi`는 바꿀 종류만 준다(모두 생략 가능 — 지금 모델만 확인·비교). 각각 **한 번만** 쓰고 파일을 이어 적는다 — 두 번 쓰면 마지막 것만 남는다. 줄 끝 `\` 뒤에 공백이 있으면 명령이 거기서 끊긴다.
- 샘플은 사진은 그대로, 동영상은 초당 `--video-fps`(기본 2)장을 JPEG(quality 95)로 넣는다. 폴더는 하위 폴더까지 읽는다.
- **"일치"는 기준과 같은 판정의 비율이지 정답률이 아니다.** `samples/`에 정답(라벨)이 없다. 어느 쪽이 맞는지는 비교 이미지를 사람이 본다.
- 출력의 `OK 0.00`은 QI 결함 중 하한(`QI_CONF`)을 넘는 결함이 없다는 뜻이다 — 모델이 아무것도 못 봤다는 뜻이 아니다.
- 임곗값이 여러 개면 가장 낮은 값으로 한 번 추론하고 높은 값은 결과를 걸러 얻는다. 값 개수가 늘어도 시간은 거의 같다.
- 비교 이미지: 왼쪽 기준, 오른쪽 조합. 빨강 = 판정에 든 결함(결과 오버레이와 같은 그리기), 파랑 = PD 제품 상자. 파일은 `model_diff/<조합>/<프레임>_<기준 판정>_to_<조합 판정>.jpg`. 폴더 이름에 한글·괄호가 있어 경로는 따옴표로 감싼다.
- 운영 detect와 같은 GPU를 잠깐 함께 쓴다 (모델이 작다).
- 통과하면 §6.1로 바꾼다. 바꾼 뒤에는 이미지의 "지금"이 새 모델이 되므로, 옛 모델과 다시 비교하려면 바꾸기 전 이미지가 필요하다.

---

## 7. 방화벽·보안

**방화벽** — 열 포트는 **TCP 8000** 하나다 (프록시). 먼저 현재 상태를 확인한다.

```bash
systemctl is-active firewalld ufw
firewall-cmd --list-ports
firewall-cmd --list-rich-rules
```

- `:8000`은 Docker 포트 매핑(`compose.yaml`의 `ports`)이라 Docker가 방화벽 규칙을 직접 넣는다. firewalld 설정과 별개로 열려 있을 수 있으니, 앱과 같은 망의 기기에서 `http://<서버 IP>:8000/health`가 `ok`를 주는지로 확인한다.
- API에 인증이 없으므로, 앱이 있는 대역으로 제한하는 편이 안전하다. 어느 쪽으로 둘지는 운영에서 정한다.

```bash
# 1. 앱이 들어오는 네트워크 카드의 zone과 대역
firewall-cmd --get-active-zones
ip -4 -br addr
#   예: wlp10s0 이 public, 192.168.0.23/24 → 아래 ZONE·NET을 그 값으로
ZONE=public
NET=192.168.0.0/24
```

```bash
# 2-가. 앱 대역만 허용 (권장 — API에 인증이 없다)
firewall-cmd --permanent --zone=$ZONE --add-rich-rule="rule family=\"ipv4\" source address=\"$NET\" port port=\"8000\" protocol=\"tcp\" accept"
firewall-cmd --reload
firewall-cmd --zone=$ZONE --list-rich-rules
#   기대: 8000 tcp 한 줄
```

```bash
# 2-나. 출처 제한 없이 열기 (2-가 대신)
firewall-cmd --permanent --zone=$ZONE --add-port=8000/tcp
firewall-cmd --reload
firewall-cmd --zone=$ZONE --list-ports
#   기대: 8000/tcp
```

```bash
# 3. 확인 — 앱과 같은 망의 다른 기기에서
curl -s --max-time 5 http://<서버 IP>:8000/health
#   기대: ok
```

- Docker가 포트 매핑 규칙을 firewalld보다 앞에 넣으므로, 위 2-가로 대역을 제한해도 Docker 규칙 때문에 다른 대역에서 열릴 수 있다. 확실히 막으려면 다른 대역의 기기에서 3을 해 본다. 막히지 않으면 `compose.yaml`의 `ports`를 `"<앱 쪽 네트워크 카드 IP>:8000:8000"`으로 묶는다.
- `--permanent` 뒤 `--reload`를 해야 바로 적용되고 재부팅 뒤에도 남는다. `--list-ports`·`--list-rich-rules`는 zone을 주지 않으면 기본 zone만 보여 준다 — 네트워크 카드가 다른 zone에 있으면 `--zone`으로 본다.
- 되돌리기: 같은 명령에서 `--add-rich-rule`을 `--remove-rich-rule`로, `--add-port`를 `--remove-port`로 바꿔 실행하고 `--reload`.
- ufw를 쓰는 서버: `ufw allow from $NET to any port 8000 proto tcp`.

**외부망(공인 IP)에서 접속** — 앱이 사내 Wi-Fi가 아닌 망(LTE 등)에서 공인 IP로 붙을 때. 공유기 포트포워딩 한 줄이 필요하다.

| 프로토콜 | 외부 포트 | 내부 IP:포트 |
|---|---|---|
| TCP | 48000 (예) | `<서버 IP>`:8000 |

- 앱의 AI 서버 주소는 `http://<공인 IP>:48000`. 서버 방화벽은 외부 출발지도 받아야 하므로 위 2-나로 연다.
- 포트포워딩된 공인 IP를 사내 Wi-Fi에서 쓰면 공유기가 NAT 루프백을 지원해야 한다. 사내에서는 내부 주소(`http://<서버 IP>:8000`)를 쓴다.

**그 밖의 보안 사항**

- **인증·HTTPS 없음.** `/predict`, `/docs`, `/results/*`, `/products*`, `/ws`가 열린 망 누구에게나 응답한다. 피드백(`PUT`)도 누구나 바꿀 수 있다.
- **DB**: 외부에 포트를 열지 않는다 (compose 내부 네트워크만). 비밀번호는 `.env`에만 있고 git에 넣지 않는다.
- **사용 통계 전송 끔**: Ultralytics는 기본값으로 사용 통계(추론 포함)를 외부로 보낸다. detect `main.py`가 기동 시 `settings.update({"sync": False})`로 끈다.
- 헤드마운트 영상에는 작업자나 작업장이 찍힐 수 있다. `product_frames/`를 보관해도 되는지는 운영 측에서 확인한다.

---

## 8. 알려진 제약

- **가모델이다.** 판정·결함 종류가 자주 틀리고, 결함 없는 곳에서도 검출이 나온다. 면은 PD가 잡은 가장 큰 상자로 정하므로 PD가 흔들리면 면 검사가 미완료로 끊긴다 (`incomplete` 수로 본다).
- **GPU 한 장(0번)만 쓴다.** detect는 하나뿐이고 프록시도 detect 하나로만 보낸다. 다른 GPU로 옮기려면 `compose.yaml`의 `device_ids`를 바꾼다.
- **프록시는 하나다.** 같은 서버 안이라 이중화하지 않는다 — 죽으면 Docker가 다시 띄운다(`restart`). 설정을 바꿀 때는 §6.4의 `nginx -t`를 거친다.
- **DB 비밀번호는 DB를 처음 만들 때만 정해진다.** `db/`가 이미 있으면 `.env`를 바꿔도 DB 비밀번호는 바뀌지 않는다 — detect·dashboard만 새 값으로 붙으려다 실패한다. 바꾸려면 `docker exec db psql -U inspection -d inspection -c "ALTER ROLE inspection PASSWORD '<새 값>'"` 뒤에 `.env`를 고치고 `docker compose up -d`.
- **자동 삭제 없음.** 사진·오버레이·로그가 계속 쌓인다 (§4.2).
- QI는 4K에서 자른 640 타일로 학습했는데 앱은 1440×1080을 보낸다 — 결함이 학습 때보다 작게 보인다 (§3.2). 운영 프레임으로 재학습할 때 맞춘다.
- 실서버에서 확인할 것: 이 구성(proxy·detect·dashboard·db)으로 §5.4·§5.2 ⑤·⑥, 실기기 앱 연결 뒤 §4.4.
