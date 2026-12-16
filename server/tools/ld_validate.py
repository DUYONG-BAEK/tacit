"""LD 검증 — 데이터셋 zip 을 학습 때 규칙으로 나누고 val 성능을 잰다.

데이터셋: 20261210 140747 LabellingDecision YOLO.zip
  0_검수장면/ · 1_기타장면/ 폴더 + manifest.tsv(file · classIndex · video · …). 그림은 긴 변 448 로 줄여 둔 것.
  나누기: 원본영상 단위. md5(manifest 의 video 값)을 16진수 정수로 보아 % 10 < 2 이면 val.
          → 영상 261개 중 val 46개 · 591장(검수 322 · 기타 269)이 나와야 한다.

추론: ultralytics 분류 기본 전처리(줄이기 + 가운데 자르기, letterbox 아님) · imgsz 224 · 64장씩.
판정: 임곗값 없이 가장 높은 확률(argmax).
성능: 놓침률 = 검수장면을 기타로 본 비율, 오경보율 = 기타장면을 검수로 본 비율,
      균형정확도 = 1 − (놓침률 + 오경보율) / 2   (기록값 0.9284)

사용법: python ld_validate.py <LD zip> <LD 모델 .pt> [--work <작업 폴더>]
필요: ultralytics
"""
import argparse
import csv
import hashlib
import io
import os
import shutil
import zipfile

from ultralytics import YOLO

CLASSES = ("0_검수장면", "1_기타장면")


def is_val(video):
    return int(hashlib.md5(video.encode("utf-8")).hexdigest(), 16) % 10 < 2


def split(zpath, work):
    shutil.rmtree(work, ignore_errors=True)
    z = zipfile.ZipFile(zpath)
    rows = list(csv.DictReader(io.StringIO(z.read("manifest.tsv").decode("utf-8")), delimiter="\t"))
    videos = {r["video"] for r in rows}
    count = {}
    for r in rows:
        part = "val" if is_val(r["video"]) else "train"
        cls, name = r["file"].split("/", 1)
        os.makedirs(f"{work}/{part}/{cls}", exist_ok=True)
        open(f"{work}/{part}/{cls}/{name}", "wb").write(z.read(r["file"]))
        count[part, cls] = count.get((part, cls), 0) + 1
    print(f"영상 {len(videos)}개 (val {sum(map(is_val, videos))}개) · " +
          " · ".join(f"{p} {c} {n}" for (p, c), n in sorted(count.items())))
    return work


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("zip"); ap.add_argument("model")
    ap.add_argument("--work", default="ld_val_work")
    a = ap.parse_args()
    work = split(a.zip, a.work)
    m = YOLO(a.model)
    conf = [[0, 0], [0, 0]]   # [정답][예측]
    for ci, cls in enumerate(CLASSES):
        d = f"{work}/val/{cls}"
        fs = [os.path.join(d, f) for f in sorted(os.listdir(d))]
        for i in range(0, len(fs), 64):
            for res in m.predict(fs[i:i + 64], imgsz=224, verbose=False):
                conf[ci][0 if m.names[int(res.probs.top1)].startswith("0") else 1] += 1
    miss = conf[0][1] / sum(conf[0]); fa = conf[1][0] / sum(conf[1])
    print(f"val {sum(map(sum, conf))}장 · 혼동행렬 [정답][예측] {conf}")
    print(f"놓침률 {miss:.4f} · 오경보율 {fa:.4f} · 균형정확도 {1 - (miss + fa) / 2:.4f}")


if __name__ == "__main__":
    main()
