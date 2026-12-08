# ==============================================================================
# Athena v2 后端统一构建镜像 Dockerfile (athena-backend:latest)
# ==============================================================================
# 架构考量：
#   使用单镜像分层缓存（先基于 pyproject.toml 安装第三方依赖，再拷贝业务源码并执行
#   --no-deps 元数据注册），日常修改业务源码可命中依赖缓存实现快速增量构建，
#   同时彻底消除双 Dockerfile 与手动预构建基础镜像的维护负担。
# ==============================================================================

FROM python:3.12-slim

# 容器内应用基础工作目录
WORKDIR /app

# 设置 Python 运行时核心环境变量：
# 1. PYTHONUNBUFFERED=1：保证日志实时输出到标准输出，便于容器日志收集与分析
# 2. PYTHONDONTWRITEBYTECODE=1：避免写入 .pyc 文件以减小容器层体积与开销
# 3. PYTHONPATH=/app/backend/src：将应用源码目录加入模块导入路径，确保各领域层模块被正确加载
ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONPATH=/app/backend/src

# 镜像加速参数：默认配置清华大学 PyPI 镜像源以大幅加速国内依赖拉取
ARG PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple
ENV PIP_INDEX_URL=${PIP_INDEX_URL}

# 步骤 1：安装编译与运行基础系统工具
# curl 用于容器探活；ca-certificates 用于 TLS 证书校验；build-essential 提供编译工具
RUN set -eux; \
    apt-get update; \
    apt-get install -y --no-install-recommends \
        curl \
        ca-certificates \
        build-essential; \
    rm -rf /var/lib/apt/lists/*

# 步骤 2：仅拷贝 pyproject.toml 并使用 Python 3.12 内置 tomllib 解析生成 requirements.txt
COPY pyproject.toml ./
RUN python3 -c 'import tomllib; cfg = tomllib.load(open("pyproject.toml", "rb")); deps = list(cfg.get("project", {}).get("dependencies", [])); open("/tmp/requirements.txt", "w").write("\n".join(deps) + "\n")'

# 步骤 3：结合 BuildKit 缓存加速预装全量第三方依赖包，随后清理编译工具保持镜像精简
RUN --mount=type=cache,target=/root/.cache/pip \
    pip install --upgrade pip setuptools wheel && \
    pip install -r /tmp/requirements.txt && \
    rm -f /tmp/requirements.txt && \
    apt-mark manual curl ca-certificates && \
    apt-get purge -y --auto-remove build-essential && \
    rm -rf /var/lib/apt/lists/*

# 步骤 4：拷贝业务源码与项目说明文件（测试/演示用 mcp_servers/ 不打入生产镜像）
COPY README.md ./
COPY backend/ ./backend/

# 在工作目录下放置 alembic.ini 并修正相对路径
# 适配后无论执行 `alembic upgrade head` 还是 `alembic -c backend/alembic.ini upgrade head` 均能正确寻址
COPY backend/alembic.ini ./alembic.ini
RUN sed -i 's|%(here)s/|%(here)s/backend/|g' ./alembic.ini

# 步骤 5：仅安装项目本身包元数据（依赖已在前述层就绪，--no-deps 耗时仅约 0.1 秒）
RUN pip install --no-deps .

# 步骤 6：拷贝通用容器入口调度脚本并赋予可执行权限
COPY entrypoint.sh /app/entrypoint.sh
RUN chmod +x /app/entrypoint.sh

# 步骤 7：加固容器运行时，创建非 root 系统用户并预建可写工作目录
RUN groupadd -r athena && \
    useradd -r -g athena -d /app -s /sbin/nologin athena && \
    mkdir -p /app/var /app/var/skill-executions && \
    chown -R athena:athena /app

# 切换为非 root 用户运行服务
USER athena

# 暴露 FastAPI HTTP 监听端口
EXPOSE 8000

# 容器启动入口与默认命令（默认启动 API 服务）
ENTRYPOINT ["/app/entrypoint.sh"]
CMD ["api"]
