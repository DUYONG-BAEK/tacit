"""실시간 공유 (2026-12-23) — 검사 중인 폰 하나와 웹 화면(/watch)을 잇는다 (main.py, API.md §3.6·§5.3·§5.4).

폰과 HMD는 한 번에 한 쌍만 쓴다 (예비 장비는 바꿔 낄 뿐이다). 그래서 서버는 '지금 폰' 하나만 기억한다.
    claim       새 /ws 연결이 지금 폰이 된다 (새 연결 우선). 앞 연결은 replaced로 표시하고 깨운다 —
                그 연결의 처리 루프가 스스로 close 4409로 닫는다 (다른 태스크에서 남의 소켓에 쓰지 않는다)
    release     /ws가 끝남. 지금 폰이었으면 비운다
    set_status  폰이 보낸 상태(HMD HELLO·연결·HMD 화면·설정)를 그 연결에 남기고, 지금 폰이면 웹에 알린다.
                HMD 고유 값(hmd_id)은 면 검사 기록(products.hmd_id)에 쓴다
    publish     지금 폰의 처리한 프레임과 그 프레임에서 나온 /ws 메시지를 웹에 보낸다
    feedback    피드백이 바뀜 (dashboard가 /internal/feedback으로 알린다) — 지금 폰과 웹에 알린다
웹 시청자(Watcher)마다 메시지는 차례대로 모두 보내고 (MAX_EVENTS를 넘게 밀리면 끊는다), 프레임은 최신 1장만 남긴다 —
느린 브라우저가 판정을 늦추지 않게.

GPU·DB 없는 순수 로직이다. 모든 메서드는 detect의 이벤트 루프 하나에서 불린다 (uvicorn 프로세스 하나).
"""

import asyncio
from collections import deque

RECENT = 5  # 웹에 처음 보내는 최근 면 검사 수 (앱 M-07 최근 검사 카드와 같다)
MAX_EVENTS = 300  # 웹 하나에 쌓을 수 있는 메시지 수 (inspect 초당 10개 기준 30초) — 넘으면 그 웹을 끊는다
HMD_ID_MAX = 128


class Phone:
    """/ws 연결 하나 (폰 한 대)."""

    def __init__(self, session_id: str, station: str | None, mode: str, opened_at: str) -> None:
        self.session_id = session_id
        self.station = station
        self.mode = mode
        self.opened_at = opened_at
        self.status: dict | None = None  # 폰이 보낸 마지막 상태
        self.status_at: str | None = None
        self.replaced = False  # 다른 폰이 붙어 밀려남 — 처리 루프가 close 4409
        self.outbox: deque[dict] = deque()  # 이 폰에 보낼 메시지 (처리 루프가 보낸다)
        self.wake = asyncio.Event()  # 처리 루프 깨우기 (밀려남 · outbox)

    def hmd_id(self) -> str | None:
        """폰이 상태로 알려 준 HMD 고유 값 (HMD HELLO의 hmd_id = HMD의 ANDROID_ID). 모르면 None."""
        hmd = (self.status or {}).get("hmd")
        value = hmd.get("id") if isinstance(hmd, dict) else None
        return value[:HMD_ID_MAX] if isinstance(value, str) and value else None

    def push(self, message: dict) -> None:
        self.outbox.append(message)
        self.wake.set()

    def info(self) -> dict:
        return {"session_id": self.session_id, "station": self.station, "mode": self.mode, "opened_at": self.opened_at}


class Watcher:
    """웹 화면 하나 (/watch 연결)."""

    def __init__(self) -> None:
        self.events: deque[dict] = deque()
        self.frame: tuple[int, bytes] | None = None  # (seq, JPEG) — 최신 1장
        self.overflow = False
        self.wake = asyncio.Event()

    def send(self, event: dict) -> None:
        if len(self.events) >= MAX_EVENTS:
            self.overflow = True
        else:
            self.events.append(event)
        self.wake.set()

    def offer_frame(self, seq: int, jpeg: bytes) -> None:
        self.frame = (seq, jpeg)
        self.wake.set()

    async def run(self, ws) -> str:
        """끊길 때까지 보낸다. 메시지를 먼저, 그다음 프레임 — 프레임은 {"type": "frame", "seq"} 바로 뒤에 바이너리 JPEG.
        같은 seq의 inspect가 프레임보다 먼저 간다. 너무 밀리면 "overflow"를 돌려준다 (보내기 실패는 예외)."""
        while True:
            await self.wake.wait()
            self.wake.clear()
            if self.overflow:
                return "overflow"
            while self.events:
                await ws.send_json(self.events.popleft())
            if self.frame is not None:
                (seq, jpeg), self.frame = self.frame, None
                await ws.send_json({"type": "frame", "seq": seq})
                await ws.send_bytes(jpeg)


class Live:
    def __init__(self) -> None:
        self.phone: Phone | None = None
        self.watchers: set[Watcher] = set()
        self.recent: deque[dict] = deque(maxlen=RECENT)  # 완료된 면 검사(product_end), 새 것이 앞

    def claim(self, phone: Phone) -> Phone | None:
        """새 연결이 지금 폰이 된다. 밀려난 앞 연결을 돌려준다 (없으면 None)."""
        old, self.phone = self.phone, phone
        if old is not None:
            old.replaced = True
            old.wake.set()
        self._broadcast({"type": "phone", "phone": phone.info()})
        return old

    def release(self, phone: Phone) -> None:
        if self.phone is phone:
            self.phone = None
            self._broadcast({"type": "phone", "phone": None})

    def set_status(self, phone: Phone, status: dict, at: str) -> None:
        phone.status, phone.status_at = status, at
        if phone is self.phone:
            self._broadcast({"type": "status", "status": status, "at": at})

    def publish(self, phone: Phone, seq: int, jpeg: bytes, messages: list[dict]) -> None:
        """처리한 프레임 하나와 그 프레임에서 나온 메시지 (searching · inspect · product_end). 밀려난 연결이면 버린다.
        messages의 dict는 기록 스레드도 읽으므로 바꾸지 않는다."""
        if phone is not self.phone:
            return
        for m in messages:
            if m.get("state") == "product_end":
                self.recent.appendleft(dict(m))
            self._broadcast({"type": "message", "message": m})
        for w in self.watchers:
            w.offer_frame(seq, jpeg)

    def feedback(self, change: dict) -> None:
        """피드백이 바뀜 — change: {"product_id", "feedback", "feedback_at"}. 지금 폰에는 {"state": "feedback", …}."""
        pid = change["product_id"]
        for i, p in enumerate(self.recent):
            if p.get("product_id") == pid:
                self.recent[i] = p | {"feedback": change["feedback"], "feedback_at": change.get("feedback_at")}
        if self.phone is not None:
            self.phone.push({"state": "feedback", **change})
        self._broadcast({"type": "feedback", **change})

    def snapshot(self) -> dict:
        """웹이 붙자마자 받는 첫 메시지 — 지금 폰 · 그 폰의 마지막 상태 · 최근 면 검사."""
        p = self.phone
        return {"type": "hello", "phone": p.info() if p else None, "status": p.status if p else None,
                "status_at": p.status_at if p else None, "recent": list(self.recent)}

    def watch(self) -> Watcher:
        w = Watcher()
        w.send(self.snapshot())
        self.watchers.add(w)
        return w

    def unwatch(self, w: Watcher) -> None:
        self.watchers.discard(w)

    def _broadcast(self, event: dict) -> None:
        for w in self.watchers:
            w.send(event)
