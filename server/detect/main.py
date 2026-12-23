"""판정 서버(detect) — LD(검수장면 판정)가 검수장면으로 보고 PD(제품 탐지)가 제품을 찾은 프레임마다 QI(불량 탐지)로 판정한다.
GPU 1장을 쓴다. 조회 API(/products*·/results*·/summary·/stats·/classes·/storage)는 dashboard가 맡는다.
앱은 프록시(:8000)를 거쳐 들어온다 (proxy/nginx.conf). 규격은 API.md, 판정 규칙·기록은 DEPLOY.md.

POST /predict (multipart, field "file") -> 사진 한 장 확인·테스트용 (result_id·DB 기록 없음). /ws와 같은 판정을 낸다.
    {
      "products": PD 상자 [{label, conf, box}], "detections": QI 결함 [{label, conf, box}],
      "score": 결함 최대 conf (없으면 0), "threshold": QI conf 기준,
      "decision": OK/NG, "defect_label": 가장 확실한 결함 (OK면 null),
      "overlay_jpg": base64 JPEG (결함 상자를 그린 사진)
    }
좌표는 사진 픽셀 좌표(EXIF 회전 반영)다.
이미지를 읽지 못하면(형식 오류·잘린 파일·해상도 초과) 400, LD가 기타장면으로 보면 422 "검수 장면이 아닙니다.",
PD가 제품을 찾지 못하면 422 "제품을 찾지 못했습니다.".

WebSocket /ws — 앱이 프레임(JPEG 등 이미지 바이너리)을 계속 보내면, 가장 최근 프레임 하나씩 LD → (검수장면이면) PD →
(제품이 있으면) QI로 판정해 바로 보낸다 (API.md). 서버 -> 앱은 JSON:
    {"state": "searching"}                          연결 직후 한 번 (앱이 연결 확인으로 쓴다)
    {"state": "searching", "reason": "no_product"}  제품이 안 보임. (state, reason)이 바뀔 때만
    {"state": "searching", "reason": "not_inspect_scene"}  LD가 기타장면으로 봄. 면 검사는 제품 없음과 같이 끊긴다
    {"state": "inspect", "seq", "frame_size", "decision", "defect_label", "score", "threshold",
     "products", "detections", "result_id", "overlay_url", "rx_at"}   제품이 보인 프레임마다
    inspect에는 product_id(면 검사 ID), face(검사 중인 면), count(그 검사의 몇 번째 장)도 붙는다
    {"state": "product_end", "product_id", "face", …}  면 검사가 완료될 때 한 번
판정 규칙과 면 검사는 stream.py. 결함 프레임(NG)은 연결마다 SAVE_INTERVAL_S에 한 장까지 오버레이·results 행을
남기고, 그 프레임의 inspect에만 result_id·overlay_url이 붙는다 (나머지는 null). 제품 프레임은 전부 사진(JPEG)과 frames 행을
남긴다. inspect를 먼저 보내고 저장은 뒤에서(연결마다 한 줄로 차례대로) 한다.
읽을 수 없는 프레임은 메시지 없이 건너뛴다. 프레임 해상도는 정하지 않는다.
/ws?mode=manual|auto — 피드백 모드 (없으면 auto). 다른 값이면 close 4422.
/ws?station=<station_id> — 값이 있으면(빈 값 포함) DB stations에 등록됐는지 검증한다. 미등록이면 close 4403,
DB 장애면 4503.
폰 → 서버 글자 메시지 {"type": "status", …} (2026-12-23) — 폰 상태(HMD HELLO·연결·HMD 화면·설정). 웹에 보이고,
hmd.id는 그 뒤 시작하는 면 검사 기록(products.hmd_id)에 남긴다. 모르는 글자 메시지는 로그만 남기고 무시한다.
새 연결 우선 (2026-12-23): 폰·HMD는 한 쌍만 쓰므로 새 /ws가 붙으면 앞 연결을 close 4409로 닫는다 (live.py).
서버 → 폰 {"state": "feedback", "product_id", "feedback", "feedback_at"} — 다른 곳(웹·이력)에서 피드백이 바뀜.

WebSocket /watch (2026-12-23) — 웹 화면. 지금 폰의 상태·/ws 메시지·처리한 프레임을 보낸다 (보기 전용, live.py · API.md §5.4).
POST /internal/feedback — dashboard가 피드백 저장 뒤 알린다 (compose 내부 전용, 프록시가 밖으로 열지 않는다).

로그 (DEPLOY.md §4.1): 요청·결과를 logs/<날짜>.jsonl에 한 줄씩 남긴다 (stdout에도 같은 줄, common/eventlog.py).
/ws 연결은 ws_open, ws_stats(5초 — ws_stats.py), ws_message(OK inspect가 아닌 메시지), ws_close(누적·끊긴 이유)를 남긴다.
제품 프레임 사진은 product_frames/<날짜>/<session_id>/<seq 6자리>.jpg에 쓴다 — 받은 것이 JPEG면 그 바이트 그대로,
다른 이미지 형식이면 FRAME_JPEG_QUALITY로 압축한다. 자동으로 지우지 않는다.
"""

