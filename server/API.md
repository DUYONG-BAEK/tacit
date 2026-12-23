# 제품 불량 판정 — 모바일 앱 연동 API

앱은 카메라 프레임(JPEG)을 서버에 보내고, 서버가 보내는 메시지(JSON)를 받아 화면에 표시한다. 제품 검출, 결함 탐지, 면 검사 판정, 기록은 모두 서버가 한다. 앱이 서버에 보내는 것은 프레임, 피드백, 조회뿐이다.

**서버 주소는 하나다** — 엣지 서버의 프록시 `http://<서버>:8000` (`ws://<서버>:8000/ws`). 프록시가 경로를 보고 판정 서버(detect)·조회 서버(dashboard)로 나눈다. 앱은 어느 서버가 답하는지 알 필요가 없다. 서버 구성·배포는 `DEPLOY.md`.

판정 방식: 서버는 프레임마다 먼저 **LD**(검수장면 판정)로 검수 장면인지 보고(아니면 검사하지 않음), **PD**(제품 탐지)로 제품이 보이는지 보고(제품 종류·개수 무관, 하나라도 보이면 통과), 제품이 보이는 프레임만 **QI**(불량 탐지)로 결함을 찾는다. 결함은 제품 상자들을 감싸는 영역에서 찾는다. 그 프레임의 판정(OK/NG)과 결함 위치를 바로 보내고, 같은 면이 연속 8장 모이면 그 8장으로 **면 검사** 판정(PASS/FAIL)을 보낸다.

| 구분 | 내용 | 횟수 |
|---|---|---|
| `searching` | 제품이 안 보임 · 검수 장면이 아님 | 바뀔 때만 |
| `inspect` | 제품이 보이는 프레임의 판정·제품 위치·결함 위치·면 | 제품이 보이는 동안 프레임마다 |
| `product_end` | 끝난 면 검사의 판정(합격/불합격)·결함 종류·면 | 면 검사마다 한 번 |
| `feedback` | 다른 곳(웹·이력)에서 바뀐 피드백 (§3.6) | 바뀔 때마다 |
| 폰 상태 (앱 → 서버) | HMD 정보·연결·HMD 화면·설정 — 웹 화면용, HMD 고유 값은 기록에 (§5.3) | 바뀔 때와 5초마다 |
| 피드백 (HTTP) | 맞음·틀림·확인필요 | 수동 모드에서 검사마다, 이력에서 언제든 (§4.4) |
| 조회 (HTTP) | 결함 오버레이, 이력·사진, 요약·통계, 디스크 사용량 | 화면에 쓸 때 (§4) |

이름 `product_id`·`product_end`·`/products`의 "제품"은 **면 검사 1건**을 뜻한다.

---

## 1. 엔드포인트

모두 `http://<서버>:8000` 아래다.

| 메서드 | 경로 | 용도 | 답하는 서버 |
|---|---|---|---|
| `WebSocket` | `/ws?station=<station_id>&mode=<manual\|auto>` | 앱 → 서버 JPEG 프레임·폰 상태, 서버 → 앱 메시지 (§5) | detect |
| `WebSocket` | `/watch` | 웹 화면 — 지금 폰의 상태·메시지·프레임 (§5.4, 보기 전용) | detect |
| `POST` | `/predict` | 사진 한 장 판정 (확인용, 기록 없음 — `DEPLOY.md` §3.6) | detect |
| `GET` | `/docs`, `/openapi.json` | 판정 서버 API 문서 | detect |
| `GET` | `/results/{result_id}` | 저장된 결함 프레임의 판정 (§4.1) | dashboard |
| `GET` | `/results/{result_id}/overlay` | 저장된 결함 프레임의 오버레이 JPEG (§4.2) | dashboard |
| `PUT` | `/products/{product_id}/feedback` | 피드백 입력·수정 (§4.4) | dashboard |
| `GET` | `/products` | 이력 목록 (§4.5) | dashboard |
| `GET` | `/products/{product_id}` | 상세·피드백 변경 기록 (§4.6) | dashboard |
| `GET` | `/products/{product_id}/frames` | 검사의 프레임 목록 (§4.7) | dashboard |
| `GET` | `/products/{product_id}/frames/{seq}.jpg` | 프레임 사진 (§4.7) | dashboard |
| `GET` | `/summary` | 기간·스테이션 요약 (§4.9) | dashboard |
| `GET` | `/stats` | 통계 (§4.10) | dashboard |
| `GET` | `/classes` | 면·결함 종류 이름 (§4.11) | dashboard |
| `GET` | `/storage` | 서버 디스크 사용량 (§4.8) | dashboard |
| `GET` | `/health` | 프록시 생존 확인 (`ok`) | proxy |

그 밖의 경로는 `404`다.

---

## 2. 식별자

### 2.1 `station_id` — 스테이션 (작업 위치)

- 앱이 연결할 때 보내는 작업 위치 ID다. 앱 설정값으로 두고 기기마다 맞게 넣는다.
- **이 앱에 배정된 값은 `ST-02`다.** 다른 값이 필요하면 서버 관리자에게 등록을 요청한다.
- **서버에 등록된 값만 쓸 수 있다** (등록은 `DEPLOY.md` §5.2 ④). 미등록이거나 빈 값이면 close `4403`.

### 2.2 `product_id` — 면 검사 1건

- 서버가 면 검사를 시작할 때(그 면의 첫 프레임) 붙인다. 그 검사의 모든 `inspect`와 `product_end`에 같은 값이 온다.
- 피드백(§4.4)·이력(§4.5~§4.7)의 키다.
- 예: `direct_c739fabd2f77-p0001`. **받은 값을 그대로 쓴다.** 형식을 해석하지 않는다. 64자 이하.

