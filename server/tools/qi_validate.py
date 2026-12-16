"""QI 검증 — 데이터셋 zip 의 val 로 성능(재현 · 정밀도)을 잰다.

데이터셋: 20261204_r83 QI QualityInspection YOLO.zip
  나누기: zip 안에 이미 train/ · val/ 이 나뉘어 있다(val = 0923 · 1001 영상, 학습과 영상 단위로 분리). val 을 그대로 쓴다.

추론(학습과 같은 방식 — 640 타일):
  1. PD 모델(conf 0.25)로 찾은 상자들의 합집합 = 생산품 영역. 못 찾으면 그림 전체
  2. 원본(3840x2160, 축소 없음)에서 그 영역을 640 타일 · stride 512 로 덮음. 끝 칸은 그림 안으로 당김
  3. 타일마다 imgsz 640 으로 추론(conf 는 가장 낮은 잣대 값)
  4. 원본 좌표로 옮긴 뒤 종류 무관 NMS(IoU 0.5)

성능(mAP 아님):
  같은 자리 = IoU >= 0.2 또는 한쪽 상자가 다른 쪽에 50% 넘게 덮임
  재현     = 정답 상자 중 같은 자리 예측이 하나라도 있는 것의 수 (종류까지 = 그 가운데 종류도 같은 예측이 있는 것)
  정밀도   = 예측 중 같은 자리 정답이 있는 것의 비율
  conf 0.1 과 0.25 두 가지로 보고한다.

사용법: python qi_validate.py <QI zip> <QI 모델 .pt> <PD 모델 .pt> [--conf 0.1,0.25]
필요: ultralytics, torch, torchvision, opencv-python, numpy
"""
import argparse
import zipfile

import cv2
import numpy as np
import torch
import torchvision
from ultralytics import YOLO

TILE, STRIDE = 640, 512
NMS_IOU = 0.5
PD_REGION_CONF = 0.25
BATCH = 16


# ---------- 타일 ----------
def tile_origins(x1, y1, x2, y2, W, H):
    """영역(x1..x2, y1..y2)을 덮는 TILE 칸의 왼쪽 위 — 그림 밖으로 나가지 않게 끝을 당긴다."""
    def axis(a, b, n):
        a, b = max(0, int(a)), min(n, int(b))
        if b - a <= TILE:
            return [max(0, min(a, n - TILE))]
        xs = list(range(a, b - TILE, STRIDE)) + [b - TILE]
        return sorted({max(0, min(x, n - TILE)) for x in xs})
    return [(ox, oy) for oy in axis(y1, y2, H) for ox in axis(x1, x2, W)]


def region(pd, img):
    """PD 상자 전부의 합집합. 못 찾으면 그림 전체."""
    H, W = img.shape[:2]
    r = pd.predict(img, conf=PD_REGION_CONF, verbose=False)[0]
    if len(r.boxes):
        b = r.boxes.xyxy.cpu().numpy()
        return b[:, 0].min(), b[:, 1].min(), b[:, 2].max(), b[:, 3].max()
    return 0, 0, W, H


def predict_tiles(qi, pd, img, conf):
    """[(cls, score, x1, y1, x2, y2)] — 원본 좌표."""
    H, W = img.shape[:2]
    origins = tile_origins(*region(pd, img), W, H)
    out = []
    for i in range(0, len(origins), BATCH):
        chunk = origins[i:i + BATCH]
        rs = qi.predict([img[oy:oy + TILE, ox:ox + TILE] for ox, oy in chunk], imgsz=TILE, conf=conf, verbose=False)
        for (ox, oy), r in zip(chunk, rs):
            for b, s, c in zip(r.boxes.xyxy.cpu().numpy(), r.boxes.conf.cpu().numpy(), r.boxes.cls.cpu().numpy()):
                out.append((int(c), float(s), b[0] + ox, b[1] + oy, b[2] + ox, b[3] + oy))
    if not out:
        return out
    keep = torchvision.ops.nms(torch.tensor([o[2:] for o in out], dtype=torch.float32),
                               torch.tensor([o[1] for o in out]), NMS_IOU).tolist()   # 종류 무관
    return [out[k] for k in keep]


# ---------- 잣대 ----------
def iou(a, b):
    ix = max(0, min(a[2], b[2]) - max(a[0], b[0])); iy = max(0, min(a[3], b[3]) - max(a[1], b[1]))
    i = ix * iy
    return i / ((a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - i + 1e-9)


def cov(a, b):   # a 가 b 에 얼마나 덮이나
    ix = max(0, min(a[2], b[2]) - max(a[0], b[0])); iy = max(0, min(a[3], b[3]) - max(a[1], b[1]))
    return ix * iy / ((a[2] - a[0]) * (a[3] - a[1]) + 1e-9)


def same(a, b):
    return iou(a, b) >= 0.2 or cov(a, b) >= 0.5 or cov(b, a) >= 0.5


def read_gt(text, W, H):
    out = []
    for line in text.splitlines():
        p = line.split()
        if len(p) == 5:
            c, x, y, w, h = int(p[0]), *map(float, p[1:])
            out.append((c, ((x - w / 2) * W, (y - h / 2) * H, (x + w / 2) * W, (y + h / 2) * H)))
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("zip"); ap.add_argument("qi"); ap.add_argument("pd")
    ap.add_argument("--conf", default="0.1,0.25")
    a = ap.parse_args()
    confs = sorted(float(c) for c in a.conf.split(","))
    qi, pd = YOLO(a.qi), YOLO(a.pd)
    z = zipfile.ZipFile(a.zip)
    names = set(z.namelist())
    imgs = sorted(n for n in names if n.startswith("val/images/") and n.lower().endswith((".jpg", ".png")))
    print(f"val 그림 {len(imgs)}장")

    gts, preds = {}, {}
    for k, n in enumerate(imgs):
        img = cv2.imdecode(np.frombuffer(z.read(n), np.uint8), cv2.IMREAD_COLOR)
        H, W = img.shape[:2]
        lab = "val/labels/" + n.split("/")[-1].rsplit(".", 1)[0] + ".txt"
        gts[n] = read_gt(z.read(lab).decode("utf-8") if lab in names else "", W, H)
        preds[n] = predict_tiles(qi, pd, img, min(confs))
        if (k + 1) % 20 == 0:
            print(f"  {k + 1}/{len(imgs)}")

    n_gt = sum(map(len, gts.values()))
    for conf in confs:
        hit = cls_ok = n_pred = ok_pred = 0
        for n, gs in gts.items():
            P = [p for p in preds[n] if p[1] >= conf]
            for c, g in gs:
                loc = [p for p in P if same(p[2:], g)]
                hit += bool(loc); cls_ok += any(p[0] == c for p in loc)
            n_pred += len(P)
            ok_pred += sum(1 for p in P if any(same(p[2:], g) for _, g in gs))
        print(f"conf {conf}: 정답 {n_gt}곳 — 찾음 {hit}({hit / max(1, n_gt):.1%}) · 종류까지 {cls_ok} | "
              f"예측 {n_pred} · 정밀도 {ok_pred}/{n_pred}({ok_pred / max(1, n_pred):.1%})")


if __name__ == "__main__":
    main()