import asyncio
import base64
import datetime
import io
import json
import threading
import time
import uuid
from contextlib import asynccontextmanager, suppress
from pathlib import Path

import numpy as np
from fastapi import FastAPI, File, HTTPException, Request, UploadFile, WebSocket, WebSocketDisconnect
from PIL import Image
from pydantic import BaseModel
from ultralytics import YOLO, settings

import db
import detect
import live as live_mod
import stream
import ws_stats
from eventlog import log_event, now_iso
from stream import FEEDBACK_MODES, Inspections, Searching, initial_feedback, judge

# Ultralytics는 기본값으로 사용 통계(추론 포함)를 외부로 보낸다 — 판정 서버에서는 끈다 (DEPLOY.md §7).
settings.update({"sync": False})
ld_model = YOLO(str(detect.LD_MODEL))
pd_model = YOLO(str(detect.PD_MODEL))
qi_model = YOLO(str(detect.QI_MODEL))
# QI 추론 하한 = 판정 기준값. 이 값을 넘는 결함이 하나라도 남으면 NG다 — 기준값은 detect.QI_CONF 하나다.
QI_MIN_CONF = detect.QI_CONF
# Ultralytics 모델은 스레드 안전하지 않다 — 모델마다 한 번에 한 호출만. 락을 모델별로 둬서
# 한 연결의 QI가 도는 동안 다른 연결·/predict의 LD·PD는 돌 수 있다.
ld_lock = threading.Lock()
pd_lock = threading.Lock()
qi_lock = threading.Lock()

SAVE_INTERVAL_S = 1.0  # 결함 프레임 저장 간격 (연결마다). API.md
REPLACED_CODE = 4409  # 새 /ws가 붙어 밀려난 연결 (새 연결 우선, 2026-12-23). 앱은 다시 연결하지 않고 검사를 마감한다
STATUS_MAX_CHARS = 65536  # 폰 상태 메시지 길이 상한 — 넘으면 무시

# 지금 폰 · 웹 화면 (live.py). 이벤트 루프 하나에서만 쓴다
live = live_mod.Live()

FRAME_JPEG_QUALITY = 90  # 제품 프레임 사진 (받은 프레임이 JPEG가 아닐 때)

PRODUCT_FRAME_DIR = Path("product_frames")  # 제품 프레임 사진 (product_frames/<날짜>/<session_id>/<seq 6자리>.jpg)
RESULT_DIR = Path("results")  # 결과 오버레이 (results/<날짜>/<result_id>/overlay.jpg)
# 폴더의 날짜와 시각은 컨테이너 시간대(Dockerfile의 TZ=Asia/Seoul)를 따른다. dashboard가 같은 폴더를 읽기 전용으로 읽는다.


def model_id(path: Path) -> str:
    return f"{path.name}@{datetime.datetime.fromtimestamp(path.stat().st_mtime):%Y-%m-%dT%H:%M:%S}"


# 결과마다 남겨, 모델이 바뀌어도 어느 모델의 판정인지 구분한다 (DB results.checkpoint).
MODEL_ID = f"{model_id(detect.LD_MODEL)}|{model_id(detect.PD_MODEL)}|{model_id(detect.QI_MODEL)}"  # 2026-12-14 전은 PD|QI

