"""조회 서버(dashboard) — 판정 기록 조회·피드백·통계·디스크 사용량. GPU·모델 추론 없이 DB와 저장 파일만 읽는다.
기록은 detect가 쓰고, 이 서버는 같은 DB와 같은 호스트 폴더(product_frames/·results/·frames/, 읽기 전용)를 본다.
앱은 프록시(:8000)를 거쳐 들어온다 (proxy/nginx.conf). 규격은 API.md.

실행: uvicorn main:app --host 0.0.0.0 --port 8000

결과 조회:
    GET  /results/<result_id>               저장된 결함 프레임의 판정. 없으면 404
    GET  /results/<result_id>/overlay       오버레이 이미지 (results/<날짜>/<result_id>/overlay.jpg)
제품·피드백·통계·저장소:
    PUT  /products/<id>/feedback            피드백 입력·수정 {"value", "source", "device"}
                                            저장 뒤 detect(/internal/feedback)에 알린다 — 지금 폰·웹 화면에 바로 보인다 (2026-12-23)
    GET  /products                          이력 목록 (station, from, to, feedback, decision, limit, before, incomplete)
    GET  /products/<id>                     제품 상세 (변경 기록 포함)
    GET  /products/<id>/frames              제품의 프레임 목록 (offset, limit)
    GET  /products/<id>/frames/<seq>.jpg    프레임 사진 (?overlay=1이면 결함 상자를 그려서)
    GET  /summary                           기간·스테이션 요약
    GET  /stats                             통계 (요약 · 면별 · 결함 종류별 · 추이 · 스테이션별)
    GET  /classes                           면·결함 종류 이름 (지금 모델의 classNames)
    GET  /storage                           디스크 사용량 (STORAGE_SCAN_S마다 계산해 둔 값)

로그: 피드백·디스크 계산을 logs/<날짜>.jsonl에 남긴다 (common/eventlog.py).
"""

import asyncio
import datetime
import io
import json
import os
import re
import shutil
import threading
import time
import urllib.request
from collections import Counter
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Literal

from fastapi import FastAPI, HTTPException, Query, Response
from fastapi.responses import FileResponse
from PIL import Image
from pydantic import BaseModel, Field

import db
from day_range import day_range
from eventlog import log_event, now_iso
from image import draw, read_image
from model_files import PD_MODEL, QI_MODEL

STORAGE_SCAN_S = 300  # /storage 용량 계산 간격
DETECT_URL = os.environ.get("DETECT_URL", "http://detect:8000")  # 피드백 변경 알림 (compose 내부 주소)
NOTIFY_TIMEOUT_S = 1.0

PRODUCT_FRAME_DIR = Path("product_frames")  # 제품 프레임 사진 (detect가 쓴다)
RESULT_DIR = Path("results")  # 결과 오버레이 (detect가 쓴다)
FRAME_DIR = Path("frames")  # 옛 결함 프레임 원본. 지금 코드는 쓰지 않고 용량만 잰다
LOG_DIR = Path("logs")  # 이 서버의 로그
DETECT_LOG_DIR = Path("detect_logs")  # detect의 로그 (읽기 전용, 용량만 잰다)


@asynccontextmanager
async def lifespan(app: FastAPI):
    # DB 접속은 기동 시점에 한다. 접속에 실패하면 기동이 멈추고 컨테이너의 restart가 다시 시도한다.
    # 테이블은 detect가 만든다 — 두 서버가 동시에 기동하며 같은 CREATE를 돌리지 않게 한다.
    await asyncio.to_thread(db.init, False)
    log_event("db_ready")
    scanner = threading.Thread(target=storage_loop, name="storage", daemon=True)
    scanner.start()
    yield
    storage_stop.set()
    db.close()


app = FastAPI(title="Inspection dashboard", lifespan=lifespan)


@app.get("/results/{result_id}")
def result_endpoint(result_id: str) -> dict:
    result = db.get_result(result_id)
    if result is None:
        raise HTTPException(status_code=404, detail="결과가 없습니다.")
    return result


@app.get("/results/{result_id}/overlay")
def result_overlay_endpoint(result_id: str) -> FileResponse:
    path = db.overlay_path(result_id)
    if not path or not Path(path).is_file():  # 결과 없음(아직 저장 중 포함), 저장 실패
        raise HTTPException(status_code=404, detail="이미지가 없습니다.")
    return FileResponse(path, media_type="image/jpeg")


# ── 제품·피드백 ──

FEEDBACK_STATES = db.FEEDBACK_STATES  # 목록 필터에 쓸 수 있는 값


class FeedbackIn(BaseModel):
    value: Literal["CORRECT", "WRONG", "UNSURE"]  # 맞음 · 틀림 · 확인필요 (NOT_ENTERED·NONE은 서버만 정한다)
    source: Literal["live", "history"]  # M-07 현장 카드 · M-05 이력
    device: str | None = Field(default=None, max_length=128)  # 앱이 정하는 기기 식별 문자열 (인증 아님, 변경 기록용)


