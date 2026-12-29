"""基于本地 ThreadingHTTPServer 的 Athena 注册脚本集成测试（零 Mock）。"""

from __future__ import annotations

import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

from mcp_servers.enterprise_payroll.athena_integration import (
    AthenaClient,
    COMP_SUBAGENT_SLUG,
    PAYROLL_SUBAGENT_SLUG,
    PROFILE_SPECS,
    ensure_comp_analytics_subagent,
    ensure_payroll_audit_subagent,
    register_profiles,
)

SUBAGENT_UPDATE_FIELDS = frozenset(
    {
        "version",
        "slug",
        "name",
        "description",
        "system_prompt",
        "model_profile_id",
        "allowed_tool_ids",
        "max_llm_requests",
        "timeout_seconds",
        "visibility_scope",
        "owner_department_id",
        "visibility_grants",
    }
)


class _FakeAthenaState:
    def __init__(self) -> None:
        self.servers: dict[str, dict] = {}
        self.tools_by_server: dict[str, list[dict]] = {}
        self.subagents: dict[str, dict] = {}
        self.rediscover_count = 0


def _make_handler(state: _FakeAthenaState):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args) -> None:  # noqa: A002
            return

        def _send_json(self, code: int, body: dict) -> None:
            raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _read_json(self) -> dict:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length) if length > 0 else b"{}"
            return json.loads(raw.decode("utf-8"))

        def do_GET(self) -> None:  # noqa: N802
            parsed = urlparse(self.path)
            if parsed.path == "/api/v1/admin/mcp/servers":
                items = list(state.servers.values())
                self._send_json(200, {"items": items, "total": len(items)})
                return
            if parsed.path.startswith("/api/v1/admin/mcp/servers/") and parsed.path.endswith("/tools"):
                server_id = parsed.path.split("/")[-2]
                items = state.tools_by_server.get(server_id, [])
                self._send_json(200, {"items": items, "total": len(items)})
                return
            if parsed.path == "/api/v1/admin/subagents":
                qs = parse_qs(parsed.query)
                offset = int(qs.get("offset", ["0"])[0])
                items = list(state.subagents.values())
                self._send_json(200, {"items": items[offset:], "total": len(items)})
                return
            self._send_json(404, {"error": "not_found"})

        def do_POST(self) -> None:  # noqa: N802
            parsed = urlparse(self.path)
            body = self._read_json()
            if parsed.path == "/api/v1/admin/mcp/servers":
                sid = f"mcp_{len(state.servers) + 1}"
                srv = {"id": sid, **body}
                state.servers[sid] = srv
                state.tools_by_server[sid] = []
                self._send_json(201, srv)
                return
            if parsed.path.startswith("/api/v1/admin/mcp/servers/") and parsed.path.endswith("/rediscover"):
                sid = parsed.path.split("/")[-2]
                state.rediscover_count += 1
                srv_name = state.servers[sid]["name"]
                count = 7 if srv_name.endswith("comp_analytics") else 8
                state.tools_by_server[sid] = [
                    {"id": f"{sid}_tool_{i}", "name": f"pay_tool_{i}"} for i in range(1, count + 1)
                ]
                self._send_json(200, {"ok": True})
                return
            if parsed.path == "/api/v1/admin/subagents":
                aid = f"subagent_{len(state.subagents) + 1}"
                sub = {"id": aid, "version": 1, **body}
                state.subagents[aid] = sub
                self._send_json(201, sub)
                return
            self._send_json(404, {"error": "not_found"})

        def do_PATCH(self) -> None:  # noqa: N802
            parsed = urlparse(self.path)
            body = self._read_json()
            if parsed.path.startswith("/api/v1/admin/tools/"):
                self._send_json(200, {"ok": True})
                return
            if parsed.path.startswith("/api/v1/admin/subagents/"):
                if not set(body) <= SUBAGENT_UPDATE_FIELDS:
                    self._send_json(422, {"detail": "request_invalid"})
                    return
                aid = parsed.path.split("/")[-1]
                cur = state.subagents[aid]
                updated = {**cur, **body, "version": cur["version"] + 1}
                state.subagents[aid] = updated
                self._send_json(200, updated)
                return
            self._send_json(404, {"error": "not_found"})

    return Handler


class AthenaIntegrationTest(unittest.TestCase):
    def test_register_and_idempotent_subagent_update(self) -> None:
        state = _FakeAthenaState()
        httpd = ThreadingHTTPServer(("127.0.0.1", 0), _make_handler(state))
        thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        thread.start()
        try:
            url = f"http://127.0.0.1:{httpd.server_port}"
            client = AthenaClient(url)
            servers = register_profiles(
                client, state_file="/tmp/payroll.db", bound_operator="P9001"
            )
            self.assertEqual(len(servers), 1)
            self.assertTrue(servers[0]["created"])
            self.assertTrue(servers[0]["rediscovered"])
            self.assertEqual(servers[0]["tool_count"], 8)

            created = ensure_payroll_audit_subagent(client, tool_ids=servers[0]["tool_ids"])
            self.assertEqual(created["action"], "created")
            self.assertEqual(created["subagent"]["slug"], PAYROLL_SUBAGENT_SLUG)
            self.assertEqual(created["subagent"]["version"], 1)

            updated = ensure_payroll_audit_subagent(
                client,
                tool_ids=servers[0]["tool_ids"],
                model_profile_id="model_prof_1",
            )
            self.assertEqual(updated["action"], "updated")
            self.assertEqual(updated["subagent"]["version"], 2)

            both = register_profiles(
                client,
                state_file="/tmp/payroll.db",
                bound_operator="P9008",
                specs=PROFILE_SPECS,
            )
            self.assertEqual(len(both), 2)
            self.assertEqual(both[0]["tool_count"], 8)
            self.assertEqual(both[1]["tool_count"], 7)

            comp_sub = ensure_comp_analytics_subagent(client, tool_ids=both[1]["tool_ids"])
            self.assertEqual(comp_sub["action"], "created")
            self.assertEqual(comp_sub["subagent"]["slug"], COMP_SUBAGENT_SLUG)
            self.assertEqual(len(comp_sub["subagent"]["allowed_tool_ids"]), 7)
            self.assertEqual(state.rediscover_count, 2)
        finally:
            httpd.shutdown()
            httpd.server_close()


if __name__ == "__main__":
    unittest.main()