# 판정 설정값 — 연결마다 DB sessions.config에 남긴다 (2026-11-09). 값을 바꾼 뒤에도(예: 면 기준 3 → 5장)
# 옛 제품·프레임 기록이 어느 값으로 계산됐는지 DB만으로 안다. 값이 바뀌면 이미지를 다시 빌드하므로 기동 때 한 번 만든다.
CONFIG = {
    "checkpoint": MODEL_ID,
    "ld_conf": detect.LD_CONF, "ld_imgsz": detect.LD_IMGSZ,
    "pd_conf": detect.PD_CONF, "pd_imgsz": detect.PD_IMGSZ,
    "qi_conf": detect.QI_CONF, "qi_min_conf": round(QI_MIN_CONF, 6),
    "tile": detect.TILE, "step": detect.STEP, "nms_iou": detect.NMS_IOU, "qi_region_conf": detect.QI_REGION_CONF,
    "inspect_frames": stream.INSPECT_FRAMES, "defect_min_frames": stream.DEFECT_MIN_FRAMES,
    "save_interval_s": SAVE_INTERVAL_S, "frame_jpeg_quality": FRAME_JPEG_QUALITY,
}


# 예열: 기동 시 한 번씩 돌려 GPU로 올리고 CUDA를 초기화한다. 첫 프레임이 몇 초 늦어지지 않게 하고,
# GPU가 없으면(--gpus 누락) 요청을 받기 전에 여기서 멈추게 한다 (detect.DEVICE).
_blank = np.zeros((detect.TILE, detect.TILE, 3), np.uint8)
detect.scene_prob(ld_model, _blank)  # LD 모델에 detect.LD_CLASS가 없으면 여기서 KeyError로 멈춘다
detect.inspect(qi_model, _blank, detect.QI_CONF, detect.find_products(pd_model, _blank)[1])

log_event("startup", checkpoint=MODEL_ID, ld_classes=list(ld_model.names.values()),
          pd_classes=list(pd_model.names.values()), qi_classes=list(qi_model.names.values()),
          ld_conf=detect.LD_CONF, pd_conf=detect.PD_CONF, qi_conf=detect.QI_CONF)


@asynccontextmanager
async def lifespan(app: FastAPI):
    # DB 접속은 import가 아니라 기동 시점에 한다 (DATABASE_URL은 db.init()에서만 읽는다).
    # 접속에 실패하면 기동이 멈추고 컨테이너의 --restart가 다시 시도한다.
    await asyncio.to_thread(db.init)
    log_event("db_ready")
    yield
    db.close()


app = FastAPI(title="Product defect inspection", lifespan=lifespan)


def to_base64(image: Image.Image, fmt: str) -> str:
    buffer = io.BytesIO()
    # 오버레이는 보기용이라 JPEG
    image.save(buffer, format=fmt, **({"quality": 90} if fmt == "JPEG" else {}))
    return base64.b64encode(buffer.getvalue()).decode()


def ms(start: float, end: float) -> int:
    return round((end - start) * 1000)


@app.post("/predict")
def predict_endpoint(request: Request, file: UploadFile = File(...)) -> dict:
    # async가 아닌 def: FastAPI가 스레드풀에서 돌려 추론이 이벤트 루프를 막지 않는다.
    t0 = time.monotonic()
    data = file.file.read()
    req = {"req": uuid.uuid4().hex[:8], "client": request.client.host if request.client else None,
           "filename": file.filename, "bytes": len(data)}
    try:
        image = detect.read_image(data)
    except OSError as e:  # UnidentifiedImageError와 잘린 파일 모두
        log_event("predict", **req, status=400, error="unreadable_image")
        raise HTTPException(status_code=400, detail="이미지를 읽을 수 없습니다 (이미지가 아니거나 잘린 파일).") from e
    except Image.DecompressionBombError as e:  # OSError가 아니다 — 픽셀 수가 Pillow 한도의 2배를 넘음
        log_event("predict", **req, status=400, error="too_large")
        raise HTTPException(status_code=400, detail="이미지 해상도가 너무 큽니다.") from e
    req["image_size"] = [image.shape[1], image.shape[0]]

    t1 = time.monotonic()
    with ld_lock:
        scene = detect.scene_prob(ld_model, image) >= detect.LD_CONF
    tl = time.monotonic()
    if not scene:
        log_event("predict", **req, status=422, error="not_inspect_scene", ms={"decode": ms(t0, t1), "ld": ms(t1, tl)})
        raise HTTPException(status_code=422, detail="검수 장면이 아닙니다.")
    with pd_lock:
        products, region = detect.find_products(pd_model, image)
    t2 = time.monotonic()
    if not products:
        log_event("predict", **req, status=422, error="product_not_found",
                  ms={"decode": ms(t0, t1), "ld": ms(t1, tl), "pd": ms(tl, t2)})
        raise HTTPException(status_code=422, detail="제품을 찾지 못했습니다.")
    with qi_lock:
        detections = detect.inspect(qi_model, image, QI_MIN_CONF, region)
    t3 = time.monotonic()
    verdict = judge(products, detections, detect.QI_CONF)
    response = {
        "products": products,
        "detections": verdict["detections"],
        "score": verdict["score"],
        "threshold": detect.QI_CONF,
        "decision": verdict["decision"],
        "defect_label": verdict["defect_label"],
        "overlay_jpg": to_base64(detect.draw(image, verdict["detections"]), "JPEG"),
    }
    log_event("predict", **req, status=200, products=len(products), defects=len(verdict["detections"]),
              score=response["score"], decision=response["decision"], threshold=detect.QI_CONF, checkpoint=MODEL_ID,
              ms={"decode": ms(t0, t1), "ld": ms(t1, tl), "pd": ms(tl, t2), "qi": ms(t2, t3),
                  "encode": ms(t3, time.monotonic())})
    return response


