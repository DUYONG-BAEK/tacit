"""
2612_월례회의_만들기.py — 12월 월례회의(2026-12-17) 스네일 발표 5장

11월 발표(01_문서/2611_월례회의_스네일_품질검사지원앱.pptx)의 머리(세션 · 제목 · 부제 · 선 · "스네일 작성")와
바닥글을 그대로 쓰고, 본문만 2026-12-08 코드 기준으로 새로 그린다. 협력사 공유용 — 서버 주소 · 내부 파일명 · 규격 세부 제외.
화면은 코드 기준 재현(img_src/2612_화면재현.html → img/2612_*.png), 값은 예시.

사용: python 2612_월례회의_만들기.py   (python-pptx, Pillow)
결과: 01_문서/2612_월례회의_스네일_품질검사지원앱.pptx
"""
import io
import os
import copy

from PIL import Image
from pptx import Presentation
from pptx.util import Cm, Pt, Emu
from pptx.dml.color import RGBColor
from pptx.enum.shapes import MSO_SHAPE
from pptx.enum.text import PP_ALIGN, MSO_ANCHOR
from pptx.oxml.ns import qn

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", "..", "..", ".."))
SRC = os.path.join(ROOT, "01_문서", "2611_월례회의_스네일_품질검사지원앱.pptx")
OUT = os.path.join(ROOT, "01_문서", "2612_월례회의_스네일_품질검사지원앱.pptx")
IMG = os.path.join(HERE, "img")

NAVY, BLUE, INK, GREY = "003876", "3D98FB", "1F2937", "6B7280"
TINT, TINT2, LINE, MUTED = "EEF3F9", "EAF3FF", "D1D5DB", "A9B8CC"
RED, GREEN, REDL, GREENL = "C0392B", "2E7D5B", "FBECEB", "E9F4EF"
FONT = {"B": "KoPub돋움체 Bold", "M": "KoPub돋움체 Medium", "L": "KoPub돋움체 Light"}
KEEP = 7          # 11월 슬라이드 머리 · 바닥글 도형 수 (Shape 0 ~ 직사각형 33)


# ── 도형 · 글자 도우미 (11월 발표와 같은 모양) ─────────────────────────────
def _font(run, size, color, w):
    f = run.font
    f.size = Pt(size)
    f.color.rgb = RGBColor.from_string(color)
    rPr = run._r.get_or_add_rPr()
    rPr.set("kern", "0")
    rPr.set("spc", "-70")
    for tag in ("a:latin", "a:ea", "a:cs"):
        el = rPr.find(qn(tag))
        if el is None:
            el = rPr.makeelement(qn(tag), {})
            rPr.append(el)
        el.set("typeface", FONT[w])


def box(slide, x, y, w, h, fill, shape=MSO_SHAPE.RECTANGLE, adj=None, line=None):
    s = slide.shapes.add_shape(shape, Cm(x), Cm(y), Cm(w), Cm(h))
    s.fill.solid()
    s.fill.fore_color.rgb = RGBColor.from_string(fill)
    if line:
        s.line.color.rgb = RGBColor.from_string(line)
        s.line.width = Pt(0.75)
    else:
        s.line.fill.background()
    s.shadow.inherit = False
    if adj is not None:
        s.adjustments[0] = adj
    return s


