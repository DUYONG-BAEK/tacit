# 학습 데이터셋의 train · val 찾기

모델을 같은 기준으로 재려면 그 모델이 학습에 쓰지 **않은** 사진(val)이 필요하다. AI팀이 주는 데이터셋 zip에는 train/val 폴더가 따로 없어서, 학습 기록으로 val을 다시 찾는다. 찾은 val은 `check_models.py`(DEPLOY.md §6.5)의 `--samples`로 넣는다.

- 데이터셋은 Seafile `/학습용데이터/<날짜>/…YOLO.zip`이다 (모델 옆 `.json`의 `datasetSeafilePath`).
- 서버의 `datasets/` 아래에 풀어 둔다. 사람이 두는 폴더이고 git에는 올리지 않는다.
- **찾은 목록이 맞는지는 학습 기록의 숫자와 같게 나오는지로 확인한다.** AI팀의 split 스크립트를 직접 본 것은 아니다.
- AI팀 검증 코드(2026-12-16 받음)를 기준으로 서버 추론을 맞춘 내용, 검증 코드에 없는 것, 프레임 비율·화질 차이는 §4.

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

---

## 3. QI (`yolo_quality_inspection_model_20261204190027`) — val 있음 · 라벨 고쳐서 검증함

**데이터셋** `datasets/qi/`: Seafile `20261204_r83 QI QualityInspection YOLO` (zip이 아니라 폴더로 받았다). LD·PD와 달리 **`train/`·`val/`이 나뉘어 있다** — val을 찾을 필요가 없다. 검증에는 `val/`과 메타 파일만 서버로 보낸다 (train은 Windows PC에만 둔다).

```powershell
cd "D:\20261204_r83 QI QualityInspection YOLO"
tar -cf ..\qi.tar val data.yaml classes.txt notes.json README.txt manifest.tsv
scp ..\qi.tar root@<서버IP>:/home/ohsung/odServer/datasets/qi.tar
```

```bash
mkdir -p datasets/qi && tar -xf datasets/qi.tar -C datasets/qi
```

- `val/`: 121장(결함 101 · 라벨이 빈 정상 20), 상자 122. 사진은 4K(3840 긴 변)다. 모두 사람이 그림 전체를 본 사진이다 (`manifest.tsv`의 `partial`이 빈 값).
- `manifest.tsv` 열: `file`, `split`, `video`(실제로는 날짜 8자리), `boxes`, `kinds`, `partial`. train 19042 + val 121.
- 데이터셋 `README.txt`(AI팀): 모델은 **4K 사진을 640 타일로 잘라 학습**했고, `data.yaml`은 그림 통째 꼴이라 그대로 `val`하면 성적이 안 나온다고 적혀 있다. 이 val("val 정답 v3, 122곳")로 잰 83판s2 성적도 있다. 이 문서는 그 말을 믿지 않고 서버에서 다시 쟀다 — 결과는 아래처럼 맞았다.

**val과 train이 떨어져 있는가 (2026-12-15)** — `manifest.tsv`로 확인

| val 날짜 | 장수 | 정답 종류 | 같은 날 train | 가장 가까운 train 사진 (이름의 시각) |
|---|---|---|---|---|
| 20260923 | 66 | 이물찍힘 35 · 칩찍힘 15 · 소재불량 12 · 비닐찍힘 11 | 0장 | — |
| 20261001 | 55 | 굴곡 19 · 미성형 19 · 크랙 10 · 칩찍힘 1 | 5005장 | 10초 이내 0장, 60초 이내 1장, 600초 이내 55장 |

- 파일명이 겹치는 것은 없다. 0923은 train과 완전히 떨어져 있다. 1001은 같은 날 다른 제품이다 (README: "1001은 제품 단위로 나눠 일부만 학습으로 옮겼다").
- **날짜와 종류가 겹친다.** 0923과 1001의 차이는 종류의 차이이기도 해서, 같은 날 train이 있어 생긴 이득을 따로 잴 수 없다.

**0923 라벨이 틀렸다 — 고쳐서 쓴다**

0923 사진은 세로(2160×3840), 1001 사진은 가로(3840×2160)다 (EXIF 회전 없음). 라벨은 두 날짜 모두 3840×2160 기준으로 정규화돼 있어 0923만 틀어졌다 (x를 3840으로, y를 2160으로 나눴다).

