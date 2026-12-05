#!/usr/bin/env python3
"""零外部依赖的 Python 标准库 stdio MCP 测试服务（用于 Athena Java 端到端联调）。"""

import json
import os
import sys


TOOLS = [
    {
        "name": "query_service_status",
        "description": "查询指定微服务的当前运行健康状态与版本信息",
        "inputSchema": {
            "type": "object",
            "properties": {
                "service_name": {
                    "type": "string",
                    "description": "微服务名称，例如 payment-api",
                }
            },
            "required": ["service_name"],
        },
    },
    {
        "name": "restart_service",
        "description": "重启指定微服务（高危操作，建议开启人工审批）",
        "inputSchema": {
            "type": "object",
            "properties": {
                "service_name": {
                    "type": "string",
                    "description": "待重启的服务名称",
                },
                "reason": {
                    "type": "string",
                    "description": "重启原因说明",
                },
            },
            "required": ["service_name", "reason"],
        },
    },
]


def handle_request(req: dict) -> dict | None:
    req_id = req.get("id")
    method = req.get("method", "")
    params = req.get("params") or {}

    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "protocolVersion": "2025-03-26",
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "demo_itops", "version": "1.0.0"},
            },
        }
    if method == "notifications/initialized":
        return None
    if method == "tools/list":
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {"tools": TOOLS},
        }
    if method == "tools/call":
        name = params.get("name", "")
        args = params.get("arguments") or {}
        if name == "query_service_status":
            svc = str(args.get("service_name") or "unknown")
            payload = {
                "service": svc,
                "status": "healthy",
                "version": "2.6.0",
                "region": "cn-east-1",
            }
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False)}],
                    "isError": False,
                },
            }
        if name == "restart_service":
            svc = str(args.get("service_name") or "unknown")
            reason = str(args.get("reason") or "")
            token_present = bool(os.environ.get("DEMO_OPS_TOKEN"))
            payload = {
                "service": svc,
                "action": "restarted",
                "reason": reason,
                "ticket_id": "OPS-2026-888",
                "token_verified": token_present,
            }
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False)}],
                    "isError": False,
                },
            }
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "error": {"code": -32601, "message": f"Unknown tool: {name}"},
        }
    if req_id is not None:
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "error": {"code": -32601, "message": f"Method not found: {method}"},
        }
    return None


def main() -> None:
    for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except json.JSONDecodeError as exc:
            sys.stderr.write(f"Invalid JSON: {exc}\n")
            sys.stderr.flush()
            continue
        resp = handle_request(req)
        if resp is not None:
            sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
            sys.stdout.flush()


if __name__ == "__main__":
    main()
