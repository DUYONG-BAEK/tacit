"""지금 쓰는 LD·PD·QI 모델 파일 — detect는 .pt를 읽어 추론하고, dashboard는 옆의 .json에서 클래스 이름(classNames)을 읽는다.
모델을 바꿀 때는 이 파일만 고친다 (DEPLOY.md §6.1).
"""

from pathlib import Path

MODEL_DIR = Path("models")  # 호스트 폴더를 읽기 전용으로 붙인다 (compose.yaml ./models:/app/models:ro)
LD_MODEL = MODEL_DIR / "yolo_labelling_decision_model_20261210140747.pt"
PD_MODEL = MODEL_DIR / "yolo_product_detection_model_20261210185259.pt"
QI_MODEL = MODEL_DIR / "yolo_quality_inspection_model_20261204190027.pt"
