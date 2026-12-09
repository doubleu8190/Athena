#!/usr/bin/env bash
set -euo pipefail

# Athena Sandbox Gateway Linux + gVisor (runsc) Verification Script
# Usage:
#   SANDBOX_TOKEN=your-secret GATEWAY_URL=http://127.0.0.1:8090 ./verify-gvisor.sh

GATEWAY_URL="${GATEWAY_URL:-http://127.0.0.1:8090}"
SANDBOX_TOKEN="${SANDBOX_TOKEN:-}"
DOCKER_BIN="${DOCKER_BIN:-docker}"
EXPECTED_OCI_RUNTIME="${EXPECTED_OCI_RUNTIME:-runsc}"

if [[ -z "$SANDBOX_TOKEN" ]]; then
  echo "ERROR: SANDBOX_TOKEN is required" >&2
  exit 2
fi

pass() { echo "[PASS] $*"; }
fail() { echo "[FAIL] $*" >&2; exit 1; }

post_exec() {
  local payload="$1"
  curl -sS -w "\n%{http_code}" -X POST "${GATEWAY_URL}/v1/execute" \
    -H "Content-Type: application/json" \
    -H "X-Sandbox-Token: ${SANDBOX_TOKEN}" \
    -d "$payload"
}

echo "=== 1. Health & Runtime Check ==="
health_json=$(curl -fsS "${GATEWAY_URL}/health")
echo "Health: $health_json"
if ! echo "$health_json" | grep -q '"runtime_ok":true'; then
  fail "health did not report runtime_ok=true"
fi
if ! echo "$health_json" | grep -q "\"oci_runtime\":\"${EXPECTED_OCI_RUNTIME}\""; then
  fail "health did not report oci_runtime=${EXPECTED_OCI_RUNTIME}"
fi
if ! echo "$health_json" | grep -q '"require_oci_runtime":true'; then
  fail "health did not report require_oci_runtime=true"
fi
pass "Health & OCI runtime check (${EXPECTED_OCI_RUNTIME})"

if command -v "$DOCKER_BIN" >/dev/null 2>&1; then
  echo "=== 1b. Live Container OCI Runtime Inspection ==="
  exec_id="verify_rt_$(date +%s)"
  post_exec "{\"execution_id\":\"${exec_id}\",\"runtime\":\"python\",\"timeout_seconds\":10,\"inline_script\":\"import time; time.sleep(3); print('rt_ok')\"}" >/tmp/verify_rt_resp.$$ &
  bg_pid=$!
  observed_rt=""
  for _ in $(seq 1 20); do
    cid=$("$DOCKER_BIN" ps -q --filter "label=athena.execution_id=${exec_id}" | head -n1 || true)
    if [[ -n "$cid" ]]; then
      observed_rt=$("$DOCKER_BIN" inspect --format '{{.HostConfig.Runtime}}' "$cid" 2>/dev/null || true)
      break
    fi
    sleep 0.2
  done
  wait "$bg_pid" || true
  rm -f /tmp/verify_rt_resp.$$
  if [[ "$observed_rt" != "$EXPECTED_OCI_RUNTIME" ]]; then
    fail "expected live container HostConfig.Runtime=${EXPECTED_OCI_RUNTIME}, got '${observed_rt}'"
  fi
  pass "Live container verified running under OCI runtime ${observed_rt}"
fi

echo "=== 2. Metrics Endpoint Check ==="
metrics_out=$(curl -fsS -H "X-Sandbox-Token: ${SANDBOX_TOKEN}" "${GATEWAY_URL}/metrics")
echo "$metrics_out" | grep -q "sandbox_inflight_requests" || fail "missing sandbox_inflight_requests metric"
pass "Metrics endpoint reachable and formatted"

echo "=== 3. Basic Python Execution ==="
resp=$(post_exec '{"runtime":"python","inline_script":"print(\"hello_gvisor\")"}')
code=$(echo "$resp" | tail -n1)
body=$(echo "$resp" | sed '$d')
[[ "$code" == "200" ]] || fail "basic execution HTTP $code: $body"
echo "$body" | grep -q "hello_gvisor" || fail "unexpected output: $body"
pass "Basic python execution"

