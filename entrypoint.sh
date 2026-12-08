#!/usr/bin/env bash
# ==============================================================================
# Athena v2 后端通用容器入口调度脚本
# ==============================================================================
# 业务意图：
# 1. 默认或传入 "api" 时，启动单进程一体化 FastAPI 服务（内嵌 Run Worker 与 Knowledge Worker）。
# 2. 传入 "migrate" 时，执行 Alembic 数据库架构自动迁移至最新 head 版本。
# 3. 传入 "cli" 时，运行运维 CLI 工具（cli.ops_cli_runner）。
# 4. 传入其他任意命令时，透传执行（支持自定义命令、python 脚本或交互式 shell）。
# ==============================================================================

set -e

# 确保后端源码目录位于 Python 模块搜索路径中，兼容容器内与自定义覆盖场景
export PYTHONPATH="${PYTHONPATH:-/app/backend/src}"

case "$1" in
  api|"")
    # 默认启动单进程一体化 FastAPI 服务（athena_application:create_app 工厂）
    # 绑定 0.0.0.0:8000 供外部与 Nginx 反向代理访问；
    # 开启 --proxy-headers 并信任容器网段反向代理（--forwarded-allow-ips='*'），确保正确解析 X-Forwarded-* 标头
    shift $(($# > 0 ? 1 : 0))
    exec uvicorn athena_application:create_app --factory --app-dir backend/src --host 0.0.0.0 --port 8000 --proxy-headers --forwarded-allow-ips='*' "$@"
    ;;
  migrate)
    # 运行 Alembic 执行数据库在线迁移（依赖 PYTHONPATH=/app/backend/src 加载 config.database）
    shift
    exec alembic -c backend/alembic.ini upgrade head "$@"
    ;;
  cli)
    # 启动运维管理 CLI 工具
    shift
    exec python -m cli.ops_cli_runner "$@"
    ;;
  *)
    # 允许透传任意命令（例如自定义 uvicorn 参数、python 脚本或 bash 交互调试）
    exec "$@"
    ;;
esac
