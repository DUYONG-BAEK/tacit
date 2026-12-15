# 학습 데이터셋의 train · val 찾기

모델을 같은 기준으로 재려면 그 모델이 학습에 쓰지 **않은** 사진(val)이 필요하다. AI팀이 주는 데이터셋 zip에는 train/val 폴더가 따로 없어서, 학습 기록으로 val을 다시 찾는다. 찾은 val은 `check_models.py`(DEPLOY.md §6.5)의 `--samples`로 넣는다.

- 데이터셋은 Seafile `/학습용데이터/<날짜>/…YOLO.zip`이다 (모델 옆 `.json`의 `datasetSeafilePath`).
- 서버의 `datasets/` 아래에 풀어 둔다. 사람이 두는 폴더이고 git에는 올리지 않는다.
- **찾은 목록이 맞는지는 학습 기록의 숫자와 같게 나오는지로 확인한다.** AI팀의 split 스크립트를 직접 본 것은 아니다.

```bash
# Windows PC → 서버 (<서버IP>는 서버 주소)
ssh root@<서버IP> "mkdir -p /home/ohsung/odServer/datasets"
scp "20261210 140747 LabellingDecision YOLO.zip" root@<서버IP>:/home/ohsung/odServer/datasets/ld.zip
scp "20261210 185259 ProductDetection YOLO.zip" root@<서버IP>:/home/ohsung/odServer/datasets/pd.zip

# 서버 (프로젝트 폴더에서)
cd datasets && unzip -q ld.zip -d ld && unzip -q pd.zip -d pd; cd ..
```

---

## 1. LD (`yolo_labelling_decision_model_20261210140747`) — 찾음 · 검증함

**데이터셋** `datasets/ld/`: `0_검수장면/`(1654장), `1_기타장면/`(1556장), `manifest.tsv`, `notes.json`

`manifest.tsv` 열: `file`(예: `0_검수장면/00000_20260826 103204-Scene-002-01.jpg`), `classIndex`, `video`(원본 영상, 예: `20260826 103204`), `kind`, `how`, `path`

**규칙** — 모델 옆 `.json`의 `split`:

```
"how": "원본영상 261개 단위(md5 % 10 < 2 → val)"
val: 0_검수장면 322, 1_기타장면 269, valVideos 46
```

기록에 없는 부분(md5를 무엇으로 계산했는지와 그 값을 숫자로 바꾸는 방법)은 아래처럼 정했다.

- md5 입력: `manifest.tsv`의 `video` 값 (UTF-8)
- 숫자: md5 16진수 결과를 정수로 바꾼 값, `% 10 < 2`이면 val

**확인 (2026-12-15, ohsungsa)** — 후보 두 가지를 계산해 기록과 비교했다.

| md5 입력 | 영상 | val 영상 | val 0_검수장면 | val 1_기타장면 |
|---|---|---|---|---|
| 기록 (`.json`) | 261 | 46 | 322 | 269 |
| `video` | 261 | **46** | **322** | **269** |
| `video` + `kind` | 261 | 45 | 213 | 411 |

`video`로 계산한 쪽이 세 숫자 모두 같다. 이 규칙을 쓴다.

```bash
# 1) 규칙 확인 — 기대: video: val 영상 46, 0_검수장면 322, 1_기타장면 269
python3 - <<'EOF'
import csv, hashlib, collections
rows = list(csv.DictReader(open('datasets/ld/manifest.tsv', encoding='utf-8-sig'), delimiter='\t'))
print('행', len(rows), '영상', len({r['video'] for r in rows}))
for name, key in {'video': lambda r: r['video'], 'video+kind': lambda r: r['video'] + r['kind']}.items():
    val = [r for r in rows if int(hashlib.md5(key(r).encode()).hexdigest(), 16) % 10 < 2]
    c = collections.Counter(r['classIndex'] for r in val)
    print(f"{name}: val 영상 {len({r['video'] for r in val})}, 0_검수장면 {c['0']}, 1_기타장면 {c['1']}")
EOF

# 2) val 사진만 datasets/ld_val/<클래스>/ 로 모은다 (하드링크 — 디스크를 더 쓰지 않는다. 다시 실행해도 된다)
python3 - <<'EOF'
import csv, hashlib, os
rows = csv.DictReader(open('datasets/ld/manifest.tsv', encoding='utf-8-sig'), delimiter='\t')
for r in rows:
    if int(hashlib.md5(r['video'].encode()).hexdigest(), 16) % 10 < 2:
        dst = 'datasets/ld_val/' + r['file']
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        if not os.path.exists(dst):
            os.link('datasets/ld/' + r['file'], dst)
EOF
ls datasets/ld_val/0_검수장면 | wc -l; ls datasets/ld_val/1_기타장면 | wc -l
#   기대: 322, 269
```