### 2.3 `result_id` — 저장된 결함 프레임

- 결함이 잡힌 프레임(NG) 중 서버가 오버레이를 저장한 것에만 붙는다. 서버는 결함 프레임을 **연결마다 1초에 최대 1장** 저장한다 — 그 외 프레임의 `inspect`에는 `result_id`가 `null`이다.
- 오버레이 조회(§4.1~§4.2)의 키다.
- 예: `direct_c739fabd2f77-000045`. **받은 값을 그대로 쓴다.** 가변 길이 문자열, 64자 이하.

---

## 3. 서버 → 앱 메시지

모든 메시지는 JSON 문자열(WebSocket 텍스트 메시지)이고 `state` 필드로 구분한다. **모르는 필드는 무시한다** — 서버가 필드를 추가할 수 있다.

### 3.1 흐름

```
연결 → searching ──(제품이 보임)──▶ inspect (count 1) ▶ … ▶ inspect (count 8) ▶ product_end ▶ inspect (count 1) …
                                       └─(다른 면 · 제품 안 보임 · 검수 장면 아님)─▶ 그 검사는 미완료 — 메시지 없음
```

- 제품이 보이는 동안은 프레임마다 `inspect`가 온다. 결함이 없으면 `decision: "OK"`, `detections: []`.
- **면** = 그 프레임에서 PD가 찾은 가장 큰 상자의 라벨(엣지·상면·하면비닐). 면이 잡히면 검사가 시작되고, `inspect.count`가 그 검사의 몇 번째 장인지 알려 준다.
- **같은 면이 연속 8장**이면 서버가 판정해 `product_end`를 한 번 보낸다. 같은 면이 계속 오면 새 검사가 시작된다 (같은 면 16장 = 2건).
- 8장 전에 다른 면이 잡히면 하던 검사는 미완료로 두고 그 면으로 새로 시작한다. 제품이 안 보이거나 검수 장면이 아닌 프레임이 한 장이라도 오면 하던 검사는 미완료다. **미완료 검사는 메시지로 오지 않는다** (서버에 기록만 — §4.5 `incomplete`).
- 서버는 처리가 밀리면 가장 최근 프레임만 처리하고 나머지는 건너뛴다. 그래서 `inspect`는 앱이 보낸 장수보다 적게 올 수 있다 (`seq`가 건너뛴다).
- 8장·결함 2장(아래 §3.5)은 서버 설정이며 바뀔 수 있다. 앱은 `count`의 끝값을 하드코딩하지 않는다.

예시 (프레임 0.1초 간격, 시각은 예시):

```
  0.00s ← searching                               연결 확인
  0.25s ← searching (no_product)                  제품 없음
  3.10s ← inspect seq 29  상면 count 1  OK
  3.20s ← inspect seq 30  상면 count 2  NG 칩찍힘 0.72  result_id …-000030   결함 — 저장됨
  3.30s ← inspect seq 31  상면 count 3  NG 칩찍힘 0.68  result_id null       1초 안이라 저장 안 함
  …
  3.80s ← inspect seq 36  상면 count 8  OK
        ← product_end  상면 FAIL (NG 칩찍힘, 결함 2장)
  3.90s ← inspect seq 37  상면 count 1  OK        같은 면 — 새 검사
  4.00s ← searching (no_product)                  제품을 내림 — 이 검사는 미완료
```

### 3.2 `searching` — 제품이 보이지 않음

```json
{ "state": "searching", "reason": "no_product" }
```

| 필드 | 타입 | 설명 |
|---|---|---|
| `reason` | string, **선택** | `no_product`: 제품이 안 보임 · `not_inspect_scene`: 검수 장면이 아님 (LD). 앱은 둘을 같게 처리해도 된다 |

- **바뀔 때만** 온다. 앱은 마지막 상태를 기억한다.
- 연결 직후 첫 메시지는 `reason` 없이 온다 (§5.1).

### 3.3 `inspect` — 프레임 한 장의 판정

```json
{
  "state": "inspect",
  "seq": 30,
  "frame_size": [1440, 1080],
  "decision": "NG",
  "defect_label": "칩찍힘",
  "score": 0.72,
  "threshold": 0.25,
  "products": [
    { "label": "상면", "conf": 0.91, "box": [402.0, 130.5, 1310.2, 1002.8] }
  ],
  "detections": [
    { "label": "칩찍힘", "conf": 0.72, "box": [1102.7, 977.6, 1109.7, 984.0] }
  ],
  "result_id": "direct_c739fabd2f77-000030",
  "overlay_url": "/results/direct_c739fabd2f77-000030/overlay",
  "rx_at": 1766300687691,
  "product_id": "direct_c739fabd2f77-p0004",
  "face": "상면",
  "count": 2
}
```

