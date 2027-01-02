FROM python:3.12-slim

WORKDIR /app

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONPATH=/app/src

ARG PRELOAD_MODELS=false
ARG DEVICE=cpu

# 安装 PaddleOCR / OpenCV / curl 所需的系统运行时依赖
RUN --mount=type=cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,target=/var/lib/apt,sharing=locked \
    set -eux; \
    rm -f /etc/apt/apt.conf.d/docker-clean; \
    apt-get update; \
    apt-get install -y --no-install-recommends \
        curl \
        ca-certificates \
        libgomp1 \
        libgl1 \
        libglib2.0-0

ARG PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple
ENV PIP_INDEX_URL=${PIP_INDEX_URL}

COPY pyproject.toml README.md ./
RUN --mount=type=cache,target=/root/.cache/pip \
    python3 -c 'import pathlib, tomllib; deps = tomllib.loads(pathlib.Path("pyproject.toml").read_text(encoding="utf-8"))["project"]["dependencies"]; pathlib.Path("/tmp/requirements.txt").write_text("\n".join(deps) + "\n", encoding="utf-8")' && \
    pip install hatchling && \
    pip install -r /tmp/requirements.txt && \
    rm -f /tmp/requirements.txt

COPY models/ ./models/
COPY scripts/ ./scripts/
COPY src/ ./src/

RUN pip install --no-deps --no-build-isolation .

ENV OCR_DEVICE=${DEVICE} \
    OCR_MODEL_CACHE_DIR=/app/models/cache

# 生产离线镜像可通过 PRELOAD_MODELS=true 固化模型并校验 manifest SHA-256
RUN if [ "$PRELOAD_MODELS" = "true" ]; then \
        python3 /app/scripts/preload_models.py; \
    fi

EXPOSE 8095

HEALTHCHECK --interval=5s --timeout=5s --start-period=15s --retries=12 \
    CMD curl -fsS http://127.0.0.1:8095/healthz || exit 1

CMD ["uvicorn", "athena_ocr.main:app", "--host", "0.0.0.0", "--port", "8095"]
