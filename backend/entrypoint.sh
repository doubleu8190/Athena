#!/usr/bin/env bash
# ==============================================================================
# Athena (Java) 后端通用容器入口调度脚本
# ==============================================================================
# 业务意图：
# 1. 默认或传入 "api" 时，启动 Spring Boot 一体化进程（Web API + Flyway + RunWorker + KnowledgeWorker）。
# 2. 传入 "cli <subcommand> [args...]" 时，以无 Web 服务器、无后台 Worker 的离线运维 CLI 模式运行。
# 3. 传入其他任意命令时，透传执行（支持 bash 调试或 python 脚本排查）。
# ==============================================================================

set -e

case "${1:-}" in
  api|"")
    # 默认启动一体化 Spring Boot 服务（监听 8000 端口）
    if [ $# -gt 0 ]; then
      shift
    fi
    exec java --enable-preview ${JAVA_OPTS:-} -jar /app/app.jar "$@"
    ;;
  cli)
    # 离线运维 CLI 模式：自动转换为 --athena.cli=<subcommand> 并透传其余参数
    shift
    if [ $# -eq 0 ]; then
      echo "用法: entrypoint.sh cli <subcommand> [options...]" >&2
      echo "支持子命令: bootstrap-super-admin | promote-admin | file-maintenance | knowledge-reindex" >&2
      exit 2
    fi
    subcommand="$1"
    shift
    exec java --enable-preview ${JAVA_OPTS:-} -jar /app/app.jar "--athena.cli=${subcommand}" "$@"
    ;;
  *)
    # 允许透传任意命令（例如 bash 交互调试）
    exec "$@"
    ;;
esac
