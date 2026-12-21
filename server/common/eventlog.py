"""이벤트 로그 — 한 줄(JSON)을 stdout과 logs/<날짜>.jsonl에 남긴다. detect와 dashboard가 같이 쓴다.
logs/는 컨테이너마다 다른 호스트 폴더를 붙인다 (compose.yaml: logs/detect, logs/dashboard).
날짜와 시각은 컨테이너 시간대(Dockerfile의 TZ=Asia/Seoul)를 따른다. 날짜가 바뀌면 새 파일에 쓰고, 지우지 않는다.
"""

import datetime
import json
import threading
from pathlib import Path

LOG_DIR = Path("logs")
_lock = threading.Lock()  # 엔드포인트는 스레드풀에서, /ws는 이벤트 루프와 스레드에서 쓴다


def now_iso() -> str:
    return datetime.datetime.now().astimezone().isoformat(timespec="milliseconds")


def log_event(event: str, **fields) -> None:
    """파일에 못 써도 서비스는 계속한다."""
    now = datetime.datetime.now().astimezone()
    line = json.dumps({"ts": now.isoformat(timespec="milliseconds"), "event": event, **fields}, ensure_ascii=False)
    print(line, flush=True)
    try:
        with _lock:
            LOG_DIR.mkdir(exist_ok=True)
            with (LOG_DIR / f"{now:%Y-%m-%d}.jsonl").open("a", encoding="utf-8") as f:
                f.write(line + "\n")
    except OSError as e:  # 디스크 부족 등
        print(f"[log] 파일 기록 실패: {e}", flush=True)
