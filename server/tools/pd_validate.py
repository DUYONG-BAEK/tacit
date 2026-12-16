"""PD 검증 — 데이터셋 zip 을 val 목록대로 나누고 성능을 잰다.

데이터셋: 20261210 185259 ProductDetection YOLO.zip (images/ · labels/ 한 폴더, train/val 미분리)
  나누기: val 목록(파일 이름 한 줄에 하나, 또는 첫 칸이 file 인 tsv)에 든 그림 = val, 나머지 = train.
  val 52장은 무작위로 뽑힌 몫이 있어 규칙으로 다시 만들 수 없다 → 목록 파일로 준다.

그림: 원본을 너비 1920 으로 줄인 jpg (데이터셋을 만들 때 이미 줄여 둠). 클래스 0 엣지 · 1 상면 · 2 하면비닐.

성능 두 가지:
  1. ultralytics val — imgsz 640 · batch 16, 그 밖은 기본값(conf 0.001 · NMS IoU 0.7).
     mAP50 · mAP50-95, 종류별 AP50 · P · R. P · R 은 고정 임곗값이 아니라 종류 평균 F1 이 가장 큰 conf 에서의 값.
     학습 기록(모델 옆 .json · results.csv)의 숫자가 이 방식이다.
  2. 운영 기준 셈 — imgsz 640 · conf >= 0.5(운영 비식별화 문턱) · IoU >= 0.5
     종류별: 같은 종류끼리, 확신 높은 예측부터 IoU 가장 큰 정답과 짝 → 맞음 · 놓침 · 헛잡음
     종류 무관: IoU 큰 쌍부터 하나씩 짝 → recall = 맞음/(맞음+놓침), precision = 맞음/(맞음+헛잡음)

사용법: python pd_validate.py <PD zip> <PD 모델 .pt> <검증목록.xlsx | val 목록 tsv> [--work <작업 폴더>]
필요: ultralytics, opencv-python, numpy (엑셀 목록을 줄 때 openpyxl)
"""
import argparse
import os
import shutil
import zipfile

import cv2
import numpy as np
from ultralytics import YOLO

NAMES = ["엣지", "상면", "하면비닐"]
SURE, IOU_OK = 0.5, 0.5


def read_list(path):
    """val 목록 — 검증목록.xlsx(「PD_val…」 시트의 file 칸), 또는 tsv/txt(첫 칸이 파일 이름)."""
    if path.lower().endswith(".xlsx"):
        from openpyxl import load_workbook   # 엑셀을 줄 때만 필요
        wb = load_workbook(path, read_only=True)
        ws = next(wb[n] for n in wb.sheetnames if n.startswith("PD_val"))
        rows = list(ws.iter_rows(values_only=True))
        col = list(rows[0]).index("file")
        return {os.path.basename(str(r[col])) for r in rows[1:] if r[col]}
    out = []
    for i, line in enumerate(open(path, encoding="utf-8")):
        f = line.rstrip("\n").split("\t")[0].strip()
        if f and not (i == 0 and f == "file"):
            out.append(os.path.basename(f))
    return set(out)


def split(zpath, val_names, work):
    """zip 을 work/{train,val}/{images,labels} 로 풀고 data.yaml 을 쓴다."""
    shutil.rmtree(work, ignore_errors=True)
    z = zipfile.ZipFile(zpath)
    names = set(z.namelist())
    imgs = [n for n in names if n.startswith("images/") and not n.endswith("/")]
    missing = val_names - {n.split("/", 1)[1] for n in imgs}
    if missing:
        raise SystemExit(f"val 목록 중 zip 에 없는 그림 {len(missing)}장: {sorted(missing)[:5]}")
    count = {"train": 0, "val": 0}
    for n in imgs:
        f = n.split("/", 1)[1]
        part = "val" if f in val_names else "train"
        for sub in ("images", "labels"):
            os.makedirs(f"{work}/{part}/{sub}", exist_ok=True)
        open(f"{work}/{part}/images/{f}", "wb").write(z.read(n))
        lab = "labels/" + f.rsplit(".", 1)[0] + ".txt"
        open(f"{work}/{part}/labels/{f.rsplit('.', 1)[0]}.txt", "wb").write(z.read(lab) if lab in names else b"")
        count[part] += 1
    with open(f"{work}/data.yaml", "w", encoding="utf-8") as y:
        y.write(f"path: {os.path.abspath(work)}\ntrain: train/images\nval: val/images\nnames:\n")
        y.writelines(f"  {i}: {n}\n" for i, n in enumerate(NAMES))
    print(f"나눔: train {count['train']} · val {count['val']}")
    return f"{work}/data.yaml"


