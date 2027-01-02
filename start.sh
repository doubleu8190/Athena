#!/usr/bin/env bash
set -Eeuo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT_DIR"

export DOCKER_BUILDKIT=1
export COMPOSE_DOCKER_CLI_BUILD=1

INFRA_COMPOSE=(docker compose -f "$ROOT_DIR/infra/compose.yml")
if [[ -f "$ROOT_DIR/infra/.env" ]]; then
  INFRA_COMPOSE+=(--env-file "$ROOT_DIR/infra/.env")
fi
APP_COMPOSE=(docker compose -f "$ROOT_DIR/compose.yml" --env-file "$ROOT_DIR/.env")
EVAL_COMPOSE=(docker compose -f "$ROOT_DIR/eval/compose.yml" --env-file "$ROOT_DIR/eval/.env")
INFRA_WAIT_SERVICES=(postgres redis qdrant minio clickhouse sandbox-gateway)

info() { printf '\033[1;34m[INFO]\033[0m %s\n' "$*"; }
fail() { printf '\033[1;31m[ERROR]\033[0m %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<'EOF'
用法: ./start.sh [--build] [--skip-eval]

选项:
  --build, -b  启动前重新构建镜像
  --skip-eval  跳过启动 eval（Langfuse）服务
  --help, -h   显示帮助

依次启动 PostgreSQL、Redis、MinIO、Qdrant、ClickHouse、sandbox-gateway、OCR、后端、前端及 eval（Langfuse）。
EOF
}

missing_services() {
  local -a compose_cmd=()
  local -a services=()
  local reading_services=false
  local arg image svc

  for arg in "$@"; do
    if [[ "$arg" == "--" ]]; then
      reading_services=true
      continue
    fi
    if [[ "$reading_services" == true ]]; then
      services+=("$arg")
    else
      compose_cmd+=("$arg")
    fi
  done

  for svc in ${services[@]+"${services[@]}"}; do
    image="$("${compose_cmd[@]}" config --images "$svc" | tail -n 1)"
    [[ -n "$image" ]] || continue
    if ! docker image inspect "$image" >/dev/null 2>&1; then
      printf '%s\n' "$svc"
    fi
  done
}

