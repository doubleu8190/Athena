#!/usr/bin/env bash
set -Eeuo pipefail

test_database="${POSTGRES_TEST_DB:-athena_test}"
eval_database="${POSTGRES_EVAL_DB:-langfuse}"

create_if_missing() {
  local database="$1"
  if [[ ! "$database" =~ ^[a-zA-Z0-9_]+$ ]]; then
    echo "Invalid database name: $database" >&2
    exit 1
  fi
  if psql --username="$POSTGRES_USER" --dbname="postgres" -tAc \
    "SELECT 1 FROM pg_database WHERE datname = '${database}'" | grep -q 1; then
    return 0
  fi
  createdb --username="$POSTGRES_USER" --owner="$POSTGRES_USER" "$database"
}

# 初始化事务按独立数据库创建，开发、测试与 eval 库互不共享 schema 或数据。
create_if_missing "$test_database"
create_if_missing "$eval_database"
