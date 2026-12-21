# AI팀 검증 코드 기준 — 서버 추론 맞추기 (2026-12-16)

AI팀이 모델별 검증 코드를 줬다: `tools/ld_validate.py`, `tools/pd_validate.py`, `tools/qi_validate.py` (받은 그대로 둔다 — 고치지 않는다). **서버 추론의 기준은 이 코드다** — 서버가 다르면 서버를 고치고, 피치 못할 때만 다르게 두며 그 이유를 여기 적는다. 임곗값(`LD_CONF`·`PD_CONF`·`QI_CONF`)은 근거가 없는 값이라 맞출 대상이 아니다.

이 문서는 아래 출처에서 직접 확인한 것만 사실로 적는다. 저장소의 다른 문서(`DEPLOY.md`의 측정 기록 등)는 정확하지 않을 수 있어 근거로 쓰지 않는다. 확인하지 못한 것은 "모름"으로 적는다.

- 검증 코드: AI팀이 준 파일 3개
- 서버 코드: `server/api/detect.py`·`api.py`·`stream.py`
- HMD·폰 코드: `02_소스/TacitQualityHmd`, `02_소스/TacitQualityMobile`
- 모델 메타: `server/models/*.json`
- Ultralytics: 8.4.117 소스 (`requirements.txt`에 고정된 버전)

## 1. 서버에 반영한 것

| 모델 | 검증 코드의 추론 | 서버 |
|---|---|---|
| LD | 긴 변 448로 줄여 둔 그림 → imgsz 224, Ultralytics 분류 전처리(짧은 변을 224로 Resize → 가운데 224×224 — Ultralytics 소스 확인), argmax | **같게 고침** — 프레임을 긴 변 448로 줄인 뒤(`detect.LD_LONG_SIDE`, INTER_AREA) 같은 전처리. 판정 p ≥ 0.5는 클래스가 2개라 argmax와 같다 |
| PD | imgsz 640, 그 밖은 Ultralytics 기본값 | 원래 같다 — 고칠 곳 없음 |
| QI | PD(conf 0.25) 상자 전부의 합집합 영역을 640 타일 · 간격 512로 덮음(끝 칸은 그림 안으로), 16장씩 추론, 종류 무관 NMS(IoU 0.5), 제품 상자 필터 없음. PD가 못 찾으면 그림 전체 | **같게 고침** (`detect.find_products`·`inspect`, `QI_REGION_CONF`는 `PD_CONF`와 따로). **다른 점: PD 상자(conf > `PD_CONF`)가 없으면 QI를 돌리지 않는다** (2026-12-16 결정으로 유지) |

- 모델·데이터셋: 검증 코드가 가리키는 데이터셋 3개가 서버 모델 옆 `.json`의 `datasetSeafilePath`와 같다. 학습 imgsz(LD 224, PD·QI 640)와 Ultralytics 버전(8.4.117)도 서버와 같다.
- 확인한 것 (작성 환경): QI — 검증 코드의 `predict_tiles`와 서버 `detect.find_products` + `detect.inspect`에 같은 가짜 PD·QI 모델을 넣어, 무작위 그림 300장(1440×1080 · 960×720 · 3840×2160 · 640보다 작은 그림)에서 결함 목록(종류·점수·좌표)이 모두 같았다. torch·torchvision은 대역으로 돌렸다. LD — 줄인 크기(1440×1080 → 448×336, 3840×2160 → 448×252, 448보다 작으면 그대로).
- 확인한 것 (ohsungsa, 2026-12-16): LD·PD를 AI팀 val 목록으로 실제 모델로 쟀다 — 기록과 거의 같다. LD 590장 [[306, 15], [27, 242]] · 균형정확도 0.9264 (기록 591장 [[307, 15], [26, 243]] · 0.9284), 서버 추론과 검증 코드 방식(imgsz 224, argmax)이 590장 모두 같다. PD mAP50 0.9175 · mAP50-95 0.7521 (기록 0.9155 · 0.7514). 검증 코드 파일 자체를 돌린 것은 아니고 같은 추론을 a4-api 이미지에서 돌렸다. val 만들기·명령·결과는 §6.
- 확인한 것 (ohsungsa, 2026-12-16): QI를 val 121장으로 실제 모델로 쟀다. 검증 코드 함수로 잰 결과가 데이터셋 README의 83판s2 성적과 거의 같다 (conf 0.1 찾음 74/122 — README 74, conf 0.25 66 — README 64). §6.5.
- 모델 `.json`의 QI mAP50 0.968과는 비교하지 않았다. QI 검증 코드는 mAP가 아니라 찾음·정밀도를 낸다.

## 2. 검증 코드에 없는 것 · 모르는 것

