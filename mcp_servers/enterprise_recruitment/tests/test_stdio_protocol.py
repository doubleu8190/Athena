"""真实 stdio 子进程 JSON-RPC 2.0 协议、8 Profile 工具隔离、CLI 与并发 WAL 测试。"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any

from mcp_servers.enterprise_recruitment.tool_outputs import TOOL_OUTPUT_SCHEMAS
from mcp_servers.enterprise_recruitment.vocab import TOOL_NAMES

REPO_ROOT = Path(__file__).resolve().parents[3]
SERVER_MODULE = "mcp_servers.enterprise_recruitment.mcp_server"

EXPECTED_PROFILE_COUNTS = {
    "recruiter": 9,
    "hiring_manager": 7,
    "interviewer": 5,
    "approver": 6,
    "vendor_ops": 8,
    "campus_ops": 6,
    "analytics": 7,
    "sim_admin": 7,
}


def _run_stdio_session(
    profile: str,
    db_path: Path,
    requests: list[dict[str, Any]],
    *,
    bound_operator: str | None = None,
) -> tuple[list[dict[str, Any]], str]:
    """启动真实 stdio 子进程，发送多条 JSON-RPC 请求并返回所有响应与 stderr。"""
    cmd = [
        sys.executable,
        "-m",
        SERVER_MODULE,
        "--profile",
        profile,
        "--state-file",
        str(db_path),
    ]
    if bound_operator:
        cmd.extend(["--bound-operator", bound_operator])

    stdin_data = "\n".join(json.dumps(r, ensure_ascii=False) for r in requests) + "\n"
    proc = subprocess.run(
        cmd,
        input=stdin_data,
        capture_output=True,
        text=True,
        cwd=str(REPO_ROOT),
        timeout=30,
        check=False,
    )
    if proc.returncode != 0:
        raise AssertionError(f"Profile {profile} 进程异常退出 {proc.returncode}: stderr={proc.stderr}")

    responses: list[dict[str, Any]] = []
    for line in proc.stdout.splitlines():
        stripped = line.strip()
        if not stripped:
            continue
        # 严格校验 stdout 每一行都是合法 JSON-RPC 2.0 对象（零日志污染）
        parsed = json.loads(stripped)
        if not isinstance(parsed, dict) or parsed.get("jsonrpc") != "2.0":
            raise AssertionError(f"stdout 存在非 JSON-RPC 污染行: {stripped!r}")
        responses.append(parsed)
    return responses, proc.stderr


class StdioProtocolAndCliTest(unittest.TestCase):
    """验证 8 个 Profile 的真实子进程协议、工具隔离、CLI 开关与跨进程 WAL 共享。"""

    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "stdio_state.db"

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def test_initialize_negotiates_supported_protocol(self) -> None:
        for requested, expected in (
            ("2024-11-05", "2024-11-05"),
            ("2025-03-26", "2025-03-26"),
            ("2025-06-18", "2025-06-18"),
            ("2025-11-25", "2025-11-25"),
            ("2026-07-28", "2026-07-28"),
            ("unsupported", "2025-06-18"),
        ):
            with self.subTest(requested=requested):
                responses, _ = _run_stdio_session("analytics", self.db_path, [{
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "initialize",
                    "params": {"protocolVersion": requested},
                }])
                self.assertEqual(responses[0]["result"]["protocolVersion"], expected)

    def test_modern_discover_tools_list_and_call(self) -> None:
        modern_meta = {"_meta": {"io.modelcontextprotocol/protocolVersion": "2026-07-28"}}
        responses, _ = _run_stdio_session(
            "recruiter",
            self.db_path,
            [
                {"jsonrpc": "2.0", "id": 1, "method": "server/discover", "params": modern_meta},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": modern_meta},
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
            ],
        )
        self.assertEqual(len(responses), 3)
        discover_res = responses[0]["result"]
        self.assertEqual(discover_res["resultType"], "complete")
        self.assertIn("2026-07-28", discover_res["supportedVersions"])
        self.assertEqual(discover_res["cacheScope"], "private")
        list_res = responses[1]["result"]
        self.assertEqual(list_res["resultType"], "complete")
        self.assertEqual(list_res["ttlMs"], 0)
        self.assertEqual(list_res["cacheScope"], "private")
        call_res = responses[2]["result"]
        self.assertEqual(call_res["resultType"], "complete")
        self.assertFalse(call_res.get("isError", False))

    def test_ping_returns_empty_result(self) -> None:
        responses, _ = _run_stdio_session(
            "analytics",
            self.db_path,
            [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
                {"jsonrpc": "2.0", "id": 2, "method": "ping"},
            ],
        )
        self.assertEqual(len(responses), 2)
        self.assertNotIn("error", responses[1])
        self.assertEqual(responses[1].get("result"), {})

    def test_all_8_profiles_initialize_and_tool_isolation(self) -> None:
        all_tool_names: set[str] = set()
        for profile, expected_count in EXPECTED_PROFILE_COUNTS.items():
            responses, stderr = _run_stdio_session(
                profile,
                self.db_path,
                [
                    {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
                    {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
                ],
            )
            self.assertEqual(len(responses), 2)
            self.assertIn("protocolVersion", responses[0]["result"])
            self.assertEqual(responses[0]["result"]["serverInfo"]["name"], f"enterprise_recruitment_{profile}")

            tools = responses[1]["result"]["tools"]
            self.assertEqual(
                len(tools),
                expected_count,
                f"Profile {profile} 工具数应为 {expected_count}，实际 {len(tools)}",
            )
            names = {t["name"] for t in tools}
            for tool in tools:
                output_schema = tool.get("outputSchema")
                self.assertIsInstance(output_schema, dict, f"工具 {tool['name']} 缺少 outputSchema")
                self.assertEqual(
                    output_schema.get("type"),
                    "object",
                    f"工具 {tool['name']} 的 outputSchema.type 须为 object",
                )
            # 验证不同 Profile 之间工具名零重叠
            overlap = all_tool_names.intersection(names)
            self.assertEqual(overlap, set(), f"Profile {profile} 存在重复注册工具: {overlap}")
            all_tool_names.update(names)
            # 验证日志确实输出到了 stderr
            self.assertIn("starting_stdio_server", stderr)

        self.assertEqual(len(all_tool_names), 55)
        self.assertEqual(set(TOOL_OUTPUT_SCHEMAS.keys()), set(TOOL_NAMES))

    def test_cross_process_wal_shared_state_and_bound_operator(self) -> None:
        # 1. sim_admin 进程推进虚拟时钟 25 小时
        sim_res, _ = _run_stdio_session(
            "sim_admin",
            self.db_path,
            [
                {
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "tools/call",
                    "params": {"name": "sim_advance_time", "arguments": {"delta_hours": 25.0}},
                }
            ],
        )
        sim_payload = json.loads(sim_res[0]["result"]["content"][0]["text"])
        expired_ids = [o["offer_id"] for o in sim_payload["jobs_triggered"]["expired_offers"]]
        self.assertIn("OFR-2026-005", expired_ids)

        # 2. recruiter 进程（强绑定 QL0604）读取同一 WAL 数据库，能看到推进后的时钟与最新状态
        rec_res, _ = _run_stdio_session(
            "recruiter",
            self.db_path,
            [
                {
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "tools/call",
                    "params": {"name": "rec_list_requisitions", "arguments": {"operator_id": "QL0604", "status": "OPEN"}},
                },
                {
                    "jsonrpc": "2.0",
                    "id": 2,
                    "method": "tools/call",
                    "params": {"name": "rec_list_requisitions", "arguments": {"operator_id": "QL0605", "status": "OPEN"}},
                },
            ],
            bound_operator="QL0604",
        )
        ok_payload = json.loads(rec_res[0]["result"]["content"][0]["text"])
        structured = rec_res[0]["result"].get("structuredContent")
        self.assertIsInstance(structured, dict)
        self.assertEqual(structured, ok_payload)
        for req_key in TOOL_OUTPUT_SCHEMAS["rec_list_requisitions"]["required"]:
            self.assertIn(req_key, structured)
        self.assertTrue(ok_payload["ok"])
        self.assertEqual(ok_payload["virtual_clock"], "2026-11-25T10:00:00+08:00")

        # 强绑定不一致应返回 isError=True 且错误码为 OPERATOR_MISMATCH
        self.assertTrue(rec_res[1]["result"].get("isError"))
        err_payload = json.loads(rec_res[1]["result"]["content"][0]["text"])
        self.assertEqual(err_payload["error_code"], "OPERATOR_MISMATCH")

    def test_cli_reset_advance_and_dump_json(self) -> None:
        snap_path = Path(self._tmpdir.name) / "snap.json"
        proc = subprocess.run(
            [
                sys.executable,
                "-m",
                SERVER_MODULE,
                "--state-file",
                str(self.db_path),
                "--reset-state",
                "--advance-hours",
                "12",
                "--dump-json",
                str(snap_path),
            ],
            capture_output=True,
            text=True,
            cwd=str(REPO_ROOT),
            timeout=30,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, f"CLI 执行失败: {proc.stderr}")
        cli_out = json.loads(proc.stdout)
        self.assertTrue(cli_out["ok"])
        self.assertEqual(cli_out["advance_time"]["virtual_clock"], "2026-11-24T21:00:00+08:00")
        self.assertTrue(snap_path.is_file())
        snap_data = json.loads(snap_path.read_text(encoding="utf-8"))
        self.assertEqual(snap_data["virtual_clock"], "2026-11-24T21:00:00+08:00")


if __name__ == "__main__":
    unittest.main()