def iou(a, b):
    w = max(0, min(a[2], b[2]) - max(a[0], b[0])); h = max(0, min(a[3], b[3]) - max(a[1], b[1]))
    i = w * h
    return i / ((a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - i + 1e-9)


def ops_count(model, d):
    per = {n: [0, 0, 0] for n in NAMES}   # 맞음 · 놓침 · 헛잡음
    tp = fn = fp = 0
    for f in sorted(os.listdir(f"{d}/images")):
        img = cv2.imdecode(np.fromfile(f"{d}/images/{f}", np.uint8), cv2.IMREAD_COLOR); H, W = img.shape[:2]
        gts = []
        for line in open(f"{d}/labels/{f.rsplit('.', 1)[0]}.txt", encoding="utf-8"):
            if line.strip():
                c, x, y, w, h = map(float, line.split())
                gts.append((NAMES[int(c)], [(x - w / 2) * W, (y - h / 2) * H, (x + w / 2) * W, (y + h / 2) * H]))
        r = model.predict(img, imgsz=640, conf=SURE, verbose=False)[0]
        preds = sorted([(NAMES[int(c)], b.tolist(), float(s)) for c, b, s in zip(r.boxes.cls, r.boxes.xyxy, r.boxes.conf)],
                       key=lambda p: -p[2])
        # 종류별
        used = set()
        for cls, b, _ in preds:
            best, bi = IOU_OK, -1
            for i, (gc, gb) in enumerate(gts):
                if i not in used and gc == cls and iou(b, gb) >= best:
                    best, bi = iou(b, gb), i
            if bi >= 0:
                used.add(bi); per[cls][0] += 1
            else:
                per[cls][2] += 1
        for i, (gc, _) in enumerate(gts):
            if i not in used:
                per[gc][1] += 1
        # 종류 무관
        pairs = sorted(((iou(gb, pb), i, j) for i, (_, gb) in enumerate(gts) for j, (_, pb, _) in enumerate(preds)), reverse=True)
        gu, pu = set(), set()
        for v, i, j in pairs:
            if v < IOU_OK:
                break
            if i not in gu and j not in pu:
                gu.add(i); pu.add(j)
        tp += len(gu); fn += len(gts) - len(gu); fp += len(preds) - len(gu)
    return per, (tp, fn, fp)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("zip"); ap.add_argument("model"); ap.add_argument("val_list")
    ap.add_argument("--work", default="pd_val_work")
    a = ap.parse_args()
    data = split(a.zip, read_list(a.val_list), a.work)
    model = YOLO(a.model)
    assert [model.names[i] for i in range(3)] == NAMES, model.names

    m = model.val(data=data, split="val", imgsz=640, batch=16, plots=False, workers=0, verbose=False)
    print(f"\n[ultralytics val] mAP50 {m.box.map50:.3f} · mAP50-95 {m.box.map:.3f}")
    for i, c in enumerate(m.box.ap_class_index):
        print(f"  {m.names[c]}: AP50 {m.box.ap50[i]:.3f} · P {m.box.p[i]:.3f} · R {m.box.r[i]:.3f}")

    per, (tp, fn, fp) = ops_count(model, f"{a.work}/val")
    print(f"\n[운영 기준 셈] conf >= {SURE} · IoU >= {IOU_OK}")
    for n, (h, mi, f) in per.items():
        print(f"  {n}: 맞음 {h} · 놓침 {mi} · 헛잡음 {f}")
    print(f"  종류 무관: 맞음 {tp} · 놓침 {fn} · 헛잡음 {fp} → recall {tp / max(1, tp + fn):.3f} · precision {tp / max(1, tp + fp):.3f}")


if __name__ == "__main__":
    main()