def process_frame(data: bytes) -> tuple[np.ndarray, bool, list[dict], list[dict], dict]:
    """/ws 프레임 하나: 디코딩 → LD → (검수장면이면) PD → (제품이 있으면) QI. 스레드에서 돈다.
    반환: (BGR 프레임, 검수장면 여부, PD 상자, QI 결함, ms {"decode", "ld"[, "pd"[, "qi"]]}).
    기타장면이면 PD 상자·QI 결함은 빈 목록이고 "pd"가 없다. "qi"는 QI를 돌렸을 때만 있다.
    읽을 수 없는 프레임은 read_image의 예외가 그대로 간다.
    """
    t0 = time.monotonic()
    image = detect.read_image(data)
    t1 = time.monotonic()
    with ld_lock:
        scene = detect.scene_prob(ld_model, image) >= detect.LD_CONF
    t2 = time.monotonic()
    timing = {"decode": ms(t0, t1), "ld": ms(t1, t2)}
    products, detections = [], []
    if scene:
        with pd_lock:
            products, region = detect.find_products(pd_model, image)
        t3 = time.monotonic()
        timing["pd"] = ms(t2, t3)
        if products:
            with qi_lock:
                detections = detect.inspect(qi_model, image, QI_MIN_CONF, region)
            timing["qi"] = ms(t3, time.monotonic())
    return image, scene, products, detections, timing


