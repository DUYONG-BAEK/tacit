# 판정 서버(detect) 이미지 — LD·PD·QI 추론 + /ws + DB 기록. 빌드 기준 폴더는 server/ (compose.yaml)
FROM pytorch/pytorch:2.10.0-cuda13.0-cudnn9-devel

# 로그·판정 프레임의 날짜와 시각을 한국 시간으로.
# tzdata가 없으면 TZ를 설정해도 에러 없이 UTC로 돈다 — 베이스 이미지마다 포함 여부가 달라 직접 설치한다.
# fonts-nanum: 결과 오버레이의 한글 결함 이름 (common/image.py FONT_PATH).
# libgl1, libglib2.0-0: ultralytics가 설치하는 opencv-python이 import 시 요구한다.
ENV TZ=Asia/Seoul
# apt 미러: 개발 서버(gpudev)의 DNS가 archive.ubuntu.com을 접속 안 되는 IP로 알려 준다
RUN sed -i 's|http://archive.ubuntu.com/ubuntu|http://mirror.kakao.com/ubuntu|g' /etc/apt/sources.list.d/ubuntu.sources
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    tzdata fonts-nanum libgl1 libglib2.0-0 \
    && rm -rf /var/lib/apt/lists/*

ENV PYTHONUNBUFFERED=1
# Ultralytics 설정 파일 위치. 이미지에 /root/.config가 없어 기동마다 "not writable" 경고를 내고 /tmp로 옮겨 갔다.
# 설정은 컨테이너마다 새로 만들어도 된다 — main.py가 기동 시 sync를 끈다 (DEPLOY.md §7)
ENV YOLO_CONFIG_DIR=/tmp
WORKDIR /app

COPY detect/requirements.txt .
RUN pip install --no-cache-dir --break-system-packages -r requirements.txt

COPY common/*.py detect/*.py ./

EXPOSE 8000
# 모델(.pt)은 이미지에 넣지 않는다 — compose.yaml이 ./models를 /app/models에 읽기 전용으로 붙인다 (common/model_files.py)
# --proxy-headers: 프록시가 넘긴 X-Forwarded-For로 접속자 IP를 기록한다 (외부에 열린 포트는 프록시뿐이다)
CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8000", "--proxy-headers", "--forwarded-allow-ips", "*"]