- 근거: 서버 결함 중심이 x 0.45±0.22, y 0.47±0.15인데, 0923 정답 중심은 x 0.25±0.12, y 0.80±0.27이다. 결함 쪽에 2160/3840, 3840/2160을 곱하면 x 0.25±0.12, y 0.84±0.27로 맞는다. 0923 라벨 73줄 중 17줄은 값이 1을 넘었다 (YOLO 라벨로 성립하지 않는다). 회전·뒤집기 8가지로는 모두 0~2곳만 겹쳤다.
- 고친 뒤 0923에서 찾음이 0/73 → 57/73(conf 0.1)이 됐다. README 성적과도 맞아(아래), AI팀 안의 정답은 맞고 **zip으로 내보낼 때 틀어진 것**으로 본다 — AI팀에 알린다.
- train 라벨: 값이 1을 넘는 파일은 없다 (2026-12-15, Windows PowerShell). 0923도 1을 넘는 줄은 일부뿐이었으므로, 세로 사진이 train에 있다면 그 날짜는 따로 본다.

```bash
# val_fixed/ — 사진은 하드링크, 0923 라벨만 실제 크기 기준으로 고친다. 기대: 20260923 1 넘는 값 (전) 17 · (후) 0
docker run --rm -i -v $PWD/datasets/qi:/data/qi a4-api python - <<'PY'
import collections, os
from PIL import Image
src, dst = '/data/qi/val', '/data/qi/val_fixed'
os.makedirs(f'{dst}/images', exist_ok=True)
os.makedirs(f'{dst}/labels', exist_ok=True)
c = collections.Counter()
for n in sorted(os.listdir(f'{src}/images')):
    stem, day = os.path.splitext(n)[0], n[:8]
    if not os.path.exists(f'{dst}/images/{n}'):
        os.link(f'{src}/images/{n}', f'{dst}/images/{n}')
    w, h = Image.open(f'{src}/images/{n}').size
    c[day, f'{w}x{h}'] += 1
    out = []
    for line in open(f'{src}/labels/{stem}.txt', encoding='utf-8'):
        if not line.strip():
            continue
        k, x, y, bw, bh = line.split()[:5]
        x, y, bw, bh = map(float, (x, y, bw, bh))
        c[day, '1 넘는 값 (전)'] += any(v > 1 for v in (x, y, bw, bh))
        if day == '20260923':  # 가로(h x w)로 보고 정규화한 라벨 -> 실제 크기(w x h) 기준으로
            x, y, bw, bh = x * h / w, y * w / h, bw * h / w, bh * w / h
        c[day, '1 넘는 값 (후)'] += any(v > 1 for v in (x, y, bw, bh))
        out.append(f'{k} {x:.6f} {y:.6f} {bw:.6f} {bh:.6f}\n')
    open(f'{dst}/labels/{stem}.txt', 'w', encoding='utf-8').writelines(out)
for (day, what), v in sorted(c.items()):
    print(day, what, v)
PY
```

```powershell
# train 라벨 중 값이 1을 넘는 파일 수 (날짜별). 아무것도 안 나오면 없다
cd "D:\20261204_r83 QI QualityInspection YOLO\train\labels"
Get-ChildItem *.txt | Where-Object { Get-Content $_.FullName | Where-Object { $v = $_ -split '\s+'; ($v[1..4] | Where-Object { [double]$_ -gt 1 }).Count -gt 0 } } | Group-Object { $_.Name.Substring(0, 8) } | Select-Object Count, Name
```

**검증 — 서버 코드로 val을 다시 판정 (2026-12-15, ohsungsa)** — `tools/qi_val.py`

> 2026-12-16 QI 추론을 AI팀 검증 코드에 맞추기 **전** 서버 코드(프레임 전체 타일 · 클래스별 NMS · 제품 상자 필터)로 잰 값이다. 바뀐 코드로는 다시 재야 한다 (§4.1).

서버와 같이 PD 제품 상자 안의 결함만 센다. 찾음 = 정답 상자 중 서버 결함과 IoU 0.1 이상 겹친 수(종류 무관), 종류까지 = 같은 종류로 겹친 수, 정밀도 = 서버 결함 중 정답과 겹친 비율. 결함이 수십 px로 작아 IoU 0.5는 상자 크기만 조금 달라도 놓침이 되므로 0.1로 본다 (0.5도 출력한다).