**검증 — 서버의 LD로 val을 다시 판정해 학습 기록과 비교 (2026-12-15, ohsungsa)**

학습 기록의 `confusion`은 줄이 정답, 칸이 판정이다 (`[[307, 15], [26, 243]]`: 검수장면 322장 중 놓침 15, 기타장면 269장 중 오탐 26). `missRate` 15/322 = 0.0466, `falseAlarmRate` 26/269 = 0.0967, `top1` 550/591 = 0.9306이 이 표와 맞는다.

| | 검수장면 → 검수 | 놓침 | 오탐 | 기타장면 → 기타 | top1 |
|---|---|---|---|---|---|
| 기록 (`.json`) | 307 | 15 (0.0466) | 26 (0.0967) | 243 | 0.9306 |
| 서버 방식 (`detect.read_image` → `detect.scene_prob`, `LD_CONF` 0.5) | 307 | 15 (0.0466) | 27 (0.1004) | 242 | 0.9289 |
| 학습 검증 방식 (파일 경로를 Ultralytics에 그대로) | 307 | 15 (0.0466) | 27 (0.1004) | 242 | 0.9289 |

- 591장 중 **1장(기타장면 1장이 오탐으로)만 다르다.** val을 바르게 찾았다고 본다. train 사진이 섞였다면 점수가 기록보다 좋게 나온다.
- 두 방식이 같다. 서버의 사진 읽기(PIL, EXIF 회전 반영)가 판정을 바꾸지 않는다.
- 1장 차이는 확률이 0.5 근처인 사진으로 보인다. 학습 PC와 서버는 JPEG을 푸는 라이브러리와 GPU가 달라 확률이 조금 다를 수 있다 (그 사진을 따로 찾아보지는 않았다).

```bash
docker run --rm -i --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/datasets/ld_val:/data/ld_val:ro \
  a4-api python - <<'EOF'
import os
from ultralytics import YOLO
import detect
m = YOLO(str(detect.LD_MODEL))
idx = {n: i for i, n in m.names.items()}[detect.LD_CLASS]
for how in ('서버 방식', '학습 검증 방식'):
    cm = [[0, 0], [0, 0]]
    for t, cls in enumerate(('0_검수장면', '1_기타장면')):
        d = f'/data/ld_val/{cls}'
        for n in sorted(os.listdir(d)):
            f = f'{d}/{n}'
            if how == '서버 방식':
                p = detect.scene_prob(m, detect.read_image(open(f, 'rb').read()))
            else:
                p = float(m.predict(f, imgsz=detect.LD_IMGSZ, device=0, verbose=False)[0].probs.data[idx])
            cm[t][0 if p >= detect.LD_CONF else 1] += 1
    total = sum(map(sum, cm))
    print(f"{how}: confusion {cm}, top1 {(cm[0][0] + cm[1][1]) / total:.4f}, "
          f"놓침 {cm[0][1]} ({cm[0][1] / sum(cm[0]):.4f}), 오탐 {cm[1][0]} ({cm[1][0] / sum(cm[1]):.4f})")
print("기록:      confusion [[307, 15], [26, 243]], top1 0.9306, 놓침 15 (0.0466), 오탐 26 (0.0967)")
EOF
```

**검증한 범위** — LD는 바꿀 것 없이 지금 그대로 쓴다 (서버 이미지에 2026-12-14부터 들어 있다).

