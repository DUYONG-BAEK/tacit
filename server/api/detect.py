"""LD(검수장면 판정) → PD(제품 탐지) → QI(불량 탐지) 모델 래퍼. api.py가 쓴다.

    read_image(data)                         프레임 바이트 -> BGR 배열 (Ultralytics가 numpy 입력을 BGR로 받는다)
    read_frame(data)                         /ws 프레임 (게이트웨이의 I420 원본 또는 이미지 파일) -> (BGR, rx_at, 이미지 파일 여부)
    encode_jpeg(image, quality)              BGR -> JPEG 바이트 (제품 프레임 사진)
    scene_prob(ld, image)                    LD가 본 검수장면 확률 (긴 변 448로 줄여 추론). LD_CONF 이상이면 그 프레임을 PD로 넘긴다 (api.process_frame)
    find_products(pd, image)                 (PD 상자 목록, QI 영역). 상자가 하나라도 있으면(클래스 무관) 그 프레임을 QI로 넘긴다
                                             (api.process_frame)
    inspect(qi, image, conf, region)         QI 결함 목록. QI 영역을 640 타일로 덮어 추론 -> 프레임 좌표 -> 종류 무관 NMS
    draw(image, detections)                  결함 상자를 상자 바깥쪽 테두리로 그린 PIL 이미지 (결과 오버레이)

검출 결과는 [{"label": 클래스 이름, "conf": 신뢰도, "box": [x1, y1, x2, y2]}] (프레임 픽셀 좌표, conf 내림차순).
"""

import io
import struct
from pathlib import Path

import cv2
import numpy as np
import torch
import torchvision
from PIL import Image, ImageDraw, ImageFont, ImageOps

MODEL_DIR = Path("models")  # 호스트 폴더를 읽기 전용으로 붙인다 (docker run -v $PWD/models:/app/models:ro)
LD_MODEL = MODEL_DIR / "yolo_labelling_decision_model_20261210140747.pt"
PD_MODEL = MODEL_DIR / "yolo_product_detection_model_20261210185259.pt"
QI_MODEL = MODEL_DIR / "yolo_quality_inspection_model_20261204190027.pt"