- **PD val 목록**: `pd_validate.py`는 val 목록 파일(`검증목록.xlsx`의 `PD_val…` 시트, 또는 tsv)을 받는다. 무작위로 뽑은 몫이 있어 규칙으로 다시 만들 수 없다고 코드에 적혀 있다. 그 목록을 2026-12-16 받아 `tools/val_lists/pd_val.tsv`로 옮겼다.
- **PD "운영 비식별화"**: `pd_validate.py`에 `conf >= 0.5(운영 비식별화 문턱)` 한 줄뿐이다. 무엇을 · 어떻게 · 어디에 가리는지 없다. 서버·HMD·폰 코드에도 비식별화는 없다.
- **데이터셋 그림을 줄인 방식**: LD(긴 변 448)·PD(너비 1920)의 보간 방식과 JPEG 품질이 없다. 서버 LD는 INTER_AREA로 두었다.
- **데이터셋 그림 비율**: 검증 코드에 적힌 것은 QI("원본 3840x2160")뿐이다. PD는 "너비 1920으로 줄인 jpg", LD는 "긴 변 448"뿐이라 비율을 모른다. QI도 모든 그림이 그 크기인지는 데이터셋을 보지 않아 모른다.
- **촬영 장비**: 세 데이터셋 모두 어떤 카메라로, 어떤 거리에서 찍었는지 없다.
- **QI 검증에 쓴 PD 모델**: `qi_validate.py`는 PD 모델을 인자로 받는다. AI팀이 점수를 낼 때 어느 PD를 썼는지 모른다 — 서버 PD(`20261210185259`)와 다르면 QI 영역이 다르다.
- **연결·규칙**: 검증 코드는 모델을 하나씩 잰다. 서버의 LD → PD → QI 연결, 면 판정(가장 큰 PD 상자의 라벨), "같은 면 8장 중 결함 2장이면 FAIL"은 재지 않는다.

## 3. 프레임 비율

HMD 송출은 **4:3 1440×1080 그대로 둔다** (2026-12-16 결정. HMD `MainActivity.kt`의 MJPEG 크기). 미리보기도 4:3이라 둘 다 센서 화각 전체를 쓴다고 코드에 적혀 있다. 16:9로 바꾸면 4:3 센서의 위아래가 잘린다 — 장비가 실제로 어떻게 자르는지는 재지 않았다.

| 모델 | 비율의 영향 (Ultralytics 8.4.117 전처리 기준) |
|---|---|
| LD | **잘린다.** 높이 전체를 한 변으로 하는 가운데 정사각형만 본다 — 4:3 1440×1080은 x 180~1260(폭의 75%, 좌우 12.5%씩 버림), 16:9는 폭의 56%(좌우 22%씩). 좌우로 비켜 있는 제품은 LD에 안 보여 기타장면이 될 수 있다 (그러면 PD·QI를 돌리지 않는다). 학습 그림의 비율이 다르면 학습 때 버려진 부분과 HMD에서 버려지는 부분이 다르다. 남은 정사각형에 담기는 장면의 넓이는 카메라의 세로 화각이 정한다 |
| PD | 잘리지 않는다. 긴 변을 640에 맞추고 남는 곳을 채운다(letterbox) — 1920×1080은 640×360(1/3), 1440×1080은 640×480(0.44배). 같은 카메라라면 4:3에서 제품이 약 1.33배 크게 들어간다. 영향은 재지 않았다 |
| QI | 잘리지도 줄지도 않는다 — 원본 화소 그대로 640 타일. 비율은 타일 수만 바꾼다. 문제는 해상도다 (4) |

```bash
# 서버에서 데이터셋 그림 크기 확인 (LD: 448x336이면 4:3, 448x252이면 16:9)
file datasets/ld/0_검수장면/* datasets/ld/1_기타장면/* | grep -o '[0-9]*x[0-9]*' | sort | uniq -c
```

## 4. 화질

- **해상도**: QI 검증 코드는 3840×2160 원본을 줄이지 않고 쓴다. 서버 프레임은 1440×1080이다. 카메라·거리가 달라 같은 결함이 몇 화소로 찍히는지는 모른다 — 같은 장면을 같은 거리에서 찍었다면 결함이 약 2.7배(3840/1440) 작게 찍힌다. 코드로는 맞출 수 없다.
- **압축** — 서버로 오는 경로는 두 가지이고, 둘 다 HMD에서 JPEG 품질 80으로 시작한다 (HMD 코드).
  - 압축 안 함(`/ws` 직접): 폰이 HMD JPEG를 그대로 보내고, 서버가 푼다 (폰 `AiDirectLink.kt`).
  - WebRTC(게이트웨이): 폰이 JPEG를 풀어 VP8(4~12Mbps)로 다시 압축하고, 게이트웨이가 풀어 I420으로 넘긴다 (폰 `AiEdgeLink.kt`, `gateway.py`) — 압축을 한 번 더 거친다.
  - 데이터셋 그림의 압축(품질)은 모른다.