def text(slide, x, y, w, h, paras, anchor="t", inset=0.0, autofit=False):
    """paras: [ ( [(글자, 크기, 색, 굵기)…], {align, bullet, after} ) … ] 또는 문자열 한 줄"""
    t = slide.shapes.add_textbox(Cm(x), Cm(y), Cm(w), Cm(h))
    tf = t.text_frame
    tf.word_wrap = True
    for side in ("left", "right", "top", "bottom"):
        setattr(tf, f"margin_{side}", Cm(inset))
    tf.vertical_anchor = {"t": MSO_ANCHOR.TOP, "ctr": MSO_ANCHOR.MIDDLE, "b": MSO_ANCHOR.BOTTOM}[anchor]
    if not autofit:
        tf.auto_size = None
    for i, (runs, opt) in enumerate(paras):
        p = tf.paragraphs[0] if i == 0 else tf.add_paragraph()
        p.alignment = {"l": PP_ALIGN.LEFT, "ctr": PP_ALIGN.CENTER, "r": PP_ALIGN.RIGHT}[opt.get("align", "l")]
        pPr = p._p.get_or_add_pPr()
        if opt.get("bullet"):
            pPr.set("marL", "177800")
            pPr.set("indent", "-177800")
            bu = pPr.makeelement(qn("a:buChar"), {"char": "•"})
            pPr.append(bu)
        else:
            pPr.append(pPr.makeelement(qn("a:buNone"), {}))
        if opt.get("after"):
            p.space_after = Pt(opt["after"])
        for (s, size, color, wgt) in runs:
            r = p.add_run()
            r.text = s
            _font(r, size, color, wgt)
    return t


def P(*runs, **opt):
    return (list(runs), opt)


def bar(slide, x, y, w, title, fill=NAVY):
    """섹션 머리 띠 — 11월 '장비와 역할' 띠와 같다 (높이 1.06cm, 흰 글자 14pt)"""
    box(slide, x, y, w, 1.06, fill)
    text(slide, x + 0.46, y, w - 0.6, 1.06, [P((title, 14, "FFFFFF", "B"))], anchor="ctr")


def pill(slide, x, y, label, fill, w=2.54, h=0.76, color="FFFFFF", size=10.5):
    box(slide, x, y, w, h, fill, MSO_SHAPE.ROUNDED_RECTANGLE, 0.5)
    text(slide, x, y, w, h, [P((label, size, color, "B"), align="ctr")], anchor="ctr")


def item(slide, x, y, w, label, fill, head, sub):
    """동그란 꼬리표 + 굵은 한 줄 + 회색 한 줄 (11월 1 · 5번 장의 목록)"""
    pill(slide, x + 0.26, y + 0.14, label, fill)
    text(slide, x + 3.32, y, w - 3.32, 0.9, [P((head, 13, INK, "B"))])
    text(slide, x + 3.32, y + 0.92, w - 3.32, 0.8, [P((sub, 11.5, GREY, "L"))])


def table(slide, x, y, colw, rows, row_h, head_h, size=11.5, first_bold=True, aligns=None):
    n, m = len(rows), len(colw)
    gf = slide.shapes.add_table(n, m, Cm(x), Cm(y), Cm(sum(colw)), Cm(head_h + row_h * (n - 1)))
    tbl = gf.table
    tblPr = tbl._tbl.tblPr
    for k in list(tblPr.attrib):
        del tblPr.attrib[k]
    for el in list(tblPr):
        tblPr.remove(el)
    for j, cw in enumerate(colw):
        tbl.columns[j].width = Cm(cw)
    for i, row in enumerate(rows):
        tbl.rows[i].height = Cm(head_h if i == 0 else row_h)
        for j, val in enumerate(row):
            c = tbl.cell(i, j)
            c.margin_left = c.margin_right = Emu(76200)
            c.margin_top = c.margin_bottom = 0
            c.vertical_anchor = MSO_ANCHOR.MIDDLE
            tf = c.text_frame
            tf.word_wrap = True
            p = tf.paragraphs[0]
            align = "ctr" if i == 0 or (j == 0 and first_bold) else (aligns[j] if aligns else "l")
            p.alignment = {"l": PP_ALIGN.LEFT, "ctr": PP_ALIGN.CENTER}[align]
            r = p.add_run()
            r.text = val
            if i == 0:
                _font(r, size + 0.5, "FFFFFF", "B")
            else:
                _font(r, size, INK, "B" if (j == 0 and first_bold) else "M")
            tcPr = c._tc.get_or_add_tcPr()
            for side in ("a:lnL", "a:lnR", "a:lnT", "a:lnB"):
                ln = tcPr.makeelement(qn(side), {"w": "9525"})
                sf = ln.makeelement(qn("a:solidFill"), {})
                sf.append(sf.makeelement(qn("a:srgbClr"), {"val": LINE}))
                ln.append(sf)
                tcPr.append(ln)
            fill = tcPr.makeelement(qn("a:solidFill"), {})
            fill.append(fill.makeelement(qn("a:srgbClr"), {"val": NAVY if i == 0 else "FFFFFF"}))
            tcPr.append(fill)
    return gf


