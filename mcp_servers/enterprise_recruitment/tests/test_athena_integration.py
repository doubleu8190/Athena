"""Athena MCP 增量重发现与场景 4 只读 Subagent 自动注册的本地 HTTP 集成测试。"""

from __future__ import annotations

import json
import re
import threading
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

from mcp_servers.enterprise_recruitment.athena_integration import (
    ANALYTICS_SUBAGENT_SLUG,
    PROFILE_SPECS,
    SERVER_PREFIX,
    AthenaClient,
    ensure_analytics_subagent,
    register_profiles,
)


def _make_tools(profile: str, count: int) -> list[dict[str, Any]]:
    return [
        {
            "tool_id": f"{profile}_tool_{idx}",
            "remote_name": f"{profile}_tool_{idx}",
            "function_name": f"mcp__{profile}__{idx}",
            "description": f"{profile} 工具 {idx}。",
            "input_schema": {"properties": {"operator_id": {}, "req_id": {}}},
            "output_schema": {"properties": {"ok": {}, "summary": {}}},
            "approval_summary_template": "",
            "result_summary_template": "",
        }
        for idx in range(1, count + 1)
    ]


class _AthenaState:
    def __init__(self) -> None:
        self.servers: dict[str, dict[str, Any]] = {}
        self.tools_by_server: dict[str, list[dict[str, Any]]] = {}
        self.tools_by_id: dict[str, dict[str, Any]] = {}
        self.subagents: dict[str, dict[str, Any]] = {}
        self.rediscovered_ids: list[str] = []
        self.next_server_idx = 1
        self.next_subagent_idx = 1

    def add_server(self, name: str, profile: str, tool_count: int) -> dict[str, Any]:
        server_id = f"srv_{self.next_server_idx}"
        self.next_server_idx += 1
        server = {"id": server_id, "name": name, "profile": profile}
        self.servers[server_id] = server
        tools = _make_tools(profile, tool_count)
        self.tools_by_server[server_id] = tools
        for tool in tools:
            self.tools_by_id[tool["tool_id"]] = tool
        return server

    def refresh_server_tools(self, server_id: str, tool_count: int) -> None:
        profile = self.servers[server_id]["profile"]
        existing_by_id = {t["tool_id"]: t for t in self.tools_by_server.get(server_id, [])}
        updated: list[dict[str, Any]] = []
        for tool in _make_tools(profile, tool_count):
            if tool["tool_id"] in existing_by_id:
                updated.append(existing_by_id[tool["tool_id"]])
            else:
                updated.append(tool)
                self.tools_by_id[tool["tool_id"]] = tool
        self.tools_by_server[server_id] = updated