- **데이터로 맞추기**: HMD 프레임을 학습·val에 넣는 것이 근본 해결이다. 서버는 면이 잡힌 프레임(PD 상자가 있는 프레임)을 모두 `product_frames/`에 저장한다 — 압축 안 함 경로는 받은 JPEG 그대로, WebRTC 경로는 I420을 JPEG 품질 90으로 (`api.save_frame`). 기타장면·제품 없는 프레임은 저장하지 않아 LD용으로는 모자란다.

## 5. AI팀에 요청할 것

- **LD**: val 목록 xlsx 8·9행이 같은 파일 — 9행에 들어갈 파일(`00049_04761_…-Scene-041-t350741-006.jpg`로 보임), 448로 줄인 보간 방식·JPEG 품질, 학습 영상의 촬영 장비·해상도·비율
- **PD**: "운영 비식별화"가 무엇인지(무엇을 · 어떻게 · 어디에, 이 시스템이 할 일인지), 원본 촬영 장비·해상도·비율과 너비 1920으로 줄인 방식, HMD 프레임(4:3 1440×1080, JPEG·VP8)을 학습·val에 넣을지, (선택) 가장 큰 상자의 라벨 = 면이 맞는 비율
- **QI**: 검증 점수에 쓴 PD 모델, 데이터셋 그림의 촬영 장비·크기

## 6. 서버에서 잰 기록 (ohsungsa)

### 6.1 데이터셋과 val 목록

서버의 `datasets/`(프로젝트 폴더 아래, git 밖 — 사람이 둔다)에 AI팀 데이터셋을 풀어 둔다.

| 폴더 | 데이터셋 (검증 코드 설명의 이름) | 구성 |
|---|---|---|
| `datasets/ld/` | `20261210 140747 LabellingDecision YOLO.zip` | `0_검수장면/` · `1_기타장면/` · `manifest.tsv`(file · classIndex · video · …) · `notes.json` |
| `datasets/pd/` | `20261210 185259 ProductDetection YOLO.zip` | `images/` · `labels/`(한 폴더, train/val 안 나뉨) · `classes.txt`(엣지 · 상면 · 하면비닐) · `notes.json` · `sources.json` |
| `datasets/qi/` | `20261204_r83 QI QualityInspection YOLO` (val만) | `val/` · `README.txt` · `classes.txt` · `data.yaml` · `manifest.tsv` · `notes.json` (2026-12-16 `ls`) |

LD·PD zip에는 train/val 구분이 없다. AI팀이 **val 목록** `2. 검증 이미지 목록.xlsx`를 줬다 (2026-12-16). 저장소에는 xlsx 대신 옮긴 tsv만 둔다.

| 시트 | 내용 | 옮긴 파일 |
|---|---|---|
| `설명` | LD: "val 591장 — 검수장면 322 · 기타장면 269". PD: "val 52장 = 영상 단위로 정해진 20장(3개 영상) + 옛 데이터셋 410장에서 무작위 32장" | — |
| `LD_val_591` | No · file(`0_검수장면/…jpg`) · classIndex · class · video | `tools/val_lists/ld_val.tsv` (file · classIndex · video) |
| `PD_val_52` | No · file(사진 이름) · sourceVideo | `tools/val_lists/pd_val.tsv` (file · sourceVideo) |

- **LD 목록의 8·9행이 같은 파일이다** (`0_검수장면/00048_04760_HMD_면 검사 테스트2-Scene-041-t350741-004.jpg`). 서로 다른 사진은 **590장(검수장면 321 · 기타장면 269)**이고, tsv에는 한 번만 옮겼다. 목록이 이름순인데 9행 다음이 `00050_…`이다. md5 규칙에는 있고 목록에는 없는 사진이 한 장 있다: `0_검수장면/00049_04761_HMD_면 검사 테스트2-Scene-041-t350741-006.jpg` (서버 `make_val.py` 출력). 9행 자리로 보이지만 추정이다 — AI팀에 묻는다 (§5).
- LD 목록의 video 46개는 모두 `ld_validate.py`의 규칙(`md5(video) % 10 < 2`)으로도 val이다 (xlsx의 video 값으로 계산).
- PD는 무작위 몫이 있어 규칙으로 만들 수 없다 (`pd_validate.py` 설명). `pd_validate.py`에는 `tools/val_lists/pd_val.tsv`를 목록으로 줄 수 있다 (첫 칸이 file인 tsv).

### 6.2 val 폴더 만들기 — `tools/make_val.py`

