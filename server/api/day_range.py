"""이력 조회 범위 — 시작 날짜(from·to, 둘 다 포함)와 그 안의 시각(from_hour·to_hour, 2026-12-08)을 [start, end) 시각으로.
안드로이드 앱 M-05가 날짜 하나 + 2시간 단위 범위를 고를 때 쓴다. 날짜만 주면 전과 같다(하루 전체).
api.py는 모델을 불러오므로, 장비 없이 시험하려고 따로 둔다."""

import datetime


def local_time(day: datetime.date, hour: int = 0) -> datetime.datetime:
    """그 날짜의 hour시 (서버 시간대 — Dockerfile의 TZ=Asia/Seoul). hour 24 = 다음 날 0시."""
    return (datetime.datetime.combine(day, datetime.time.min) + datetime.timedelta(hours=hour)).astimezone()


def day_range(from_: datetime.date | None, to: datetime.date | None,
              from_hour: int | None = None, to_hour: int | None = None
              ) -> tuple[datetime.datetime | None, datetime.datetime | None]:
    """(start, end) — 없는 쪽은 None(제한 없음). from_hour는 from 날짜의 시각(0~23), to_hour는 to 날짜의 시각(1~24, 그 시각 전까지).
    시각만 있고 날짜가 없거나, 시작이 끝보다 늦으면 ValueError."""
    if from_hour is not None and from_ is None:
        raise ValueError("from_hour는 from과 함께 준다.")
    if to_hour is not None and to is None:
        raise ValueError("to_hour는 to와 함께 준다.")
    start = local_time(from_, from_hour or 0) if from_ else None
    end = local_time(to, 24 if to_hour is None else to_hour) if to else None
    if start and end and start >= end:
        raise ValueError("시작이 끝보다 같거나 늦다.")
    return start, end
