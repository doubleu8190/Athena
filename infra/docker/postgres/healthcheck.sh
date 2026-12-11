#!/usr/bin/env sh

set -eu

# TCP 检查避开初始化阶段仅开放 Unix socket 的临时 PostgreSQL。
postgres_user="$(cat /run/secrets/postgres_user)"
postgres_password="$(cat /run/secrets/postgres_password)"
pg_isready -h 127.0.0.1 -U "$postgres_user" -d "$POSTGRES_DB"

check_database() {
  database="$1"
  PGPASSWORD="$postgres_password" psql -X -h 127.0.0.1 \
    -U "$postgres_user" -d "$database" -v ON_ERROR_STOP=1 -Atqc "SELECT 1" >/dev/null || return 1
}

# 两个应用数据库都必须可连接，才能报告服务健康。
check_database "$POSTGRES_DB"
check_database "$POSTGRES_TEST_DB"