DEVICE = 0  # 컨테이너에 보이는 첫 GPU (docker run --gpus). GPU가 없으면 api.py 기동 시 예열에서 멈춘다 — CPU로 조용히 돌지 않게
# LD(분류 모델, 2026-12-14 추가). Ultralytics 분류 전처리(짧은 변을 224로 Resize → CenterCrop 224)라 프레임 높이 전체의
# 가운데 정사각형만 본다 (4:3 1440×1080이면 x 180~1260, 폭의 75%) — 학습 검증 점수도 같은 전처리로 잰 값이다.
# 기타장면 프레임은 PD·QI를 돌리지 않는다 (searching not_inspect_scene).
LD_IMGSZ = 224  # LD 학습 imgsz
# LD 검증 코드(ld_validate.py)의 데이터셋 그림은 긴 변 448로 줄여 둔 것이다 — 같게 하려고 프레임을 먼저 긴 변 448로 줄인다
# (2026-12-16). 줄인 방식(보간·JPEG 재저장 품질)은 AI팀에 확인 전이라 INTER_AREA로 둔다
LD_LONG_SIDE = 448
LD_CLASS = "0_검수장면"  # 검수장면 클래스 이름 (LD 모델의 names)
LD_CONF = 0.5  # p(검수장면)이 이 값 이상이면 검수장면. 클래스가 2개라 0.5는 top1과 같다 — 놓침·오탐을 보고 조정한다
PD_IMGSZ = 640  # PD 학습 imgsz — 프레임 전체를 줄여서 본다
# PD 상자로 인정하는 신뢰도 = Ultralytics predict 기본 conf 0.25 — 모델 파일에 conf가 없고, 검증한 값이 없어 기본값을 쓴다
# (2026-12-15 0.4 → 0.25, 2026-12-14 전 0.3, 2026-12-03 전 0.25)
PD_CONF = 0.25
# QI 결함 판정 기준 (임시, 가모델). 프레임 점수 = 그 프레임 결함의 최대 conf, 결함이 없으면 0.
# 판정은 stream.py: 점수 > QI_CONF × (1 + REVIEW_MARGIN)이면 NG, < QI_CONF × (1 - REVIEW_MARGIN)이면 OK, 그 사이는 REVIEW.
# REVIEW_MARGIN이 0이라(2026-12-15) QI_CONF가 곧 QI 추론 하한(api.QI_MIN_CONF)이고, 남은 결함이 있으면 NG다.
# 값은 Ultralytics predict 기본 conf 0.25 — 모델 파일에 conf가 없고, val로는 기준을 세울 만한 차이가 없었다 (tools/train_val_split.md §3).
# 2026-12-15 0.4 → 0.25 (2026-12-14 전 0.3, 2026-12-03 전 0.25 — 그때는 REVIEW 구간 ×0.9~×1.1이 있었다)
QI_CONF = 0.25
# (2026-12-03 0.25 → 0.3)
# QI 추론은 AI팀 QI 검증 코드(qi_validate.py, 2026-12-16 받음)와 같게 한다:
#   1. PD 상자(conf > QI_REGION_CONF) 전부의 합집합 = 생산품 영역. 없으면 프레임 전체 (find_products)
#   2. 그 영역을 TILE 타일 · 간격 STEP으로 덮는다. 끝 칸은 그림 안으로 당긴다 (_tile_origins)
#   3. 타일마다 imgsz TILE로 추론 (BATCH장씩)
#   4. 프레임 좌표로 옮긴 뒤 종류 무관 NMS (IoU NMS_IOU)
# 검증 코드와 다른 점: PD 상자가 없으면(conf > PD_CONF) QI를 돌리지 않는다 (api.process_frame — 2026-12-16 결정으로 유지)
TILE, STEP = 640, 512
NMS_IOU = 0.5
BATCH = 16
# QI 영역을 정하는 PD 신뢰도 — 검증 코드의 PD_REGION_CONF. PD_CONF(제품 판정)와 따로 둔다: PD_CONF를 바꿔도 QI 영역은 그대로
QI_REGION_CONF = 0.25

FONT_PATH = "/usr/share/fonts/truetype/nanum/NanumGothic.ttf"  # 한글 클래스 이름용 (Dockerfile의 fonts-nanum)


def read_image(data: bytes) -> np.ndarray:
    """프레임 바이트 -> BGR uint8 (H, W, 3). EXIF 회전을 반영한다 (폰 사진).
    이미지가 아니거나 잘렸으면 OSError, 픽셀 수가 Pillow 한도의 2배를 넘으면 Image.DecompressionBombError.
    """
    with Image.open(io.BytesIO(data)) as image:
        rgb = np.asarray(ImageOps.exif_transpose(image).convert("RGB"))
    return np.ascontiguousarray(rgb[:, :, ::-1])


I420_MAGIC = b"I420"
I420_HEADER = struct.Struct("<4sHHq")  # magic, width, height, rx_at(epoch ms) — 게이트웨이가 붙인다 (gateway.to_i420)