build_infra_images() {
  local -a services=("$@")
  if (( ${#services[@]} == 0 )); then
    services=(sandbox-runtime sandbox-gateway postgres qdrant minio minio-init clickhouse ocr)
  fi
  info "构建基础设施镜像: ${services[*]}"
  "${INFRA_COMPOSE[@]}" --profile sandbox-image build "${services[@]}"
}

build_app_images() {
  local -a services=("$@")
  if (( ${#services[@]} == 0 )); then
    services=(backend frontend mcp-recruitment)
  fi
  info "构建应用镜像: ${services[*]}"
  "${APP_COMPOSE[@]}" build "${services[@]}"
}

wait_for_http() {
  local name="$1"
  local url="$2"
  local attempt

  for attempt in $(seq 1 120); do
    if curl -fsS --max-time 3 -o /dev/null "$url"; then
      return 0
    fi
    sleep 1
  done
  fail "$name 未在预期时间内就绪：$url"
}

ensure_eval_databases() {
  info "确保 PostgreSQL 与 ClickHouse 的 eval 数据库已就绪"
  "${INFRA_COMPOSE[@]}" exec -T postgres sh -eu -c '
    db="${POSTGRES_EVAL_DB:-langfuse}"
    case "$db" in
      ""|*[!a-zA-Z0-9_]*)
        echo "POSTGRES_EVAL_DB 仅允许字母、数字与下划线：$db" >&2
        exit 1
        ;;
    esac
    user="$(cat /run/secrets/postgres_user)"
    password="$(cat /run/secrets/postgres_password)"
    exists="$(PGPASSWORD="$password" psql -X -h 127.0.0.1 -U "$user" -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname = '\''${db}'\''")"
    if [ "$exists" != "1" ]; then
      PGPASSWORD="$password" createdb -h 127.0.0.1 -U "$user" --owner="$user" "$db"
    fi
  '

  "${INFRA_COMPOSE[@]}" exec -T clickhouse sh -eu -c '
    db="${CLICKHOUSE_DB:-langfuse}"
    case "$db" in
      ""|*[!a-zA-Z0-9_]*)
        echo "CLICKHOUSE_DB 仅允许字母、数字与下划线：$db" >&2
        exit 1
        ;;
    esac
    user="$(cat /run/secrets/clickhouse_user)"
    password="$(cat /run/secrets/clickhouse_password)"
    clickhouse-client --host 127.0.0.1 --user "$user" --password "$password" \
      --query "CREATE DATABASE IF NOT EXISTS \`${db}\`"
  '
}

REBUILD=false
SKIP_EVAL=false
while (( $# > 0 )); do
  case "$1" in
    --build|-b) REBUILD=true; shift ;;
    --skip-eval) SKIP_EVAL=true; shift ;;
    --help|-h) usage; exit 0 ;;
    *) usage >&2; fail "未知参数：$1" ;;
  esac
done

command -v docker >/dev/null 2>&1 || fail "未找到 docker 命令"
docker info >/dev/null 2>&1 || fail "Docker 守护进程未运行"
docker compose version >/dev/null 2>&1 || fail "未安装 Docker Compose 插件"
[[ -f "$ROOT_DIR/.env" ]] || fail "缺少根目录 .env 文件"
if [[ "$SKIP_EVAL" == false && ! -f "$ROOT_DIR/eval/.env" ]]; then
  fail "缺少 eval/.env 文件，请参考 eval/.env.example 创建"
fi

info "校验并初始化共享基础设施 secrets"
python3 "$ROOT_DIR/infra/scripts/bootstrap-secrets.py"

if [[ "$REBUILD" == true ]]; then
  build_infra_images
  build_app_images
else
  missing_infra=()
  while IFS= read -r svc; do
    [[ -n "$svc" ]] && missing_infra+=("$svc")
  done < <(missing_services "${INFRA_COMPOSE[@]}" --profile sandbox-image -- \
    sandbox-runtime sandbox-gateway postgres qdrant minio minio-init clickhouse ocr)
  if (( ${#missing_infra[@]} > 0 )); then
    build_infra_images "${missing_infra[@]}"
  fi

  missing_app=()
  while IFS= read -r svc; do
    [[ -n "$svc" ]] && missing_app+=("$svc")
  done < <(missing_services "${APP_COMPOSE[@]}" -- backend frontend mcp-recruitment)
  if (( ${#missing_app[@]} > 0 )); then
    build_app_images "${missing_app[@]}"
  fi
fi

info "启动基础设施"
"${INFRA_COMPOSE[@]}" up -d --no-build
info "等待基础设施健康"
"${INFRA_COMPOSE[@]}" up -d --no-build --wait --wait-timeout 240 "${INFRA_WAIT_SERVICES[@]}"
if ! "${INFRA_COMPOSE[@]}" wait minio-init >/dev/null 2>&1; then
  fail "minio-init 初始化失败，请检查容器日志"
fi
ensure_eval_databases

ensure_mcp_certs() {
  local cert_dir="$ROOT_DIR/var/mcp-certs"
  if [[ -f "$cert_dir/ca.crt" && -f "$cert_dir/server.crt" && -f "$cert_dir/server.key" ]]; then
    return 0
  fi
  command -v openssl >/dev/null 2>&1 || fail "缺少 openssl，无法生成 MCP HTTPS 内部证书"
  info "生成内网 MCP HTTPS CA 与服务端证书"
  mkdir -p "$cert_dir"
  openssl genrsa -out "$cert_dir/ca.key" 2048 >/dev/null 2>&1
  openssl req -x509 -new -nodes -key "$cert_dir/ca.key" -sha256 -days 3650 \
    -subj "/CN=Athena-Internal-MCP-CA" -out "$cert_dir/ca.crt" >/dev/null 2>&1
  openssl genrsa -out "$cert_dir/server.key" 2048 >/dev/null 2>&1
  openssl req -new -key "$cert_dir/server.key" \
    -subj "/CN=mcp-recruitment" -out "$cert_dir/server.csr" >/dev/null 2>&1
  cat > "$cert_dir/server.ext" <<'EXT'
basicConstraints=CA:FALSE
keyUsage=digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:mcp-recruitment,DNS:mcp-payroll,DNS:localhost,IP:127.0.0.1
EXT
  openssl x509 -req -in "$cert_dir/server.csr" -CA "$cert_dir/ca.crt" -CAkey "$cert_dir/ca.key" \
    -CAcreateserial -out "$cert_dir/server.crt" -days 825 -sha256 \
    -extfile "$cert_dir/server.ext" >/dev/null 2>&1
  rm -f "$cert_dir/server.csr" "$cert_dir/server.ext"
}

info "启动后端、MCP 服务和前端"
ensure_mcp_certs
"${APP_COMPOSE[@]}" up -d --no-build

BACKEND_PORT="$("${APP_COMPOSE[@]}" port backend 8000 | tail -n 1)"
BACKEND_PORT="${BACKEND_PORT##*:}"
FRONTEND_PORT="$("${APP_COMPOSE[@]}" port frontend 80 | tail -n 1)"
FRONTEND_PORT="${FRONTEND_PORT##*:}"

if command -v curl >/dev/null 2>&1; then
  wait_for_http "后端" "http://127.0.0.1:${BACKEND_PORT}/health"
  wait_for_http "前端" "http://127.0.0.1:${FRONTEND_PORT}/"
fi

if grep -Eq "^ATHENA_AUTH_MOCK_ENABLED=['\"]?true['\"]?[[:space:]]*$" "$ROOT_DIR/.env"; then
  info "初始化招聘系统状态并注册招聘与薪酬 MCP（Streamable HTTP + HMAC）"
  "${APP_COMPOSE[@]}" exec -T mcp-recruitment python3 \
    -m mcp_servers.enterprise_recruitment.mcp_server \
    --state-file /data/role_accounts.db \
    --provision-role-accounts >/dev/null
  python3 "$ROOT_DIR/mcp_servers/enterprise_recruitment/athena_integration.py" \
    --athena-url "http://127.0.0.1:${BACKEND_PORT}" \
    --transport streamable-http \
    --mcp-base-url "https://mcp-recruitment:8443/mcp" \
    > "$ROOT_DIR/var/recruitment-mcp-registration.json"
  python3 "$ROOT_DIR/mcp_servers/enterprise_payroll/athena_integration.py" \
    --athena-url "http://127.0.0.1:${BACKEND_PORT}" \
    --transport streamable-http \
    --mcp-base-url "https://mcp-payroll:8443/mcp" \
    > "$ROOT_DIR/var/payroll-mcp-registration.json"
fi

if [[ "$SKIP_EVAL" == false ]]; then
  info "启动 eval（Langfuse）服务"
  "${EVAL_COMPOSE[@]}" up -d

  LANGFUSE_PORT="$("${EVAL_COMPOSE[@]}" port langfuse-web 3000 | tail -n 1)"
  LANGFUSE_PORT="${LANGFUSE_PORT##*:}"
  if command -v curl >/dev/null 2>&1; then
    wait_for_http "Langfuse" "http://127.0.0.1:${LANGFUSE_PORT}/api/public/health"
  fi
fi

info "Athena 已启动"
printf '  前端: http://127.0.0.1:%s\n' "$FRONTEND_PORT"
printf '  后端: http://127.0.0.1:%s\n' "$BACKEND_PORT"
printf '  健康检查: http://127.0.0.1:%s/health\n' "$BACKEND_PORT"
if [[ "$SKIP_EVAL" == false ]]; then
  printf '  Langfuse: http://127.0.0.1:%s\n' "$LANGFUSE_PORT"
fi
"${APP_COMPOSE[@]}" ps
if [[ "$SKIP_EVAL" == false ]]; then
  "${EVAL_COMPOSE[@]}" ps
fi
