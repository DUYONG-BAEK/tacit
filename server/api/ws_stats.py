"""/ws 연결 하나의 수신·처리·전송 통계 (api.py) — STATS_S초마다 ws_stats 한 줄, 연결 끝에 ws_close에 누적.

게이트웨이를 거친 연결(8080)과 직접 연결(8000)이 같은 항목을 남긴다 (2026-12-02). 전송 방식에만 있는 것
(WebRTC 패킷·손실·jitter·디코딩)은 게이트웨이 video_stats에 남는다.

    frames        받은 프레임 (깨진 것·처리가 밀려 건너뛴 것 포함 = inspect의 seq)
    bytes         받은 바이트 — 직접 연결은 JPEG, 게이트웨이는 I420 원본 크기다
    gap_max_ms    프레임 도착 간격의 최대값 — 네트워크가 막히면 커진다 (TCP라 손실 대신 멈칫으로 나타난다)
    broken        깨진 프레임(이미지 아님·잘림·해상도 초과) — ws_close에는 옛 이름 skipped_frames로도 남긴다
    processed     처리한 프레임 (디코딩 → LD → 검수장면이면 PD → 제품이 있으면 QI)
    not_scene     LD가 기타장면으로 봐 PD·QI를 돌리지 않은 프레임 (2026-12-14)
    lagged        처리가 밀려 건너뛴 프레임 = frames − processed − broken (5초 증가분은 처리 중인 장 때문에 ±1)
    product_frames 제품이 보인 프레임 (inspect를 보낸 프레임), decisions: 그중 판정별 개수
    ms_avg        decode·ld는 processed로, pd는 processed − not_scene(PD를 돌린 수)으로, qi는 product_frames로 나눈 평균
    rx_to_send_ms 프레임을 받은 때부터 그 프레임의 메시지를 앱(또는 게이트웨이)에 보낸 때까지 (서버 안 지연)
    sent          보낸 메시지 수 (searching·inspect·product_end), send_failed: 보내기 실패

GPU·I/O 없는 순수 로직이다(시각은 밖에서 넣는다). 한 연결의 메서드는 모두 그 연결의 이벤트 루프에서 불린다.
"""

STATS_S = 5.0  # ws_stats 간격 — 앱 통신 로그·게이트웨이 video_stats의 5초 요약과 같다
DECISIONS = ("OK", "REVIEW", "NG")
STATES = ("searching", "inspect", "product_end")


def _zero() -> dict:
    return {"frames": 0, "bytes": 0, "gap_max_ms": 0, "broken": 0, "processed": 0, "not_scene": 0, "product_frames": 0,
            "decisions": dict.fromkeys(DECISIONS, 0), "ms": {"decode": 0, "ld": 0, "pd": 0, "qi": 0},
            "rx_to_send": {"sum": 0, "max": 0, "n": 0}, "sent": dict.fromkeys(STATES, 0), "send_failed": 0}


class WsStats:
    def __init__(self) -> None:
        self.total = _zero()   # 연결 누적
        self.window = _zero()  # 직전 take() 뒤 증가분
        self.last_rx: float | None = None

    def _both(self):
        return self.total, self.window

    def on_receive(self, nbytes: int, now: float) -> None:
        """프레임 한 장을 받음. now는 time.monotonic() (초)."""
        gap = round((now - self.last_rx) * 1000) if self.last_rx is not None else 0
        self.last_rx = now
        for c in self._both():
            c["frames"] += 1
            c["bytes"] += nbytes
            c["gap_max_ms"] = max(c["gap_max_ms"], gap)

    def on_broken(self) -> None:
        for c in self._both():
            c["broken"] += 1

    def on_processed(self, timing: dict) -> None:
        """timing: api.process_frame의 ms {"decode", "ld"[, "pd"[, "qi"]]}. "pd"가 없으면 LD가 기타장면으로 본 프레임"""
        for c in self._both():
            c["processed"] += 1
            if "pd" not in timing:
                c["not_scene"] += 1
            for key, value in timing.items():
                c["ms"][key] += value

    def on_inspect(self, decision: str) -> None:
        for c in self._both():
            c["product_frames"] += 1
            c["decisions"][decision] = c["decisions"].get(decision, 0) + 1

    def on_sent(self, state: str, rx_at: float | None, now: float) -> None:
        """메시지 하나를 보냄. rx_at·now는 time.monotonic() — 그 메시지를 낸 프레임을 받은 때와 보낸 때."""
        ms = round((now - rx_at) * 1000) if rx_at is not None else None
        for c in self._both():
            c["sent"][state] = c["sent"].get(state, 0) + 1
            if ms is not None:
                r = c["rx_to_send"]
                r["sum"] += ms
                r["max"] = max(r["max"], ms)
                r["n"] += 1

    def on_send_failed(self) -> None:
        for c in self._both():
            c["send_failed"] += 1

    def take(self, seconds: float) -> dict:
        """ws_stats 한 줄 — 직전 take() 뒤 증가분과 누적. 꺼내면 증가분을 0부터 다시 센다."""
        line = {"window_s": round(seconds, 1), **_summary(self.window, seconds),
                "total_frames": self.total["frames"], "total_processed": self.total["processed"]}
        self.window = _zero()
        return line

    def close_fields(self) -> dict:
        """ws_close·sessions.stats에 넣을 누적 — 옛 필드(processed, skipped_frames, product_frames, defect_frames, ms_avg)
        이름과 뜻은 그대로 둔다 (DEPLOY.md 확인 SQL이 쓴다)."""
        t = self.total
        s = _summary(t, None)
        return {"processed": t["processed"], "not_scene": t["not_scene"], "skipped_frames": t["broken"],
                "product_frames": t["product_frames"],
                "defect_frames": t["product_frames"] - t["decisions"].get("OK", 0), "ms_avg": s["ms_avg"],
                "bytes": t["bytes"], "gap_max_ms": t["gap_max_ms"], "decisions": dict(t["decisions"]),
                "rx_to_send_ms": s["rx_to_send_ms"], "sent": dict(t["sent"]), "send_failed": t["send_failed"]}


def _avg(total: int, n: int) -> int | None:
    return round(total / n) if n else None


def _summary(c: dict, seconds: float | None) -> dict:
    out = {"frames": c["frames"], "kb_avg": _avg(c["bytes"], c["frames"] * 1024)}
    if seconds:
        out["mbps"] = round(c["bytes"] * 8 / seconds / 1e6, 2)
    r = c["rx_to_send"]
    return out | {
        "gap_max_ms": c["gap_max_ms"], "broken": c["broken"], "processed": c["processed"],
        "lagged": max(c["frames"] - c["processed"] - c["broken"], 0), "not_scene": c["not_scene"],
        "product_frames": c["product_frames"], "decisions": dict(c["decisions"]),
        "ms_avg": {"decode": _avg(c["ms"]["decode"], c["processed"]), "ld": _avg(c["ms"]["ld"], c["processed"]),
                   "pd": _avg(c["ms"]["pd"], c["processed"] - c["not_scene"]),
                   "qi": _avg(c["ms"]["qi"], c["product_frames"])},
        "rx_to_send_ms": {"avg": _avg(r["sum"], r["n"]), "max": r["max"] if r["n"] else None},
        "sent": dict(c["sent"]), "send_failed": c["send_failed"],
    }