tsv 목록대로 `datasets/ld_val/`과 `datasets/pd_val/`을 **지우고 새로 만든다.** 사진·라벨은 원본의 하드링크라 디스크를 더 쓰지 않고, 지워도 원본은 남는다. 다시 실행해도 결과가 같다.

1. 목록을 원본과 대조한다. LD는 사진이 있는지, `manifest.tsv`의 classIndex·video가 같은지, 폴더와 classIndex가 맞는지 본다. PD는 사진과 라벨이 있는지 보고, `sources.json`의 원본 영상과 같은지 출력만 한다. **하나라도 어긋나면 아무것도 지우지 않고 멈춘다.**
2. `ld_val`·`pd_val`을 통째로 지운다. 옛 `labels.cache`도 같이 지워진다.
3. 하드링크로 다시 만들고 `pd_val/data.yaml`을 쓴다 (`path: /data/pd_val`, train·val 모두 `images`, names는 `pd/classes.txt` 순서).
4. 폴더 내용이 목록과 정확히 같은지, 모두 원본과 같은 파일인지 다시 확인한다.

```bash
# 프로젝트 폴더에서. 기대: ld_val 0_검수장면 321 · 1_기타장면 269 / pd_val 사진 52 · 라벨 52
python3 tools/make_val.py
```

**2026-12-16 서버 결과** — 처음에는 같은 목록을 넣은 셸 명령(저장소에 두지 않음, 사진·라벨이 있는지만 확인)으로 만들었다: `ld_val 0_검수장면 321 · 1_기타장면 269`, `pd_val images 52 · labels 52`. 같은 날 저장소를 서버 프로젝트 폴더에 붙여 넣고 `make_val.py`로 다시 만들었다 — 결과가 같다.

```
LD 목록 590장 {'0': 321, '1': 269} · 규칙(md5) 591장 · 겹침 590
  규칙에만: 0_검수장면/00049_04761_HMD_면 검사 테스트2-Scene-041-t350741-006.jpg
PD 목록 52장 · {'원본 영상 같음': 20, 'sources.json 에 없음': 32}

만듦: datasets/ld_val 0_검수장면 321 · 1_기타장면 269
만듦: datasets/pd_val 사진 52 · 라벨 52 · 상자 엣지 46 · 상면 22 · 하면비닐 98
```

- LD 590장 모두 `manifest.tsv`의 classIndex·video와 같다.
- PD: `sources.json`에 원본 영상이 있는 20장은 모두 목록과 같고, 32장은 `sources.json`에 없다. `설명` 시트의 "영상 단위 20장 + 옛 데이터셋에서 무작위 32장"과 장수가 같다. 상자 166개는 §6.3 PD val의 Ultralytics `Instances` 166과 같다.

### 6.3 LD·PD 재기

`a4-api` 이미지 안에서 돈다. GPU를 쓰지만 서비스는 멈추지 않는다.

```bash
cd /home/ohsung/odServer && docker run --rm -i --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/datasets/ld_val:/data/ld_val:ro \
  -v $PWD/datasets/pd_val:/data/pd_val \
  a4-api python - <<'EOF'
import os
from ultralytics import YOLO
import detect

# LD — 서버 방식(detect.read_image → scene_prob, LD_CONF) · AI팀 ld_validate 방식(파일 경로 그대로, imgsz 224, argmax)
m = YOLO(str(detect.LD_MODEL))
idx = {n: i for i, n in m.names.items()}[detect.LD_CLASS]
for how in ('서버 방식', 'AI팀 방식'):
    cm = [[0, 0], [0, 0]]
    for t, cls in enumerate(('0_검수장면', '1_기타장면')):
        d = f'/data/ld_val/{cls}'
        for n in sorted(os.listdir(d)):
            f = f'{d}/{n}'
            if how == '서버 방식':
                p = detect.scene_prob(m, detect.read_image(open(f, 'rb').read()))
                cm[t][0 if p >= detect.LD_CONF else 1] += 1
            else:
                r = m.predict(f, imgsz=224, verbose=False)[0]
                cm[t][0 if int(r.probs.top1) == idx else 1] += 1
    miss, fa = cm[0][1] / sum(cm[0]), cm[1][0] / sum(cm[1])
    print(f"LD {how}: {sum(map(sum, cm))}장 confusion {cm} · 놓침 {cm[0][1]} ({miss:.4f}) · 오탐 {cm[1][0]} ({fa:.4f}) · 균형정확도 {1 - (miss + fa) / 2:.4f}")
print("LD 기록(591장): confusion [[307, 15], [26, 243]] · 놓침 15 (0.0466) · 오탐 26 (0.0967) · 균형정확도 0.9284")

# PD — ultralytics val (imgsz 640, 학습 기록과 같은 방식)
pd = YOLO(str(detect.PD_MODEL))
r = pd.val(data='/data/pd_val/data.yaml', imgsz=640, batch=16, device=0, workers=0, plots=False, project='/tmp/val', verbose=False)
print('PD 결과', {k.replace('metrics/', ''): round(v, 5) for k, v in r.results_dict.items()})
print('PD 기록', {'precision(B)': 0.90619, 'recall(B)': 0.78516, 'mAP50(B)': 0.91555, 'mAP50-95(B)': 0.75144})
EOF
```

