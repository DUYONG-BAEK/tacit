"""검증(val) 사진 폴더 datasets/ld_val · datasets/pd_val 을 AI팀 목록대로 새로 만든다.

목록: tools/val_lists/ld_val.tsv · pd_val.tsv (AI팀 「2. 검증 이미지 목록.xlsx」를 옮긴 것. LD 8·9행이 같은 파일이라 한 번만 → 590장)
원본: datasets/ld/ (LD zip 푼 것) · datasets/pd/ (PD zip 푼 것)
만드는 것 (하드링크 — 디스크를 더 쓰지 않는다):
  datasets/ld_val/<0_검수장면|1_기타장면>/<사진>
  datasets/pd_val/images/<사진> · labels/<사진>.txt · data.yaml

목록을 원본과 먼저 모두 대조하고, 하나라도 어긋나면 아무것도 지우지 않고 멈춘다.
통과하면 ld_val · pd_val 을 통째로 지우고(옛 labels.cache 포함) 다시 만든 뒤, 장수와 링크를 다시 확인한다.

사용법 (프로젝트 폴더에서): python3 tools/make_val.py
"""
import collections
import csv
import hashlib
import json
import os
import shutil

LISTS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "val_lists")
LD, LD_VAL, PD, PD_VAL = "datasets/ld", "datasets/ld_val", "datasets/pd", "datasets/pd_val"


def tsv(path):
    return list(csv.DictReader(open(path, encoding="utf-8-sig"), delimiter="\t"))


def check_ld(errors):
    rows = tsv(f"{LISTS}/ld_val.tsv")
    manifest = {r["file"]: r for r in tsv(f"{LD}/manifest.tsv")}
    for r in rows:
        m = manifest.get(r["file"])
        if m is None:
            errors.append(f"LD manifest 에 없음: {r['file']}")
        elif (m["classIndex"], m["video"]) != (r["classIndex"], r["video"]):
            errors.append(f"LD classIndex·video 다름: {r['file']} 목록 {r['classIndex']}·{r['video']} / manifest {m['classIndex']}·{m['video']}")
        if r["file"].split("/")[0] != ("0_검수장면", "1_기타장면")[int(r["classIndex"])]:
            errors.append(f"LD 폴더와 classIndex 다름: {r['file']} {r['classIndex']}")
        if not os.path.isfile(f"{LD}/{r['file']}"):
            errors.append(f"LD 사진 없음: {LD}/{r['file']}")
    # 참고: 학습 기록의 규칙(md5(video) % 10 < 2)으로 고른 val 과 비교 — 어긋나도 목록을 따른다
    rule = {f for f, m in manifest.items() if int(hashlib.md5(m["video"].encode("utf-8")).hexdigest(), 16) % 10 < 2}
    listed = {r["file"] for r in rows}
    print(f"LD 목록 {len(rows)}장 {dict(sorted(collections.Counter(r['classIndex'] for r in rows).items()))} · "
          f"규칙(md5) {len(rule)}장 · 겹침 {len(rule & listed)}")
    for f in sorted(listed - rule):
        print("  목록에만:", f)
    for f in sorted(rule - listed):
        print("  규칙에만:", f)
    return rows


def check_pd(errors):
    rows = tsv(f"{LISTS}/pd_val.tsv")
    src = json.load(open(f"{PD}/sources.json", encoding="utf-8"))["sourceVideo"]
    same = collections.Counter()
    for r in rows:
        stem = os.path.splitext(r["file"])[0]
        for p in (f"{PD}/images/{r['file']}", f"{PD}/labels/{stem}.txt"):
            if not os.path.isfile(p):
                errors.append(f"PD 파일 없음: {p}")
        same["sources.json 에 없음" if r["file"] not in src else "원본 영상 같음" if src[r["file"]] == r["sourceVideo"] else "원본 영상 다름"] += 1
        if r["file"] in src and src[r["file"]] != r["sourceVideo"]:
            print(f"  원본 영상 다름: {r['file']} 목록 {r['sourceVideo']} / sources.json {src[r['file']]}")
    print(f"PD 목록 {len(rows)}장 · {dict(same)}")
    return rows


def link(src, dst):
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    os.link(src, dst)


def main():
    errors = []
    ld, pd = check_ld(errors), check_pd(errors)
    if errors:
        print(f"\n어긋남 {len(errors)}건 — 아무것도 지우지 않았다")
        for e in errors:
            print(" ", e)
        raise SystemExit(1)

    for d in (LD_VAL, PD_VAL):
        shutil.rmtree(d, ignore_errors=True)
    for r in ld:
        link(f"{LD}/{r['file']}", f"{LD_VAL}/{r['file']}")
    for r in pd:
        stem = os.path.splitext(r["file"])[0]
        link(f"{PD}/images/{r['file']}", f"{PD_VAL}/images/{r['file']}")
        link(f"{PD}/labels/{stem}.txt", f"{PD_VAL}/labels/{stem}.txt")
    names = [n.strip() for n in open(f"{PD}/classes.txt", encoding="utf-8") if n.strip()]
    with open(f"{PD_VAL}/data.yaml", "w", encoding="utf-8") as y:  # 컨테이너에 -v $PWD/datasets/pd_val:/data/pd_val 로 붙인다
        y.write("path: /data/pd_val\ntrain: images\nval: images\nnames:\n")
        y.writelines(f"  {i}: {n}\n" for i, n in enumerate(names))

    # 다시 확인: 폴더에 든 것이 목록과 정확히 같고, 모두 원본과 같은 파일(하드링크)인가
    got_ld = {f"{c}/{n}" for c in os.listdir(LD_VAL) for n in os.listdir(f"{LD_VAL}/{c}")}
    got_pd = set(os.listdir(f"{PD_VAL}/images"))
    assert got_ld == {r["file"] for r in ld}, "ld_val 이 목록과 다르다"
    assert got_pd == {r["file"] for r in pd}, "pd_val/images 가 목록과 다르다"
    assert len(os.listdir(f"{PD_VAL}/labels")) == len(pd), "pd_val/labels 장수가 다르다"
    assert all(os.path.samefile(f"{LD}/{f}", f"{LD_VAL}/{f}") for f in got_ld)
    assert all(os.path.samefile(f"{PD}/images/{f}", f"{PD_VAL}/images/{f}") for f in got_pd)
    boxes = collections.Counter(int(line.split()[0]) for f in os.listdir(f"{PD_VAL}/labels")
                                for line in open(f"{PD_VAL}/labels/{f}", encoding="utf-8") if line.strip())
    print(f"\n만듦: {LD_VAL} " + " · ".join(f"{c} {len(os.listdir(f'{LD_VAL}/{c}'))}" for c in sorted(os.listdir(LD_VAL))))
    print(f"만듦: {PD_VAL} 사진 {len(got_pd)} · 라벨 {len(pd)} · 상자 " + " · ".join(f"{names[k]} {n}" for k, n in sorted(boxes.items())))


if __name__ == "__main__":
    main()