@app.put("/products/{product_id}/feedback")
def feedback_endpoint(product_id: str, body: FeedbackIn) -> dict:
    product = db.set_feedback(product_id, body.value, body.source, body.device)
    if product is None:
        raise HTTPException(status_code=404, detail="제품이 없습니다.")
    log_event("feedback", product_id=product_id, value=body.value, source=body.source, device=body.device)
    notify_feedback(product)
    return product


def notify_feedback(product: dict) -> None:
    """피드백 변경을 detect에 알린다 → 지금 폰(/ws)과 웹(/watch). 실패해도 저장은 끝났다 — 로그만 남긴다
    (detect가 다시 뜨는 중이면 폰·웹은 다음 조회 때 새 값을 본다)."""
    body = json.dumps({"product_id": product["product_id"], "feedback": product["feedback"],
                       "feedback_at": product["feedback_at"]}).encode()
    req = urllib.request.Request(DETECT_URL + "/internal/feedback", data=body, method="POST",
                                 headers={"Content-Type": "application/json"})
    try:
        urllib.request.urlopen(req, timeout=NOTIFY_TIMEOUT_S).close()
    except Exception as e:
        log_event("feedback_notify_error", product_id=product["product_id"], error=f"{type(e).__name__}: {e}")


def _range(from_, to, from_hour, to_hour):
    """시작 날짜 범위(+ 그 안의 시각) → [start, end). 잘못된 조합은 422 (day_range.py)."""
    try:
        return day_range(from_, to, from_hour, to_hour)
    except ValueError as e:
        raise HTTPException(status_code=422, detail=str(e)) from None


@app.get("/products")
def products_endpoint(station: str | None = None, from_: datetime.date | None = Query(default=None, alias="from"),
                      to: datetime.date | None = None, feedback: str | None = None,
                      decision: Literal["PASS", "FAIL"] | None = None, limit: int = Query(default=50, ge=1, le=200),
                      before: str | None = None, incomplete: bool = False,
                      from_hour: int | None = Query(default=None, ge=0, le=23),
                      to_hour: int | None = Query(default=None, ge=1, le=24),
                      face: str | None = None, defect_label: str | None = None) -> dict:
    """이력 목록, 최신 순. from·to는 시작 날짜 범위(둘 다 포함), feedback은 쉼표로 여러 값.
    from_hour·to_hour(선택)는 from 날짜 from_hour시 ~ to 날짜 to_hour시 전까지로 좁힌다.
    face·defect_label(선택)은 면(상면·하면비닐·엣지)·결함 종류(불합격 검사의 결함).
    판정이 없는 행(끊긴 면 검사·진행 중)은 incomplete=1일 때만 넣는다."""
    states = [v for v in feedback.split(",") if v] if feedback else None
    if states and any(v not in FEEDBACK_STATES for v in states):
        raise HTTPException(status_code=422, detail=f"feedback은 {', '.join(FEEDBACK_STATES)} 중에서 고른다.")
    start, end = _range(from_, to, from_hour, to_hour)
    return db.list_products(station, start, end, states, decision, limit, before, incomplete, face, defect_label)


@app.get("/summary")
def summary_endpoint(station: str | None = None, from_: datetime.date | None = Query(default=None, alias="from"),
                     to: datetime.date | None = None,
                     from_hour: int | None = Query(default=None, ge=0, le=23),
                     to_hour: int | None = Query(default=None, ge=1, le=24), face: str | None = None) -> dict:
    """기간·스테이션 요약 — 전체·합격·불합격 건수, 불합격률, 끊긴 검사 건수, 작업자 확인 상태별 건수.
    범위는 /products와 같다(from·to 둘 다 포함 · from_hour·to_hour · face, 시작 시각 기준)."""
    start, end = _range(from_, to, from_hour, to_hour)
    return db.summary(station, start, end, face)


@app.get("/stats")
def stats_endpoint(station: str | None = None, from_: datetime.date | None = Query(default=None, alias="from"),
                   to: datetime.date | None = None,
                   from_hour: int | None = Query(default=None, ge=0, le=23),
                   to_hour: int | None = Query(default=None, ge=1, le=24), face: str | None = None,
                   bucket: Literal["hour2", "day", "month"] = "day") -> dict:
    """통계(앱 M-08) — 요약 · 면별 · 결함 종류별 · 추이(bucket) · 스테이션별. 범위는 /summary와 같다."""
    start, end = _range(from_, to, from_hour, to_hour)
    return db.stats(station, start, end, face, bucket, os.environ.get("TZ") or "Asia/Seoul")


def class_names(model: Path) -> list[str]:
    """모델 파일 옆 .json의 classNames (모델 클래스 번호 순)."""
    return json.loads(model.with_suffix(".json").read_text(encoding="utf-8"))["classNames"]


@app.get("/classes")
def classes_endpoint() -> dict:
    """앱 조건 고르기용 이름 — faces = PD 면 이름, defects = QI 결함 종류. detect가 쓰는 모델(common/model_files.py)의
    .json에서 읽는다. 모델을 바꾸면 앱 목록도 따라 바뀐다."""
    return {"faces": class_names(PD_MODEL), "defects": class_names(QI_MODEL)}


