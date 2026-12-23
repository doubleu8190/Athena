#!/usr/bin/env bash
set -Eeuo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT_DIR"

INFRA_COMPOSE=(docker compose -f "$ROOT_DIR/infra/compose.yml")
APP_COMPOSE=(docker compose -f "$ROOT_DIR/compose.yml")
INFRA_WAIT_SERVICES=(postgres redis qdrant minio sandbox-gateway ocr)

info() { printf '\033[1;34m[INFO]\033[0m %s\n' "$*"; }
fail() { printf '\033[1;31m[ERROR]\033[0m %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<'EOF'
用法: ./start.sh [--build]

选项:
  --build, -b  启动前重新构建镜像
  --help, -h   显示帮助

依次启动 PostgreSQL、Redis、MinIO、Qdrant、sandbox-gateway、OCR 和后端、前端。
EOF
}

images_missing() {
  local image
  while IFS= read -r image; do
    [[ -n "$image" ]] || continue
    if ! docker image inspect "$image" >/dev/null 2>&1; then
      return 0
    fi
  done < <("$@" config --images)
  return 1
}

build_infra_images() {
  info "构建基础设施镜像"
  "${INFRA_COMPOSE[@]}" --profile sandbox-image build \
    sandbox-runtime sandbox-gateway postgres qdrant minio minio-init
  "${INFRA_COMPOSE[@]}" build \
    --build-arg "PIP_INDEX_URL=${OCR_PIP_INDEX_URL:-https://pypi.org/simple}" \
    ocr
}

build_app_images() {
  info "构建后端、MCP 服务和前端镜像"
  "${APP_COMPOSE[@]}" build backend frontend mcp-recruitment mcp-payroll
}

wait_for_http() {
  local name="$1"
  local url="$2"
  local attempt

  for attempt in $(seq 1 60); do
    if curl -fsS --max-time 3 -o /dev/null "$url"; then
      return 0
    fi
    sleep 2
  done
  fail "$name 未在预期时间内就绪：$url"
}

REBUILD=false
while (( $# > 0 )); do
  case "$1" in
    --build|-b) REBUILD=true; shift ;;
    --help|-h) usage; exit 0 ;;
    *) usage >&2; fail "未知参数：$1" ;;
  esac
done

command -v docker >/dev/null 2>&1 || fail "未找到 docker 命令"
docker info >/dev/null 2>&1 || fail "Docker 守护进程未运行"
docker compose version >/dev/null 2>&1 || fail "未安装 Docker Compose 插件"
[[ -f "$ROOT_DIR/.env" ]] || fail "缺少根目录 .env 文件"

if [[ "$REBUILD" == true ]]; then
  build_infra_images
  build_app_images
else
  if images_missing "${INFRA_COMPOSE[@]}" --profile sandbox-image; then
    build_infra_images
  fi
  if images_missing "${APP_COMPOSE[@]}"; then
    build_app_images
  fi
fi

info "启动基础设施"
"${INFRA_COMPOSE[@]}" up -d --no-build
info "等待基础设施健康"
"${INFRA_COMPOSE[@]}" up -d --no-build --wait --wait-timeout 240 "${INFRA_WAIT_SERVICES[@]}"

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

info "Athena 已启动"
printf '  前端: http://127.0.0.1:%s\n' "$FRONTEND_PORT"
printf '  后端: http://127.0.0.1:%s\n' "$BACKEND_PORT"
printf '  健康检查: http://127.0.0.1:%s/health\n' "$BACKEND_PORT"
"${APP_COMPOSE[@]}" ps
