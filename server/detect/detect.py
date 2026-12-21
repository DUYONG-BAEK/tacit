"""LD(검수장면 판정) → PD(제품 탐지) → QI(불량 탐지) 모델 래퍼. main.py가 쓴다.

    encode_jpeg(image, quality)              BGR -> JPEG 바이트 (제품 프레임 사진)
    scene_prob(ld, image)                    LD가 본 검수장면 확률 (긴 변 448로 줄여 추론). LD_CONF 이상이면 그 프레임을 PD로 넘긴다 (main.process_frame)
    find_products(pd, image)                 (PD 상자 목록, QI 영역). 상자가 하나라도 있으면(클래스 무관) 그 프레임을 QI로 넘긴다
                                             (main.process_frame)
    inspect(qi, image, conf, region)         QI 결함 목록. QI 영역을 640 타일로 덮어 추론 -> 프레임 좌표 -> 종류 무관 NMS
이미지 읽기(read_image)·오버레이 그리기(draw)는 common/image.py, 모델 파일 경로는 common/model_files.py에 있다
(tools/가 detect.read_image·detect.draw·detect.LD_MODEL로 쓰므로 여기서 다시 내보낸다).

검출 결과는 [{"label": 클래스 이름, "conf": 신뢰도, "box": [x1, y1, x2, y2]}] (프레임 픽셀 좌표, conf 내림차순).
"""

import cv2
import numpy as np
import torch
import torchvision

from image import FONT_PATH, draw, read_image  # noqa: F401 — tools/가 detect.*로 쓴다
from model_files import LD_MODEL, MODEL_DIR, PD_MODEL, QI_MODEL  # noqa: F401 — 같은 이유

DEVICE = 0  # 컨테이너에 보이는 첫 GPU (compose.yaml device_ids). GPU가 없으면 main.py 기동 시 예열에서 멈춘다 — CPU로 조용히 돌지 않게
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
# 판정은 stream.py: QI_CONF가 곧 QI 추론 하한(main.QI_MIN_CONF)이고, 남은 결함이 있으면 NG, 없으면 OK다.
# 값은 Ultralytics predict 기본 conf 0.25 — 모델 파일에 conf가 없고, 근거가 있는 값이 없다.
# 2026-12-15 0.4 → 0.25 (2026-12-14 전 0.3, 2026-12-03 전 0.25)
QI_CONF = 0.25
# (2026-12-03 0.25 → 0.3)
# QI 추론은 AI팀 QI 검증 코드(qi_validate.py, 2026-12-16 받음)와 같게 한다:
#   1. PD 상자(conf > QI_REGION_CONF) 전부의 합집합 = 생산품 영역. 없으면 프레임 전체 (find_products)
#   2. 그 영역을 TILE 타일 · 간격 STEP으로 덮는다. 끝 칸은 그림 안으로 당긴다 (_tile_origins)
#   3. 타일마다 imgsz TILE로 추론 (BATCH장씩)
#   4. 프레임 좌표로 옮긴 뒤 종류 무관 NMS (IoU NMS_IOU)
# 검증 코드와 다른 점: PD 상자가 없으면(conf > PD_CONF) QI를 돌리지 않는다 (main.process_frame — 2026-12-16 결정으로 유지)
TILE, STEP = 640, 512
NMS_IOU = 0.5
BATCH = 16
# QI 영역을 정하는 PD 신뢰도 — 검증 코드의 PD_REGION_CONF. PD_CONF(제품 판정)와 따로 둔다: PD_CONF를 바꿔도 QI 영역은 그대로
QI_REGION_CONF = 0.25

def encode_jpeg(image: np.ndarray, quality: int) -> bytes:
    """BGR 프레임 -> JPEG 바이트 (제품 프레임 사진 저장용)."""
    ok, buffer = cv2.imencode(".jpg", image, [cv2.IMWRITE_JPEG_QUALITY, quality])
    if not ok:
        raise OSError("JPEG 인코딩 실패")
    return buffer.tobytes()


def scene_prob(model, image: np.ndarray) -> float:
    """LD가 본 검수장면(LD_CLASS) 확률. 모델에 LD_CLASS가 없으면 KeyError (main.py 예열에서 기동이 멈춘다)."""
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