def picture(slide, name, x, y, w=None, h=None, quality=88):
    """PNG 재현 화면을 JPEG 로 줄여 넣는다 (발표 파일 크기)"""
    im = Image.open(os.path.join(IMG, name)).convert("RGB")
    buf = io.BytesIO()
    im.save(buf, "JPEG", quality=quality)
    buf.seek(0)
    return slide.shapes.add_picture(buf, Cm(x), Cm(y), Cm(w) if w else None, Cm(h) if h else None)


def caption(slide, x, y, w, s):
    text(slide, x, y, w, 0.6, [P((s, 11, GREY, "M"), align="ctr")])


# ── 머리 · 바닥글 ───────────────────────────────────────────────────────────
def reset(slide, title, subtitle):
    shapes = list(slide.shapes)
    for s in shapes[KEEP:]:
        el = s._element
        rids = [b.get(qn("r:embed")) for b in el.iter(qn("a:blip"))]
        el.getparent().remove(el)
        for rid in rids:
            if rid:
                slide.part.drop_rel(rid)
    head = {s.name: s for s in shapes[:KEEP]}
    runs = head["Text 2"].text_frame.paragraphs[0].runs
    runs[1].text = f"({title})"
    head["Text 3"].text_frame.paragraphs[0].runs[0].text = subtitle
    for r in head["Text 5"].text_frame.paragraphs[0].runs:
        r.text = r.text.replace("11월", "12월")


# ── 1. 11월 이후 변경 — 현장 의견 반영 ──────────────────────────────────────
def slide1(s):
    reset(s, "11월 이후 변경 — 현장 의견 반영",
          "현장 시험 의견으로 판정 단위 · 화질 · HMD 알림을 바꿈 — 면마다 결과를 소리로 앎")
    bar(s, 1.25, 4.5, 16.5, "현장 의견 → 반영")
    rows = [
        ("판정 단위", "제품이 화면에서 완전히 빠지지 않아 \"제품 끝\"이 안 옴",
         "→ 면 검사: 같은 면이 연속 8장 잡히면 그 8장으로 판정"),
        ("판정 빈도", "결과와 알림이 너무 잦아 정신없음",
         "→ 한 건 5장 → 8장, 결함 프레임 2장 이상일 때만 불합격"),
        ("HMD 알림", "HMD는 진동이 없어 화면 말고는 알릴 길이 없음",
         "→ 알림음: 삐빅(검사 중) · 띵(합격) · 부저(불합격) 등 5가지"),
        ("결과 표시", "HMD 아래쪽 결과 글자가 작아 잘 안 보임",
         "→ 오른쪽 위 \"직전 검사\" 칸에 크게, 다음 결과까지 유지"),
        ("불합격 근거", "왜 불합격인지 대표 사진 1장으로는 알기 어려움",
         "→ 폰에 그 검사의 결함 사진 전부(최대 8장)를 가로로"),
    ]
    for i, (lab, head, sub) in enumerate(rows):
        item(s, 1.25, 6.0 + i * 2.25, 16.5, lab, NAVY if i < 4 else BLUE, head, sub)

    bar(s, 18.54, 4.5, 14.0, "판정 · 영상 기준 (11월 → 12월)", BLUE)
    tiles = [("2장 이상", "같은 면 8장 중 결함 프레임이 2장 이상이면 불합격"),
             ("약 0.8초", "제품을 비추는 동안 면 검사 결과가 나오는 간격"),
             ("1080p", "HMD 영상 1440×1080 · 초당 10장 (11월 720p)")]
    for i, (big, sub) in enumerate(tiles):
        x = 18.54 + i * 4.85
        box(s, x, 5.89, 4.3, 3.3, TINT, MSO_SHAPE.ROUNDED_RECTANGLE, 0.08)
        text(s, x, 5.89, 4.3, 3.3, [P((big, 20, BLUE, "B"), after=8), P((sub, 11, GREY, "M"))],
             anchor="ctr", inset=0.35)
    table(s, 18.54, 9.6, [2.8, 5.2, 6.0], [
        ["항목", "11월", "12월"],
        ["한 건", "제품 — 내려놓고 1초 뒤 끝", "면 — 같은 면 연속 8장"],
        ["불합격", "최근 5장 중 결함 2장", "8장 중 결함 2장"],
        ["HMD 영상", "720p · 초당 12장", "1080p · 초당 10장"],
        ["HMD 알림", "화면 글자 (폰만 진동)", "화면 + 알림음 5가지"],
        ["불합격 사진", "대표 1장", "결함 프레임 전부 (최대 8장)"],
        ["이력 · 통계", "제품 목록 조회", "면 · 결함 종류 조건 + 통계 탭"],
    ], row_h=0.82, head_h=0.85, size=11)
    text(s, 18.54, 15.65, 14.0, 2.3, [
        P(("1080p는 11-10 사무실 실측에서 손실 3% · 초당 10장 빠짐 없이 도착 — AI 서버 권장(1080p 이상)에 맞춤",
           11.5, INK, "M"), bullet=True, after=4),
        P(("제품을 계속 비추면 다음 검사를 바로 시작 — 제품 사이에 빈 화면을 만들 필요 없음", 11.5, INK, "M"),
          bullet=True),
    ])