- `workers=0`: 컨테이너의 공유 메모리(기본 64MB)가 모자라 데이터 로더 작업자가 실패할 수 있어서 쓴다.
- `pd_val`은 쓰기 가능하게 붙인다. Ultralytics가 `labels.cache`를 만든다.

**2026-12-16 결과 (ohsungsa, RTX 5070 Ti, Ultralytics 8.4.117)**

| LD | 장수 | confusion (줄 정답, 칸 판정) | 놓침 | 오탐 | 균형정확도 |
|---|---|---|---|---|---|
| 기록 (모델 `.json`) | 591 | [[307, 15], [26, 243]] | 15 (0.0466) | 26 (0.0967) | 0.9284 |
| 서버 방식 | 590 | [[306, 15], [27, 242]] | 15 (0.0467) | 27 (0.1004) | 0.9264 |
| AI팀 방식 | 590 | [[306, 15], [27, 242]] | 15 (0.0467) | 27 (0.1004) | 0.9264 |

- 검수장면: 목록에서 빠진 1장(8·9행 중복)이 맞힌 사진이었다 (307 → 306). 놓침 15장은 기록과 같다.
- 기타장면: 1장이 오탐으로 기록과 다르다. 어느 사진인지는 찾아보지 않았다.
- 서버 방식과 AI팀 방식이 590장 모두 같다.

| PD (ultralytics val, imgsz 640) | 장수 | precision | recall | mAP50 | mAP50-95 |
|---|---|---|---|---|---|
| 기록 (모델 `.json` `score`) | 52 | 0.90619 | 0.78516 | 0.91555 | 0.75144 |
| AI팀 목록 | 52 | 0.91694 | 0.77988 | 0.91753 | 0.75206 |

- mAP50 +0.002, mAP50-95 +0.0006으로 거의 같고, recall은 조금 낮다. train 사진이 섞였다면 네 값이 모두 기록보다 높게 나온다 → **val 52장이 맞다고 본다.** precision·recall은 F1이 가장 큰 conf에서 고른 값이라 작은 차이에도 더 움직인다.
- 남은 작은 차이의 원인은 모른다. 학습 PC와 서버의 JPEG 디코더·GPU 차이로 짐작한다.

### 6.4 서버 이미지의 코드 (2026-12-16)

`a4-api` 이미지 안의 코드는 **커밋 `67580c9`(2026-12-15)**다. `detect.py` sha256 `32427013…`, `stream.py` `87e9b356…`. 이 커밋의 파일과 해시를 대조해 찾았다. §1의 서버 변경 두 가지는 **아직 배포되지 않았다**: `1225265`(LD 긴 변 448로 줄임), `6a993df`(QI를 검증 코드와 같게). 같은 날 저장소를 서버 프로젝트 폴더에 붙여 넣고 `a4-api`를 다시 빌드·재시작했다 — **2026-12-16 14:35 배포** (DEPLOY.md §5.1의 2·3).

- 재시작 전: 옛 컨테이너의 옵션(network `a4-net` · 포트 8000 · restart `unless-stopped` · GPU 0 · 마운트 5개 · `DATABASE_URL`)이 DEPLOY.md의 `docker run`과 같은지 `docker inspect`로 확인했다. `TZ`는 Dockerfile의 `ENV TZ=Asia/Seoul`에서 온다.
- 배포 뒤: `BUILD OK`, 이미지 안 `detect.py` `0aec343f…` · `stream.py` `d6f9a7aa…`, `API ready`, `startup`(ld_conf 0.5 · pd_conf 0.25 · qi_conf 0.25) 다음 `db_ready`. `qi_region_conf`는 `startup` 로그에 없고 연결마다 DB에 남기는 `CONFIG`에만 있다.
- 배포한 이미지만으로(`tools/qi_val.py`만 붙여) QI를 다시 쟀다. §6.5 재기 2와 모든 숫자가 같다 (conf 0.25 찾음 67/122 · 사진 단위 결함 101장 NG 72 · 정상 20장 NG 6).
- 아래는 배포 전의 기록이다.