| 전체 122곳, IoU≥0.1 | 찾음 | 종류까지 | 정밀도 |
|---|---|---|---|
| README 83판s2, conf 0.1 | 74 | 50 | 48% |
| 서버, conf 0.1 | 73 | 51 | 50% (236개 중) |
| README 83판s2, conf 0.25 | 64 | 45 | 64% |
| 서버, conf 0.25 | 67 | 48 | 65% (136개 중) |
| **서버, 하한 0.36 (`QI_CONF` 0.4, 2026-12-15 전 설정)** | **66** | **48** | **68% (118개 중)** |
| 통째 640, conf 0.1 (비교용) | 5 | 4 | — (11개 중) |

| 하한 0.36 (`QI_CONF` 0.4) | 0923 (train과 떨어짐) | 1001 |
|---|---|---|
| 찾음 / 종류까지 / 정밀도 | 52/73 · 37 · 75% | 14/49 · 11 · 48% |
| 종류별 찾음 | 비닐찍힘 10/11, 이물찍힘 25/35, 소재불량 7/12 | 미성형 10/19, 크랙 2/10, 굴곡 1/19 |
| 사진 단위 판정, 결함 사진 | 54장: NG 43 · REVIEW 4 · OK 7 | 47장: NG 21 · OK 26 |
| 사진 단위 판정, 정상 사진 | 12장: NG 3 · OK 9 | 8장: NG 1 · OK 7 |

- **서버의 QI 설치와 타일 방식이 AI팀 측정과 같은 결과를 낸다** — README 성적과 1~3곳 차이. 그 차이는 PD 모델(서버는 20261210185259)·타일 격자·NMS가 AI팀과 다를 수 있어서로 본다.
- **타일이 맞다** — 통째 640은 거의 못 찾는다 (5/122).
- 칩찍힘은 두 날짜를 합쳐 11/16이다 (0923 15곳 · 1001 1곳, 날짜별로는 세지 않았다).
- 사진 단위 판정은 정답 상자 위치를 쓰지 않아, 라벨을 고치기 전과 같다. LD는 빼고 봤다 (이 사진은 HMD가 아니라 거치형).
- 1001이 낮은 것은 그날 정답이 약한 종류(굴곡·미성형·크랙)여서다. README도 이 셋은 "예가 적다"고 적었다. 다만 train에 굴곡 1397 · 크랙 1555 상자가 있다 (미성형 144). 굴곡처럼 큰 결함은 640 타일에 다 들어가지 않을 수 있다 — 상자 크기는 아직 보지 않았다. 크랙 정답은 README가 "옛 기준"(크랙 다시 보기 전)이라고 적었다.

```bash
# val_fixed 를 만든 뒤 (위). 그림은 datasets/qi/out_fixed/ (이름 앞 맞음/놓침/오탐)
mkdir -p datasets/qi/out_fixed && docker run --rm --gpus '"device=0"' \
  -v $PWD/models:/app/models:ro \
  -v $PWD/datasets/qi/val_fixed:/data/qi_val:ro \
  -v $PWD/datasets/qi/out_fixed:/data/out \
  -v $PWD/tools/qi_val.py:/app/qi_val.py:ro \
  a4-api python qi_val.py 2>&1 | grep -v -e '^==*$' -e CUDA -e NVIDIA -e license -e Ultralytics -e '^$' \
  | tee qi_val_$(TZ=Asia/Seoul date +%Y%m%d_%H%M).log
#   HMD 크기 모의: -e LONG=1440 을 붙이고 out 폴더는 붙이지 않는다
#   처음 한 번 "NMS time limit 2.050s exceeded" 경고가 난다 (첫 GPU 실행). 사진 한 장의 결과가 빠졌을 수 있다
```

**임곗값 — `QI_CONF` 훑기 (2026-12-15, ohsungsa)** — `qi_val.py` 끝의 "임곗값 훑기". 결함 프레임 = 제품 안 결함 점수 ≥ `QI_CONF` × 0.9 (서버 규칙, REVIEW 포함)