| 필드 | 타입 | 설명 |
|---|---|---|
| `seq` | int | 이 연결에서 서버가 받은 프레임 순번 (건너뛴 프레임도 번호를 차지한다). 늘어나기만 한다 |
| `frame_size` | int[2] | 이 프레임의 `[가로, 세로]` (서버가 받은 크기). `box` 좌표의 기준 |
| `decision` | string | 이 프레임의 판정. `OK` / `NG` |
| `defect_label` | string 또는 null | 가장 확실한 결함 종류 (`detections[0].label`). OK면 `null` |
| `score` | float | 이 프레임 결함의 최대 신뢰도. 결함이 없으면 0 |
| `threshold` | float | 판정 기준값(결함 신뢰도). 모델·설정에 따라 바뀌므로 **앱에 하드코딩하지 않는다** |
| `products` | object[] | PD가 찾은 제품 상자 (1개 이상), 신뢰도 높은 순 |
| `products[].label` | string | 제품 부위 (`엣지` / `상면` / `하면비닐`) |
| `detections` | object[] | 결함, 신뢰도 높은 순. **OK면 항상 빈 배열, NG면 항상 1개 이상** |
| `detections[].label` | string | 결함 종류 |
| `products[].conf`, `detections[].conf` | float | 신뢰도 0~1 |
| `products[].box`, `detections[].box` | float[4] | `[x1, y1, x2, y2]` 픽셀 좌표. 기준은 `frame_size` |
| `result_id` | string 또는 null | 이 프레임의 오버레이를 서버가 저장했으면 그 ID (§2.3), 아니면 `null`. OK 프레임은 항상 `null` |
| `overlay_url` | string 또는 null | 저장했으면 오버레이 JPEG 경로 (§4.2), 아니면 `null`. 서버 주소 뒤에 붙인다 |
| `rx_at` | int | 서버가 이 프레임을 받은 시각 (epoch ms). 지연 측정용 |
| `product_id` | string | 이 프레임이 속한 면 검사 (§2.2) |
| `face` | string | 검사 중인 면 (가장 큰 제품 상자의 라벨). 이름은 모델이 정한다 — **하드코딩하지 않는다** (`GET /classes`) |
| `count` | int | 그 검사의 몇 번째 장 (1부터) |

- `decision`은 서버가 정한다: `threshold` 이하의 결함은 받지 않고, 결함이 하나라도 있으면 NG, 없으면 OK다. 앱은 `decision`만 본다.
- 메시지에 이미지는 들어 있지 않다.
- 결함이 타일(640px) 경계에 걸치면 같은 결함에 상자가 겹쳐 두세 개 올 수 있다.

### 3.4 실시간 표시 (권장)

- **결함 표시**: `detections`를 카메라 화면 위에 그린다. 좌표는 화면 크기에 맞춰 같은 비율로 바꾼다: `화면 x = box x × 화면 폭 / frame_size[0]`, `화면 y = box y × 화면 높이 / frame_size[1]`. 매번 `frame_size`로 나눈다.
- **결함은 아주 작다** (4K에서 13×13px ~ 91×72px). 화면 크기로 줄이면 몇 픽셀이라 상자 테두리만으로는 보이지 않는다. 결함 위치에 **눈에 띄는 크기의 표시**(예: 지름 40dp 이상의 빨간 원)를 그린다.
- **표시 유지**: 결함은 프레임마다 잡혔다 안 잡혔다 할 수 있다. 마지막으로 결함이 온 뒤 **약 0.5초 동안** 그 표시를 유지한다. `searching`이 오면 바로 지운다.
- **지연**: 상자는 서버가 받은 프레임 기준이라 화면보다 늦다. 제품을 빨리 돌리면 표시가 실제 결함 위치에서 밀려 보인다.
- **판정 문구**: NG는 빨강, OK는 표시하지 않거나 초록처럼 구분한다. `defect_label`을 함께 보여 준다.
- `face`·`count`로 진행 안내(예: "상면 검사 중 3/8")를 보여 줄 수 있다.

### 3.5 `product_end` — 면 검사 1건의 판정

```json
{
  "state": "product_end",
  "product_id": "direct_c739fabd2f77-p0004",
  "face": "상면",
  "started_at": "2026-12-21T10:12:03.120+09:00",
  "ended_at": "2026-12-21T10:12:03.870+09:00",
  "end_reason": "done",
  "decision": "FAIL",
  "ai_decision": "NG",
  "defect_label": "칩찍힘",
  "frames": 8,
  "defect_frames": 2,
  "best_seq": 30,
  "best_result_id": "direct_c739fabd2f77-000030",
  "result_ids": ["direct_c739fabd2f77-000030"],
  "defect_seqs": [30, 31],
  "threshold": 0.25,
  "feedback_mode": "manual",
  "feedback": "NOT_ENTERED"
}
```

| 필드 | 타입 | 설명 |
|---|---|---|
| `decision` | string | 검사 판정. `PASS`(합격) / `FAIL`(불합격). **앱은 이 값만 보고 합격·불합격을 표시한다** |
| `ai_decision` | string | `OK` / `NG`. 합격이면 `OK` |
| `defect_label` | string 또는 null | 점수가 가장 높은 결함 프레임의 결함 종류. 합격이면 `null` |
| `face` | string | 검사한 면 |
| `frames`, `defect_frames` | int | 이 검사의 프레임 수(완료면 8), 그중 NG 수 |
| `best_seq` | int | 대표 프레임 — FAIL이면 점수가 가장 높은 결함 프레임, PASS면 마지막 프레임. 사진은 `GET /products/{id}/frames/{best_seq}.jpg?overlay=1` |
| `best_result_id` | string 또는 null | 점수가 가장 높은 저장 결함 프레임 (§4.2). 없으면 `null` |
| `result_ids` | string[] | 이 검사의 저장 결함 프레임, 점수 높은 순 |
| `defect_seqs` | int[] | 결함 프레임(NG) seq 전부, seq 순. 결함이 없으면 `[]` |
| `end_reason` | string | 메시지로 오는 것은 항상 `done` (미완료 `incomplete`·연결 끊김 `disconnect`는 기록만 — §6) |
| `feedback_mode`, `feedback` | string | 이 연결의 모드와 피드백 초기값: `manual` → `NOT_ENTERED`(미입력), `auto` → `NONE`(피드백 없음) |