- §6.3 LD 결과는 그대로 유효하다. 옛 `scene_prob`에는 줄이는 단계가 없지만, LD 데이터셋 그림은 이미 긴 변 448로 줄여 둔 것이다 (`ld_validate.py` 설명). 새 코드도 448보다 클 때만 줄이므로 입력이 같다. 데이터셋 그림 크기를 서버에서 직접 세지는 않았다 (명령은 §3).
- PD 추론은 두 커밋 사이에 바뀌지 않았다 (`PD_IMGSZ` 640).
- `tools/qi_val.py`는 새 `detect.find_products`(상자와 영역을 함께 돌려줌)·`inspect(…, region)`에 맞춰져 있어, 이 이미지로는 돈다고 볼 수 없다. 배포 전에 새 코드로 재려면 저장소의 파일을 서버 `/tmp/qi_srv/`에 두고 컨테이너에 덮어 붙인다 (§6.5 재기 2). 서버의 `api/`와 서비스는 건드리지 않는다.

```bash
# 이미지 안 코드 확인 — 2026-12-16 배포 이미지는 detect.py 0aec343f…, stream.py d6f9a7aa….
# 저장소는 2026-12-21 판정 코드 정리로 detect.py fd78f63c…, stream.py e816882c… — 다시 배포한 뒤에는 이 값과 같아야 한다
docker run --rm --entrypoint sh a4-api -c 'sha256sum detect.py stream.py'
```

### 6.5 QI — 데이터셋 확인 · 재기 (2026-12-16)

`datasets/qi/`: `val/`(`images/` · `labels/`) · `README.txt` · `classes.txt` · `data.yaml` · `manifest.tsv` · `notes.json`. train 사진은 서버에 없다.

- 클래스 18개 (`classes.txt` = `data.yaml` = `notes.json`): 0 칩찍힘 … 9 비닐찍힘 · 12 이물찍힘 · 13 굴곡 · 15 소재불량 · 16 미성형 · 17 크랙. `notes.json`: `made` 2026-12-04T19:00:27, `round` 83판 — 서버 QI 모델 파일 이름(`…20261204190027`)과 시각이 같다. README: "r83s2 … 12-04 18:48 끝 — 이 묶음의 모델".
- `manifest.tsv`: train 19042 · val 121.
- `val/`: 사진 121 · 라벨 121 (라벨 없는 사진 0).

| val | 사진 크기 | 사진 | 빈 라벨 | 상자 | 종류별 상자 | 0~1 밖 값 |
|---|---|---|---|---|---|---|
| 20260923 | 2160×3840 | 66 | 12 | 73 | 이물찍힘 35 · 칩찍힘 15 · 소재불량 12 · 비닐찍힘 11 | 0 |
| 20261001 | 3840×2160 | 55 | 8 | 49 | 굴곡 19 · 미성형 19 · 크랙 10 · 칩찍힘 1 | 0 |

- 합계 상자 122 · 종류별 수가 README의 val("121장 · 상자 122 (이물찍힘 35, 미성형 19, 굴곡 19, 칩찍힘 16, 소재불량 12, 비닐찍힘 11, 크랙 10)")과 같다.
- README의 성적 (val 정답 v3, 122곳 · 찾음 / 종류까지 / 정밀도): **83판s2** conf 0.1 74 / 50 / 48%, conf 0.25 64 / 45 / 64%. README의 추론은 PD 합집합 영역 → 640 타일 → NMS(`qi_validate.py`와 같은 순서). 그 성적을 낸 "같은 자리" 잣대와 PD 모델은 README에 없다 — 모름.

```bash
# 확인한 명령 (GPU 필요 없음)
docker run --rm -i -v $PWD/datasets/qi/val:/data/val:ro a4-api python - <<'PY'
import collections, os
from PIL import Image
imgs = sorted(os.listdir('/data/val/images'))
labs = set(os.listdir('/data/val/labels'))
print('사진', len(imgs), '라벨 파일', len(labs))
print('라벨 없는 사진', [n for n in imgs if os.path.splitext(n)[0] + '.txt' not in labs][:5])
c = collections.Counter()
for n in imgs:
    day = n[:8]
    w, h = Image.open(f'/data/val/images/{n}').size
    c[day, '사진', f'{w}x{h}'] += 1
    lab = f'/data/val/labels/{os.path.splitext(n)[0]}.txt'
    lines = [l.split() for l in open(lab, encoding='utf-8') if l.strip()] if os.path.exists(lab) else []
    c[day, '빈 라벨 사진', ''] += not lines
    for p in lines:
        c[day, '상자 종류', p[0]] += 1
        c[day, '0~1 밖 값이 있는 상자', ''] += any(not 0 <= float(v) <= 1 for v in p[1:5])
for k, v in sorted(c.items()):
    print(*k, v)
PY
```

#### 재기 1 — AI팀 기준 (`qi_validate.py` 함수 그대로)