# ── 2. 작업자 사용 흐름 — 바코드 스캐너 방식 ────────────────────────────────
def slide2(s):
    reset(s, "작업자 사용 흐름 — 바코드 스캐너 방식",
          "제품을 비추는 동안 \"삐빅\"이 이어지면 검사 중 — 면마다 약 0.8초에 \"띵\"(합격) 또는 부저(불합격)")
    steps = [
        ("① HMD 전원", "작업자", ["앱이 뒤에서 자동 대기", "HMD에서 앱 실행 필요 없음"]),
        ("② 폰 \"검사 시작\"", "작업자", ["시작 전 자동 확인 — 블루투스 · AI 서버", "HMD 화면 자동 켜짐 · 시작음"]),
        ("③ 제품 비추기", "자동 판정", ["\"상면 검사 중\" + 삐빅 반복", "결함이 보이면 ✕ 불량 + 위치 원"]),
        ("④ 면 결과", "자동 판정", ["같은 면 8장(약 0.8초)마다 판정", "띵 = 합격 · 부저 = 불합격"]),
        ("⑤ 결과 확인", "폰 (필요할 때)", ["불합격이면 결함 사진 전부", "수동 모드: 맞음 · 틀림 · 확인필요"]),
    ]
    for i, (head, who, lines) in enumerate(steps):
        x = 1.27 + i * 6.3323
        box(s, x, 4.59, 6.24, 1.13, NAVY if i < 2 else BLUE,
            MSO_SHAPE.PENTAGON if i == 0 else MSO_SHAPE.CHEVRON)
        text(s, x + (0.42 if i == 0 else 0.75), 4.59, 4.9, 1.13, [P((head, 13.5, "FFFFFF", "B"))], anchor="ctr")
        box(s, x, 6.0, 6.0, 3.3, TINT)
        text(s, x + 0.35, 6.25, 5.3, 0.55, [P((who, 11.5, NAVY if i < 2 else BLUE, "B"))])
        text(s, x + 0.35, 6.95, 5.3, 2.3,
             [P((ln, 11.5, INK, "M"), bullet=True, after=6) for ln in lines])

    # 소리로 듣는 검사 진행 — 같은 면 8장 = 검사 1건
    text(s, 1.27, 9.75, 31.3, 0.7, [P(("제품을 비추는 동안 들리는 소리 — 같은 면 8장 = 검사 1건", 13, NAVY, "B"))])
    segs = [("상면 검사 1", [], "띵", "결함 0장 → 합격", GREEN),
            ("상면 검사 2", [5], "띵", "결함 1장 → 합격", GREEN),
            ("상면 검사 3", [2, 3, 6], "부저", "결함 3장 → 불합격", RED)]
    sq, gap, x0 = 0.72, 0.12, 1.27
    seg_w = 8 * sq + 7 * gap
    for k, (lab, bad, snd, note, col) in enumerate(segs):
        x = x0 + k * (seg_w + 1.0)
        text(s, x, 10.55, seg_w, 0.55, [P((lab, 10.5, GREY, "M"))])
        for f in range(8):
            box(s, x + f * (sq + gap), 11.15, sq, sq, "E05A4F" if f in bad else "B9C7D8")
        for b in range(2):
            pill(s, x + b * 1.3, 12.1, "삐빅", "DCE6F2", w=1.2, h=0.62, color=NAVY, size=10)
        pill(s, x + 2.6, 12.1, snd, col, w=1.2, h=0.62, size=10.5)
        text(s, x + 3.95, 12.1, seg_w - 3.95 + 0.95, 0.62, [P((note, 10.5, col, "B"))], anchor="ctr")
    xq = x0 + 3 * (seg_w + 1.0)
    box(s, xq, 11.15, 31.3 + 1.27 - xq, sq, "F3F4F6")
    text(s, xq, 11.15, 31.3 + 1.27 - xq, sq, [P(("제품 내려놓음", 10.5, GREY, "M"), align="ctr")], anchor="ctr")
    text(s, xq, 12.1, 31.3 + 1.27 - xq, 0.62, [P(("조용함 = 제품이 안 잡힘", 10.5, GREY, "B"), align="ctr")],
         anchor="ctr")
    text(s, 1.27, 12.95, 31.3, 0.6, [P(("■", 10, "E05A4F", "M"), (" 결함 프레임   ", 10, GREY, "M"),
                                       ("■", 10, "B9C7D8", "M"), (" 정상 프레임   · 삐빅은 서버 판정이 실제로 오는 "
                                                                   "동안만 (영상 · 서버가 끊기면 멈춤)", 10, GREY, "M"))])

    # 아래 두 칸 — 현장 동작 기준 · HMD 알림음
    box(s, 1.27, 13.85, 15.4, 3.75, TINT2)
    box(s, 1.27, 13.85, 0.18, 3.75, BLUE)
    text(s, 1.9, 14.1, 14.5, 0.7, [P(("현장 동작 기준 (AI 서버 규칙)", 13, BLUE, "B"))])
    text(s, 1.9, 14.9, 14.5, 2.6, [
        P(("면마다 약 1초 비추기 — 같은 면이 8장(초당 10장) 잡혀야 검사 1건", 11.5, INK, "M"), bullet=True, after=4),
        P(("8장 전에 다른 면이 잡히면 그 건은 미완료(기록만) — 새 면으로 다시 시작", 11.5, INK, "M"), bullet=True, after=4),
        P(("HMD 화면 · 소리는 코드 기준 재현 · 값은 예시", 11.5, GREY, "M"), bullet=True),
    ])
    box(s, 17.2, 13.85, 15.37, 3.75, TINT2)
    box(s, 17.2, 13.85, 0.18, 3.75, BLUE)
    text(s, 17.83, 14.1, 14.5, 0.7, [P(("HMD 알림음 5가지 (경보 볼륨)", 13, BLUE, "B"))])
    sounds = [("삐빅", "검사 중"), ("띵", "합격"), ("부저", "불합격"),
              ("올라가는 음", "시작 · 복구"), ("내려가는 음", "멈춤 — 교대 마감 · 폰 끊김")]
    for i, (snd, mean) in enumerate(sounds):
        col, row = i % 2, i // 2
        x, y = 17.83 + col * 7.2, 14.95 + row * 0.85
        text(s, x, y, 7.1, 0.75, [P((snd, 11.5, NAVY, "B"), ("  " + mean, 11.5, INK, "M"))], anchor="ctr")