def read_frame(data: bytes) -> tuple[np.ndarray, int | None, bool]:
    """/ws 프레임 하나 -> (BGR 프레임, rx_at, 이미지 파일 여부).
    게이트웨이는 디코딩한 원본 픽셀을 I420으로 보낸다 (머리말 I420_HEADER + Y·U·V 평면). rx_at은 게이트웨이가
    프레임을 받은 시각(epoch ms). 그 밖(JPEG 등 이미지 파일, 테스트 클라이언트·직접 연결)은 read_image로 읽고 rx_at은 None.
    I420 길이가 머리말과 맞지 않으면 OSError (깨진 프레임으로 건너뛴다).
    """
    if data[:4] != I420_MAGIC:
        return read_image(data), None, True
    if len(data) < I420_HEADER.size:
        raise OSError("I420 머리말이 잘렸다")
    _, w, h, rx_at = I420_HEADER.unpack_from(data)
    if w == 0 or h == 0 or w % 2 or h % 2 or len(data) - I420_HEADER.size != w * h * 3 // 2:
        raise OSError(f"I420 크기가 맞지 않는다 ({w}x{h}, {len(data)}바이트)")
    yuv = np.frombuffer(data, np.uint8, offset=I420_HEADER.size).reshape(h * 3 // 2, w)
    return cv2.cvtColor(yuv, cv2.COLOR_YUV2BGR_I420), rx_at, False


def encode_jpeg(image: np.ndarray, quality: int) -> bytes:
    """BGR 프레임 -> JPEG 바이트 (제품 프레임 사진 저장용)."""
    ok, buffer = cv2.imencode(".jpg", image, [cv2.IMWRITE_JPEG_QUALITY, quality])
    if not ok:
        raise OSError("JPEG 인코딩 실패")
    return buffer.tobytes()


def scene_prob(model, image: np.ndarray) -> float:
    """LD가 본 검수장면(LD_CLASS) 확률. 모델에 LD_CLASS가 없으면 KeyError (api.py 예열에서 기동이 멈춘다)."""
    index = {name: i for i, name in model.names.items()}[LD_CLASS]
    h, w = image.shape[:2]
    if max(h, w) > LD_LONG_SIDE:  # 데이터셋과 같이 긴 변 LD_LONG_SIDE로 (줄이기만 한다)
        s = LD_LONG_SIDE / max(h, w)
        image = cv2.resize(image, (round(w * s), round(h * s)), interpolation=cv2.INTER_AREA)
    result = model.predict(image, imgsz=LD_IMGSZ, device=DEVICE, verbose=False)[0]
    return float(result.probs.data[index])


def find_products(model, image: np.ndarray) -> tuple[list[dict], tuple[float, float, float, float]]:
    """(PD 상자 목록 (클래스 무관, conf > PD_CONF), QI 영역 (x1, y1, x2, y2)).
    상자 목록이 비어 있으면 제품이 없는 프레임이다. QI 영역 = conf > QI_REGION_CONF인 PD 상자 전부의 합집합,
    없으면 프레임 전체 (qi_validate.region). 두 기준 중 낮은 값으로 한 번 추론하고 거른다 — NMS는 점수 순으로 고르므로
    낮게 추론한 뒤 거른 결과는 그 값으로 추론한 결과와 같다 (Ultralytics처럼 conf > 기준으로 거른다).
    """
    h, w = image.shape[:2]
    result = model.predict(image, imgsz=PD_IMGSZ, conf=min(PD_CONF, QI_REGION_CONF), device=DEVICE, verbose=False)[0]
    boxes = _as_list(model.names, *_boxes(result, 0, 0))
    near = [b["box"] for b in boxes if b["conf"] > QI_REGION_CONF]
    region = ((min(b[0] for b in near), min(b[1] for b in near), max(b[2] for b in near), max(b[3] for b in near))
              if near else (0, 0, w, h))
    return [b for b in boxes if b["conf"] > PD_CONF], region


def inspect(model, image: np.ndarray, conf: float, region: tuple[float, float, float, float]) -> list[dict]:
    """QI 영역(find_products)을 TILE 타일(간격 STEP)로 덮어 QI 추론 -> 프레임 좌표로 옮김 -> 종류 무관 NMS.
    conf 이하의 결함은 받지 않는다. qi_validate.predict_tiles와 같다.
    """
    h, w = image.shape[:2]
    offsets = _tile_origins(*region, w, h)
    parts = []
    for i in range(0, len(offsets), BATCH):
        chunk = offsets[i:i + BATCH]
        results = model.predict([image[y:y + TILE, x:x + TILE] for x, y in chunk], imgsz=TILE, conf=conf,
                                device=DEVICE, verbose=False)
        parts += [_boxes(r, x, y) for (x, y), r in zip(chunk, results, strict=True)]
    xyxy, cls, scores = (np.concatenate(p) for p in zip(*parts))
    if len(xyxy) == 0:
        return []
    keep = torchvision.ops.nms(torch.tensor(xyxy, dtype=torch.float32), torch.tensor(scores, dtype=torch.float32),
                               NMS_IOU).numpy()
    return _as_list(model.names, xyxy[keep], cls[keep], scores[keep])


def draw(image: np.ndarray, detections: list[dict]) -> Image.Image:
    """BGR 프레임 위에 결함 상자와 "이름 conf"를 빨간색으로 그린다.
    테두리와 글자는 상자 바깥쪽에 그린다 — 결함은 수십 px로 작아서, 안쪽에 그리면 결함을 덮는다.
    """
    out = Image.fromarray(np.ascontiguousarray(image[:, :, ::-1]))
    pen = ImageDraw.Draw(out)
    size = max(16, round(min(out.size) / 40))  # 1080p에서 27px
    width = max(2, round(min(out.size) / 360))  # 1080p에서 3px
    try:
        font = ImageFont.truetype(FONT_PATH, size)
    except OSError:  # 폰트가 없는 환경 (Docker 밖) — 한글이 깨져 보일 뿐 그리기는 계속한다
        font = ImageFont.load_default(size)
    for d in detections:
        x1, y1, x2, y2 = d["box"]
        # Pillow는 width만큼 사각형 안쪽으로 채우므로, width만큼 넓혀 그리면 테두리가 원래 상자 바깥에 놓인다
        pen.rectangle((x1 - width, y1 - width, x2 + width, y2 + width), outline=(255, 0, 0), width=width)
        text = f"{d['label']} {d['conf']:.2f}"
        # 글자 배경의 아래 끝을 테두리 위에 맞춘다. 높이는 폰트마다 size보다 커서(한글 폰트) 실제 글자 상자로 잰다.
        # 위에 자리가 없으면(프레임 위 끝) 테두리 아래에 둔다
        _, top, _, bottom = pen.textbbox((0, 0), text, font=font)
        y = y1 - width - bottom
        if y + top < 0:
            y = y2 + width - top
        origin = (x1 - width, y)
        pen.rectangle(pen.textbbox(origin, text, font=font), fill=(255, 0, 0))
        pen.text(origin, text, fill=(255, 255, 255), font=font)
    return out


def _tile_origins(x1: float, y1: float, x2: float, y2: float, w: int, h: int) -> list[tuple[int, int]]:
    """영역(x1..x2, y1..y2)을 덮는 TILE 칸의 왼쪽 위 (x, y) — 그림 밖으로 나가지 않게 끝을 당긴다.
    qi_validate.tile_origins 그대로 (1440×1080 전체 -> x 0,512,800 · y 0,440). TILE보다 짧은 변은 칸 하나이고
    모델이 letterbox로 채운다.
    """
    def axis(a, b, n):
        a, b = max(0, int(a)), min(n, int(b))
        if b - a <= TILE:
            return [max(0, min(a, n - TILE))]
        xs = list(range(a, b - TILE, STEP)) + [b - TILE]
        return sorted({max(0, min(x, n - TILE)) for x in xs})
    return [(ox, oy) for oy in axis(y1, y2, h) for ox in axis(x1, x2, w)]


def _boxes(result, dx: int, dy: int) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Ultralytics 결과 -> (xyxy (N, 4), 클래스 번호 (N,), conf (N,)). 좌표는 (dx, dy)만큼 옮긴다."""
    boxes = result.boxes
    xyxy = boxes.xyxy.cpu().numpy().reshape(-1, 4) + (dx, dy, dx, dy)
    return xyxy, boxes.cls.cpu().numpy().astype(int).ravel(), boxes.conf.cpu().numpy().ravel()


def _as_list(names: dict, xyxy: np.ndarray, cls: np.ndarray, scores: np.ndarray) -> list[dict]:
    order = np.argsort(-scores, kind="stable")
    return [{"label": names[int(cls[i])], "conf": float(scores[i]), "box": [float(v) for v in xyxy[i]]}
            for i in order]
