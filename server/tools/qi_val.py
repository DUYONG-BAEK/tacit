"""QI val(datasets/qi/val, 121장)을 서버 코드(detect.find_products · detect.inspect · stream.judge)로 잰다.
a4-api 이미지 안에서 돈다 (실행·결과: tools/ai_validate.md §6.5).
날짜(사진 이름 앞 8자리)별로 나눠 본다.
"통째 640"은 비교용 — 사진 통째를 640으로 줄여 한 번에 (데이터셋 data.yaml 의 꼴).
LONG=1440: 사진을 긴 변 1440으로 줄여서 (HMD 프레임 크기 모의).
/data/out 이 붙어 있으면 사진마다 정답(초록)·서버 결함(빨강)·PD 제품(파랑)을 그려 저장한다 (이름 앞: 맞음/놓침/오탐)."""
import collections
import os

import cv2
import numpy as np
from PIL import ImageDraw, ImageFont
from ultralytics import YOLO

import detect
import stream

LONG = int(os.environ.get("LONG") or 0)
D, OUT = "/data/qi_val", "/data/out"
qi, pd = YOLO(str(detect.QI_MODEL)), YOLO(str(detect.PD_MODEL))
T = detect.QI_CONF
LOW = T * (1 - stream.REVIEW_MARGIN)  # 서버 QI 추론 하한 (api.QI_MIN_CONF)
METHODS = ("타일 (서버)", "통째 640")


def whole(model, img, conf):
    """비교용: 그림 통째를 640으로 줄여 한 번에 (data.yaml 의 학습 꼴)."""
    r = model.predict(img, imgsz=detect.TILE, conf=conf, device=detect.DEVICE, verbose=False)[0]
    return detect._as_list(model.names, *detect._boxes(r, 0, 0))


def ious(a, b):
    a, b = np.asarray(a, float).reshape(-1, 4), np.asarray(b, float).reshape(-1, 4)
    x1, y1 = np.maximum(a[:, None, 0], b[None, :, 0]), np.maximum(a[:, None, 1], b[None, :, 1])
    x2, y2 = np.minimum(a[:, None, 2], b[None, :, 2]), np.minimum(a[:, None, 3], b[None, :, 3])
    inter = np.clip(x2 - x1, 0, None) * np.clip(y2 - y1, 0, None)
    area = lambda r: (r[:, 2] - r[:, 0]) * (r[:, 3] - r[:, 1])
    return inter / (area(a)[:, None] + area(b)[None, :] - inter)


def matched(gts, dets, thr):
    """(정답마다 겹친 결함이 있나, 결함마다 겹친 정답이 있나, 정답마다 같은 종류로 겹쳤나)"""
    if not gts or not dets:
        return np.zeros(len(gts), bool), np.zeros(len(dets), bool), np.zeros(len(gts), bool)
    m = ious([g["box"] for g in gts], [d["box"] for d in dets]) >= thr
    same = m & np.array([[g["label"] == d["label"] for d in dets] for g in gts])
    return m.any(1), m.any(0), same.any(1)


def kept(r, method, conf):
    """conf 이상인 결함. 제품이 없으면 서버는 QI를 돌리지 않으므로 없음."""
    return [d for d in r["dets"][method] if d["conf"] >= conf] if r["products"] else []


def save(img, r, dets):
    found, hit, _ = matched(r["gts"], dets, 0.1)
    tag = ("놓침" if not found.all() else "") + ("오탐" if not hit.all() else "") or "맞음"
    out = detect.draw(img, dets)
    pen = ImageDraw.Draw(out)
    width = max(2, round(min(out.size) / 360))
    font = ImageFont.truetype(detect.FONT_PATH, max(16, round(min(out.size) / 40)))
    for p in r["products"]:
        pen.rectangle(p["box"], outline=(0, 128, 255), width=width)
    for g in r["gts"]:  # 빨간 테두리 바깥에 초록, 이름은 상자 아래
        x1, y1, x2, y2 = g["box"]
        pen.rectangle((x1 - 2 * width, y1 - 2 * width, x2 + 2 * width, y2 + 2 * width), outline=(0, 200, 0), width=width)
        origin = (x1 - 2 * width, y2 + 2 * width)
        pen.rectangle(pen.textbbox(origin, g["label"], font=font), fill=(0, 160, 0))
        pen.text(origin, g["label"], fill=(255, 255, 255), font=font)
    out.save(f"{OUT}/{tag}_{r['name']}", quality=90)


data = []
for n in sorted(os.listdir(f"{D}/images")):
    img = detect.read_image(open(f"{D}/images/{n}", "rb").read())
    if LONG:
        s = LONG / max(img.shape[:2])
        img = cv2.resize(img, None, fx=s, fy=s, interpolation=cv2.INTER_AREA)
    h, w = img.shape[:2]
    gts = []
    for line in open(f"{D}/labels/{os.path.splitext(n)[0]}.txt", encoding="utf-8"):
        if line.strip():
            c, cx, cy, bw, bh = map(float, line.split()[:5])
            gts.append({"label": qi.names[int(c)],
                        "box": [(cx - bw / 2) * w, (cy - bh / 2) * h, (cx + bw / 2) * w, (cy + bh / 2) * h]})
    products, region = detect.find_products(pd, img)
    r = {"name": n, "day": n[:8], "size": (w, h), "gts": gts, "products": products,
         "dets": {"타일 (서버)": detect.inspect(qi, img, 0.1, region), "통째 640": whole(qi, img, 0.1)}}
    data.append(r)
    if os.path.isdir(OUT):
        save(img, r, kept(r, METHODS[0], LOW))