- 확인한 것: val을 바르게 찾았다. 서버의 LD가 학습 때와 같은 성능을 낸다 (설치·사진 읽기에 문제가 없다).
- 확인하지 않은 것: 이 성능이 현장에 충분한가. LD가 검수장면을 놓치면 그 프레임에서 면 검사가 제품 없음과 같이 끊긴다 (`api.py` `not_inspect_scene`). 판정에 같은 면 연속 8장이 필요해, 한 장만 놓쳐도 그 검사는 미완료가 된다. val의 프레임당 놓침 4.7%를 서로 무관하다고 단순 계산하면 8장이 모두 통과할 확률은 약 68%(0.953⁸)다. 다만 val은 어려운 장면을 고르게 모은 것이고 실제 영상은 앞뒤 프레임이 닮아서, 현장에서 이만큼 끊긴다는 뜻은 아니다.
- 오탐(약 10%)은 다음 단계인 PD가 제품이 없으면 걸러 내어 영향이 작다.
- `LD_CONF`를 정할 때는 이 val의 놓침·오탐(`check_models.py --ld-conf`)과 운영 기록에서 `not_inspect_scene`으로 끊긴 검사가 얼마나 되는지를 함께 본다.

**쓸 때 주의**

- `0_검수장면` 사진은 PD 학습 데이터에서 가져왔다 (`path`가 `PD34ds:PD-재학습-20261202-34판-상면엣지/ds/train/images/…`). 그래서 **PD 비교에는 쓰지 않는다.** 그 사진으로 학습한 PD가 유리하게 나온다.
- `notes.json`의 `testVideosNotRemoved`: 시험용 영상(`MOV20261124_095631`, `_091735`)은 데이터셋에서 빼지 않았다. 이 두 영상으로 LD를 시험하면 그 영상이 train에 들어 있을 수 있다.

---

## 2. PD (`yolo_product_detection_model_20261210185259`) — 아직 못 찾음 (후보 1개 아님으로 확인)

**데이터셋** `datasets/pd/`: `images/`(2662장, 한 폴더), `labels/`(2662개, YOLO 형식), `classes.txt`, `notes.json`, `sources.json`

- 클래스 순서는 `엣지, 상면, 하면비닐`로 모델과 같다 (`classes.txt`, `notes.json`). 라벨 번호를 그대로 쓸 수 있다. 옛 데이터셋(`20260901 092234 …`)은 순서가 반대(`하면비닐, 상면, 엣지`)였다.

**지금까지 아는 것**

- `notes.json`: `train 2,610 · val 52`. AI팀 비교표의 "HMD val52"가 이 val이다 (37판 → 38판 0.882 → 0.907). 장수만 있고, 어느 사진인지는 없다.
- 모델 옆 `.json`(`score`: mAP50 0.9155, mAP50-95 0.7514, precision 0.9062, recall 0.7852)에는 LD와 달리 `split`이 없다.
- `stats.json`(zip 옆): `"images": []`, `"sourceVideos": null`. 목록이 없다.
- `sources.json`: `version`, `sourceVideo`(사진 이름 → 원본 영상 경로, 2404개)뿐이다. split이 없다.
- val 52장은 전체의 2%다. LD 규칙(`md5 % 10 < 2`, 약 20%)과는 다르다.
- 체크포인트의 `train_args`: `data = C:\Users\jimi0\Desktop\학습데이터셋, AI 모델\PD-재학습-20261210-38판-새영상확신부족\ds\data.yaml`, `split = val`, `name = r38_s0`. **AI팀 PC의 `ds/`에는 train·val이 나뉘어 있었고, zip으로 받을 때 한 폴더로 합쳐져 구분이 없어졌다.**
- 체크포인트의 `train_metrics`(precision 0.90619, recall 0.78516, mAP50 0.91555, mAP50-95 0.75144)가 `.json`의 `score`와 같다. 이 값이 val 52장으로 잰 값이다.

**찾는 방법**