# ── 3. 현장 화면 ────────────────────────────────────────────────────────────
def slide3(s):
    reset(s, "현장 화면",
          "HMD 오른쪽 위에 직전 검사 결과, 옆 폰에는 결함 사진 전부와 검사 통계 (코드 기준 재현 화면 · 값은 예시)")
    bar(s, 1.25, 4.5, 17.6, "HMD 화면 — 작업자 시야")
    for i, (img, head, lines) in enumerate([
        ("2612_hmd_inspect.png", "검사 중 — \"상면 검사 중\" + 삐빅",
         ["판정이 오는 동안 0.4초마다 삐빅", "오른쪽 위: 직전 검사 결과 (다음 결과까지)"]),
        ("2612_hmd_fail.png", "결함 — ✕ 불량 + 결함 위치 원",
         ["8장 중 결함 2장 이상이면 부저", "직전 검사 칸이 빨강 — \"상면 ✕ 칩찍힘\""]),
    ]):
        y = 5.9 + i * 5.85
        picture(s, img, 1.25, y, w=9.6)
        text(s, 11.25, y + 0.3, 7.6, 0.9, [P((head, 13, INK, "B"))])
        text(s, 11.25, y + 1.35, 7.6, 3.0, [P((ln, 11.5, GREY, "M"), bullet=True, after=6) for ln in lines])
    bar(s, 19.6, 4.5, 13.0, "모바일 화면 — 작업자 옆 거치", BLUE)
    for i, (img, cap) in enumerate([("2612_m07.png", "영상 · 최근 검사 (결함 사진 전부)"),
                                    ("2612_m08.png", "통계 — 면별 · 결함 종류")]):
        x = 19.95 + i * 6.35
        picture(s, img, x, 5.9, w=5.3)
        caption(s, x - 0.5, 17.15, 6.3, cap)