- 판정 규칙(서버): 8장 중 결함(NG) 프레임이 **2장 이상**이면 FAIL, 아니면 PASS.
- **수동 모드**면 결과와 함께 피드백 버튼 3개(맞음·틀림·확인필요)를 띄운다 (§4.4). 누르기 전에 다음 `product_end`가 와도 이전 검사는 서버에 미입력으로 남고 이력에서 고친다.

### 3.6 `feedback` — 다른 곳에서 바뀐 피드백 (2026-12-23)

```json
{ "state": "feedback", "product_id": "direct_c739fabd2f77-p0004", "feedback": "WRONG", "feedback_at": "2026-12-23T10:12:09.512+09:00" }
```

- 누가 바꾸든(웹 화면·이력·이 폰) `PUT /products/{id}/feedback`(§4.4)이 저장되면 지금 연결된 폰에 온다. 이 폰이 보낸 것도 다시 온다 — 같은 값이다.
- 앱은 최근 검사 카드에 그 `product_id`가 있으면 피드백을 이 값으로 바꾼다. 없으면 무시한다.

---

## 4. 조회·피드백 (HTTP)

§4.1~§4.2는 `result_id`가 붙은 프레임(저장된 결함 프레임), §4.4~§4.7은 면 검사(`product_id`), §4.8~§4.11은 서버 전체다.

### 4.1 `GET /results/{result_id}` — 저장된 프레임의 판정

```json
{
  "result_id": "direct_c739fabd2f77-000030",
  "station_id": "ST-02",
  "status": "done",
  "decision": "NG",
  "defect_label": "칩찍힘",
  "score": 0.72,
  "scores": [0.72],
  "threshold": 0.25,
  "detections": [
    { "label": "칩찍힘", "conf": 0.72, "box": [1102.7, 977.6, 1109.7, 984.0] }
  ],
  "frame_size": [1440, 1080],
  "overlay_url": "/results/direct_c739fabd2f77-000030/overlay",
  "captured_at": "2026-12-21T10:12:03.220+09:00",
  "result_at": "2026-12-21T10:12:03.220+09:00",
  "alert": null
}
```

- 값은 그 프레임의 `inspect`와 같다. `status`는 항상 `done`, `scores`는 `[score]`, `alert`는 항상 `null`이다. `products`는 들어 있지 않다.

### 4.2 `GET /results/{result_id}/overlay` — 저장된 프레임의 오버레이

`inspect`의 `overlay_url`을 서버 주소 뒤에 붙여 요청한다. 서버에 계속 보관된다.

| 경로 | Content-Type | 내용 |
|---|---|---|
| `/results/{result_id}/overlay` | `image/jpeg` | 그 프레임 위에 결함 상자와 `종류 신뢰도`를 빨간색으로 표시. 크기는 `frame_size`와 같다 |

- 서버는 `inspect`를 보낸 뒤에 이미지를 저장한다. **`inspect`를 받자마자 요청하면 `404`일 수 있다** — 0.5초 뒤 한 번 더 요청한다.
- 빨간 테두리와 글자는 결함 상자 **바깥쪽**에 그려져 결함 자체를 가리지 않는다 (글자는 상자 위, 프레임 위 끝이면 상자 아래).

#### 결함 확대 보기 (권장)

결함이 작아 실시간 표시만으로는 무엇인지 알아보기 어렵다. 저장된 결함 프레임을 **전체 이미지 + 결함별 확대 이미지 + 손가락 확대·이동**으로 보여 준다.

- **전체 이미지 (위치 파악용)**: 오버레이 전체를 화면에 맞추고, 결함마다 눈에 띄는 표시를 덧그린다. 좌표 변환은 §3.4와 같다.
- **결함별 확대 이미지 (판단용)**: 결함마다 결함을 가운데 둔 정사각형으로 오버레이를 잘라 크게 보여 준다. 오버레이 크기가 `frame_size`와 같으므로 `box`로 그대로 자른다. 신뢰도 높은 순으로 넘겨 보게 한다.
- 자르는 규칙: 겹치거나 맞닿은 상자는 하나로 합친다. 정사각형 한 변 = 프레임 짧은 변의 20%와 상자 긴 변의 3배 중 큰 값. 프레임 밖으로 나가면 안쪽으로 밀어 넣는다. 20%·3배는 출발값이므로 실제 화면에서 보고 조정한다.

### 4.3 에러

| 코드 | 본문 | 경우 |
|---|---|---|
| `404` | `{"detail": "결과가 없습니다."}` | 없는 `result_id` |
| `404` | `{"detail": "이미지가 없습니다."}` | 오버레이·프레임 사진: 아직 저장 중(0.5초 뒤 다시), 없음, 저장 실패 |
| `404` | `{"detail": "제품이 없습니다."}` | 없는 `product_id` (§4.4~§4.7) |
| `404` | 프록시 HTML 페이지 | 없는 경로 |
| `422` | FastAPI 검증 에러 | 잘못된 값 (§4.4 `value`·`source`, §4.5 필터, §4.10 `bucket`) |
| `502` | 프록시 오류 페이지 | 판정·조회 서버가 재시작 중. 잠시 뒤 다시 요청 |

### 4.4 `PUT /products/{product_id}/feedback` — 피드백 입력·수정

```json
{ "value": "CORRECT", "source": "live", "device": "SM-S931N-1a2b3c" }
```

| 필드 | 설명 |
|---|---|
| `value` | `CORRECT`(맞음 — AI 판정이 맞다) / `WRONG`(틀림) / `UNSURE`(확인필요 — 작업자가 판단하지 못함). 이 셋만 받는다 |
| `source` | `live`(현장 결과 화면) / `history`(이력 화면) |
| `device` | 선택. 앱이 정하는 기기 이름 (변경 기록용, 인증 아님). 128자 이하 |

