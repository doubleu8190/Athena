# ==============================================================================
# Athena 沙盒隔离执行运行时镜像 (athena-sandbox-runtime:latest)
# ------------------------------------------------------------------------------
# 预装 Python 3.12 数据分析与办公文档处理栈、Bash 常用工具与 Node.js。
# 在完全断网 (--network=none) 与只读根文件系统 (--read-only) 下以非 root 用户 1000:1000 运行。
# ==============================================================================

FROM python:3.12-slim-bookworm

RUN --mount=type=cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,target=/var/lib/apt,sharing=locked \
    set -eux; \
    rm -f /etc/apt/apt.conf.d/docker-clean; \
    apt-get update; \
    apt-get install -y --no-install-recommends \
        gawk \
        jq \
        bc \
        zip \
        unzip \
        ca-certificates \
        libgomp1 \
        fonts-wqy-zenhei \
        nodejs

ARG PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple
RUN --mount=type=cache,target=/root/.cache/pip \
    pip install -i "${PIP_INDEX_URL}" \
    numpy \
    pandas \
    scipy \
    matplotlib \
    seaborn \
    openpyxl \
    xlsxwriter \
    xlrd \
    python-docx \
    python-pptx \
    pypdf \
    pdfplumber \
    pillow \
    pyyaml \
    tabulate \
    jinja2 \
    beautifulsoup4 \
    lxml

RUN groupadd -g 1000 sandbox && \
    useradd -u 1000 -g 1000 -M -d /tmp -s /bin/bash sandbox && \
    mkdir -p /workspace /workspace/inputs /workspace/outputs /sandbox-in && \
    chown -R 1000:1000 /workspace && \
    chmod 0755 /workspace /workspace/inputs /workspace/outputs && \
    chown 0:0 /sandbox-in && \
    chmod 0555 /sandbox-in

COPY entrypoint.sh /usr/local/bin/athena-sandbox-entrypoint.sh
COPY collect_outputs.py /usr/local/bin/collect_outputs.py
RUN chown root:root /usr/local/bin/athena-sandbox-entrypoint.sh /usr/local/bin/collect_outputs.py && \
    chmod 0755 /usr/local/bin/athena-sandbox-entrypoint.sh /usr/local/bin/collect_outputs.py

ENV MPLBACKEND=Agg \
    MPLCONFIGDIR=/tmp/matplotlib \
    PYTHONIOENCODING=utf-8 \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    HOME=/tmp \
    TMPDIR=/tmp

USER 1000:1000
WORKDIR /workspace

ENTRYPOINT ["/usr/local/bin/athena-sandbox-entrypoint.sh"]