| `QI_CONF` (하한) | 0923 결함 사진 / 정상 사진 오탐 | 전체 결함 / 오탐 | 전체 찾음 · 정밀도 |
|---|---|---|---|
| 0.20 (0.18) | 50/54 · 3/12 | 78/101 · 7/20 | 69/122 · 57% |
| 0.25 (0.225) | 48/54 · 3/12 | 74/101 · 6/20 | 69/122 · 64% |
| 0.30 (0.27) | 47/54 · 3/12 | 71/101 · 6/20 | 67/122 · 66% |
| 0.35 (0.315) | 47/54 · 3/12 | 69/101 · 4/20 | 66/122 · 67% |
| 0.40 (0.36) | 47/54 · 3/12 | 68/101 · 4/20 | 66/122 · 68% |
| 0.45 (0.405) | 43/54 · 3/12 | 64/101 · 4/20 | 61/122 · 68% |
| 0.50 (0.45) | 43/54 · 3/12 | 63/101 · 4/20 | 59/122 · 71% |
| 0.55 (0.495) | 40/54 · 2/12 | 58/101 · 3/20 | 54/122 · 71% |
| 0.60 (0.54) | 38/54 · 2/12 | 54/101 · 3/20 | 51/122 · 73% |
| 0.70 (0.63) | 30/54 · 2/12 | 41/101 · 3/20 | 41/122 · 82% |

- 검출 − 오탐이 가장 큰 값은 0923만 보면 0.20, 전체로 보면 0.35·0.40이다. 하한 0.18~0.36 사이에서 0923 결함 사진은 3장(50→47)밖에 다르지 않다. 정상 사진은 20장뿐이라 한 장이 5%다.
- **결정 (2026-12-15): 하한을 Ultralytics predict 기본값 0.25로** — `QI_CONF` 0.25, `REVIEW_MARGIN` 0. 모델 파일에는 conf가 없고(`conf: None`, `train_metrics` 없음), val로는 기준을 세울 만한 차이가 없어서다. 하한 0.25는 표의 0.25와 0.30 줄 사이다 (따로 재지 않았다). PD_CONF도 같은 이유로 0.25.
- **REVIEW 구간(×0.9~×1.1)을 없앴다.** 0.1의 근거가 저장소에 없고 (첫 커밋부터 있던 값), Ultralytics에도 없는 규칙이다. val로 보면 0.25~0.36 결함 18개 중 정답과 겹친 것은 8~9개(44~50%)로, 0.36 이상(80/118, 68%)보다 덜 맞는다 — 점수가 낮을수록 덜 믿을 만하다는 것은 보이지만 폭 0.1을 정할 근거는 아니다. REVIEW도 결함 프레임으로 세므로 면 검사 FAIL/PASS는 바뀌지 않고, 화면의 ✕ 불합격 / ? 애매 구분만 없어진다.
- 이 val은 낱장 사진이라 "같은 면 8장 중 2장" 규칙은 보지 못했다. 하한을 낮추면 프레임 오탐이 8장 동안 쌓이는 쪽으로 불리하다.

**HMD 크기로 줄이면 (`LONG=1440`, 참고)** — 사진 단위, 전체: 결함 101장 NG 32 · REVIEW 8 · OK 61 (4K: NG 64 · REVIEW 4 · OK 33), 정상 20장 NG 0 (4K: 4). 결함이 약 2.7배 작게 보여 절반쯤 놓친다. 사진을 줄인 것일 뿐이고 HMD 카메라의 화각·거리와는 다르다.

**검증한 범위**

- 확인한 것: 서버의 QI가 AI팀 측정과 같은 성능을 낸다 (설치·타일 추론에 문제가 없다). 4K를 통째로 넣으면 안 된다. train과 떨어진 0923에서 하한 0.36은 결함 71%를 찾고, 결함 사진의 87%(47/54)를 결함 프레임으로 본다.
- 확인하지 않은 것: HMD 영상에서의 성능. 이 val은 거치형 4K이고, 학습 사진 대부분에는 사람의 펜 표시가 있다 (README "한계"). 굴곡·크랙이 약한 이유. `QI_CONF`(하한 0.25)가 현장에 맞는지 — 이 val의 정상 사진은 20장뿐이고, HMD 영상·8장 규칙으로 재지 않았다.

---

## 4. AI팀 검증 코드 기준 (2026-12-16)

AI팀이 모델별 검증 코드를 줬다: `ld_validate.py`, `pd_validate.py`, `qi_validate.py` (저장소에는 없다). **서버 추론의 기준은 이 코드다** — 서버가 다르면 서버를 고치고, 피치 못할 때만 다르게 두며 그 이유를 여기 적는다. 임곗값(`LD_CONF`·`PD_CONF`·`QI_CONF`)은 근거가 없는 값이라 맞출 대상이 아니다.

### 4.1 서버에 반영한 것