- 응답 `200`: 바뀐 검사 (§4.6과 같은 모양, 변경 기록 포함). 같은 값을 다시 보내도 `200`이고 변경 기록은 늘지 않는다.
- 처음 입력과 수정을 구분하지 않는다. 모드와 상관없이 **누구나 어느 검사든** 바꿀 수 있다 (인증 없음). 바꿀 때마다 서버가 변경 기록을 남긴다.
- 피드백 값 5가지: `CORRECT`·`WRONG`·`UNSURE`(사람이 넣음), `NOT_ENTERED`(수동 모드 초기값 — 미입력), `NONE`(자동 모드 초기값 — 피드백 없음). 학습 라벨은 맞음 → 판정 그대로, 틀림 → 반대, 나머지 → 제외.
- 저장되면 지금 폰(`feedback` 메시지, §3.6)과 웹 화면(§5.4)에 바로 알린다 (2026-12-23 — dashboard가 detect의 compose 내부 경로 `POST /internal/feedback`을 부른다. 밖에서는 열리지 않는다).

### 4.5 `GET /products` — 이력 목록

```
GET /products?station=ST-02&feedback=NOT_ENTERED,UNSURE&decision=FAIL&from=2026-12-21&to=2026-12-21&limit=50&before=<product_id>
```

| 쿼리 | 설명 |
|---|---|
| `station` | 스테이션 (없으면 전체) |
| `feedback` | 피드백 값, 쉼표로 여러 개 (§4.4의 5가지) |
| `decision` | `PASS` / `FAIL` |
| `from`, `to` | 시작 날짜 범위 `YYYY-MM-DD` (둘 다 포함, 서버 시간대 KST) |
| `from_hour`, `to_hour` | 시각으로 좁히기 — `from` 날짜 `from_hour`시(0~23)부터 `to` 날짜 `to_hour`시(1~24, 24 = 다음 날 0시) 전까지. 시각만 주거나 시작이 끝보다 늦으면 422 |
| `face` | 면 (§4.11 `faces`) |
| `defect_label` | 결함 종류 (§4.11 `defects`). 결함 종류는 불합격 검사에만 있으므로 불합격만 나온다 |
| `limit` | 1~200, 기본 50 |
| `before` | 이전 응답의 `next_before` — 다음 페이지 |
| `incomplete` | `1`이면 판정이 없는 검사(미완료·끊김·진행 중)도 넣는다. 기본은 뺀다 |

응답:

```json
{
  "items": [
    { "product_id": "direct_c739fabd2f77-p0004", "station_id": "ST-02", "face": "상면",
      "started_at": "…", "ended_at": "…", "decision": "FAIL", "ai_decision": "NG", "defect_label": "칩찍힘",
      "frames": 8, "defect_frames": 2, "complete": false, "best_seq": 30, "defect_seqs": [30, 31],
      "best_result_id": "direct_c739fabd2f77-000030", "feedback_mode": "manual",
      "feedback": "NOT_ENTERED", "feedback_at": null, "hmd_id": "a1b2c3d4e5f60718" }
  ],
  "next_before": "direct_c739fabd2f77-p0003"
}
```

- 최신 순. `next_before`가 `null`이면 마지막 페이지다.
- `complete`는 면 검사 이전 기록에만 쓰인 필드다 — 지금 검사는 항상 `false`. 읽지 않는다.
- `hmd_id`(2026-12-23)는 그 검사를 한 HMD의 고유 값 — 검사를 시작할 때 폰이 마지막으로 알려 준 폰 상태(§5.3)의 `hmd.id`(HMD HELLO의 `hmd_id`, HMD의 ANDROID_ID). 상태를 보내지 않는 옛 앱이거나 HMD를 아직 모르면 `null`. 시리얼 번호가 아니다 — HMD를 공장 초기화하면 바뀐다.
- `incomplete=1`일 때 `ended_at`이 `null`인 항목은 진행 중이거나 서버가 기록 중 멈춘 검사다.

### 4.6 `GET /products/{product_id}` — 상세

§4.5 항목 + `result_ids`, `threshold`, `checkpoint`(모델), `end_reason`, `feedback_log` (그리고 옛 기록용 `faces`·`faces_seen` — 지금 검사는 `null`):

```json
"feedback_log": [
  { "before": "NOT_ENTERED", "after": "UNSURE", "source": "live", "device": "SM-S931N-1a2b3c", "changed_at": "…" },
  { "before": "UNSURE", "after": "WRONG", "source": "history", "device": null, "changed_at": "…" }
]
```

### 4.7 검사의 프레임과 사진

```
GET /products/{product_id}/frames?offset=0&limit=100        (limit 1~500)
GET /products/{product_id}/frames/{seq}.jpg[?overlay=1]
```

- 목록 응답: `{"items": [{"seq", "ts", "decision", "score", "defect_label", "products", "detections", "frame_size", "result_id", "has_image"}], "total": 8}` (seq 순).
- 사진: 서버가 저장한 그 프레임 JPEG. `overlay=1`이면 결함 상자를 그려서 준다 (결함이 없으면 그대로). `has_image`가 `false`(저장 실패)면 `404`.
- 서버는 제품이 보인 프레임 **전부**를 저장하고 지우지 않는다. 목록을 먼저 띄우고 사진은 화면에 보일 때 받는다.

### 4.8 `GET /storage` — 서버 디스크 사용량