def save_frame(fields: dict, data: bytes, image: np.ndarray, message: dict, wall: str, timing: dict) -> None:
    """제품 프레임 하나를 기록한다. 연결마다 한 줄(writer)에서 차례로 돌고, 예외를 밖으로 내지 않는다.
    1. 사진 product_frames/<날짜>/<session_id>/<seq 6자리>.jpg — JPEG를 받았으면 그 바이트, 아니면 FRAME_JPEG_QUALITY로 압축
    2. result_id가 있으면(저장할 결함 프레임) 오버레이 results/<날짜>/<result_id>/overlay.jpg + results 행 + inspect_saved 로그
    3. frames 행. results 행보다 뒤다 (frames.result_id 외래 키). products 행은 그 제품의 첫 프레임보다 먼저 들어가 있다.
    조회(/overlay)는 DB의 overlay_path를 보므로, results 행이 보이면 오버레이 파일도 있다.
    """
    session, seq = fields["session"], message["seq"]
    day = wall[:10]
    file = None
    try:
        jpeg = data if data[:3] == b"\xff\xd8\xff" else detect.encode_jpeg(image, FRAME_JPEG_QUALITY)
        rel = f"{day}/{session}/{seq:06d}.jpg"
        (PRODUCT_FRAME_DIR / day / session).mkdir(parents=True, exist_ok=True)
        (PRODUCT_FRAME_DIR / rel).write_bytes(jpeg)
        file = rel
    except OSError as e:  # 디스크 부족 등 — 로그는 남기고 판정 서비스는 계속한다
        log_event("frame_save_error", session=session, seq=seq, error=str(e))
    result_id = message["result_id"]
    if result_id:
        out = RESULT_DIR / day / result_id
        overlay_path = None
        try:
            out.mkdir(parents=True, exist_ok=True)
            detect.draw(image, message["detections"]).save(out / "overlay.jpg", format="JPEG", quality=90)
            overlay_path = str(out / "overlay.jpg")
        except Exception as e:  # 디스크 부족 등 — 판정은 남기고 이미지 조회만 404가 된다
            log_event("result_save_error", result_id=result_id, error=f"{type(e).__name__}: {e}")
        try:
            db.insert_result(result_id, session, fields["station"], seq, message, MODEL_ID, file, overlay_path)
        except Exception as e:
            log_event("db_error", where="insert_result", error=f"{type(e).__name__}: {e}")
            message = message | {"result_id": None}  # 행이 없으면 frames.result_id 외래 키가 막는다
        log_event("inspect_saved", result_id=result_id, **fields, seq=seq, product_id=message["product_id"],
                  decision=message["decision"], defect_label=message["defect_label"], score=message["score"],
                  detections=message["detections"], products=len(message["products"]),
                  frame_size=message["frame_size"], threshold=message["threshold"], checkpoint=MODEL_ID, file=file,
                  ms=timing)
    try:
        db.insert_frame(session, message, wall, file)
    except Exception as e:
        log_event("db_error", where="insert_frame", error=f"{type(e).__name__}: {e}")


def start_product(fields: dict, product_id: str, face: str, wall: str, hmd_id: str | None) -> None:
    """면 검사 행을 넣는다 (그 검사의 첫 프레임 기록보다 먼저, 같은 writer에서). hmd_id는 검사를 시작할 때 폰이 알려 준 HMD."""
    try:
        db.insert_product(product_id, fields["session"], fields["station"], fields["mode"], face, wall,
                          initial_feedback(fields["mode"]), MODEL_ID, hmd_id)
    except Exception as e:
        log_event("db_error", where="insert_product", error=f"{type(e).__name__}: {e}")


def finish_product(fields: dict, end: dict) -> None:
    try:
        db.end_product(end)
    except Exception as e:
        log_event("db_error", where="end_product", error=f"{type(e).__name__}: {e}")
    log_event("product_end", **fields, **{k: v for k, v in end.items() if k != "state"})


async def db_call(fn, *args):
    """/ws 안의 DB 호출. 실패해도 판정은 계속한다 — db_error만 남기고 None (DEPLOY.md §4.3)."""
    try:
        return await asyncio.to_thread(fn, *args)
    except Exception as e:
        log_event("db_error", where=fn.__name__, error=f"{type(e).__name__}: {e}")
        return None


