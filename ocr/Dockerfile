FROM python:3.12-slim

WORKDIR /app

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONPATH=/app/src

ARG PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple
ENV PIP_INDEX_URL=${PIP_INDEX_URL}

ARG PRELOAD_MODELS=false
ARG DEVICE=cpu

# 安装 PaddleOCR / OpenCV / curl 所需的系统运行时依赖
RUN set -eux; \
    apt-get update; \
    apt-get install -y --no-install-recommends \
        curl \
        ca-certificates \
        libgomp1 \
        libgl1 \
        libglib2.0-0; \
    rm -rf /var/lib/apt/lists/*

COPY pyproject.toml README.md ./
COPY models/ ./models/
COPY scripts/ ./scripts/
COPY src/ ./src/

RUN --mount=type=cache,target=/root/.cache/pip \
    pip install --upgrade pip setuptools wheel && \
    pip install .

ENV OCR_DEVICE=${DEVICE} \
    OCR_MODEL_CACHE_DIR=/app/models/cache

# 生产离线镜像可通过 PRELOAD_MODELS=true 固化模型并校验 manifest SHA-256
RUN if [ "$PRELOAD_MODELS" = "true" ]; then \
        python3 /app/scripts/preload_models.py; \
    fi

EXPOSE 8095

HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=5 \
    CMD curl -fsS http://127.0.0.1:8095/healthz || exit 1

CMD ["uvicorn", "athena_ocr.main:app", "--host", "0.0.0.0", "--port", "8095"]
