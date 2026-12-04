#!/usr/bin/env bash
# ==============================================================================
# Athena_Golang 后端通用容器入口调度脚本
# ==============================================================================
set -e

case "$1" in
  api|"")
    shift $(($# > 0 ? 1 : 0))
    exec /app/athena api "$@"
    ;;
  worker)
    shift
    exec /app/athena worker "$@"
    ;;
  knowledge-worker)
    shift
    exec /app/athena knowledge-worker "$@"
    ;;
  migrate)
    shift
    exec /app/athena migrate "$@"
    ;;
  *)
    exec "$@"
    ;;
esac