@app.websocket("/ws")
async def stream_endpoint(ws: WebSocket) -> None:
    await ws.accept()
    mode = ws.query_params.get("mode", "auto")
    if mode not in FEEDBACK_MODES:
        log_event("ws_rejected", mode=mode, reason="bad_mode")
        await ws.close(code=4422)
        return
    # ?station=: 값이 있으면 빈 값이어도 검증한다 — 빈 값을 "생략"으로 보면 앱의 설정 오류가 조용히 넘어간다.
    # accept 후 close 코드로 거부해야 앱이 미등록(4403)과 DB 장애(4503)를 구분한다.
    station = ws.query_params.get("station")
    if station is not None:
        try:
            registered = await asyncio.to_thread(db.station_exists, station)
        except Exception as e:
            log_event("db_error", where="station_exists", error=f"{type(e).__name__}: {e}")
            await ws.close(code=4503)
            return
        if not registered:
            log_event("ws_rejected", station=station, reason="unregistered")
            await ws.close(code=4403)
            return
    await ws.send_json({"state": "searching"})  # 앱은 이 첫 메시지를 연결 확인으로 쓴다

    # 세션 ID는 result_id(DB 기본키)에 들어가므로 12자리 — 6자리는 세션 약 5,000개에서 충돌 확률 50%다.
    session_id = uuid.uuid4().hex[:12]
    log_fields = {"session": session_id, "station": station, "mode": mode}
    opened = time.monotonic()
    # 수신·처리·전송 통계 — STATS_S초마다 ws_stats, 끝에 ws_close (ws_stats.py).
    # frames(받은 수) = processed + skipped_frames(깨진 프레임) + 처리가 밀려 건너뛴 수.
    stats = ws_stats.WsStats()
    # saved는 저장을 시작한 수(result_id를 보낸 수)다 — 저장 실패는 frame_save_error 등으로 따로 남는다.
    # products = 시작한 면 검사 수 = done(완료) + incomplete(끊김, 연결 종료 포함)
    counts = {"saved": 0, "products": 0, "done": 0, "incomplete": 0}
    log_event("ws_open", **log_fields, peer=ws.client.host if ws.client else None)
    # 새 연결 우선 — 앞 폰의 연결은 그 처리 루프가 깨어나 close 4409로 닫는다 (live.py)
    phone = live_mod.Phone(session_id, station, mode, now_iso())
    old = live.claim(phone)
    if old is not None:
        log_event("ws_replace", **log_fields, replaced=old.session_id)
    # sessions.source·client는 지난 기록과 같은 값으로 채운다 (지금은 연결 방식이 하나다)
    await db_call(db.open_session, session_id, station, "direct", None, mode, CONFIG)

    searching = Searching()
    # ID 앞의 direct_는 지난 기록과 형식을 맞추려고 그대로 둔다
    inspections = Inspections(f"direct_{session_id}", mode)
    last_saved = float("-inf")
    def finish(end: dict) -> None:
        counts["done" if end["end_reason"] == "done" else "incomplete"] += 1
        writes.put_nowait((finish_product, log_fields, end))

    # 기록(사진·DB)은 연결마다 한 줄로 차례대로 한다 — products → results → frames 행의 외래 키 순서를 지키려고.
    # 끊긴 뒤에도 남은 기록을 끝낸다.
    writes: asyncio.Queue = asyncio.Queue()

    async def writer() -> None:
        while (job := await writes.get()) is not None:
            try:
                await asyncio.to_thread(*job)
            except Exception as e:  # 기록 함수는 예외를 내지 않지만, 나도 다음 기록은 계속한다
                log_event("write_error", **log_fields, error=f"{type(e).__name__}: {e}")

    writing = asyncio.create_task(writer())

    # 수신은 따로 돌리고 가장 최근 프레임 하나만 남긴다. 처리가 프레임 속도보다 느려도
    # 화면과 판정 사이가 벌어지지 않게 하기 위해서다.
    latest: bytes | None = None
    latest_seq = 0  # 받은 순번 (건너뛴 프레임 포함) — inspect의 seq
    # 받은 시각 (monotonic 초, epoch ms). epoch은 inspect의 rx_at
    latest_rx: tuple[float, int] = (0.0, 0)
    arrived = asyncio.Event()

    def on_text(text: str) -> None:
        """폰 → 서버 글자 메시지 (2026-12-23). 지금은 폰 상태 {"type": "status", …} 하나. 깨진 것·모르는 것은 로그만."""
        try:
            body = json.loads(text) if len(text) <= STATUS_MAX_CHARS else None
        except ValueError:
            body = None
        if not (isinstance(body, dict) and body.get("type") == "status"):
            log_event("ws_text_ignored", **log_fields, chars=len(text), text=text[:200])
            return
        before = (phone.status is None, phone.hmd_id())
        live.set_status(phone, body, now_iso())
        if before != (False, phone.hmd_id()):  # 첫 상태·HMD가 바뀔 때만 (상태는 5초마다 온다)
            log_event("phone_status", **log_fields, hmd_id=phone.hmd_id(), status=body)

    async def receive() -> None:
        nonlocal latest, latest_seq, latest_rx
        while True:
            message = await ws.receive()
            if message["type"] == "websocket.disconnect":
                raise WebSocketDisconnect(message.get("code", 1000), message.get("reason"))
            if message.get("bytes") is not None:  # 프레임
                latest = message["bytes"]
                latest_seq += 1
                latest_rx = (time.monotonic(), round(time.time() * 1000))
                stats.on_receive(len(latest), latest_rx[0])
                arrived.set()
            elif message.get("text") is not None:
                on_text(message["text"])

    async def report() -> None:
        """STATS_S초마다 ws_stats 한 줄 (연결이 끝나면 취소된다)."""
        since = time.monotonic()
        while True:
            await asyncio.sleep(ws_stats.STATS_S)
            now = time.monotonic()
            log_event("ws_stats", **log_fields, **stats.take(now - since))
            since = now

    receiver = asyncio.create_task(receive())
    reporter = asyncio.create_task(report())
    error = None
    close = None  # 끊긴 이유 — ws_close.close (앱이 닫음 / 보내기 실패 / 서버 오류)
    try:
        while True:
            waiter = asyncio.create_task(arrived.wait())
            kicker = asyncio.create_task(phone.wake.wait())  # 밀려남 · 폰에 보낼 메시지 (live.py)
            await asyncio.wait({receiver, waiter, kicker}, return_when=asyncio.FIRST_COMPLETED)
            waiter.cancel()
            kicker.cancel()
            if receiver.done():  # 앱이 연결을 끊음
                break
            if phone.replaced:  # 다른 폰이 붙음 — 새 연결 우선
                with suppress(Exception):
                    await ws.close(code=REPLACED_CODE)
                break
            phone.wake.clear()
            pushed = list(phone.outbox)  # 피드백 변경 등 — 프레임과 상관없는 메시지
            phone.outbox.clear()
            messages = []
            rx_mono = None
            if arrived.is_set():
                arrived.clear()
                data, latest = latest, None
                seq = latest_seq
                rx_mono, rx_wall = latest_rx
                # 디코딩·LD·PD·QI는 스레드에서 — 이벤트 루프(수신)를 막지 않는다
                try:
                    image, scene, found, detections, timing = await asyncio.to_thread(process_frame, data)
                except (OSError, Image.DecompressionBombError):  # 이미지가 아니거나 잘렸거나 너무 큰 프레임 — 이 프레임만 건너뛴다
                    stats.on_broken()
                    found = None
                if found is not None:
                    stats.on_processed(timing)
                    if not found:
                        # 면이 없는 프레임(기타장면 포함) — 진행 중이던 검사는 미완료
                        end = inspections.no_product(now_iso())
                        if end:
                            finish(end)
                        messages += searching.not_inspected("no_product" if scene else "not_inspect_scene")
                    else:
                        searching.inspected()
                        h, w = image.shape[:2]
                        wall = now_iso()
                        message = judge(found, detections, detect.QI_CONF) | {
                            "seq": seq, "frame_size": [w, h], "result_id": None, "overlay_url": None, "rx_at": rx_wall}
                        stats.on_inspect(message["decision"])
                        if message["decision"] != "OK":
                            now = time.monotonic()
                            if now - last_saved >= SAVE_INTERVAL_S:
                                last_saved = now
                                result_id = f"{inspections.prefix}-{seq:06d}"
                                message |= {"result_id": result_id, "overlay_url": f"/results/{result_id}/overlay"}
                                counts["saved"] += 1
                        dropped, inspection, started, done = inspections.inspect(wall, message)
                        if dropped:  # 다른 면이 잡혀 끊긴 검사 (기록만, 앱에는 보내지 않는다)
                            finish(dropped)
                        if started:
                            counts["products"] += 1
                            writes.put_nowait((start_product, log_fields, inspection.product_id, inspection.face,
                                               inspection.started_at, phone.hmd_id()))
                        # inspect를 먼저 보내고 기록은 뒤에서 한다 — 오버레이 인코딩(4K 약 90ms)·사진 압축이 전송을 늦추지 않게.
                        # 이 뒤로 message를 바꾸지 않는다 (기록 스레드와 전송이 같은 dict를 읽는다)
                        writes.put_nowait((save_frame, log_fields, data, image, message, wall, timing))
                        messages.append(message)
                        if done:  # 같은 면 INSPECT_FRAMES장 — 판정을 앱에 보낸다
                            finish(done)
                            messages.append(done)
                    live.publish(phone, seq, data, messages)  # 웹 화면 (/watch) — 처리한 프레임과 그 메시지
            try:
                for message in pushed:
                    await ws.send_json(message)
                    stats.on_sent(message["state"], None, time.monotonic())
                    log_event("ws_message", **log_fields, message=message)
                for message in messages:
                    await ws.send_json(message)
                    stats.on_sent(message["state"], rx_mono, time.monotonic())
                    # 메시지 흐름 — OK inspect는 초당 여러 개라 개수(ws_stats.decisions)로만 남긴다
                    if message["state"] != "inspect" or message["decision"] != "OK":
                        log_event("ws_message", **log_fields, message=message)
            except Exception as e:  # 앱이 끊음 — 수신 쪽도 곧 끝난다
                stats.on_send_failed()
                close = {"by": "send_failed", "error": f"{type(e).__name__}: {e}"}
                break
    except Exception as e:  # 추론 오류 등 — ws_close에 남기고 그대로 올린다
        error = e
        raise
    finally:
        live.release(phone)
        reporter.cancel()
        if not receiver.done():
            receiver.cancel()
        elif not receiver.cancelled():
            gone = receiver.exception()  # 연결 종료 예외를 회수 (미회수 경고 방지)
            if isinstance(gone, WebSocketDisconnect):  # 1000 정상 종료 · 1001 떠남 · 1005·1006 닫는 코드 없이 끊김(네트워크 끊김·강제 종료)
                close = {"by": "client", "code": gone.code, "reason": getattr(gone, "reason", None) or None}
            elif gone is not None:
                close = {"by": "client", "error": f"{type(gone).__name__}: {gone}"}
        if close is None and error is not None:
            close = {"by": "server", "error": f"{type(error).__name__}: {error}"}
        if phone.replaced:  # 새 연결에 밀려남 (close 4409)
            close = {"by": "replaced", "code": REPLACED_CODE}
        end = inspections.close(now_iso())  # 진행 중인 검사는 disconnect로 끝낸다 (앱에는 못 보낸다)
        if end:
            finish(end)
        writes.put_nowait(None)
        try:  # 끊겨도 남은 기록은 끝낸다
            await asyncio.wait_for(asyncio.shield(writing), timeout=60)
        except TimeoutError:
            log_event("write_timeout", **log_fields, pending=writes.qsize())
        summary = {"duration_s": round(time.monotonic() - opened, 1), "frames": latest_seq, **stats.close_fields(),
                   **counts, "error": f"{type(error).__name__}: {error}" if error else None, "close": close}
        await db_call(db.close_session, session_id, summary)  # 연결 통계를 DB sessions.stats에도 (2026-11-09)
        log_event("ws_close", **log_fields, **summary)