# ── 4. 현장 적용 조건 (12월 갱신) ───────────────────────────────────────────
def slide4(s):
    reset(s, "현장 적용 조건 — 12월 갱신",
          "실증 라인 적용 전 네트워크 · 서버 · 장비 · 작업 조건 확인 필요 (12월 추가: 영상 전송 방식 · 알림음 · 면 검사)")
    table(s, 1.27, 4.55, [3.35, 11.29, 9.17, 7.5], [
        ["구분", "조건", "현재 확인 상태 (사무실)", "현장에서 확인할 것"],
        ["무선망", "스테이션당 HMD→폰 약 7Mbps(1080p · 초당 10장) + 폰→서버 최대 12Mbps, 5GHz 권장",
         "사내 Wi-Fi 5GHz — 손실 3%, 초당 10장 도착", "Wi-Fi 대역 · 신호 세기 · 동시 사용 스테이션 수"],
        ["영상 전송", "압축(기본) / 압축 안 함 중 선택 — 현장 망에 맞춰 고름",
         "두 방식 같은 판정 · 기록 — 실기기 QA 완료", "현장 망에서 안정적인 방식"],
        ["망 정책", "기기 간 직접 통신 허용, 폰과 AI 서버가 같은 망, 서버 포트 개방",
         "게스트 Wi-Fi에서는 연결 안 됨 · 포트가 틀리면 시작 전 알림", "AP 격리 여부 · 서버 망 연결 · 방화벽"],
        ["AI 서버", "GPU 서버, 스테이션 등록, 검사 사진 저장 공간",
         "1장 판정 0.04초 · 검사 프레임 사진 전부 저장", "설치 위치 · 전원 · 저장 공간 운영"],
        ["HMD", "RealWear Navigator 520, 새 HMD는 최초 1회 USB 설치",
         "설치 스크립트 · 전원만 켜면 자동 대기", "대수 · 보관 · 충전 위치"],
        ["폰", "안드로이드 폰 + 거치대, 작업자 손이 닿는 곳",
         "수동 모드 피드백 버튼 크게(장갑 고려)", "거치 위치 · 화면 각도"],
        ["조명 · 소음", "카메라 노출 고정 촬영 · HMD 알림음은 경보 볼륨",
         "사무실 조명에서 확인 · 알림음 실기기 QA 완료", "라인 조명 · 금속 반사 · 공장 소음 속 알림음"],
        ["작업 동작", "면마다 약 1초 비추기 (같은 면 8장)",
         "제품이 화면에 계속 있어도 면 단위로 판정", "실제 작업 속도에서 8장이 채워지는지"],
        ["전원", "HMD 배터리 15% 미만이면 폰에 빨간 띠 (충전할 때까지)",
         "HMD 배터리 % 표시", "교대 시간 대비 배터리 · 충전 방식"],
    ], row_h=1.2, head_h=0.95, size=11.5)


