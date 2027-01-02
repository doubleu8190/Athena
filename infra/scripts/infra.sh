#!/usr/bin/env bash
# ==============================================================================
# Athena 共享基础设施运维脚本 (PostgreSQL, Redis, MinIO, Sandbox, OCR)
# ==============================================================================
set -Eeuo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

COMPOSE_FILE="$ROOT_DIR/compose.yml"
ENV_FILE="$ROOT_DIR/.env"

info() { printf '\033[1;34m[INFO]\033[0m %s\n' "$1"; }
success() { printf '\033[1;32m[SUCCESS]\033[0m %s\n' "$1"; }
fail() { printf '\033[1;31m[ERROR]\033[0m %s\n' "$1" >&2; exit 1; }

usage() {
  cat <<'EOF'
用法:
  scripts/infra.sh [命令] [选项]

命令:
  up      初始化凭据（如缺失）、构建沙盒镜像并启动共享基础设施容器 (默认)
  down    停止共享基础设施容器
  status  查看共享基础设施容器运行状态
  logs    查看容器日志 (支持透传参数，如 -f postgres)
EOF
}

resolve_data_dir() {
  local raw="${ATHENA_DATA_DIR:-../../docker_volume/athena}"
  if [[ "$raw" == /* ]]; then
    printf '%s' "$raw"
  else
    printf '%s' "$ROOT_DIR/$raw"
  fi
}

load_env() {
  if [[ -f "$ENV_FILE" ]]; then
    set -a
    # shellcheck disable=SC1090
    source "$ENV_FILE"
    set +a
  fi
  export ATHENA_DATA_DIR="${ATHENA_DATA_DIR:-../../docker_volume/athena}"
}

compose_cmd() {
  docker compose --project-directory "$ROOT_DIR" -f "$COMPOSE_FILE" "$@"
}

ensure_eval_databases() {
  local pg_eval_db="${POSTGRES_EVAL_DB:-langfuse}"
  local ch_eval_db="${CLICKHOUSE_EVAL_DB:-langfuse}"
  if [[ ! "$pg_eval_db" =~ ^[a-zA-Z0-9_]+$ ]]; then
    fail "POSTGRES_EVAL_DB 仅允许字母、数字与下划线：$pg_eval_db"
  fi
  if [[ ! "$ch_eval_db" =~ ^[a-zA-Z0-9_]+$ ]]; then
    fail "CLICKHOUSE_EVAL_DB 仅允许字母、数字与下划线：$ch_eval_db"
  fi

  info "确保 PostgreSQL 与 ClickHouse 的 eval 数据库已就绪..."
  compose_cmd exec -T postgres sh -eu -c '
    db="$1"
    user="$(cat /run/secrets/postgres_user)"
    password="$(cat /run/secrets/postgres_password)"
    exists="$(PGPASSWORD="$password" psql -X -h 127.0.0.1 -U "$user" -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname = '\''${db}'\''")"
    if [ "$exists" != "1" ]; then
      PGPASSWORD="$password" createdb -h 127.0.0.1 -U "$user" --owner="$user" "$db"
    fi
  ' -- "$pg_eval_db"

  compose_cmd exec -T clickhouse sh -eu -c '
    db="$1"
    user="$(cat /run/secrets/clickhouse_user)"
    password="$(cat /run/secrets/clickhouse_password)"
    clickhouse-client --host 127.0.0.1 --user "$user" --password "$password" \
      --query "CREATE DATABASE IF NOT EXISTS \`${db}\`"
  ' -- "$ch_eval_db"
}

cmd_up() {
  command -v docker >/dev/null 2>&1 || fail "未检测到 docker 命令。"
  docker info >/dev/null 2>&1 || fail "Docker 守护进程未运行。"
  load_env
  info "校验并初始化共享凭据目录..."
  python3 "$ROOT_DIR/scripts/bootstrap-secrets.py"
  info "构建沙盒运行时基础镜像 (athena-sandbox-runtime:latest)..."
  compose_cmd --profile sandbox-image build sandbox-runtime
  info "启动 Athena 共享基础设施 (PostgreSQL, Redis, MinIO, ClickHouse, Sandbox Gateway, OCR)..."
  compose_cmd up -d --build
  compose_cmd up -d --no-build --wait --wait-timeout 240 postgres clickhouse
  compose_cmd wait minio-init >/dev/null 2>&1 || true
  ensure_eval_databases
  success "Athena 共享基础设施已启动。"
  compose_cmd ps
}

cmd_down() {
  load_env
  info "停止 Athena 共享基础设施容器..."
  compose_cmd down "$@"
  success "已停止共享基础设施容器。"
}

cmd_status() {
  load_env
  compose_cmd ps "$@"
}

cmd_logs() {
  load_env
  compose_cmd logs -f "$@"
}

COMMAND="${1:-up}"
if [[ $# -gt 0 ]]; then
  shift
fi

case "$COMMAND" in
  up) cmd_up "$@" ;;
  down) cmd_down "$@" ;;
  status) cmd_status "$@" ;;
  logs) cmd_logs "$@" ;;
  -h|--help) usage ;;
  *) usage >&2; fail "未知命令: $COMMAND" ;;
esac