groups = {"전체": data} | {day: [r for r in data if r["day"] == day] for day in sorted({r["day"] for r in data})}
print(f"사진 {len(data)}장 ({f'긴 변 {LONG}으로 줄임' if LONG else '원본'}, 예: {data[0]['size'][0]}x{data[0]['size'][1]}), "
      + ", ".join(f"{g} {len(rs)}장·정답 {sum(len(r['gts']) for r in rs)}" for g, rs in groups.items()))
print(f"PD가 제품을 못 찾은 사진 {sum(not r['products'] for r in data)}장 (서버는 그 사진에서 QI를 돌리지 않는다 — 결함 0으로 셈)")
print(f"QI {detect.QI_MODEL.name}, PD {detect.PD_MODEL.name} (PD_CONF {detect.PD_CONF})")

print("\n== 상자 단위  찾음 = 정답 상자 중 서버 결함과 IoU 이상 겹친 수(종류 무관), 종류 = 같은 종류로 겹친 수,"
      "\n   정밀도 = 서버 결함 중 정답과 겹친 비율. 제품이 없는 사진은 결함 0 (서버와 같다)")
for method in METHODS:
    for conf in sorted({0.1, 0.25, LOW}):  # LOW 가 0.25 이면 한 번만
        for thr in (0.1, 0.5):
            parts = []
            for g, rs in groups.items():
                c = collections.Counter()
                for r in rs:
                    dets = kept(r, method, conf)
                    found, hit, same = matched(r["gts"], dets, thr)
                    c.update(gt=len(r["gts"]), found=int(found.sum()), same=int(same.sum()),
                             dets=len(dets), hit=int(hit.sum()))
                parts.append(f"{g} {c['found']}/{c['gt']}·{c['same']}·{c['hit'] / max(c['dets'], 1):.0%}({c['dets']})")
            print(f"  {method} conf {conf:.2f} IoU≥{thr}: " + "  ".join(parts))

print(f"\n== 종류별 찾음  타일 (서버), conf {LOW:.2f}, IoU≥0.1 (전체)")
per = collections.defaultdict(lambda: [0, 0])
for r in data:
    found, _, _ = matched(r["gts"], kept(r, METHODS[0], LOW), 0.1)
    for g, ok in zip(r["gts"], found):
        per[g["label"]][0] += int(ok)
        per[g["label"]][1] += 1
print("  " + ", ".join(f"{k} {a}/{b}" for k, (a, b) in sorted(per.items(), key=lambda x: -x[1][1])))

print(f"\n== 사진 단위  서버 판정 (타일, QI_CONF {T}: NG > {T * (1 + stream.REVIEW_MARGIN):.2f}, "
      f"REVIEW {LOW:.2f}~{T * (1 + stream.REVIEW_MARGIN):.2f}, 그 아래 OK, 제품 없음 NO_PRODUCT. LD는 빼고 봄)")
for g, rs in groups.items():
    cnt = collections.Counter()
    for r in rs:
        truth = "결함" if r["gts"] else "정상"
        if r["products"]:
            dets = [d for d in r["dets"][METHODS[0]] if d["conf"] >= LOW]
            cnt[truth, stream.judge(r["products"], dets, T)["decision"]] += 1
        else:
            cnt[truth, "NO_PRODUCT"] += 1
    print(f"  {g}: " + "  ".join(f"{truth} {sum(cnt[truth, k] for k in ('NG', 'REVIEW', 'OK', 'NO_PRODUCT'))}장 "
                                 + str({k: cnt[truth, k] for k in ('NG', 'REVIEW', 'OK', 'NO_PRODUCT')})
                                 for truth in ("결함", "정상")))

print(f"\n== 임곗값 훑기  결함 프레임 = 제품 안 결함 점수 ≥ QI_CONF × {1 - stream.REVIEW_MARGIN:g} (서버 규칙: NG·REVIEW 모두 결함 프레임)."
      "\n   결함 = 결함 사진 중 결함 프레임으로 본 수, 정상 = 정상 사진 중 결함 프레임으로 본 수(오탐), 찾음·정밀도 = IoU≥0.1")
for t in np.arange(0.2, 0.701, 0.05):
    low = t * (1 - stream.REVIEW_MARGIN)
    parts = []
    for g, rs in groups.items():
        c = collections.Counter()
        for r in rs:
            dets = kept(r, METHODS[0], low)
            found, hit, _ = matched(r["gts"], dets, 0.1)
            truth = "bad" if r["gts"] else "good"
            c.update({truth: 1, truth + "_ng": int(bool(dets)), "gt": len(r["gts"]), "found": int(found.sum()),
                      "dets": len(dets), "hit": int(hit.sum())})
        parts.append(f"{g} 결함 {c['bad_ng']}/{c['bad']} 정상 {c['good_ng']}/{c['good']} "
                     f"찾음 {c['found']}/{c['gt']} 정밀도 {c['hit'] / max(c['dets'], 1):.0%}")
    print(f"  QI_CONF {t:.2f} (하한 {low:.3f}): " + "  ".join(parts))