@app.get("/products/{product_id}")
def product_endpoint(product_id: str) -> dict:
    product = db.get_product(product_id)
    if product is None:
        raise HTTPException(status_code=404, detail="제품이 없습니다.")
    return product


@app.get("/products/{product_id}/frames")
def product_frames_endpoint(product_id: str, offset: int = Query(default=0, ge=0),
                            limit: int = Query(default=100, ge=1, le=500)) -> dict:
    frames = db.list_frames(product_id, offset, limit)
    if frames is None:
        raise HTTPException(status_code=404, detail="제품이 없습니다.")
    return frames


@app.get("/products/{product_id}/frames/{seq}.jpg")
def product_frame_image_endpoint(product_id: str, seq: int, overlay: bool = False) -> Response:
    """프레임 사진. overlay=1이면 결함 상자를 그려서 (image.draw, 저장 오버레이와 같은 그리기)."""
    row = db.get_frame(product_id, seq)
    path = PRODUCT_FRAME_DIR / row["file"] if row and row["file"] else None
    if path is None or not path.is_file():
        raise HTTPException(status_code=404, detail="이미지가 없습니다.")
    if not overlay or not row["detections"]:
        return FileResponse(path, media_type="image/jpeg")
    try:
        image = read_image(path.read_bytes())
    except (OSError, Image.DecompressionBombError):
        raise HTTPException(status_code=404, detail="이미지가 없습니다.") from None
    buffer = io.BytesIO()
    draw(image, row["detections"]).save(buffer, format="JPEG", quality=90)
    return Response(buffer.getvalue(), media_type="image/jpeg")


# ── 디스크 사용량 ──
# 폴더를 훑는 것은 무거우므로 STORAGE_SCAN_S마다 뒤에서 계산해 둔다. 날짜 폴더(<YYYY-MM-DD>)는 이틀 전까지의 값을
# 캐시하고 어제·오늘만 다시 잰다 (자정 직후에도 어제 폴더에 기록이 남아 있을 수 있다).
# logs는 detect와 dashboard의 로그를 합친 값이다.

DATA_DIRS = {"product_frames": [PRODUCT_FRAME_DIR], "results": [RESULT_DIR], "frames": [FRAME_DIR],
             "logs": [DETECT_LOG_DIR, LOG_DIR]}
DAY_NAME = re.compile(r"\d{4}-\d{2}-\d{2}")
storage: dict = {"measured_at": None, "data_bytes": None, "per_day_bytes": []}
storage_stop = threading.Event()
_day_cache: dict[tuple[str, str], int] = {}


def tree_bytes(path: str) -> int:
    total = 0
    for root, _, files in os.walk(path):
        for name in files:
            try:
                total += os.stat(os.path.join(root, name)).st_size
            except OSError:  # 그 사이에 지워졌거나 권한 없음
                pass
    return total


def scan_storage() -> None:
    today = datetime.date.today()
    recent = {today.isoformat(), (today - datetime.timedelta(days=1)).isoformat()}
    data, per_day = {}, Counter()
    for kind, roots in DATA_DIRS.items():
        total = 0
        for root in roots:
            if not root.is_dir():
                continue
            for entry in os.scandir(root):
                day = entry.name[:10] if DAY_NAME.match(entry.name) else None
                if entry.is_dir():
                    key = (str(root), entry.name)
                    if day and day not in recent and key in _day_cache:
                        size = _day_cache[key]
                    else:
                        size = tree_bytes(entry.path)
                        if day and day not in recent:
                            _day_cache[key] = size
                else:
                    size = entry.stat().st_size  # logs/<날짜>.jsonl 등
                total += size
                if day:
                    per_day[day] += size
        data[kind] = total
    storage.update(measured_at=now_iso(), data_bytes=data,
                   per_day_bytes=[{"date": d, "bytes": per_day[d]} for d in sorted(per_day, reverse=True)])


def storage_loop() -> None:
    while True:
        started = time.monotonic()
        try:
            scan_storage()
            log_event("storage_scan", ms=round((time.monotonic() - started) * 1000), data_bytes=storage["data_bytes"])
        except Exception as e:
            log_event("storage_scan_error", error=f"{type(e).__name__}: {e}")
        if storage_stop.wait(STORAGE_SCAN_S):
            return


@app.get("/storage")
def storage_endpoint() -> dict:
    """디스크 값은 요청 때 잰다 (가볍다). 폴더별·날짜별 용량은 마지막 계산 값 (measured_at, 기동 직후에는 null)."""
    base = PRODUCT_FRAME_DIR if PRODUCT_FRAME_DIR.is_dir() else Path(".")
    disk = shutil.disk_usage(base)
    return {"measured_at": storage["measured_at"], "disk_total_bytes": disk.total, "disk_used_bytes": disk.used,
            "disk_free_bytes": disk.free, "data_bytes": storage["data_bytes"], "per_day_bytes": storage["per_day_bytes"]}
