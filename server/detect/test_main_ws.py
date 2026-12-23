"""main.py /ws · /watch · /internal/feedback 연결 시험 (2026-12-23) — 모델·GPU·DB 없이.
ultralytics·detect(모델 추론)·db를 가짜 모듈로 바꿔 main을 불러온다. 프레임 바이트 앞 글자로 장면을 정한다:
    b"N…" 제품 없음 · b"O…" 제품, 결함 없음 · b"G…" 제품, 결함 있음
실행: cd server/detect && python -m pytest test_main_ws.py   (fastapi · httpx 필요 — 없으면 건너뛴다)
"""

import importlib
import sys
import types
from pathlib import Path

import numpy as np
import pytest
from PIL import Image

pytest.importorskip("httpx")
from fastapi.testclient import TestClient  # noqa: E402
from starlette.websockets import WebSocketDisconnect  # noqa: E402

import stream  # noqa: E402

CODE = {ord("N"): 0, ord("O"): 1, ord("G"): 2}


def fake_detect() -> types.ModuleType:
    m = types.ModuleType("detect")
    here = Path(__file__)
    m.LD_MODEL = m.PD_MODEL = m.QI_MODEL = here
    m.LD_CONF, m.PD_CONF, m.QI_CONF = 0.5, 0.25, 0.25
    m.LD_IMGSZ, m.PD_IMGSZ, m.TILE, m.STEP, m.NMS_IOU, m.QI_REGION_CONF = 224, 640, 8, 8, 0.5, 0.1
    m.read_image = lambda data: np.full((6, 8, 3), CODE[data[0]], np.uint8)
    m.scene_prob = lambda model, image: 1.0
    m.find_products = lambda model, image: (
        ([{"label": "상면", "conf": 0.9, "box": [0, 0, 8, 6]}], (0, 0, 8, 6)) if image[0, 0, 0] else ([], None))
    m.inspect = lambda model, image, conf, region: (
        [{"label": "찍힘", "conf": 0.8, "box": [0, 0, 2, 2]}] if image[0, 0, 0] == 2 else [])
    m.draw = lambda image, detections: Image.new("RGB", (8, 6))
    m.encode_jpeg = lambda image, quality: b"\xff\xd8\xffjpeg"
    return m


class FakeDb(types.ModuleType):
    def __init__(self) -> None:
        super().__init__("db")
        self.products: list[tuple] = []

    def init(self, create_schema=True): pass
    def close(self): pass
    def station_exists(self, station): return station == "ST-02"
    def open_session(self, *a): pass
    def close_session(self, *a): pass
    def insert_product(self, *a): self.products.append(a)
    def insert_frame(self, *a): pass
    def end_product(self, *a): pass
    def insert_result(self, *a): pass


@pytest.fixture
def app(tmp_path, monkeypatch):
    ultra = types.ModuleType("ultralytics")
    ultra.YOLO = lambda path: types.SimpleNamespace(names={0: "x"})
    ultra.settings = types.SimpleNamespace(update=lambda d: None)
    db = FakeDb()
    saved = {k: sys.modules.get(k) for k in ("ultralytics", "detect", "db", "main")}
    sys.modules.update({"ultralytics": ultra, "detect": fake_detect(), "db": db})
    sys.modules.pop("main", None)
    monkeypatch.chdir(tmp_path)  # 프레임 사진·로그를 임시 폴더에
    main = importlib.import_module("main")
    try:
        with TestClient(main.app) as client:
            yield client, db
    finally:
        for k, v in saved.items():
            if v is None:
                sys.modules.pop(k, None)
            else:
                sys.modules[k] = v


def connect(client, mode="manual"):
    ws = client.websocket_connect(f"/ws?station=ST-02&mode={mode}")
    phone = ws.__enter__()
    assert phone.receive_json() == {"state": "searching"}
    return ws, phone


def test_status_hmd_id_is_recorded_with_inspection(app):
    client, db = app
    ws, phone = connect(client)
    phone.send_json({"type": "status", "hmd": {"id": "hmd-A"}})
    for i in range(stream.INSPECT_FRAMES):
        phone.send_bytes(b"O%d" % i)
        assert phone.receive_json()["state"] == "inspect"
    assert phone.receive_json()["state"] == "product_end"
    ws.__exit__(None, None, None)
    [row] = db.products
    assert row[-1] == "hmd-A"


def test_unknown_text_is_ignored(app):
    client, _ = app
    ws, phone = connect(client)
    phone.send_text("깨진 글")
    phone.send_json({"type": "nope"})
    phone.send_bytes(b"O")
    assert phone.receive_json()["state"] == "inspect"  # 연결은 그대로
    ws.__exit__(None, None, None)


def test_new_phone_replaces_old_with_4409(app):
    client, _ = app
    ws_a, a = connect(client)
    ws_b, b = connect(client)
    with pytest.raises(WebSocketDisconnect) as e:
        a.receive_json()
    assert e.value.code == 4409
    ws_a.__exit__(None, None, None)
    b.send_bytes(b"O")  # 새 폰은 그대로 검사
    assert b.receive_json()["state"] == "inspect"
    ws_b.__exit__(None, None, None)


def test_watch_sees_phone_status_messages_frames_and_feedback(app):
    client, _ = app
    with client.websocket_connect("/watch") as web:
        hello = web.receive_json()
        assert hello["type"] == "hello" and hello["phone"] is None
        ws, phone = connect(client)
        assert web.receive_json()["type"] == "phone"
        phone.send_json({"type": "status", "hmd": {"id": "hmd-B", "battery": 80}})
        status = web.receive_json()
        assert status["type"] == "status" and status["status"]["hmd"]["battery"] == 80
        phone.send_bytes(b"G1")
        inspect = phone.receive_json()
        assert inspect["decision"] == "NG"
        m = web.receive_json()
        assert m["type"] == "message" and m["message"]["seq"] == inspect["seq"]
        assert web.receive_json() == {"type": "frame", "seq": inspect["seq"]}
        assert web.receive_bytes() == b"G1"

        r = client.post("/internal/feedback", json={"product_id": "p1", "feedback": "WRONG", "feedback_at": "t"})
        assert r.status_code == 200
        assert phone.receive_json() == {"state": "feedback", "product_id": "p1", "feedback": "WRONG", "feedback_at": "t"}
        assert web.receive_json() == {"type": "feedback", "product_id": "p1", "feedback": "WRONG", "feedback_at": "t"}

        ws.__exit__(None, None, None)
        assert web.receive_json() == {"type": "phone", "phone": None}
