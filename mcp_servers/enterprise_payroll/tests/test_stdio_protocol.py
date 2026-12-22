"""真实 stdio 子进程 JSON-RPC 2.0 协议契约测试。"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from mcp_servers.enterprise_payroll.vocab import COMP_TOOL_NAMES, TOOL_NAMES


class StdioProtocolTest(unittest.TestCase):
    def test_stdio_initialize_list_and_call(self) -> None:
        repo_root = Path(__file__).resolve().parents[3]
        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "stdio_payroll.db"
            proc = subprocess.Popen(
                [
                    sys.executable,
                    "-m",
                    "mcp_servers.enterprise_payroll.mcp_server",
                    "--profile",
                    "payroll_audit",
                    "--state-file",
                    str(db_path),
                    "--bound-operator",
                    "P9001",
                ],
                cwd=str(repo_root),
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
            )
            try:
                assert proc.stdin is not None and proc.stdout is not None

                def _rpc(msg: dict) -> dict:
                    proc.stdin.write(json.dumps(msg, ensure_ascii=False) + "\n")
                    proc.stdin.flush()
                    line = proc.stdout.readline()
                    self.assertTrue(line, "stdio server returned empty line")
                    return json.loads(line)

                init = _rpc(
                    {
                        "jsonrpc": "2.0",
                        "id": 1,
                        "method": "initialize",
                        "params": {
                            "protocolVersion": "2025-06-18",
                            "capabilities": {},
                            "clientInfo": {"name": "test-client", "version": "1.0.0"},
                        },
                    }
                )
                self.assertIn("result", init)

                discover_resp = _rpc(
                    {
                        "jsonrpc": "2.0",
                        "id": 9,
                        "method": "server/discover",
                        "params": {
                            "_meta": {"io.modelcontextprotocol/protocolVersion": "2026-07-28"}
                        },
                    }
                )
                self.assertEqual(discover_resp["result"]["resultType"], "complete")
                self.assertIn("2026-07-28", discover_resp["result"]["supportedVersions"])

                ping_resp = _rpc({"jsonrpc": "2.0", "id": 5, "method": "ping"})
                self.assertNotIn("error", ping_resp)
                self.assertEqual(ping_resp.get("result"), {})

                tools_resp = _rpc({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
                tools = tools_resp["result"]["tools"]
                self.assertEqual(len(tools), 8)
                self.assertEqual({t["name"] for t in tools}, set(TOOL_NAMES))
                for t in tools:
                    self.assertEqual(t["inputSchema"]["type"], "object")
                    self.assertIs(t["inputSchema"].get("additionalProperties"), False)
                    self.assertEqual(t["outputSchema"]["type"], "object")

                ok_call = _rpc(
                    {
                        "jsonrpc": "2.0",
                        "id": 3,
                        "method": "tools/call",
                        "params": {
                            "name": "pay_list_variance_alerts",
                            "arguments": {
                                "operator_id": "P9001",
                                "run_id": "RUN-2026-12-HQ",
                                "severity": "HIGH",
                            },
                        },
                    }
                )
                self.assertFalse(ok_call["result"].get("isError", False))
                payload = json.loads(ok_call["result"]["content"][0]["text"])
                self.assertEqual(payload["total"], 6)

                denied_call = _rpc(
                    {
                        "jsonrpc": "2.0",
                        "id": 4,
                        "method": "tools/call",
                        "params": {
                            "name": "pay_list_runs_and_scopes",
                            "arguments": {"operator_id": "P9002"},
                        },
                    }
                )
                self.assertTrue(denied_call["result"].get("isError", False))
                err_text = denied_call["result"]["content"][0]["text"]
                self.assertIn("OPERATOR_MISMATCH", err_text)
            finally:
                proc.terminate()
                proc.wait(timeout=5)

    def test_stdio_comp_analytics_profile(self) -> None:
        repo_root = Path(__file__).resolve().parents[3]
        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "stdio_comp.db"
            proc = subprocess.Popen(
                [
                    sys.executable,
                    "-m",
                    "mcp_servers.enterprise_payroll.mcp_server",
                    "--profile",
                    "comp_analytics",
                    "--state-file",
                    str(db_path),
                    "--bound-operator",
                    "P9008",
                ],
                cwd=str(repo_root),
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
            )
            try:
                assert proc.stdin is not None and proc.stdout is not None

                def _rpc(msg: dict) -> dict:
                    proc.stdin.write(json.dumps(msg, ensure_ascii=False) + "\n")
                    proc.stdin.flush()
                    line = proc.stdout.readline()
                    self.assertTrue(line, "stdio server returned empty line")
                    return json.loads(line)

                _rpc(
                    {
                        "jsonrpc": "2.0",
                        "id": 1,
                        "method": "initialize",
                        "params": {
                            "protocolVersion": "2025-06-18",
                            "capabilities": {},
                            "clientInfo": {"name": "test-client", "version": "1.0.0"},
                        },
                    }
                )
                tools = _rpc({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})["result"]["tools"]
                self.assertEqual(len(tools), 7)
                self.assertEqual({t["name"] for t in tools}, set(COMP_TOOL_NAMES))
                for t in tools:
                    self.assertIs(t["inputSchema"].get("additionalProperties"), False)

                ok_call = _rpc(
                    {
                        "jsonrpc": "2.0",
                        "id": 3,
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
                    }
                )
                self.assertFalse(ok_call["result"].get("isError", False))
                payload = json.loads(ok_call["result"]["content"][0]["text"])
                self.assertEqual(payload["summary"]["variance_yuan"], 60000.0)
            finally:
                proc.terminate()
                proc.wait(timeout=5)


if __name__ == "__main__":
    unittest.main()
