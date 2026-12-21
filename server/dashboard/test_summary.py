"""db.summary 시험 — 실제 PostgreSQL이 필요하다. TEST_DATABASE_URL이 없으면 건너뛴다.
실행: cd server/dashboard && TEST_DATABASE_URL=postgresql://… python -m pytest test_summary.py
주의: 시험용 DB를 쓴다. 시작할 때 products·frames·sessions·stations를 비운다."""

import datetime
import os

import pytest

URL = os.environ.get("TEST_DATABASE_URL")
pytestmark = pytest.mark.skipif(not URL, reason="TEST_DATABASE_URL 없음")

KST = datetime.timezone(datetime.timedelta(hours=9))


@pytest.fixture(scope="module")
def db():
    os.environ["DATABASE_URL"] = URL
    import db as dbmod
    dbmod.init()
    with dbmod.pool.connection() as conn:
        conn.execute("TRUNCATE feedback_log, frames, products, results, sessions, alerts, stations CASCADE")
        conn.execute("INSERT INTO stations (station_id, name) VALUES ('ST-01', '1번'), ('ST-02', '2번')")
    dbmod.open_session("s1", "ST-01", "test", None, "OFF", {})
    dbmod.open_session("s2", "ST-02", "test", None, "OFF", {})
    day = datetime.datetime(2026, 12, 3, 10, tzinfo=KST)
    rows = [  # (id, 세션, 스테이션, 시작, 판정, 피드백)
        ("a1", "s1", "ST-01", day, "PASS", "NOT_ENTERED"),
        ("a2", "s1", "ST-01", day, "FAIL", "CORRECT"),
        ("a3", "s1", "ST-01", day, "FAIL", "UNSURE"),
        ("a4", "s1", "ST-01", day, None, "NOT_ENTERED"),           # 끊긴 검사
        ("a5", "s1", "ST-01", day + datetime.timedelta(days=1), "PASS", "NONE"),
        ("b1", "s2", "ST-02", day, "FAIL", "WRONG"),
    ]
    for pid, sid, st, started, decision, fb in rows:
        dbmod.insert_product(pid, sid, st, "OFF", "상면", started.isoformat(), fb, "test")
        if decision:
            with dbmod.pool.connection() as conn:
                conn.execute("UPDATE products SET decision = %s WHERE product_id = %s", (decision, pid))
    try:
        yield dbmod
    finally:
        dbmod.close()


def midnight(d: int) -> datetime.datetime:
    return datetime.datetime(2026, 12, d, tzinfo=KST)


def test_전체(db):
    s = db.summary(None, None, None)
    assert (s["total"], s["pass"], s["fail"], s["incomplete"]) == (5, 2, 3, 1)
    assert s["fail_rate"] == 0.6
    assert s["feedback"] == {"CORRECT": 1, "WRONG": 1, "UNSURE": 1, "NOT_ENTERED": 1, "NONE": 1}


def test_스테이션과_날짜(db):
    s = db.summary("ST-01", midnight(3), midnight(4))
    assert (s["total"], s["pass"], s["fail"], s["incomplete"]) == (3, 1, 2, 1)
    assert s["fail_rate"] == round(2 / 3, 4)
    assert s["feedback"]["NOT_ENTERED"] == 1  # 끊긴 검사(a4)는 세지 않는다


def test_빈_범위(db):
    s = db.summary("ST-02", midnight(4), midnight(5))
    assert (s["total"], s["fail_rate"], s["incomplete"]) == (0, None, 0)
    assert set(s["feedback"].values()) == {0}