@app.websocket("/watch")
async def watch_endpoint(ws: WebSocket) -> None:
    """웹 화면 (2026-12-23) — 지금 폰의 상태·/ws 메시지·처리한 프레임 (live.py, API.md §5.4). 보기 전용:
    브라우저가 보내는 것은 읽고 버린다 (끊김을 알려고 읽는다). 너무 밀린 웹은 close 1013 — 다시 붙으면 hello부터 받는다."""
    await ws.accept()
    watcher = live.watch()
    peer = ws.client.host if ws.client else None
    log_event("watch_open", peer=peer, watchers=len(live.watchers))

    async def drain() -> None:
        while (await ws.receive())["type"] != "websocket.disconnect":
            pass

    reader = asyncio.create_task(drain())
    sender = asyncio.create_task(watcher.run(ws))
    reason = "client"
    try:
        done, _ = await asyncio.wait({reader, sender}, return_when=asyncio.FIRST_COMPLETED)
        if sender in done:
            if sender.exception() is not None:  # 보내기 실패 — 브라우저가 끊음
                reason = f"send_failed: {type(sender.exception()).__name__}"
            else:
                reason = sender.result()
                with suppress(Exception):
                    await ws.close(code=1013)
    finally:
        for t in (reader, sender):
            t.cancel()
        live.unwatch(watcher)
        log_event("watch_close", peer=peer, reason=reason, watchers=len(live.watchers))


class FeedbackChange(BaseModel):
    product_id: str
    feedback: str
    feedback_at: str | None = None


@app.post("/internal/feedback")
async def internal_feedback_endpoint(body: FeedbackChange) -> dict:
    """dashboard가 피드백을 저장한 뒤 부른다 — 지금 폰(/ws)과 웹(/watch)에 알린다. compose 내부 전용
    (프록시가 /internal을 밖으로 넘기지 않는다). async: live는 이벤트 루프에서만 쓴다."""
    live.feedback(body.model_dump())
    return {"ok": True}
