"""ws_stats.WsStats 시험. 실행: cd server/api && python -m pytest test_ws_stats.py"""

from ws_stats import WsStats


def feed(s: WsStats) -> None:
    """프레임 4장: 제품 OK · 제품 NG · 제품 없음 · 깨짐 (0.1초 간격, 마지막만 0.5초 뒤)"""
    s.on_receive(100_000, 0.0)
    s.on_processed({"decode": 2, "pd": 10, "qi": 30})
    s.on_inspect("OK")
    s.on_sent("inspect", 0.0, 0.05)
    s.on_receive(100_000, 0.1)
    s.on_processed({"decode": 4, "pd": 12, "qi": 50})
    s.on_inspect("NG")
    s.on_sent("inspect", 0.1, 0.2)
    s.on_receive(100_000, 0.2)
    s.on_processed({"decode": 3, "pd": 11})
    s.on_sent("searching", 0.2, 0.22)
    s.on_receive(10, 0.7)
    s.on_broken()


def test_take_window_and_reset():
    s = WsStats()
    feed(s)
    line = s.take(5.0)
    assert line["frames"] == 4 and line["processed"] == 3 and line["broken"] == 1 and line["lagged"] == 0
    assert line["gap_max_ms"] == 500
    assert line["product_frames"] == 2 and line["decisions"] == {"OK": 1, "REVIEW": 0, "NG": 1}
    assert line["ms_avg"] == {"decode": 3, "pd": 11, "qi": 40}       # qi는 제품 프레임(2장)으로 나눈다
    assert line["rx_to_send_ms"] == {"avg": 57, "max": 100}         # (50 + 100 + 20) / 3
    assert line["sent"] == {"searching": 1, "inspect": 2, "product_end": 0}
    assert line["mbps"] == round(300_010 * 8 / 5 / 1e6, 2)
    assert line["total_frames"] == 4
    empty = s.take(5.0)
    assert empty["frames"] == 0 and empty["kb_avg"] is None and empty["ms_avg"]["decode"] is None
    assert empty["total_frames"] == 4, "누적은 남는다"


def test_close_fields_keep_old_names():
    s = WsStats()
    feed(s)
    s.on_send_failed()
    c = s.close_fields()
    assert c["processed"] == 3 and c["skipped_frames"] == 1, "skipped_frames = 깨진 프레임 (옛 뜻 그대로)"
    assert c["product_frames"] == 2 and c["defect_frames"] == 1
    assert c["ms_avg"] == {"decode": 3, "pd": 11, "qi": 40}
    assert c["send_failed"] == 1 and c["decisions"]["NG"] == 1 and c["gap_max_ms"] == 500


def test_lagged_counts_frames_overwritten_before_processing():
    s = WsStats()
    for i in range(5):                         # 5장 받는 동안 2장만 처리
        s.on_receive(1, i * 0.1)
    s.on_processed({"decode": 1, "pd": 1})
    s.on_processed({"decode": 1, "pd": 1})
    assert s.take(1.0)["lagged"] == 3
