"""enterprise_payroll 真实 Streamable HTTP 协议、多 Profile、强绑定与 CLI 集成测试。"""

from __future__ import annotations

import json
import logging
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

from mcp_servers.auth_core import (
    HEADER_OPERATOR_ID,
    HEADER_SIGNATURE,
    HEADER_TIMESTAMP,
    compute_operator_signature,
)
from mcp_servers.enterprise_payroll.db import PayrollDB
from mcp_servers.enterprise_payroll.mcp_server import VALID_PROFILES, build_server
from mcp_servers.enterprise_payroll.vocab import COMP_TOOL_NAMES, TOOL_NAMES
from mcp_servers.streamable_http import StreamableHttpMCPServer

REPO_ROOT = Path(__file__).resolve().parents[3]
SERVER_MODULE = "mcp_servers.enterprise_payroll.mcp_server"
_DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))
_TEST_SIGNING_SECRET = "test-payroll-hmac-secret"


def _find_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _http_request(
    url: str,
    *,
    method: str = "POST",
    body: bytes | None = None,
    headers: dict[str, str] | None = None,
    timeout: float = 10.0,
) -> tuple[int, dict[str, str], bytes]:
    req = urllib.request.Request(url, data=body, headers=headers or {}, method=method)
    try:
        with _DIRECT_OPENER.open(req, timeout=timeout) as resp:
            resp_headers = {k.lower(): v for k, v in resp.headers.items()}
            return int(resp.status), resp_headers, resp.read()
    except urllib.error.HTTPError as err:
        err_headers = {k.lower(): v for k, v in err.headers.items()}
        return int(err.code), err_headers, err.read()


def _rpc_post(
    url: str,
    payload: Any,
    *,
    session_id: str | None = None,
    operator_id: str | None = None,
    signing_secret: str | None = _TEST_SIGNING_SECRET,
    timestamp: int | None = None,
) -> tuple[int, dict[str, str], bytes]:
    from urllib.parse import urlsplit

    headers = {
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
    }
    if session_id:
        headers["Mcp-Session-Id"] = session_id
    if operator_id and signing_secret:
        ts = int(time.time()) if timestamp is None else int(timestamp)
        route_path = urlsplit(url).path or "/"
        headers[HEADER_OPERATOR_ID] = operator_id
        headers[HEADER_TIMESTAMP] = str(ts)
        headers[HEADER_SIGNATURE] = compute_operator_signature(
            signing_secret,
            operator_id=operator_id,
            timestamp=ts,
            method="POST",
            route_path=route_path,
        )
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    return _http_request(url, method="POST", body=raw, headers=headers)


class _RunningHttpServer:
    def __init__(self, routes: dict[str, Any], *, signing_secret: str = _TEST_SIGNING_SECRET) -> None:
        logger = logging.getLogger("athena.mcp.test.payroll_http")
        logger.handlers.clear()
        logger.addHandler(logging.NullHandler())
        self.server = StreamableHttpMCPServer(
            routes=routes,
            host="127.0.0.1",
            port=0,
            auth_token=None,
            identity_signing_secret=signing_secret,
            tls_cert=None,
            tls_key=None,
            max_body_bytes=4 * 1024 * 1024,
            max_workers=8,
            logger=logger,
        )
        host, port = self.server.server_address
        self.base_url = f"http://{host}:{port}"
        self._thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self) -> _RunningHttpServer:
        self._thread.start()
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.server.shutdown()
        self.server.server_close()
        self._thread.join(timeout=5)


class PayrollStreamableHttpTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "http_payroll.db"
        self.db = PayrollDB(self.db_path)

    def tearDown(self) -> None:
        self.db.close_all()
        self._tmpdir.cleanup()

    def test_payroll_audit_bound_operator_and_lifecycle(self) -> None:
        srv = build_server("payroll_audit", self.db, bound_operator="P9001")
        with _RunningHttpServer({"/mcp": srv}) as running:
            endpoint = f"{running.base_url}/mcp"
            status, headers, _ = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
            )
            self.assertEqual(status, 200)
            session_id = headers["mcp-session-id"]

            status, _, raw = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
                session_id=session_id,
            )
            self.assertEqual(status, 200)
            tools = json.loads(raw.decode("utf-8"))["result"]["tools"]
            self.assertEqual({t["name"] for t in tools}, set(TOOL_NAMES))

            # 缺签名头返回 401
            status_no_sig, _, _ = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 20,
                    "method": "tools/call",
                    "params": {
                        "name": "pay_list_variance_alerts",
                        "arguments": {"operator_id": "P9001", "run_id": "RUN-2026-12-HQ"},
                    },
                },
                session_id=session_id,
            )
            self.assertEqual(status_no_sig, 401)

            # 过期时间戳返回 401
            status_expired, _, _ = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 21,
                    "method": "tools/call",
                    "params": {
                        "name": "pay_list_variance_alerts",
                        "arguments": {"operator_id": "P9001", "run_id": "RUN-2026-12-HQ"},
                    },
                },
                session_id=session_id,
                operator_id="P9001",
                timestamp=int(time.time()) - 600,
            )
            self.assertEqual(status_expired, 401)

            # 错误密钥签名返回 401
            status_bad_sig, _, _ = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 22,
                    "method": "tools/call",
                    "params": {
                        "name": "pay_list_variance_alerts",
                        "arguments": {"operator_id": "P9001", "run_id": "RUN-2026-12-HQ"},
                    },
                },
                session_id=session_id,
                operator_id="P9001",
                signing_secret="wrong-secret",
            )
            self.assertEqual(status_bad_sig, 401)

            # 合法签名头自动补齐缺省 operator_id
            status, _, raw = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 3,
                    "method": "tools/call",
                    "params": {
                        "name": "pay_list_variance_alerts",
                        "arguments": {
                            "run_id": "RUN-2026-12-HQ",
                            "severity": "HIGH",
                        },
                    },
                },
                session_id=session_id,
                operator_id="P9001",
            )
            self.assertEqual(status, 200)
            result = json.loads(raw.decode("utf-8"))["result"]
            self.assertFalse(result.get("isError", False))
            self.assertEqual(result["structuredContent"]["total"], 6)

            # 伪造与签名身份不一致的 operator_id 触发 OPERATOR_MISMATCH
            status, _, raw = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 4,
                    "method": "tools/call",
                    "params": {
                        "name": "pay_list_runs_and_scopes",
                        "arguments": {"operator_id": "P9002"},
                    },
                },
                session_id=session_id,
                operator_id="P9001",
            )
            self.assertEqual(status, 200)
            err_res = json.loads(raw.decode("utf-8"))["result"]
            self.assertTrue(err_res.get("isError", False))
            self.assertIn("OPERATOR_MISMATCH", err_res["content"][0]["text"])

    def test_all_profiles_mounted(self) -> None:
        routes = {f"/mcp/{prof}": build_server(prof, self.db) for prof in VALID_PROFILES}
        with _RunningHttpServer(routes) as running:
            status, _, raw = _rpc_post(
                f"{running.base_url}/mcp/comp_analytics",
                {"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}},
            )
            self.assertEqual(status, 200)
            tools = json.loads(raw.decode("utf-8"))["result"]["tools"]
            self.assertEqual({t["name"] for t in tools}, set(COMP_TOOL_NAMES))

            status, _, raw = _rpc_post(
                f"{running.base_url}/mcp/comp_analytics",
                {
                    "jsonrpc": "2.0",
                    "id": 2,
                    "method": "tools/call",
                    "params": {
                        "name": "comp_get_labor_cost_vs_budget",
                        "arguments": {
                            "operator_id": "P9008",
                            "start_period": "2026-07",
                            "end_period": "2026-09",
                            "department_id": "DEPT_RD",
                            "group_by": "COST_COMPONENT",
                        },
                    },
                },
                operator_id="P9008",
            )
            self.assertEqual(status, 200)
            payload = json.loads(raw.decode("utf-8"))["result"]["structuredContent"]
            self.assertEqual(payload["summary"]["variance_yuan"], 60000.0)

    def test_cli_subprocess_all_profiles(self) -> None:
        port = _find_free_port()
        proc = subprocess.Popen(
            [
                sys.executable,
                "-m",
                SERVER_MODULE,
                "--transport",
                "streamable-http",
                "--profile",
                "all",
                "--host",
                "127.0.0.1",
                "--port",
                str(port),
                "--state-file",
                str(self.db_path),
                "--identity-signing-secret",
                _TEST_SIGNING_SECRET,
            ],
            cwd=str(REPO_ROOT),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        try:
            health_url = f"http://127.0.0.1:{port}/healthz"
            deadline = time.monotonic() + 10.0
            ready = False
            while time.monotonic() < deadline:
                if proc.poll() is not None:
                    stderr = proc.stderr.read() if proc.stderr else ""
                    raise AssertionError(f"CLI HTTP 服务提前退出 code={proc.returncode} stderr={stderr}")
                try:
                    st, _, raw = _http_request(health_url, method="GET", timeout=1.0)
                    if st == 200:
                        health = json.loads(raw.decode("utf-8"))
                        self.assertEqual(len(health["endpoints"]), 2)
                        ready = True
                        break
                except OSError:
                    time.sleep(0.1)
            self.assertTrue(ready, "CLI HTTP 服务未在 10s 内就绪")

            status, _, raw = _rpc_post(
                f"http://127.0.0.1:{port}/mcp/payroll_audit",
                {"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}},
            )
            self.assertEqual(status, 200)
            self.assertEqual(len(json.loads(raw.decode("utf-8"))["result"]["tools"]), 8)
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)


if __name__ == "__main__":
    unittest.main()
