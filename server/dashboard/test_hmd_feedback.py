"""products.hmd_id 기록·조회와 피드백 변경 알림(detect /internal/feedback) 시험 (2026-12-23).
hmd_id 시험은 실제 PostgreSQL이 필요하다 — TEST_DATABASE_URL이 없으면 건너뛴다.
실행: cd server/dashboard && TEST_DATABASE_URL=postgresql://… python -m pytest test_hmd_feedback.py
"""

import json
import os

import pytest

URL = os.environ.get("TEST_DATABASE_URL")


@pytest.mark.skipif(not URL, reason="TEST_DATABASE_URL 없음")
def test_hmd_id_is_stored_and_listed():
    os.environ["DATABASE_URL"] = URL
    import db as dbmod
    dbmod.init()
    try:
        with dbmod.pool.connection() as conn:
            conn.execute("TRUNCATE feedback_log, frames, products, results, sessions, alerts, stations CASCADE")
            conn.execute("INSERT INTO stations (station_id, name) VALUES ('ST-02', '2번')")
        dbmod.open_session("s1", "ST-02", "test", None, "manual", {})
        start = "2026-12-23T10:00:00+09:00"
        dbmod.insert_product("h1", "s1", "ST-02", "manual", "상면", start, "NOT_ENTERED", "test", "hmd-A")
        dbmod.insert_product("h2", "s1", "ST-02", "manual", "상면", start, "NOT_ENTERED", "test")  # 옛 앱 — 모름
        items = {p["product_id"]: p for p in dbmod.list_products(None, None, None, None, None, 10, None, True)["items"]}
        assert items["h1"]["hmd_id"] == "hmd-A" and items["h2"]["hmd_id"] is None
        assert dbmod.get_product("h1")["hmd_id"] == "hmd-A"
    finally:
        dbmod.close()


def test_feedback_change_is_sent_to_detect(monkeypatch):
    import main
    calls = []

    class Reply:
        def close(self): pass

    def urlopen(req, timeout):
        calls.append((req.full_url, req.get_method(), json.loads(req.data), timeout))
        return Reply()

    monkeypatch.setattr(main.urllib.request, "urlopen", urlopen)
    main.notify_feedback({"product_id": "p1", "feedback": "WRONG", "feedback_at": "t", "other": 1})
    assert calls == [("http://detect:8000/internal/feedback", "POST",
                      {"product_id": "p1", "feedback": "WRONG", "feedback_at": "t"}, main.NOTIFY_TIMEOUT_S)]


def test_feedback_notify_failure_is_only_logged(monkeypatch):
    import main

    def urlopen(req, timeout):
        raise OSError("detect 없음")

    monkeypatch.setattr(main.urllib.request, "urlopen", urlopen)
    main.notify_feedback({"product_id": "p1", "feedback": "WRONG", "feedback_at": None})  # 예외 없이 끝난다