| 모델 | 검증 코드의 추론 | 서버 |
|---|---|---|
| LD | 긴 변 448로 줄여 둔 그림 → imgsz 224, Ultralytics 분류 전처리(짧은 변을 224로 Resize → 가운데 224×224), argmax | **같게 고침** — 프레임을 긴 변 448로 줄인 뒤(`detect.LD_LONG_SIDE`, INTER_AREA) 같은 전처리. 판정 p ≥ 0.5는 클래스가 2개라 argmax와 같다 |
| PD | imgsz 640, 그 밖은 Ultralytics 기본값 | 원래 같다 — 고칠 곳 없음 |
| QI | PD(conf 0.25) 상자 전부의 합집합 영역을 640 타일 · 간격 512로 덮음(끝 칸은 그림 안으로), 16장씩 추론, 종류 무관 NMS(IoU 0.5), 제품 상자 필터 없음. PD가 못 찾으면 그림 전체 | **같게 고침** (`detect.find_products`·`inspect`, `QI_REGION_CONF`는 `PD_CONF`와 따로). **다른 점: PD 상자(conf > `PD_CONF`)가 없으면 QI를 돌리지 않는다** (2026-12-16 결정으로 유지) |

- 확인한 것 (작성 환경): QI — 받은 `qi_validate.py`의 `predict_tiles`와 서버 `detect.find_products` + `detect.inspect`에 같은 가짜 PD·QI 모델을 넣어, 무작위 그림 300장(1440×1080 · 960×720 · 4K · 640보다 작은 그림)에서 결함 목록(종류·점수·좌표)이 모두 같았다. torch·torchvision은 대역으로 돌렸다. LD — 줄인 크기(1440×1080 → 448×336, 4K → 448×252, 448보다 작으면 그대로).
- 확인하지 않은 것: 실제 모델로 돌린 결과. 서버에서 검증 코드 3개를 돌려 학습 기록 숫자(LD 혼동행렬 [[307, 15], [26, 243]] · 균형정확도 0.9284, PD mAP50 0.9155, QI README 성적)가 다시 나오는지 볼 것. PD는 val 목록이 없어 아직 못 돌린다 (4.2).

### 4.2 검증 코드에 없는 것 · 모르는 것

- **PD val 52장 목록**: `pd_validate.py`는 목록 파일(`검증목록.xlsx`의 `PD_val…` 시트, 또는 tsv)을 받는다. 무작위로 뽑은 몫이 있어 규칙으로 다시 만들 수 없다고 코드에 적혀 있고, §2에서도 찾지 못했다 → 목록을 받기 전에는 `pd_validate.py`를 돌릴 수 없다.
- **PD "운영 비식별화"**: `pd_validate.py`에 `conf >= 0.5(운영 비식별화 문턱)` 한 줄뿐이다. 무엇을 · 어떻게 · 어디에 가리는지 없다. 저장소의 다른 코드·문서에도 없다.
- **데이터셋 그림을 줄인 방식**: LD(긴 변 448)·PD(너비 1920)의 보간 방식과 JPEG 품질이 없다. 서버 LD는 INTER_AREA로 두었다.
- **데이터셋 그림 비율**: 코드에 적힌 것은 QI(3840×2160)뿐이고, 실제로는 0923 사진이 세로 2160×3840이다 (§3). PD는 "너비 1920"뿐, LD는 "긴 변 448"뿐이다.
- **촬영 장비**: 세 데이터셋 모두 어떤 카메라로 찍었는지 없다. QI val은 거치형 4K다 (§3). LD `manifest.tsv` 예(§1)의 영상 이름이 `20260826 103204`이다 — 날짜로 읽으면 HMD 앱 코드 주석의 가장 이른 날짜(2026-10-07)보다 앞서지만, 이름이 촬영 날짜인지와 HMD 앱이 언제 생겼는지는 확인하지 않았다.
- **QI 검증에 쓴 PD 모델**: `qi_validate.py`는 PD 모델을 인자로 받는다. AI팀 점수에 어느 PD를 썼는지 모른다 — 서버 PD(`20261210185259`)와 다르면 QI 영역이 다르다.
- **QI 0923 라벨**: zip의 0923 라벨이 가로 기준으로 정규화돼 있다 (§3). `qi_validate.py`의 `read_gt`는 실제 그림 크기로 풀므로 이 zip을 그대로 넣으면 0923 정답이 틀어진다.
- **연결·규칙**: 검증 코드는 모델을 하나씩 잰다. 서버의 LD → PD → QI 연결, 면 판정(가장 큰 PD 상자의 라벨), "같은 면 8장 중 결함 2장이면 FAIL"은 재지 않는다.