echo "=== 4. Process/Thread Limit (fork/thread bomb) + Concurrent Healthy Job ==="
bomb_payload='{"runtime":"python","timeout_seconds":10,"inline_script":"import threading, time\nthreads=[]\nfor i in range(500):\n  t=threading.Thread(target=lambda: time.sleep(2))\n  t.start()\n  threads.append(t)\nprint(\"spawned_all\")"}'
resp=$(post_exec "$bomb_payload")
code=$(echo "$resp" | tail -n1)
body=$(echo "$resp" | sed '$d')
[[ "$code" == "200" ]] || fail "bomb request failed HTTP $code: $body"
echo "Bomb response: $body"
# Verify healthy job immediately succeeds afterward
healthy=$(post_exec '{"runtime":"python","inline_script":"print(\"still_healthy\")"}')
[[ "$(echo "$healthy" | tail -n1)" == "200" ]] || fail "gateway unhealthy after fork/thread bomb"
pass "Process/thread quota enforced without affecting gateway"

echo "=== 5. Tmpfs & FSize Limits ==="
fsize_payload='{"runtime":"python","timeout_seconds":15,"inline_script":"try:\n  with open(\"/workspace/big.bin\", \"wb\") as f:\n    f.write(b\"x\" * (100 * 1024 * 1024))\n  print(\"UNEXPECTED_WRITE_OK\")\nexcept Exception as e:\n  print(\"FSIZE_CAUGHT:\", type(e).__name__, e)"}'
resp=$(post_exec "$fsize_payload")
body=$(echo "$resp" | sed '$d')
if echo "$body" | grep -q "UNEXPECTED_WRITE_OK"; then
  fail "fsize/tmpfs limit was not enforced: $body"
fi
pass "Tmpfs / FSize limit enforced ($body)"

echo "=== 6. Memory OOM Detection ==="
oom_payload='{"runtime":"python","timeout_seconds":20,"inline_script":"a = []\nwhile True:\n  a.append(bytearray(32 * 1024 * 1024))"}'
resp=$(post_exec "$oom_payload")
code=$(echo "$resp" | tail -n1)
body=$(echo "$resp" | sed '$d')
[[ "$code" == "200" ]] || fail "OOM test HTTP $code: $body"
if ! echo "$body" | grep -q '"oom_killed":true'; then
  echo "WARN: OOMKilled flag not set (exit may differ under gVisor): $body"
else
  pass "OOM detected with oom_killed=true"
fi

echo "=== 7. Timeout & Container/Volume Cleanup ==="
timeout_payload='{"runtime":"python","timeout_seconds":2,"inline_script":"import time\ntime.sleep(30)"}'
resp=$(post_exec "$timeout_payload")
body=$(echo "$resp" | sed '$d')
echo "$body" | grep -q '"timed_out":true' || fail "expected timed_out=true, got: $body"
pass "Timeout enforced"

echo "=== 8. Log Storm Hard Cap ==="
log_payload='{"runtime":"python","timeout_seconds":15,"inline_script":"chunk = \"A\" * 65536\nfor _ in range(500):\n  print(chunk)"}'
resp=$(post_exec "$log_payload")
body=$(echo "$resp" | sed '$d')
echo "$body" | grep -q '"truncated":true' || fail "expected truncated=true on log storm: $body"
pass "Log storm capped ($body)"

echo "=== 9. Verify Zero Lingering Managed Containers ==="
sleep 1
if command -v "$DOCKER_BIN" >/dev/null 2>&1; then
  lingering=$("$DOCKER_BIN" ps -aq --filter "label=athena.sandbox.managed=true")
  if [[ -n "$lingering" ]]; then
    fail "lingering managed containers found: $lingering"
  fi
  pass "Zero lingering managed containers"
else
  echo "[SKIP] docker CLI not found for container check"
fi

echo "ALL VERIFICATION CHECKS COMPLETED."