```json
{
  "measured_at": "2026-12-21T10:15:00.000+09:00",
  "disk_total_bytes": 2000000000000, "disk_used_bytes": 812000000000, "disk_free_bytes": 1188000000000,
  "data_bytes": { "product_frames": 640000000000, "results": 21000000000, "frames": 3000000000, "logs": 900000000 },
  "per_day_bytes": [ { "date": "2026-12-21", "bytes": 61000000000 } ]
}
```

- `disk_*`는 요청 때 잰 값, `data_bytes`·`per_day_bytes`는 서버가 5분마다 계산해 둔 값이다 (`measured_at`). 서버 기동 직후에는 `data_bytes`가 `null`일 수 있다.
- `data_bytes`: `product_frames`(제품 프레임 사진), `results`(결함 오버레이), `frames`(옛 결함 원본), `logs`(판정·조회 서버 로그). 서버는 자동으로 지우지 않으므로 남은 공간을 이 값으로 지켜본다.

### 4.9 `GET /summary` — 기간·스테이션 요약

```
GET /summary?station=ST-02&from=2026-12-21&to=2026-12-21
```

쿼리는 §4.5의 `station`·`from`·`to`·`from_hour`·`to_hour`·`face`와 같다 (모두 선택, 없으면 전체). 피드백·판정·결함 종류 필터는 받지 않는다.

```json
{
  "total": 37, "pass": 34, "fail": 3, "fail_rate": 0.0811, "incomplete": 1,
  "feedback": { "CORRECT": 2, "WRONG": 0, "UNSURE": 1, "NOT_ENTERED": 5, "NONE": 29 }
}
```

- `total`·`pass`·`fail`·`feedback`: 판정이 있는 검사만 센다 — §4.5 목록(기본)과 같은 범위.
- `fail_rate` = `fail / total` (소수 넷째 자리). `total`이 0이면 `null`.
- `incomplete`: 판정이 없는 검사 수 — §4.5 `incomplete=1`일 때 더 보이는 행.

### 4.10 `GET /stats` — 통계

```
GET /stats?station=ST-02&from=2026-12-15&to=2026-12-21&face=상면&bucket=day
```

쿼리는 §4.9와 같고, `bucket`으로 추이 칸을 고른다 — `hour2`(2시간, `YYYY-MM-DD HH` · HH = 00, 02 … 22), `day`(`YYYY-MM-DD`, 기본), `month`(`YYYY-MM`). 그 밖의 값은 422. 모두 **면 검사 1건** 단위이고 판정이 있는 검사만 센다.

```json
{
  "summary": { "total": 37, "pass": 34, "fail": 3, "fail_rate": 0.0811, "incomplete": 1,
               "feedback": { "CORRECT": 2, "WRONG": 0, "UNSURE": 1, "NOT_ENTERED": 5, "NONE": 29 } },
  "faces":    [ { "face": "상면", "total": 20, "pass": 18, "fail": 2 } ],
  "defects":  [ { "label": "스크래치", "count": 2, "faces": { "상면": 1, "엣지": 1 } } ],
  "series":   [ { "t": "2026-12-15", "total": 5, "fail": 1 } ],
  "stations": [ { "station_id": "ST-02", "total": 37, "fail": 3 } ]
}
```

- `summary`: §4.9와 같다.
- `faces`: 면별, 많은 순. 면이 없는 옛 기록은 `face: null`.
- `defects`: 불합격 검사의 결함 종류별(검사마다 가장 나쁜 결함 하나), 많은 순. `faces`는 면별 나눔(면이 없으면 `"-"`).
- `series`: 시각 순, 서버 시간대(KST) 기준. 검사가 없는 칸은 빠진다 — 앱이 0으로 채운다.
- `stations`: 스테이션별, 많은 순 (`station`을 주면 하나).

### 4.11 `GET /classes` — 면·결함 종류 이름

```json
{ "faces": ["엣지", "상면", "하면비닐"], "defects": ["칩찍힘", "라벨불량", "…", "크랙"] }
```

- 지금 올라간 모델의 클래스 이름 그대로다(`models/*.json`의 `classNames`) — `faces`는 PD, `defects`는 QI. 앱은 이 목록으로 이력·통계의 면·결함 종류 조건을 만든다.

---

## 5. WebSocket — 프레임 보내기

### 5.1 연결과 프레임 전송

```
ws://<서버>:8000/ws?station=ST-02&mode=manual
```

- `station`은 항상 넣는다. `mode`는 `manual`(수동 — 검사마다 피드백) / `auto`(자동 — 피드백 건너뜀), 없으면 `auto`. 모드를 바꾸려면 새로 연결한다.
- 연결 직후 `{"state": "searching"}`이 온다. **이 첫 메시지를 받은 때를 연결 성공으로 본다.** 서버는 연결을 수락한 뒤 스테이션을 검사해 close 코드로 닫으므로, 거부될 때도 `onOpen`이 먼저 불리고 바로 `onClose(4403)`이 온다.
- 카메라 프레임을 **JPEG 바이너리 메시지**로 보낸다. 해상도는 1080p 이상을 권장한다 — QI는 프레임을 640px 타일로 나눠 보므로 해상도가 낮을수록 작은 결함을 놓친다. 촬영 조건은 §7.
- **초당 10프레임 이하**로 보내고, **이전 프레임 전송이 끝나기 전의 새 프레임은 버린다** (쌓아 두면 화면과 판정 사이가 벌어진다).
- 깨진 프레임은 서버가 건너뛴다. 연결은 유지된다.
- **연결 하나 = 세션 하나.** 연결을 유지한 채 제품을 계속 바꿔 가며 비춘다. 제품을 비추지 않는 동안 메시지가 오지 않는 것은 정상이다 — 앱은 ping(5초)으로 연결을 확인한다. 프록시는 1시간 동안 아무것도 오가지 않는 연결을 닫는다.

