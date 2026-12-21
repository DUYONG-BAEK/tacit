# 조회 서버(dashboard) 이미지 — DB·저장 파일 조회. GPU·torch 불필요. 빌드 기준 폴더는 server/ (compose.yaml)
FROM python:3.12-slim

# 날짜와 시각을 한국 시간으로 (통계 추이의 날짜 경계, 로그). tzdata가 없으면 TZ를 설정해도 UTC로 돈다.
# fonts-nanum: 프레임 사진 오버레이의 한글 결함 이름 (common/image.py FONT_PATH).
ENV TZ=Asia/Seoul
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    tzdata fonts-nanum \
    && rm -rf /var/lib/apt/lists/*

ENV PYTHONUNBUFFERED=1
WORKDIR /app

COPY dashboard/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY common/*.py dashboard/*.py ./

EXPOSE 8000
# --proxy-headers: 프록시가 넘긴 X-Forwarded-For로 접속자 IP를 기록한다
CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8000", "--proxy-headers", "--forwarded-allow-ips", "*"]