### 4.3 프레임 비율

HMD 송출은 **4:3 1440×1080 그대로 둔다** (2026-12-16 결정). 16:9로 바꾸면 4:3 센서의 위아래를 잘라 세로 화각이 25% 준다 (HMD `MainActivity.kt` 2026-11-05 메모 "16:9는 약 1.33배 확대돼 보였다").

| 모델 | 비율의 영향 |
|---|---|
| LD | **잘린다.** 높이 전체를 한 변으로 하는 가운데 정사각형만 본다 — 4:3 1440×1080은 x 180~1260(폭의 75%, 좌우 12.5%씩 버림), 16:9는 폭의 56%(좌우 22%씩). 좌우로 비켜 있는 제품은 LD에 안 보여 기타장면이 될 수 있다 (그러면 PD·QI를 돌리지 않는다). 학습 그림이 16:9였다면 학습 때 버려진 부분과 HMD에서 버려지는 부분이 다르다. 남은 정사각형에 담기는 장면의 넓이는 카메라의 세로 화각이 정한다 |
| PD | 잘리지 않는다. 긴 변을 640에 맞추고 남는 곳을 채운다(letterbox) — 16:9 1920×1080은 640×360(1/3), 4:3 1440×1080은 640×480(0.44배). 같은 카메라면 4:3에서 제품이 약 1.33배 크게 들어간다. 학습 증강(크기 ±50%)이 있어 영향은 작을 것으로 본다 (재지 않았다) |
| QI | 잘리지도 줄지도 않는다 — 원본 화소 그대로 640 타일. 비율은 타일 수만 바꾼다. 문제는 해상도다 (4.4) |

```bash
# LD 데이터셋 그림 비율 — 448x336이면 4:3, 448x252이면 16:9
file datasets/ld/0_검수장면/* datasets/ld/1_기타장면/* | grep -o '[0-9]*x[0-9]*' | sort | uniq -c
# LD 영상 이름 앞 8자리 분포 (촬영 날짜라면 언제 찍었나)
cut -f3 datasets/ld/manifest.tsv | tail -n +2 | cut -c1-8 | sort | uniq -c
```

### 4.4 화질

- **해상도**: QI는 4K 원본을 줄이지 않고 학습·검증했다. 서버는 1440×1080이다. 같은 사진을 긴 변 1440으로 줄이면 결함이 약 2.7배 작아지고 결함 사진의 절반쯤을 놓쳤다 (§3 `LONG=1440`). HMD 카메라의 화각·거리가 거치형과 달라 실제 배율은 모른다. 코드로는 맞출 수 없다.
- **압축** — 서버로 오는 경로는 두 가지이고, 둘 다 HMD에서 JPEG 품질 80으로 시작한다.
  - 압축 안 함(`/ws` 직접, 2026-12-02): HMD JPEG를 그대로 서버로 보내고, 서버가 푼다.
  - WebRTC(게이트웨이): 폰이 JPEG를 풀어 VP8(4~12Mbps)로 다시 압축하고, 게이트웨이가 풀어 I420으로 넘긴다 — 압축을 한 번 더 거친다.
  - 데이터셋은 jpg(품질 모름)이고, LD는 영상에서 뽑은 그림이다.
- **데이터로 맞추기**: HMD 프레임을 학습·val에 넣는 것이 근본 해결이다. 서버는 제품이 보인 프레임을 모두 `product_frames/`에 저장한다 (DEPLOY.md §4.2). 기타장면 프레임은 저장하지 않아 LD용으로는 모자란다.

### 4.5 AI팀에 요청할 것

- **LD**: 448로 줄인 보간 방식·JPEG 품질, 학습 영상의 촬영 장비·해상도
- **PD**: val 52장 목록(`검증목록.xlsx`), "운영 비식별화"가 무엇인지(무엇을 · 어떻게 · 어디에, 이 시스템이 할 일인지), 원본 촬영 장비·해상도와 너비 1920으로 줄인 방식, HMD 프레임(4:3 1440×1080, JPEG·VP8)을 학습·val에 넣을지, (선택) 가장 큰 상자의 라벨 = 면이 맞는 비율
- **QI**: 검증 점수에 쓴 PD 모델, 0923 라벨 내보내기 오류 (§3)