### 5.2 거부·장애와 재연결

| close 코드 | 경우 | 앱 처리 |
|---|---|---|
| `4403` | `station`이 미등록이거나 빈 값 | 설정 오류 — 재시도하지 않는다 |
| `4422` | `mode`가 manual·auto가 아님 | 설정 오류 — 재시도하지 않는다 |
| `4503` | 서버 DB 장애 | 재연결 |
| `4409` | 다른 폰이 `/ws`에 붙음 — **새 연결 우선** (2026-12-23, 폰·HMD는 한 쌍만 쓴다) | 재시도하지 않는다. 알리고 검사를 마감한다 (다시 붙으면 그 폰이 밀려난다) |
| 연결 실패 `404` | 주소가 이 서버가 아님 (포트·경로 확인) | 설정 오류 — 재시도하지 않는다 |
| 연결 실패 `502` · 그 밖의 끊김 | 판정 서버 재시작, 네트워크 단절 | 재연결 (새 세션) |

- **재연결 간격**: 첫 재시도는 1초 뒤. 연속으로 실패하면 1초 → 2초 → 4초 → 5초로 늘리고 이후 5초마다 재시도한다. 연결에 성공하면 1초로 되돌린다.
- 같은 폰이 다시 연결해도 새 연결이 앞 연결(서버에 아직 남아 있던 것)을 4409로 닫는다. 앱은 이미 버린 소켓이라 영향이 없다.

### 5.3 폰 상태 — 앱 → 서버 글자 메시지 (2026-12-23)

프레임(바이너리) 사이에 **글자(JSON) 메시지**로 보낸다. 값이 바뀌면 바로(0.5초 안), 안 바뀌어도 5초마다, 연결 직후에 보낸다. 서버는 웹 화면(§5.4)에 그대로 넘기고, `hmd.id`를 그 뒤 시작하는 면 검사 기록(`hmd_id`, §4.5)에 남긴다. 판정에는 쓰지 않는다.

```json
{
  "type": "status", "v": 1,
  "phone": { "app": "0.3.0(4)", "device": "SM-S931N-1a2b3c" },
  "settings": { "station": "ST-02", "mode": "manual", "live_marks": true },
  "hmd": { "ble": "HMD 연결됨", "connected": true, "peer": "HMD-1(AA:BB:CC:DD:EE:FF)", "video": true,
           "name": "HMD-1", "id": "a1b2c3d4e5f60718", "proto": 2, "app": "0.3.0(3)", "camera": "정상",
           "battery": 87, "charging": false, "battery_low": false, "video_url": "http://172.20.10.3:8080",
           "protocol_mismatch": null },
  "hud": { "screen": "H-01", "fields": { "part_no": "ST-02" }, "hint": { "text": "상면 검사 중", "tone": "INFO" },
           "overlay": null, "result": { "decision": "FAIL", "label": "칩찍힘", "face": "상면" } },
  "link": { "received": 1203, "sent": 1187 },
  "alerts": []
}
```

| 필드 | 설명 |
|---|---|
| `v` | 메시지 모양 번호 (지금 1). 받는 쪽은 모르는 필드를 무시한다 |
| `phone` | 폰 앱 버전 · 기기 이름(피드백 `device`와 같은 값) |
| `settings` | M-01 입력값 — 스테이션 · 모드 · HMD 결함 원 |
| `hmd` | BLE 연결 문구·연결 여부·붙은 HMD, HMD 영상 받는 중, HMD HELLO(이름·고유 값·쪽지 규격·앱 버전·카메라·배터리·충전·영상 주소 — 폰이 30초마다 다시 읽는다. 모르면 `null`), 규격 불일치 문구 |
| `hud` | HMD에 보낸 마지막 화면 지시 · 진행 안내 · 예외 띠 · 직전 검사 결과 칸 (앱 M-07 따라 그리기와 같은 값). 결함 원은 `inspect`(§3.3)로 그린다 |
| `link` | 이번 교대에 HMD에서 받은 장수 · 서버로 보낸 장수 (두 번 받아 빼면 초당 장수) |
| `alerts` | 폰에서 확인을 기다리는 알림 창 문구 |

- 64KB를 넘거나 깨졌거나 `type`이 `status`가 아닌 글자 메시지는 서버가 로그만 남기고 무시한다. 연결은 유지된다.

### 5.4 `/watch` — 웹 화면 (2026-12-23)

```
ws://<서버>:8000/watch
```

지금 폰(§5.2 새 연결 우선 — 언제나 하나)의 상태·메시지·프레임을 보낸다. **보기 전용**이다 — 브라우저가 보내는 것은 읽고 버린다. 여러 브라우저가 함께 붙을 수 있다.

| 메시지 (모두 JSON, `frame` 뒤에만 바이너리) | 내용 |
|---|---|
| `{"type": "hello", "phone", "status", "status_at", "recent"}` | 붙자마자 한 번. `phone`: 지금 폰 `{session_id, station, mode, opened_at}` 또는 `null`, `status`: 그 폰의 마지막 상태(§5.3) 또는 `null`, `recent`: 최근 면 검사 `product_end` 5건(새 것이 앞, 피드백 반영) |
| `{"type": "phone", "phone"}` | 폰이 붙음(`phone` 객체) · 끊김(`null`) |
| `{"type": "status", "status", "at"}` | 폰 상태가 옴 (§5.3) |
| `{"type": "message", "message"}` | 폰에 보낸 `searching`·`inspect`·`product_end` 그대로 (§3) |
| `{"type": "frame", "seq"}` + 바이너리 JPEG | 서버가 처리한 프레임. `seq`는 `inspect.seq`와 같다 — 같은 `seq`의 `inspect`가 먼저 온다 (결함 상자를 그 프레임 위에 그린다) |
| `{"type": "feedback", "product_id", "feedback", "feedback_at"}` | 피드백이 바뀜 (§3.6) |

