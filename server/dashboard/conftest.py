"""pytest가 common/ 모듈(db·image·eventlog·model_files)을 찾게 한다. 이미지 안에서는 common/*.py가 같은 폴더에 복사돼 있다."""

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "common"))
