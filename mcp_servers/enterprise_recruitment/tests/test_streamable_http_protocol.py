"""真实 Streamable HTTP 协议、会话生命周期、鉴权、多 Profile 共享与 CLI 集成测试。"""

from __future__ import annotations

import concurrent.futures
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
    HEADER_IDEMPOTENCY_KEY,
    HEADER_OPERATOR_ID,
    HEADER_SIGNATURE,
    HEADER_TIMESTAMP,
    compute_operator_signature,
)
from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.mcp_server import VALID_PROFILES, build_server
from mcp_servers.enterprise_recruitment.tool_outputs import TOOL_OUTPUT_SCHEMAS
from mcp_servers.streamable_http import StreamableHttpMCPServer

REPO_ROOT = Path(__file__).resolve().parents[3]
SERVER_MODULE = "mcp_servers.enterprise_recruitment.mcp_server"
_DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))
_TEST_SIGNING_SECRET = "test-recruitment-hmac-secret"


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
    accept: str = "application/json, text/event-stream",
    token: str | None = None,
    content_type: str = "application/json",
    operator_id: str | None = None,
    idempotency_key: str | None = None,
    signing_secret: str | None = _TEST_SIGNING_SECRET,
    timestamp: int | None = None,
) -> tuple[int, dict[str, str], bytes]:
    from urllib.parse import urlsplit

    headers = {
        "Content-Type": content_type,
        "Accept": accept,
    }
    if session_id:
        headers["Mcp-Session-Id"] = session_id
    if token:
        headers["Authorization"] = f"Bearer {token}"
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
    if idempotency_key:
        headers[HEADER_IDEMPOTENCY_KEY] = idempotency_key
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    return _http_request(url, method="POST", body=raw, headers=headers)