- 메시지는 빠짐없이 차례대로 보내고, **프레임은 최신 1장만** 남긴다 — 느린 브라우저는 프레임을 건너뛴다. 메시지가 300개 넘게 밀리면 서버가 close `1013`으로 닫는다 — 다시 붙으면 `hello`부터 받는다.
- 웹 영상의 초당 장수는 서버가 처리한 속도다 (폰 화면은 HMD가 보낸 장수 그대로라 더 많을 수 있다).
- 인증이 없다 (§8) — 사내망에서만 연다.

---

## 6. 연결이 끊겼을 때

- 끊긴 동안의 프레임은 판정되지 않는다. 다시 보낼 것은 없다 — 재연결 후 제품을 계속 비춘다.
- 끊길 때 진행 중이던 검사는 서버가 `end_reason: "disconnect"`, 판정 없음으로 기록한다. 메시지로는 오지 않는다.
- 끊기기 전에 받은 `result_id`·`product_id`의 기록은 서버에 남아 있어 재연결 뒤에도 조회할 수 있다 (§4).
- 재연결하면 `seq`는 다시 작은 수부터 시작한다 (새 세션).

---

## 7. 촬영 조건

- 검수 장면인 프레임만 검사한다 (LD). 검수 장면이 아니면 `searching`(`not_inspect_scene`)이 온다. LD는 화면 가운데 정사각형(높이 전체, 4:3이면 폭의 75%, 16:9면 56%)만 보고 판단한다.
- 제품이 화면에 보이면 인식한다 (PD가 엣지·상면·하면비닐 중 하나라도 찾으면 된다). 크기·위치 조건은 없다.
- **한 면을 8장(약 1초) 이상 이어서 비춘다.** 그 사이 다른 면이 더 크게 잡히거나 제품이 화면을 벗어나면 검사가 끊긴다.
- **멈출 필요는 없지만, 천천히 돌릴수록 좋다.** 빨리 돌리면 프레임이 흐려져 작은 결함을 놓치고, 실시간 표시가 실제 위치에서 밀려 보인다.
- 결함은 PD가 찾은 제품 상자들을 감싸는 영역에서 찾는다. 영역 안의 배경에서도 결함이 잡힐 수 있다.
- 한 화면에 제품이 여러 개면 모든 결함을 함께 보여 준다 (제품별로 나누지 않는다).

---

## 8. 제약 사항

- **같은 네트워크 전제.** 접속할 수 있는 대역은 서버 방화벽 설정을 따른다 (`DEPLOY.md` §7). 연결이 안 되면 서버 관리자에게 확인한다. USB 연결(`adb reverse tcp:8000 tcp:8000`)로도 된다.
- **인증·HTTPS 없음.** `http://`·`ws://` 평문이므로 Android cleartext traffic 예외 설정이 필요하다.
- **판정 모델은 가모델이다.** 결함 위치·종류가 자주 틀리고, 결함 없는 곳에서도 검출이 나온다. 프레임마다 판정하므로 이런 오탐이 화면에 그대로 보인다.
- **서버 DB 장애 중**에는 새 연결이 거부된다 (`4503`). 이미 연결된 세션의 실시간 메시지는 계속되지만, 그동안의 기록은 조회에서 빠질 수 있다.
- 판정 서버가 재시작하는 동안(모델을 읽는 수십 초) 연결이 끊기고 재연결이 `502`로 실패한다. 조회(dashboard)는 그동안에도 된다.

---

## 9. 앱 구현 요점

- [ ] 서버 주소 하나(`http://<서버>:8000`)를 설정값으로 두고, WebSocket은 `ws://…/ws`, 조회는 같은 주소에 경로를 붙인다
- [ ] `station`·`mode`를 쿼리로 보내고, 첫 `searching`을 연결 성공으로 본다 (§5.1)
- [ ] 프레임은 JPEG 바이너리, 초당 10장 이하, 앞 장이 나가는 중이면 새 장을 버린다 (§5.1)
- [ ] `4403`·`4422`·`404`는 설정 오류로 표시하고 재시도하지 않는다. 그 밖의 끊김은 1→2→4→5초 간격으로 재연결 (§5.2)
- [ ] `4409`(다른 폰이 붙음)는 재시도하지 않고 알린 뒤 검사를 마감한다 (§5.2)
- [ ] 폰 상태를 글자 메시지로 — 바뀌면 바로, 5초마다, 연결 직후 (§5.3)
- [ ] `feedback` 메시지로 최근 검사 카드의 피드백을 바꾼다 (§3.6)
- [ ] `inspect`의 `detections`를 크게 표시하고 0.5초 유지, `searching`이면 지운다 (§3.4)
- [ ] `product_end`의 `decision`(PASS/FAIL)으로 결과를 보여 주고, 수동 모드면 맞음·틀림·확인필요 → `PUT /products/{id}/feedback` (`source: live`) (§3.5·§4.4)
- [ ] 이력·요약·통계: `GET /products`·`/summary`·`/stats`, 면·결함 이름은 `GET /classes` — 이름을 하드코딩하지 않는다 (§4.5~§4.11)
- [ ] 결함 사진: `GET /products/{id}/frames/{seq}.jpg?overlay=1` (`best_seq`·`defect_seqs`), 오버레이 404면 0.5초 뒤 한 번 더 (§4.2·§4.7)