# ── 5. 진행 현황 및 다음 계획 ───────────────────────────────────────────────
def slide5(s):
    reset(s, "진행 현황 및 실증 준비",
          "현장 의견 반영 개발 · 실기기 QA 완료 — 다음은 현장 조건에서 실증 시험")
    bar(s, 1.25, 4.5, 18.3, "진행 현황 (11-12 ~ 12-08)")
    rows = [
        ("개발 완료", NAVY, "면 검사 판정 — 같은 면 8장 중 결함 2장 이상이면 불합격",
         "AI 서버 · 폰 · HMD 반영 (11-23 면 검사, 12-03 8장 기준)"),
        ("개발 완료", NAVY, "HMD 영상 1080p · 초당 10장 · 영상 전송 방식 선택",
         "압축 / 압축 안 함 — 두 방식 같은 판정 · 기록"),
        ("개발 완료", NAVY, "HMD 알림음 · 직전 검사 칸 · 불합격 사진 전부",
         "12-02 ~ 12-04 — 폰 통신 로그 파일 저장 · 공유 포함"),
        ("개발 완료", NAVY, "통계 탭 · 이력 조회 조건 · 앱 버전 표시",
         "12-08 — 기간 · 2시간 단위 시각 · 면 · 결함 종류별 불합격"),
        ("QA 완료", NAVY, "실기기 · 실서버 QA",
         "12-02 ~ 12-08 변경 — 사무실 실장비 · 개발 AI 서버"),
        ("예정", MUTED, "현장 조건 시험 · 피드백으로 AI 재학습",
         "실증 라인 망 · 조명 · 소음 · 작업 속도"),
    ]
    for i, (lab, col, head, sub) in enumerate(rows):
        item(s, 1.25, 5.95 + i * 1.95, 18.3, lab, col, head, sub)

    box(s, 20.28, 4.5, 12.3, 6.6, TINT2)
    box(s, 20.28, 4.5, 0.18, 6.6, BLUE)
    text(s, 20.92, 4.85, 11.3, 0.7, [P(("현장 실증 준비 — 협의 필요 사항", 13, BLUE, "B"))])
    text(s, 20.92, 5.75, 11.3, 5.2, [P((t, 11.5, INK, "M"), bullet=True, after=6) for t in [
        "시험 일정 · 대상 제품 · 참여 작업자",
        "실증 라인 Wi-Fi(5GHz) · 기기 간 통신 · 서버 포트 개방",
        "AI 서버 설치 위치 · 전원 · 사내망 연결",
        "공장 소음 속 알림음 확인 — 작업자가 직접 들어 보기",
        "피드백(맞음 · 틀림) 입력 담당 · 시점 — AI 재학습 자료",
    ]])
    text(s, 20.28, 11.5, 12.3, 3.2, [P((t, 11.5, INK, "M"), bullet=True, after=6) for t in [
        "스테이션 1개 = HMD 1 · 폰 1 (AI 서버는 여러 스테이션 공용)",
        "이력 · 통계는 AI 서버 기록 — 폰을 바꿔도 남음, 면별 · 결함 종류별 불합격을 폰에서 바로 조회",
        "연결 문제는 폰 통신 로그를 파일로 공유(메신저 · 메일) — 원인 확인 시간 단축",
    ]])


def main():
    prs = Presentation(SRC)
    for s, fn in zip(prs.slides, (slide1, slide2, slide3, slide4, slide5)):
        fn(s)
    prs.save(OUT)
    print("저장:", OUT, f"{os.path.getsize(OUT) / 1e6:.1f} MB")


if __name__ == "__main__":
    main()