def _start_local_athena(state: _AthenaState) -> tuple[ThreadingHTTPServer, str]:
    spec_counts = {spec.profile: spec.tool_count for spec in PROFILE_SPECS}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, _format: str, *_args: Any) -> None:
            return

        def _send_json(self, code: int, payload: Any) -> None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _read_json(self) -> dict[str, Any]:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length).decode("utf-8") if length else ""
            return json.loads(raw) if raw else {}

        def do_GET(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            query = urllib.parse.parse_qs(parsed.query)
            if path == "/api/v1/auth/providers":
                self._send_json(200, {"mock_enabled": True})
                return
            if path == "/api/v1/auth/test/accounts":
                self._send_json(200, {"items": [{"id": "mock_super_admin", "role": "super_admin"}]})
                return
            if path == "/api/v1/admin/mcp/servers":
                page = int(query.get("page", ["1"])[0])
                items = list(state.servers.values()) if page == 1 else []
                self._send_json(200, {"items": items, "total": len(state.servers)})
                return
            m_tools = re.fullmatch(r"/api/v1/admin/mcp/servers/([^/]+)/tools", path)
            if m_tools:
                server_id = urllib.parse.unquote(m_tools.group(1))
                self._send_json(200, {"items": state.tools_by_server.get(server_id, [])})
                return
            if path == "/api/v1/admin/subagents":
                offset = int(query.get("offset", ["0"])[0])
                limit = int(query.get("limit", ["100"])[0])
                all_items = list(state.subagents.values())
                self._send_json(200, {"items": all_items[offset : offset + limit], "total": len(all_items)})
                return
            self._send_json(404, {"detail": path})

        def do_POST(self) -> None:
            path = urllib.parse.urlparse(self.path).path
            body = self._read_json()
            if path in ("/api/v1/auth/test/login", "/api/v1/auth/logout"):
                self._send_json(200, {"ok": True})
                return
            if path == "/api/v1/admin/mcp/servers":
                name = str(body["name"])
                profile = name.removeprefix(SERVER_PREFIX)
                server = state.add_server(name, profile, spec_counts[profile])
                self._send_json(201, server)
                return
            m_rediscover = re.fullmatch(r"/api/v1/admin/mcp/servers/([^/]+)/rediscover", path)
            if m_rediscover:
                server_id = urllib.parse.unquote(m_rediscover.group(1))
                profile = state.servers[server_id]["profile"]
                state.rediscovered_ids.append(server_id)
                state.refresh_server_tools(server_id, spec_counts[profile])
                self._send_json(200, state.servers[server_id])
                return
            if path == "/api/v1/admin/subagents":
                sub_id = f"sub_{state.next_subagent_idx}"
                state.next_subagent_idx += 1
                subagent = {**body, "id": sub_id, "version": 1}
                state.subagents[sub_id] = subagent
                self._send_json(201, subagent)
                return
            self._send_json(404, {"detail": path})

        def do_PATCH(self) -> None:
            path = urllib.parse.urlparse(self.path).path
            body = self._read_json()
            m_tool = re.fullmatch(r"/api/v1/admin/tools/([^/]+)", path)
            if m_tool:
                tool_id = urllib.parse.unquote(m_tool.group(1))
                state.tools_by_id[tool_id].update(body)
                self._send_json(200, state.tools_by_id[tool_id])
                return
            m_sub = re.fullmatch(r"/api/v1/admin/subagents/([^/]+)", path)
            if m_sub:
                sub_id = urllib.parse.unquote(m_sub.group(1))
                existing = state.subagents[sub_id]
                if int(body["version"]) != int(existing["version"]):
                    self._send_json(409, {"detail": "version_conflict"})
                    return
                updated = {**existing, **body, "version": int(existing["version"]) + 1}
                state.subagents[sub_id] = updated
                self._send_json(200, updated)
                return
            self._send_json(404, {"detail": path})

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    host, port = server.server_address
    return server, f"http://{host}:{port}"


class AthenaIntegrationTest(unittest.TestCase):
    def test_fresh_register_and_subagent_creation(self) -> None:
        state = _AthenaState()
        httpd, url = _start_local_athena(state)
        try:
            client = AthenaClient(url)
            client.login_test_super_admin()
            summary = register_profiles(
                client,
                state_file="/app/recruitment-state/role_accounts.db",
                bind_operator=True,
            )
            self.assertEqual(len(summary["created"]), 8)
            self.assertEqual(summary["total_tools"], 55)
            self.assertEqual(summary["templates_updated"], 55)
            self.assertEqual(summary["rediscovered"], [])

            analytics = next(p for p in summary["profiles"] if p["profile"] == "analytics")
            sub_result = ensure_analytics_subagent(
                client,
                analytics["tool_ids"],
                model_profile_id="mp_test",
            )
            self.assertEqual(sub_result["action"], "created")
            self.assertEqual(sub_result["slug"], ANALYTICS_SUBAGENT_SLUG)
            self.assertEqual(sub_result["version"], 1)
            self.assertEqual(sub_result["allowed_tool_count"], 7)
            stored = next(iter(state.subagents.values()))
            self.assertEqual(stored["allowed_tool_ids"], sorted(analytics["tool_ids"]))
            self.assertEqual(stored["model_profile_id"], "mp_test")
            self.assertEqual(stored["visibility_scope"], "restricted")
            self.assertIsNone(stored["owner_department_id"])
            self.assertEqual(
                sorted(g["target_id"] for g in stored["visibility_grants"]),
                sorted(
                    [
                        "mock_recruit_hr_lead",
                        "mock_recruit_hrd",
                        "mock_recruit_cfo",
                        "mock_recruit_analyst",
                    ]
                ),
            )
        finally:
            httpd.shutdown()
            httpd.server_close()

    def test_rediscover_outdated_analytics_and_update_subagent(self) -> None:
        state = _AthenaState()
        for spec in PROFILE_SPECS:
            count = 5 if spec.profile == "analytics" else spec.tool_count
            state.add_server(f"{SERVER_PREFIX}{spec.profile}", spec.profile, count)
        state.subagents["sub_existing"] = {
            "id": "sub_existing",
            "slug": ANALYTICS_SUBAGENT_SLUG,
            "name": "旧名称",
            "description": "旧描述",
            "system_prompt": "旧提示词",
            "allowed_tool_ids": [f"analytics_tool_{i}" for i in range(1, 6)],
            "version": 1,
        }
        httpd, url = _start_local_athena(state)
        try:
            client = AthenaClient(url)
            client.login_test_super_admin()
            summary = register_profiles(
                client,
                state_file="/app/recruitment-state/role_accounts.db",
                bind_operator=True,
            )
            self.assertEqual(summary["rediscovered"], [f"{SERVER_PREFIX}analytics"])
            self.assertEqual(summary["total_tools"], 55)

            analytics = next(p for p in summary["profiles"] if p["profile"] == "analytics")
            sub_result = ensure_analytics_subagent(client, analytics["tool_ids"])
            self.assertEqual(sub_result["action"], "updated")
            self.assertEqual(sub_result["id"], "sub_existing")
            self.assertEqual(sub_result["version"], 2)
            self.assertEqual(sub_result["allowed_tool_count"], 7)
            self.assertEqual(
                state.subagents["sub_existing"]["allowed_tool_ids"],
                sorted(analytics["tool_ids"]),
            )
        finally:
            httpd.shutdown()
            httpd.server_close()


if __name__ == "__main__":
    unittest.main()