1. 단서를 모은다: 체크포인트의 `train_args`·`train_metrics`, 사진 이름의 모양별 장수, 원본 영상 폴더(거치형 / HMD)별 장수, `sourceVideo`에 없는 사진.
2. 단서로 val 52장 후보를 정한다.
3. **후보가 맞는지는 학습 기록의 점수를 다시 재서 확인한다.** 새 PD로 후보 52장을 `val`(imgsz 640)하면 `train_metrics`와 같은 값이 나와야 한다. LD에서 세 숫자를 맞춘 것과 같은 방식이다. train 사진이 섞이면 모델이 이미 본 사진이라 점수가 기록보다 **높게** 나온다.
4. 찾지 못하면 AI팀에 `ds/val/images`의 파일 목록을 받는다 (가장 확실하다).

```bash
# 단서 모으기 (GPU 필요 없음)
docker run --rm -i -v $PWD/models:/app/models:ro -v $PWD/datasets/pd:/data/pd:ro a4-api python - <<'EOF'
import json, re, os, collections, torch
ck = torch.load('/app/models/yolo_product_detection_model_20261210185259.pt', map_location='cpu', weights_only=False)
ta = ck.get('train_args') or {}
for k in ('data', 'split', 'fraction', 'imgsz', 'seed', 'project', 'name'):
    print(' ', k, ta.get(k))
print('train_metrics', ck.get('train_metrics'))
imgs = sorted(os.listdir('/data/pd/images'))
src = json.load(open('/data/pd/sources.json', encoding='utf-8'))['sourceVideo']
print('사진', len(imgs), 'sourceVideo', len(src), '겹침', len(set(imgs) & set(src)))
for p, c in collections.Counter(re.sub(r'\d', '9', os.path.splitext(n)[0]) for n in imgs).most_common(15):
    print(f'  {c:5d} {p}')
for d, c in collections.Counter(os.path.dirname(v) for v in src.values()).most_common(20):
    print(f'  {c:5d} {d}')
EOF

# 후보 확인 — datasets/pd_val/{images,labels}/ 에 후보를 하드링크로 두고 data.yaml 을 만든 뒤:
#   data.yaml: path: /data/pd_val / train: images / val: images / names: {0: 엣지, 1: 상면, 2: 하면비닐}
#   workers=0: 컨테이너의 공유 메모리(기본 64MB)가 모자라 데이터 로더 작업자가 "unable to allocate shared memory" 로 실패한다
docker run --rm -i --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/datasets/pd_val:/data/pd_val \
  a4-api python - <<'EOF'
from ultralytics import YOLO
m = YOLO('/app/models/yolo_product_detection_model_20261210185259.pt')
r = m.val(data='/data/pd_val/data.yaml', imgsz=640, batch=16, device=0, workers=0, plots=False, project='/tmp/val', verbose=False)
print('결과', {k: round(v, 5) for k, v in r.results_dict.items()})
print('기록', {'precision': 0.90619, 'recall': 0.78516, 'mAP50': 0.91555, 'mAP50-95': 0.75144})
EOF
```

**시도한 후보**

| 후보 | 장수 | precision | recall | mAP50 | mAP50-95 | 판단 |
|---|---|---|---|---|---|---|
| 기록 (`train_metrics`) | 52 | 0.90619 | 0.78516 | 0.91555 | 0.75144 | |
| 이름이 `YYYYMMDD HHMMSS-t<7자리>-NNN` (2026-12-15) | 52 | 0.94447 | 0.84311 | 0.95134 | 0.87134 | **아님** — 네 값 모두 기록보다 높다 (train 사진으로 보인다). 원본 영상에 거치형도 섞여 있어 "HMD val52"와도 맞지 않는다 |

첫 시도는 `workers=0` 없이 돌려 공유 메모리 오류가 함께 났다. 값이 기록과 크게 달라 판단은 바뀌지 않을 것으로 보지만, 다시 잴 때는 `workers=0`을 쓴다.

또 하나 확인할 것: `notes.json` 끝에 "등록 판, pin 은 #223 그대로"라고 적혀 있다. 이 38판을 현장에 넣어도 되는지 AI팀에 묻는다.
