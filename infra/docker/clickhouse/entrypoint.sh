#!/usr/bin/env sh

set -eu

# ClickHouse 镜像没有 _FILE 支持；在入口以 root 读取 secret 后再交给上游脚本降权启动。
CLICKHOUSE_USER="$(cat "$CLICKHOUSE_USER_FILE")"
CLICKHOUSE_PASSWORD="$(cat "$CLICKHOUSE_PASSWORD_FILE")"
export CLICKHOUSE_USER CLICKHOUSE_PASSWORD
unset CLICKHOUSE_USER_FILE CLICKHOUSE_PASSWORD_FILE

exec /entrypoint.sh "$@"
