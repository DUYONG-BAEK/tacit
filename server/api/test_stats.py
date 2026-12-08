"""db.stats · 면·결함 종류 조건 시험(2026-12-08) — 실제 PostgreSQL이 필요하다. TEST_DATABASE_URL이 없으면 건너뛴다.
실행: cd server/api && TEST_DATABASE_URL=postgresql://… python -m pytest test_stats.py
주의: 시험용 DB를 쓴다. 시작할 때 products·frames·sessions·stations를 비운다."""

import datetime
import os

import pytest

URL = os.environ.get("TEST_DATABASE_URL")
pytestmark = pytest.mark.skipif(not URL, reason="TEST_DATABASE_URL 없음")

KST = datetime.timezone(datetime.timedelta(hours=9))
TZ = "Asia/Seoul"


def at(day: int, hour: int, minute: int = 0) -> datetime.datetime:
    return datetime.datetime(2026, 12, day, hour, minute, tzinfo=KST)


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
    rows = [  # (id, 세션, 스테이션, 면, 시작, 판정, AI 판정, 결함, 피드백)
        ("p1", "s1", "ST-01", "상면", at(8, 8, 10), "PASS", "OK", None, "CORRECT"),
        ("p2", "s1", "ST-01", "상면", at(8, 9, 50), "FAIL", "NG", "칩찍힘", "CORRECT"),
        ("p3", "s1", "ST-01", "하면비닐", at(8, 10, 0), "FAIL", "REVIEW", "비닐찍힘", "WRONG"),
        ("p4", "s1", "ST-01", "엣지", at(8, 23, 59), "FAIL", "NG", "칩찍힘", "NOT_ENTERED"),
        ("p5", "s1", "ST-01", "엣지", at(8, 0, 5), "PASS", "OK", None, "NOT_ENTERED"),
        ("p6", "s1", "ST-01", "상면", at(8, 12, 0), None, None, None, "NOT_ENTERED"),     # 끊긴 검사
        ("q1", "s2", "ST-02", "상면", at(7, 15, 0), "FAIL", "NG", "스크래치", "NONE"),
        ("q2", "s2", "ST-02", "엣지", at(9, 1, 0), "PASS", "OK", None, "NONE"),
    ]
    for pid, sid, st, face, started, decision, ai, label, fb in rows:
        dbmod.insert_product(pid, sid, st, "OFF", face, started.isoformat(), fb, "test")
        with dbmod.pool.connection() as conn:
            conn.execute("UPDATE products SET decision = %s, ai_decision = %s, defect_label = %s WHERE product_id = %s",
                         (decision, ai, label, pid))
    try:
        yield dbmod
    finally:
        dbmod.close()


def test_하루_통계(db):
    s = db.stats("ST-01", at(8, 0), at(9, 0), None, "hour2", TZ)
    assert (s["summary"]["total"], s["summary"]["fail"], s["summary"]["incomplete"], s["summary"]["review"]) == (5, 3, 1, 1)
    assert {f["face"]: (f["total"], f["pass"], f["fail"]) for f in s["faces"]} == \
        {"상면": (2, 1, 1), "하면비닐": (1, 0, 1), "엣지": (2, 1, 1)}
    assert s["defects"] == [
        {"label": "칩찍힘", "count": 2, "faces": {"상면": 1, "엣지": 1}},
        {"label": "비닐찍힘", "count": 1, "faces": {"하면비닐": 1}},
    ]
    # 2시간 칸 — 서버 시간대 기준(00:05 → 00, 09:50 → 08, 10:00 → 10, 23:59 → 22). 검사가 없는 칸은 없다
    assert s["series"] == [
        {"t": "2026-12-08 00", "total": 1, "fail": 0},
        {"t": "2026-12-08 08", "total": 2, "fail": 1},
        {"t": "2026-12-08 10", "total": 1, "fail": 1},
        {"t": "2026-12-08 22", "total": 1, "fail": 1},
    ]
    assert s["stations"] == [{"station_id": "ST-01", "total": 5, "fail": 3}]


def test_면과_일별_추이_전체_스테이션(db):
    s = db.stats(None, None, None, "엣지", "day", TZ)
    assert s["summary"]["total"] == 3
    assert [f["face"] for f in s["faces"]] == ["엣지"]
    assert s["series"] == [{"t": "2026-12-08", "total": 2, "fail": 1}, {"t": "2026-12-09", "total": 1, "fail": 0}]
    assert s["stations"] == [{"station_id": "ST-01", "total": 2, "fail": 1}, {"station_id": "ST-02", "total": 1, "fail": 0}]


def test_월별과_빈_범위(db):
    assert db.stats(None, None, None, None, "month", TZ)["series"] == [{"t": "2026-12", "total": 7, "fail": 4}]
    s = db.stats("ST-02", at(10, 0), at(11, 0), None, "day", TZ)
    assert (s["summary"]["total"], s["faces"], s["defects"], s["series"], s["stations"]) == (0, [], [], [], [])
    with pytest.raises(ValueError):
        db.stats(None, None, None, None, "week", TZ)


def test_이력_면과_결함_종류_조건(db):
    ids = lambda r: [p["product_id"] for p in r["items"]]
    assert ids(db.list_products(None, None, None, None, None, 50, None, face="엣지")) == ["q2", "p4", "p5"]
    assert ids(db.list_products(None, None, None, None, None, 50, None, defect_label="칩찍힘")) == ["p4", "p2"]
    assert ids(db.list_products("ST-01", None, None, None, None, 50, None, face="상면", defect_label="칩찍힘")) == ["p2"]
    assert ids(db.list_products(None, None, None, None, None, 50, None, incomplete=True, face="상면")) == ["p6", "p2", "p1", "q1"]


def test_요약도_면을_따른다(db):
    s = db.summary("ST-01", None, None, "상면")
    assert (s["total"], s["fail"], s["incomplete"], s["review"]) == (2, 1, 1, 0)