`qi_validate.py`는 zip을 받는다. 서버에는 zip이 없어서, 코드를 고치지 않고 모듈로 불러 함수(`predict_tiles` · `read_gt` · `same`)를 쓰고 `val/` 폴더를 바로 읽는다. 세는 부분은 `main()`과 같다. "같은 자리" = IoU ≥ 0.2 또는 한쪽 상자가 다른 쪽에 50% 넘게 덮임.

```bash
cd /home/ohsung/odServer && docker run --rm -i --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/datasets/qi/val:/data/val:ro \
  -v $PWD/tools/qi_validate.py:/app/qi_validate.py:ro \
  a4-api python - <<'EOF' 2>&1 | grep -v -e '^==*$' -e CUDA -e NVIDIA -e license -e '^$'
import os
import cv2
import numpy as np
from ultralytics import YOLO
import qi_validate as q   # AI팀 코드 — 고치지 않고 함수만 쓴다

qi = YOLO('/app/models/yolo_quality_inspection_model_20261204190027.pt')
pd = YOLO('/app/models/yolo_product_detection_model_20261210185259.pt')
confs = [0.1, 0.25]
D = '/data/val'
gts, preds = {}, {}
for n in sorted(os.listdir(f'{D}/images')):
    img = cv2.imdecode(np.fromfile(f'{D}/images/{n}', np.uint8), cv2.IMREAD_COLOR)   # main() 과 같은 읽기
    H, W = img.shape[:2]
    gts[n] = q.read_gt(open(f'{D}/labels/{os.path.splitext(n)[0]}.txt', encoding='utf-8').read(), W, H)
    preds[n] = q.predict_tiles(qi, pd, img, min(confs))
print(f'val 그림 {len(gts)}장')

# 아래는 qi_validate.main() 의 셈 그대로
n_gt = sum(map(len, gts.values()))
for conf in confs:
    hit = cls_ok = n_pred = ok_pred = 0
    for n, gs in gts.items():
        P = [p for p in preds[n] if p[1] >= conf]
        for c, g in gs:
            loc = [p for p in P if q.same(p[2:], g)]
            hit += bool(loc); cls_ok += any(p[0] == c for p in loc)
        n_pred += len(P)
        ok_pred += sum(1 for p in P if any(q.same(p[2:], g) for _, g in gs))
    print(f"conf {conf}: 정답 {n_gt}곳 — 찾음 {hit}({hit / max(1, n_gt):.1%}) · 종류까지 {cls_ok} | "
          f"예측 {n_pred} · 정밀도 {ok_pred}/{n_pred}({ok_pred / max(1, n_pred):.1%})")
print('README 83판s2 (val v3, 122곳): conf 0.1 찾음 74 · 종류까지 50 · 정밀도 48% / conf 0.25 64 · 45 · 64%')
EOF
```

**2026-12-16 결과**

| 정답 122곳 | 찾음 | 종류까지 | 예측 | 정밀도 |
|---|---|---|---|---|
| README 83판s2, conf 0.1 | 74 | 50 | — | 48% |
| 서버, conf 0.1 | 74 | 51 | 199 | 51.8% (103) |
| README 83판s2, conf 0.25 | 64 | 45 | — | 64% |
| 서버, conf 0.25 | 66 | 47 | 120 | 60.0% (72) |

- README 성적과 찾음 0~2곳, 종류까지 1~2곳 차이다. **서버에 둔 QI 모델과 검증 코드의 타일 추론이 AI팀 측정과 같은 수준을 낸다.** README가 어느 PD 모델과 잣대로 쟀는지는 모른다 (위).
- `NMS time limit 2.050s exceeded` 경고가 한 번 났다. 이때 그 사진 한 장의 결과가 일부 빠질 수 있다 (Ultralytics). 어느 사진인지는 모른다.

#### 재기 2 — 서버 코드 (`tools/qi_val.py`)

`detect.find_products` · `detect.inspect` · `stream.judge`로 잰다. 서버 이미지가 옛 코드라(§6.4), 저장소의 `api/detect.py` · `api/stream.py` · `tools/qi_val.py`를 서버 `/tmp/qi_srv/`에 두고 컨테이너에 덮어 붙인다. 서버의 `api/`와 서비스는 건드리지 않는다. 파일은 git으로 받지 않는다. 2026-12-16에는 세 파일의 내용을 담은 셸 스크립트(`qi_measure.sh`, 저장소에 두지 않음)로 옮겼다. 그 뒤 저장소를 서버 프로젝트 폴더에 붙여 넣었으므로, 이제는 `/tmp/qi_srv/` 대신 `$PWD/api/detect.py` · `$PWD/api/stream.py` · `$PWD/tools/qi_val.py`를 붙이면 된다.

