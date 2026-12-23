"""live.Live (지금 폰 · 웹 화면) 시험. 실행: cd server/detect && python -m pytest test_live.py"""

import asyncio

import live
from live import Live, Phone, Watcher


class FakeWs:
    def __init__(self) -> None:
        self.sent: list = []

    async def send_json(self, m: dict) -> None:
        self.sent.append(m)

    async def send_bytes(self, b: bytes) -> None:
        self.sent.append(b)


def phone(sid: str = "a") -> Phone:
    return Phone(sid, "ST-02", "manual", "2026-12-23T10:00:00.000+09:00")


def drain(w: Watcher) -> list:
    """보낼 것을 다 보낼 때까지 run을 돌린다."""
    ws = FakeWs()

    async def go() -> None:
        task = asyncio.create_task(w.run(ws))
        await asyncio.sleep(0.01)
        task.cancel()

    asyncio.run(go())
    return ws.sent


def test_new_connection_replaces_old():
    lv = Live()
    a, b = phone("a"), phone("b")
    assert lv.claim(a) is None
    assert lv.claim(b) is a
    assert a.replaced and a.wake.is_set() and not b.replaced
    lv.release(a)  # 밀려난 연결이 끝나도 지금 폰은 그대로
    assert lv.phone is b
    lv.release(b)
    assert lv.phone is None


def test_hmd_id_from_status():
    p = phone()
    assert p.hmd_id() is None
    Live().set_status(p, {"type": "status", "hmd": {"id": "abc123"}}, "t")
    assert p.hmd_id() == "abc123"
    for bad in ({"hmd": None}, {"hmd": {"id": ""}}, {"hmd": {"id": 5}}, {"hmd": "x"}):
        p.status = bad
        assert p.hmd_id() is None
    p.status = {"hmd": {"id": "x" * 500}}
    assert len(p.hmd_id()) == live.HMD_ID_MAX


def test_watcher_gets_hello_then_events_then_latest_frame():
    lv = Live()
    p = phone()
    lv.claim(p)
    lv.set_status(p, {"type": "status", "hmd": {"id": "h1"}}, "t0")
    w = lv.watch()
    inspect = {"state": "inspect", "seq": 1}
    lv.publish(p, 1, b"jpeg1", [inspect])
    lv.publish(p, 2, b"jpeg2", [])
    sent = drain(w)
    hello = sent[0]
    assert hello["type"] == "hello" and hello["phone"]["session_id"] == "a" and hello["status"]["hmd"]["id"] == "h1"
    assert sent[1] == {"type": "message", "message": inspect}
    # 프레임은 최신 1장만 — seq 1은 버려지고 2만 간다
    assert sent[2:] == [{"type": "frame", "seq": 2}, b"jpeg2"]


def test_replaced_phone_is_not_published():
    lv = Live()
    a, b = phone("a"), phone("b")
    lv.claim(a)
    lv.claim(b)
    w = lv.watch()
    lv.publish(a, 1, b"old", [{"state": "inspect", "seq": 1}])
    lv.set_status(a, {"type": "status"}, "t")
    assert [m["type"] for m in drain(w)] == ["hello"]


def test_recent_and_feedback():
    lv = Live()
    p = phone()
    lv.claim(p)
    for i in range(live.RECENT + 2):
        lv.publish(p, i, b"j", [{"state": "product_end", "product_id": f"p{i}", "feedback": "NOT_ENTERED"}])
    assert [r["product_id"] for r in lv.recent] == [f"p{i}" for i in range(live.RECENT + 1, 1, -1)]
    w = lv.watch()
    lv.feedback({"product_id": "p6", "feedback": "WRONG", "feedback_at": "t"})
    assert lv.recent[0]["feedback"] == "WRONG"
    assert list(p.outbox) == [{"state": "feedback", "product_id": "p6", "feedback": "WRONG", "feedback_at": "t"}]
    assert p.wake.is_set()
    sent = drain(w)
    assert sent[0]["recent"][0]["feedback"] == "NOT_ENTERED"  # hello는 붙을 때의 것, 바뀐 값은 뒤의 feedback으로
    assert lv.snapshot()["recent"][0]["feedback"] == "WRONG"  # 새로 붙는 웹은 바뀐 값부터
    assert sent[1] == {"type": "feedback", "product_id": "p6", "feedback": "WRONG", "feedback_at": "t"}


def test_feedback_without_phone_goes_to_web_only():
    lv = Live()
    w = lv.watch()
    lv.feedback({"product_id": "x", "feedback": "CORRECT", "feedback_at": None})
    assert [m["type"] for m in drain(w)] == ["hello", "feedback"]


def test_phone_connect_and_disconnect_are_broadcast():
    lv = Live()
    w = lv.watch()
    p = phone()
    lv.claim(p)
    lv.release(p)
    sent = drain(w)
    assert [m["type"] for m in sent] == ["hello", "phone", "phone"]
    assert sent[1]["phone"]["session_id"] == "a" and sent[2]["phone"] is None


def test_slow_watcher_overflows():
    lv = Live()
    p = phone()
    lv.claim(p)
    w = lv.watch()
    for i in range(live.MAX_EVENTS + 1):
        lv.publish(p, i, b"j", [{"state": "inspect", "seq": i}])
    assert w.overflow

    async def go():
        return await w.run(FakeWs())

    assert asyncio.run(go()) == "overflow"
