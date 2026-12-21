"""day_range 시험 — 이력 조회 범위(날짜 · 2시간 단위 시각). 실행: cd server/dashboard && TZ=Asia/Seoul python -m pytest test_day_range.py"""

import datetime
import os
import time

import pytest

os.environ["TZ"] = "Asia/Seoul"      # 서버 컨테이너와 같은 시간대(Dockerfile)
time.tzset()

from day_range import day_range  # noqa: E402

KST = datetime.timezone(datetime.timedelta(hours=9))
D = datetime.date(2026, 12, 8)


def kst(day: int, hour: int) -> datetime.datetime:
    return datetime.datetime(2026, 12, day, hour, tzinfo=KST)


def test_날짜만이면_하루_전체_전과_같다():
    assert day_range(D, D) == (kst(8, 0), kst(9, 0))
    assert day_range(None, None) == (None, None)
    assert day_range(D, None) == (kst(8, 0), None)


def test_2시간_범위():
    assert day_range(D, D, 8, 10) == (kst(8, 8), kst(8, 10))
    assert day_range(D, D, 22, 24) == (kst(8, 22), kst(9, 0))     # 24 = 다음 날 0시
    assert day_range(D, D, 0, 2) == (kst(8, 0), kst(8, 2))


def test_시각만_있고_날짜가_없거나_거꾸로면_거절():
    with pytest.raises(ValueError):
        day_range(None, D, 8, 10)
    with pytest.raises(ValueError):
        day_range(D, None, None, 10)
    with pytest.raises(ValueError):
        day_range(D, D, 10, 8)