- 붙일 파일이 없는 채로 `docker run -v`를 하면 docker가 그 경로에 빈 폴더를 만들고, 컨테이너가 뜨지 않는다 ("not a directory"). 해시를 먼저 확인한다.
- "찾음"의 잣대가 재기 1과 다르다: 정답 상자와 IoU ≥ 0.1로 겹치면 찾음이다 (0.5도 출력). 결함이 수십 px로 작아서다.

```bash
cd /home/ohsung/odServer
sha256sum /tmp/qi_srv/detect.py /tmp/qi_srv/stream.py /tmp/qi_srv/qi_val.py   # 저장소의 세 파일과 같아야 한다
docker run --rm --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/datasets/qi/val:/data/qi_val:ro \
  -v /tmp/qi_srv/qi_val.py:/app/qi_val.py:ro \
  -v /tmp/qi_srv/detect.py:/app/detect.py:ro \
  -v /tmp/qi_srv/stream.py:/app/stream.py:ro \
  a4-api python qi_val.py 2>&1 | grep -v -e '^==*$' -e CUDA -e NVIDIA -e license -e Ultralytics -e '^$' \
  | tee qi_val_$(TZ=Asia/Seoul date +%Y%m%d_%H%M).log
```

**2026-12-16 결과** — `detect.py` `0aec343f…` · `stream.py` `d6f9a7aa…` · `qi_val.py` `e6261f1e…`로 쟀다. 그 뒤 `qi_val.py`는 출력 두 곳만 고쳤다: conf 0.25 줄이 두 번 찍히던 것, 머리말의 "× 0.9" → "× 1". 숫자는 바뀌지 않는다.

- PD가 제품을 못 찾은 사진: 0장. 모든 사진에서 QI를 돌렸다.

| 상자 단위, IoU ≥ 0.1 | 전체 122곳 | 20260923 (73곳) | 20261001 (49곳) |
|---|---|---|---|
| 타일 (서버), conf 0.1 | 찾음 76 · 종류까지 51 · 정밀도 51% (199개) | 56 · 38 · 60% (126) | 20 · 13 · 34% (73) |
| 타일 (서버), conf 0.25 | 67 · 46 · 61% (120) | 50 · 33 · 68% (81) | 17 · 13 · 46% (39) |
| 통째 640 (비교용), conf 0.1 | 5 · 4 · 55% (11) | 5 · 4 · 60% (10) | 0 · 0 · 0% (1) |

- IoU ≥ 0.5로 보면 conf 0.25에서 찾음 48 · 종류까지 33 · 정밀도 40%다.
- 예측 수(conf 0.1에서 199, 0.25에서 120)가 재기 1과 같다. 상자를 하나씩 대조하지는 않았다.
- 통째 640은 거의 못 찾는다. 타일로 돌려야 한다 (README와 같다).
- 종류별 찾음 (conf 0.25, IoU ≥ 0.1): 비닐찍힘 10/11 · 칩찍힘 11/16 · 이물찍힘 25/35 · 미성형 10/19 · 소재불량 5/12 · 크랙 3/10 · 굴곡 3/19. README "한계"에 "굴곡 · 미성형 · 크랙은 예가 적다"고 적혀 있다.

사진 단위 판정 (`stream.judge`, `QI_CONF` 0.25, LD는 빼고 봄):

| | 결함 사진 → NG / OK | 정상 사진 → NG / OK |
|---|---|---|
| 전체 | 101장: 72 / 29 | 20장: 6 / 14 |
| 20260923 | 54장: 46 / 8 | 12장: 3 / 9 |
| 20261001 | 47장: 26 / 21 | 8장: 3 / 5 |

`QI_CONF` 훑기 (전체; 결함 = 결함 사진 101장 중 결함 프레임으로 본 수, 정상 = 정상 사진 20장 중 결함 프레임으로 본 수):

| `QI_CONF` | 0.20 | 0.25 | 0.30 | 0.35 | 0.40 | 0.45 | 0.50 | 0.55 | 0.60 | 0.65 | 0.70 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 결함 /101 | 74 | 72 | 69 | 67 | 63 | 61 | 58 | 52 | 47 | 40 | 28 |
| 정상 /20 | 6 | 6 | 5 | 5 | 4 | 4 | 4 | 3 | 3 | 3 | 1 |
| 찾음 /122 | 70 | 67 | 67 | 64 | 59 | 58 | 55 | 48 | 45 | 40 | 27 |
| 정밀도 | 59% | 61% | 65% | 65% | 66% | 67% | 71% | 71% | 77% | 80% | 81% |

- 날짜별 값은 서버의 `qi_val_<시각>.log`에 있다.
- 이 val은 낱장 사진이다. 서버의 "같은 면 8장 중 결함 2장이면 FAIL"은 재지 않았다. 정상 사진은 20장뿐이라 한 장이 5%다.
