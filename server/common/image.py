"""이미지 읽기·결함 오버레이 그리기 — detect(판정)와 dashboard(조회)가 같이 쓴다. GPU·torch 없이 돈다.

    read_image(data)              이미지 바이트 -> BGR 배열 (Ultralytics가 numpy 입력을 BGR로 받는다)
    draw(image, detections)       결함 상자를 상자 바깥쪽 테두리로 그린 PIL 이미지 (결과 오버레이)

검출 결과는 [{"label": 클래스 이름, "conf": 신뢰도, "box": [x1, y1, x2, y2]}] (프레임 픽셀 좌표).
"""

import io

import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageOps

FONT_PATH = "/usr/share/fonts/truetype/nanum/NanumGothic.ttf"  # 한글 클래스 이름용 (Dockerfile의 fonts-nanum)


def read_image(data: bytes) -> np.ndarray:
    """이미지 바이트 -> BGR uint8 (H, W, 3). EXIF 회전을 반영한다 (폰 사진).
    이미지가 아니거나 잘렸으면 OSError, 픽셀 수가 Pillow 한도의 2배를 넘으면 Image.DecompressionBombError.
    """
    with Image.open(io.BytesIO(data)) as image:
        rgb = np.asarray(ImageOps.exif_transpose(image).convert("RGB"))
    return np.ascontiguousarray(rgb[:, :, ::-1])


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