class _RunningHttpServer:
    def __init__(
        self,
        routes: dict[str, Any],
        *,
        auth_token: str | None = None,
        signing_secret: str = _TEST_SIGNING_SECRET,
        max_body_bytes: int = 4 * 1024 * 1024,
        max_workers: int = 8,
    ) -> None:
        logger = logging.getLogger("athena.mcp.test.recruitment_http")
        logger.handlers.clear()
        logger.addHandler(logging.NullHandler())
        self.server = StreamableHttpMCPServer(
            routes=routes,
            host="127.0.0.1",
            port=0,
            auth_token=auth_token,
            identity_signing_secret=signing_secret,
            tls_cert=None,
            tls_key=None,
            max_body_bytes=max_body_bytes,
            max_workers=max_workers,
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


class RecruitmentStreamableHttpTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "http_recruit.db"
        self.db = RecruitmentDB(self.db_path)

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def test_modern_stateless_2026_07_28_lifecycle(self) -> None:
        srv = build_server("recruiter", self.db, bound_operator="QL0604")
        with _RunningHttpServer({"/mcp": srv}) as running:
            endpoint = f"{running.base_url}/mcp"
            modern_meta = {
                "_meta": {"io.modelcontextprotocol/protocolVersion": "2026-07-28"}
            }

            status, headers, raw = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "server/discover",
                    "params": modern_meta,
                },
            )
            self.assertEqual(status, 200)
            self.assertIsNone(headers.get("mcp-session-id"))
            self.assertEqual(headers.get("mcp-protocol-version"), "2026-07-28")
            discover_resp = json.loads(raw.decode("utf-8"))["result"]
            self.assertEqual(discover_resp["resultType"], "complete")
            self.assertIn("2026-07-28", discover_resp["supportedVersions"])

            status, headers, raw = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 2,
                    "method": "tools/list",
                    "params": modern_meta,
                },
                session_id="ignored-stale-session",
            )
            self.assertEqual(status, 200)
            self.assertIsNone(headers.get("mcp-session-id"))
            self.assertEqual(headers.get("mcp-protocol-version"), "2026-07-28")
            list_resp = json.loads(raw.decode("utf-8"))["result"]
            self.assertEqual(list_resp["resultType"], "complete")
            self.assertEqual(len(list_resp["tools"]), 9)

            status, headers, raw = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 3,
                    "method": "tools/call",
                    "params": {
                        **modern_meta,
                        "name": "rec_list_requisitions",
                        "arguments": {"operator_id": "QL0604", "status": "OPEN"},
                    },
                },
                operator_id="QL0604",
            )
            self.assertEqual(status, 200)
            self.assertEqual(headers.get("mcp-protocol-version"), "2026-07-28")
            call_resp = json.loads(raw.decode("utf-8"))["result"]
            self.assertEqual(call_resp["resultType"], "complete")
            self.assertFalse(call_resp.get("isError", False))

    def test_single_profile_full_lifecycle(self) -> None:
        srv = build_server("recruiter", self.db, bound_operator="QL0604")
        with _RunningHttpServer({"/mcp": srv}) as running:
            endpoint = f"{running.base_url}/mcp"

            status, _, raw = _http_request(f"{running.base_url}/healthz", method="GET")
            self.assertEqual(status, 200)
            health = json.loads(raw.decode("utf-8"))
            self.assertEqual(health["status"], "ok")
            self.assertEqual(
                health["endpoints"],
                [{"path": "/mcp", "server": "enterprise_recruitment_recruiter"}],
            )

            status, headers, raw = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "initialize",
                    "params": {"protocolVersion": "2025-11-25", "capabilities": {}},
                },
            )
            self.assertEqual(status, 200)
            session_id = headers.get("mcp-session-id")
            self.assertTrue(session_id)
            self.assertEqual(headers.get("mcp-protocol-version"), "2025-11-25")
            init_resp = json.loads(raw.decode("utf-8"))
            self.assertEqual(init_resp["result"]["protocolVersion"], "2025-11-25")

            status, _, raw = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "method": "notifications/initialized"},
                session_id=session_id,
            )
            self.assertEqual(status, 202)
            self.assertEqual(raw, b"")

            status, _, raw = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 2, "method": "ping"},
                session_id=session_id,
            )
            self.assertEqual(status, 200)
            self.assertEqual(json.loads(raw.decode("utf-8"))["result"], {})

            status, _, raw = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 3, "method": "tools/list", "params": {}},
                session_id=session_id,
            )
            self.assertEqual(status, 200)
            tools = json.loads(raw.decode("utf-8"))["result"]["tools"]
            self.assertEqual(len(tools), 9)

            status, _, raw = _rpc_post(
                endpoint,
                {
                    "jsonrpc": "2.0",
                    "id": 4,
                    "method": "tools/call",
                    "params": {
                        "name": "rec_list_requisitions",
                        "arguments": {"operator_id": "QL0604", "status": "OPEN"},
                    },
                },
                session_id=session_id,
                operator_id="QL0604",
            )
            self.assertEqual(status, 200)
            call_resp = json.loads(raw.decode("utf-8"))["result"]
            self.assertFalse(call_resp.get("isError", False))
            structured = call_resp.get("structuredContent")
            self.assertIsInstance(structured, dict)
            for req_key in TOOL_OUTPUT_SCHEMAS["rec_list_requisitions"]["required"]:
                self.assertIn(req_key, structured)

            status, _, _ = _http_request(
                endpoint,
                method="DELETE",
                headers={"Mcp-Session-Id": session_id or ""},
            )
            self.assertEqual(status, 204)

            status, _, _ = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 5, "method": "ping"},
                session_id=session_id,
            )
            self.assertEqual(status, 404)

    def test_protocol_validation_sse_and_batch(self) -> None:
        srv = build_server("analytics", self.db)
        with _RunningHttpServer({"/mcp": srv}) as running:
            endpoint = f"{running.base_url}/mcp"

            status, headers, _ = _http_request(endpoint, method="GET")
            self.assertEqual(status, 405)
            self.assertIn("POST", headers.get("allow", ""))

            status, _, _ = _http_request(
                f"{running.base_url}/unknown", method="POST", body=b"{}"
            )
            self.assertEqual(status, 404)

            status, _, _ = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 1, "method": "ping"},
                content_type="text/plain",
            )
            self.assertEqual(status, 415)

            status, _, raw = _http_request(
                endpoint,
                method="POST",
                body=b"{not-json",
                headers={
                    "Content-Type": "application/json",
                    "Accept": "application/json",
                },
            )
            self.assertEqual(status, 400)
            self.assertEqual(json.loads(raw.decode("utf-8"))["error"]["code"], -32700)

            status, headers, raw = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 2, "method": "ping"},
                accept="text/event-stream",
            )
            self.assertEqual(status, 200)
            self.assertTrue(
                headers.get("content-type", "").startswith("text/event-stream")
            )
            body_text = raw.decode("utf-8")
            self.assertTrue(body_text.startswith("event: message\ndata: "))
            data_line = body_text.splitlines()[1][len("data: ") :]
            self.assertEqual(json.loads(data_line)["result"], {})

            status, _, raw = _rpc_post(
                endpoint,
                [
                    {"jsonrpc": "2.0", "id": 10, "method": "ping"},
                    {"jsonrpc": "2.0", "id": 11, "method": "tools/list", "params": {}},
                ],
            )
            self.assertEqual(status, 200)
            batch_resp = json.loads(raw.decode("utf-8"))
            self.assertIsInstance(batch_resp, list)
            self.assertEqual(len(batch_resp), 2)
            self.assertEqual(batch_resp[0]["id"], 10)
            self.assertEqual(batch_resp[1]["id"], 11)

    def test_write_idempotency_from_request_header(self) -> None:
        self.db.reset_to_baseline()
        srv = build_server("recruiter", self.db, bound_operator="QL0604")
        with _RunningHttpServer({"/mcp": srv}) as running:
            endpoint = f"{running.base_url}/mcp"
            status, _, raw = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}},
            )
            self.assertEqual(status, 200)
            tools = {
                tool["name"]: tool
                for tool in json.loads(raw.decode("utf-8"))["result"]["tools"]
            }
            self.assertNotIn(
                "idempotency_key",
                tools["rec_submit_application"]["inputSchema"]["properties"],
            )

            payload = {
                "jsonrpc": "2.0",
                "id": 2,
                "method": "tools/call",
                "params": {
                    "name": "rec_submit_application",
                    "arguments": {
                        "operator_id": "QL0604",
                        "req_id": "REQ-2026-001",
                        "candidate_payload": {
                            "name": "请求头幂等候选人",
                            "phone": "13711223355",
                            "email": "header-idem@example.com",
                        },
                    },
                },
            }
            status, _, raw = _rpc_post(
                endpoint,
                payload,
                operator_id="QL0604",
                idempotency_key="HTTP-IDEM-KEY-001",
            )
            self.assertEqual(status, 200)
            first = json.loads(raw.decode("utf-8"))["result"]
            self.assertFalse(first.get("isError", False))

            status, _, raw = _rpc_post(
                endpoint,
                payload,
                operator_id="QL0604",
                idempotency_key="HTTP-IDEM-KEY-001",
            )
            self.assertEqual(status, 200)
            second = json.loads(raw.decode("utf-8"))["result"]
            self.assertFalse(second.get("isError", False))
            self.assertEqual(
                first["structuredContent"]["application"]["application_id"],
                second["structuredContent"]["application"]["application_id"],
            )

            payload["params"]["arguments"]["req_id"] = "REQ-2026-002"
            status, _, raw = _rpc_post(
                endpoint,
                payload,
                operator_id="QL0604",
                idempotency_key="HTTP-IDEM-KEY-001",
            )
            self.assertEqual(status, 200)
            conflict = json.loads(raw.decode("utf-8"))["result"]
            self.assertTrue(conflict.get("isError", False))
            self.assertIn("IDEMPOTENCY_CONFLICT", conflict["content"][0]["text"])

            # Without X-Idempotency-Key, repeated write calls are not cached/replayed.
            no_key_payload = {
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {
                    "name": "rec_submit_application",
                    "arguments": {
                        "operator_id": "QL0604",
                        "req_id": "REQ-2026-001",
                        "candidate_payload": {
                            "name": "无幂等键候选人",
                            "phone": "13711223366",
                            "email": "no-key-idem@example.com",
                        },
                    },
                },
            }
            status, _, raw = _rpc_post(endpoint, no_key_payload, operator_id="QL0604")
            self.assertEqual(status, 200)
            no_key_first = json.loads(raw.decode("utf-8"))["result"]
            self.assertFalse(no_key_first.get("isError", False))
            status, _, raw = _rpc_post(endpoint, no_key_payload, operator_id="QL0604")
            self.assertEqual(status, 200)
            no_key_second = json.loads(raw.decode("utf-8"))["result"]
            self.assertTrue(no_key_second.get("isError", False))

            # Batch containing multiple tools/call with X-Idempotency-Key is rejected with 400.
            batch_payload = [
                {
                    "jsonrpc": "2.0",
                    "id": 4,
                    "method": "tools/call",
                    "params": {"name": "rec_get_requisition", "arguments": {"operator_id": "QL0604", "req_id": "REQ-2026-001"}},
                },
                {
                    "jsonrpc": "2.0",
                    "id": 5,
                    "method": "tools/call",
                    "params": {"name": "rec_get_requisition", "arguments": {"operator_id": "QL0604", "req_id": "REQ-2026-002"}},
                },
            ]
            status, _, raw = _rpc_post(
                endpoint,
                batch_payload,
                operator_id="QL0604",
                idempotency_key="HTTP-BATCH-IDEM-001",
            )
            self.assertEqual(status, 400)
            self.assertEqual(
                json.loads(raw.decode("utf-8"))["error"],
                "batch_idempotency_key_unsupported",
            )

    def test_write_idempotency_isolated_by_operator(self) -> None:
        self.db.reset_to_baseline()
        srv = build_server("recruiter", self.db)
        with _RunningHttpServer({"/mcp": srv}) as running:
            endpoint = f"{running.base_url}/mcp"
            op_a_payload = {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "tools/call",
                "params": {
                    "name": "rec_submit_application",
                    "arguments": {
                        "operator_id": "QL0604",
                        "req_id": "REQ-2026-001",
                        "candidate_payload": {
                            "name": "隔离候选人A",
                            "phone": "13700001111",
                            "email": "iso-a@example.com",
                        },
                    },
                },
            }
            op_b_payload = {
                "jsonrpc": "2.0",
                "id": 2,
                "method": "tools/call",
                "params": {
                    "name": "rec_submit_application",
                    "arguments": {
                        "operator_id": "QL0603",
                        "req_id": "REQ-2026-001",
                        "candidate_payload": {
                            "name": "隔离候选人B",
                            "phone": "13700002222",
                            "email": "iso-b@example.com",
                        },
                    },
                },
            }
            status, _, raw = _rpc_post(
                endpoint,
                op_a_payload,
                operator_id="QL0604",
                idempotency_key="SHARED-OP-IDEM-001",
            )
            self.assertEqual(status, 200)
            res_a = json.loads(raw.decode("utf-8"))["result"]
            self.assertFalse(res_a.get("isError", False))

            status, _, raw = _rpc_post(
                endpoint,
                op_b_payload,
                operator_id="QL0603",
                idempotency_key="SHARED-OP-IDEM-001",
            )
            self.assertEqual(status, 200)
            res_b = json.loads(raw.decode("utf-8"))["result"]
            # Global idempotency key table rejects cross-operator reuse with IDEMPOTENCY_CONFLICT rather than replaying operator A's result.
            self.assertTrue(res_b.get("isError", False))
            self.assertIn("IDEMPOTENCY_CONFLICT", res_b["content"][0]["text"])
            self.assertNotIn(
                res_a["structuredContent"]["application"]["application_id"],
                res_b["content"][0]["text"],
            )

    def test_bearer_auth_protection(self) -> None:
        srv = build_server("analytics", self.db)
        with _RunningHttpServer(
            {"/mcp": srv}, auth_token="secret-token-123"
        ) as running:
            endpoint = f"{running.base_url}/mcp"

            status, _, _ = _http_request(f"{running.base_url}/healthz", method="GET")
            self.assertEqual(status, 200)

            status, headers, _ = _rpc_post(
                endpoint, {"jsonrpc": "2.0", "id": 1, "method": "ping"}
            )
            self.assertEqual(status, 401)
            self.assertEqual(headers.get("www-authenticate"), "Bearer")

            status, _, _ = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 1, "method": "ping"},
                token="wrong-token",
            )
            self.assertEqual(status, 401)

            status, _, raw = _rpc_post(
                endpoint,
                {"jsonrpc": "2.0", "id": 1, "method": "ping"},
                token="secret-token-123",
            )
            self.assertEqual(status, 200)
            self.assertEqual(json.loads(raw.decode("utf-8"))["result"], {})

    def test_all_profiles_shared_wal_and_concurrency(self) -> None:
        routes = {
            f"/mcp/{prof}": build_server(prof, self.db) for prof in VALID_PROFILES
        }
        with _RunningHttpServer(routes, max_workers=8) as running:
            status, _, raw = _rpc_post(
                f"{running.base_url}/mcp/sim_admin",
                {
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "tools/call",
                    "params": {
                        "name": "sim_advance_time",
                        "arguments": {"delta_hours": 25.0},
                    },
                },
                operator_id="QL0604",
            )
            self.assertEqual(status, 200)
            sim_resp = json.loads(raw.decode("utf-8"))["result"]
            self.assertFalse(sim_resp.get("isError", False))

            def _fetch_requisitions(idx: int) -> str:
                st, _, body = _rpc_post(
                    f"{running.base_url}/mcp/recruiter",
                    {
                        "jsonrpc": "2.0",
                        "id": idx,
                        "method": "tools/call",
                        "params": {
                            "name": "rec_list_requisitions",
                            "arguments": {"operator_id": "QL0604", "status": "OPEN"},
                        },
                    },
                    operator_id="QL0604",
                )
                if st != 200:
                    raise AssertionError(f"并发请求失败 status={st} body={body!r}")
                payload = json.loads(body.decode("utf-8"))["result"][
                    "structuredContent"
                ]
                return str(payload["virtual_clock"])

            with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
                clocks = list(pool.map(_fetch_requisitions, range(12)))
            self.assertEqual(set(clocks), {"2026-11-25T10:00:00+08:00"})

    def test_cli_subprocess_streamable_http(self) -> None:
        port = _find_free_port()
        proc = subprocess.Popen(
            [
                sys.executable,
                "-m",
                SERVER_MODULE,
                "--transport",
                "streamable-http",
                "--profile",
                "analytics",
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
                    raise AssertionError(
                        f"CLI HTTP 服务提前退出 code={proc.returncode} stderr={stderr}"
                    )
                try:
                    st, _, _ = _http_request(health_url, method="GET", timeout=1.0)
                    if st == 200:
                        ready = True
                        break
                except OSError:
                    time.sleep(0.1)
            self.assertTrue(ready, "CLI HTTP 服务未在 10s 内就绪")

            endpoint = f"http://127.0.0.1:{port}/mcp"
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
            self.assertEqual(len(tools), 7)
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)


if __name__ == "__main__":
    unittest.main()
