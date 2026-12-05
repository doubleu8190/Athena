"""MCP 异步传输客户端（对应 McpTransportClient.java，支持 Streamable HTTP/SSE 与 stdio 子进程）。"""

from __future__ import annotations

import asyncio
import json
import os
import time
from collections.abc import Mapping
from dataclasses import dataclass, field
from typing import Any

import httpx
from config.http_client_config import HttpClientConfig

MCP_PROTOCOL_VERSION = "2025-03-26"
MAX_RESPONSE_BYTES = 2 * 1024 * 1024
MAX_DISCOVERY_PAGES = 100
MAX_DISCOVERED_TOOLS = 200

# 仅保留启动子进程所需的最小安全基础环境变量，严禁透传 ATHENA_* 等宿主密钥
_SAFE_BASE_ENV_KEYS = frozenset(
    {
        "PATH",
        "HOME",
        "USER",
        "LOGNAME",
        "LANG",
        "LC_ALL",
        "LC_CTYPE",
        "TERM",
        "TMPDIR",
        "TEMP",
        "TMP",
        "SYSTEMROOT",
    }
)


@dataclass(frozen=True, slots=True)
class McpToolCallResult:
    ok: bool
    code: str
    message: str
    text: str = ""
    structured: Any = None
    truncated: bool = False
    extra: dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True, slots=True)
class McpDiscoveredTool:
    remote_name: str
    description: str | None = None
    input_schema: dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True, slots=True)
class McpToolDiscoveryResult:
    ok: bool
    code: str
    message: str
    tools: list[McpDiscoveredTool] = field(default_factory=list)


def _build_stdio_environment(secret_env: Mapping[str, str] | None) -> dict[str, str]:
    """清洗子进程环境变量：仅保留安全基础变量与显式配置的服务器 secret_env。"""
    cleaned: dict[str, str] = {}
    for key in _SAFE_BASE_ENV_KEYS:
        val = os.environ.get(key)
        if val is not None and "\x00" not in val:
            cleaned[key] = val

    if secret_env:
        for k, v in secret_env.items():
            if not k or "=" in k or "\x00" in k or v is None or "\x00" in v:
                raise ValueError("mcp_stdio_environment_invalid")
            cleaned[k] = v
    return cleaned


def _parse_sse_first_json_rpc(raw_bytes: bytes) -> dict[str, Any]:
    """解析 text/event-stream 响应流，提取首个有效 JSON-RPC data 事件。"""
    if len(raw_bytes) > MAX_RESPONSE_BYTES:
        raise ValueError("mcp_response_too_large")
    text = raw_bytes.decode("utf-8", errors="replace")
    data_lines: list[str] = []
    for raw_line in text.splitlines():
        line = raw_line.rstrip("\r")
        if not line:
            if data_lines:
                payload = "\n".join(data_lines).strip()
                data_lines.clear()
                if payload:
                    parsed = json.loads(payload)
                    if isinstance(parsed, dict):
                        return parsed
            continue
        if line.startswith(":"):
            continue
        if line.startswith("data:"):
            data_lines.append(line[5:].lstrip(" "))

    if data_lines:
        payload = "\n".join(data_lines).strip()
        if payload:
            parsed = json.loads(payload)
            if isinstance(parsed, dict):
                return parsed
    raise ValueError("mcp_sse_empty")


def _extract_http_json_rpc(resp: httpx.Response) -> dict[str, Any]:
    """支持 application/json 与 text/event-stream 双格式 JSON-RPC 响应解析。"""
    content = resp.content or b""
    if len(content) > MAX_RESPONSE_BYTES:
        raise ValueError("mcp_response_too_large")
    content_type = (resp.headers.get("Content-Type") or "application/json").lower()
    if "text/event-stream" in content_type:
        return _parse_sse_first_json_rpc(content)
    parsed = resp.json()
    if not isinstance(parsed, dict):
        raise ValueError("mcp_jsonrpc_invalid")
    return parsed


def _map_http_error_code(status_code: int) -> str:
    if 300 <= status_code < 400:
        return "mcp_redirect_rejected"
    if status_code in (401, 403):
        return "mcp_access_denied"
    return "mcp_http_error"


async def _terminate_subprocess(proc: asyncio.subprocess.Process) -> None:
    """超时或异常退出时安全终止并回收子进程，防止僵尸进程残留。"""
    if proc.stdin is not None and not proc.stdin.is_closing():
        try:
            proc.stdin.close()
        except Exception:
            pass
    if proc.returncode is None:
        try:
            proc.terminate()
            await asyncio.wait_for(proc.wait(), timeout=1.0)
        except TimeoutError:
            proc.kill()
            await proc.wait()
        except ProcessLookupError:
            pass
    else:
        await proc.wait()


async def _read_jsonrpc_response(
    stdout: asyncio.StreamReader,
    expected_id: int,
    deadline: float,
) -> dict[str, Any]:
    """从 stdio stdout 按行读取 JSON-RPC 2.0 响应，跳过通知与非 JSON 调试输出。"""
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("mcp_stdio_timeout")
        raw_line = await asyncio.wait_for(stdout.readline(), timeout=remaining)
        if not raw_line:
            raise EOFError("mcp_stdio_eof")
        line = raw_line.decode("utf-8", errors="replace").strip()
        if not line:
            continue
        try:
            parsed = json.loads(line)
        except json.JSONDecodeError:
            continue
        if isinstance(parsed, dict) and parsed.get("id") == expected_id:
            return parsed


class McpTransportClient:
    """支持 Streamable HTTP（JSON/SSE + 会话握手）与 stdio JSON-RPC 2.0 的 MCP 客户端。"""

    @staticmethod
    def _build_base_http_headers(
        extra_headers: Mapping[str, str] | None,
        session_id: str | None = None,
    ) -> dict[str, str]:
        merged = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "MCP-Protocol-Version": MCP_PROTOCOL_VERSION,
        }
        if session_id:
            merged["Mcp-Session-Id"] = session_id
        if extra_headers:
            merged.update(extra_headers)
        return merged

    async def _post_http_rpc(
        self,
        client: Any,
        endpoint_url: str,
        payload: dict[str, Any],
        *,
        headers: Mapping[str, str] | None = None,
        session_id: str | None = None,
        expect_response: bool = True,
    ) -> tuple[dict[str, Any] | None, str | None, str | None]:
        """发送单次 Streamable HTTP JSON-RPC 请求并返回 (body, next_session_id, error_code)。"""
        req_headers = self._build_base_http_headers(headers, session_id)
        resp = await client.post(endpoint_url, headers=req_headers, json=payload)
        if resp.status_code < 200 or resp.status_code >= 300:
            return None, session_id, _map_http_error_code(resp.status_code)

        next_session_id = resp.headers.get("Mcp-Session-Id") or session_id
        if not expect_response and not resp.content:
            return None, next_session_id, None
        data = _extract_http_json_rpc(resp)
        return data, next_session_id, None

    async def _initialize_http_session(
        self,
        client: Any,
        endpoint_url: str,
        headers: Mapping[str, str] | None,
    ) -> tuple[str | None, str | None, str]:
        """执行 Streamable HTTP initialize 与 notifications/initialized 握手。"""
        init_payload = {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {
                "protocolVersion": MCP_PROTOCOL_VERSION,
                "capabilities": {},
                "clientInfo": {"name": "athena-python", "version": "2.0.0"},
            },
        }
        data, session_id, err_code = await self._post_http_rpc(
            client, endpoint_url, init_payload, headers=headers, expect_response=True
        )
        if err_code is not None or data is None:
            return None, err_code or "mcp_http_error", "MCP initialize 握手失败。"
        if "error" in data and data["error"] is not None:
            return (
                None,
                "mcp_remote_error",
                str(data["error"].get("message", "mcp_initialize_error")),
            )

        # 发送 notifications/initialized 通知，透传 Mcp-Session-Id，允许服务端返回 202/204 空响应
        notif_payload = {
            "jsonrpc": "2.0",
            "method": "notifications/initialized",
            "params": {},
        }
        _, next_session_id, notif_err = await self._post_http_rpc(
            client,
            endpoint_url,
            notif_payload,
            headers=headers,
            session_id=session_id,
            expect_response=False,
        )
        if notif_err is not None:
            return None, notif_err, "MCP initialized 通知失败。"
        return next_session_id, None, ""

    async def call_http(
        self,
        endpoint_url: str,
        tool_name: str,
        arguments: Mapping[str, Any],
        *,
        headers: Mapping[str, str] | None = None,
        timeout_seconds: float = 30.0,
    ) -> McpToolCallResult:
        """通过 Streamable HTTP (JSON/SSE) 执行 initialize 握手并调用远程工具。"""
        try:
            async with HttpClientConfig.create_async_client(
                timeout_seconds=timeout_seconds
            ) as client:
                session_id, err_code, err_msg = await self._initialize_http_session(
                    client, endpoint_url, headers
                )
                if err_code is not None:
                    return McpToolCallResult(ok=False, code=err_code, message=err_msg)

                payload = {
                    "jsonrpc": "2.0",
                    "id": 2,
                    "method": "tools/call",
                    "params": {"name": tool_name, "arguments": dict(arguments)},
                }
                data, _, call_err = await self._post_http_rpc(
                    client,
                    endpoint_url,
                    payload,
                    headers=headers,
                    session_id=session_id,
                    expect_response=True,
                )
                if call_err is not None or data is None:
                    return McpToolCallResult(
                        ok=False, code=call_err or "mcp_http_error", message="MCP HTTP 调用失败。"
                    )
                return self._build_call_result(data)
        except (TimeoutError, httpx.TimeoutException):
            return McpToolCallResult(ok=False, code="mcp_timeout", message="MCP 调用超时。")
        except Exception as exc:
            return McpToolCallResult(
                ok=False, code="mcp_transport_error", message=type(exc).__name__
            )

    async def call_stdio(
        self,
        command: str,
        args: list[str],
        tool_name: str,
        arguments: Mapping[str, Any],
        *,
        env: Mapping[str, str] | None = None,
        timeout_seconds: float = 30.0,
    ) -> McpToolCallResult:
        """通过 stdio 子进程执行标准 MCP 握手流程并调用远程工具。"""
        try:
            proc_env = _build_stdio_environment(env)
        except ValueError as exc:
            return McpToolCallResult(
                ok=False, code="mcp_stdio_environment_invalid", message=str(exc)
            )

        proc = await asyncio.create_subprocess_exec(
            command,
            *args,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            env=proc_env,
        )
        deadline = time.monotonic() + timeout_seconds
        try:
            assert proc.stdin is not None and proc.stdout is not None
            await self._stdio_handshake(proc.stdin, proc.stdout, deadline)

            call_msg = json.dumps(
                {
                    "jsonrpc": "2.0",
                    "id": 2,
                    "method": "tools/call",
                    "params": {"name": tool_name, "arguments": dict(arguments)},
                }
            )
            proc.stdin.write(f"{call_msg}\n".encode())
            await proc.stdin.drain()
            parsed = await _read_jsonrpc_response(proc.stdout, 2, deadline)
            return self._build_call_result(parsed)
        except TimeoutError:
            return McpToolCallResult(ok=False, code="mcp_timeout", message="MCP stdio 调用超时。")
        except EOFError:
            return McpToolCallResult(
                ok=False, code="mcp_protocol_error", message="MCP stdio 子进程提前关闭输出流。"
            )
        except Exception as exc:
            return McpToolCallResult(
                ok=False, code="mcp_transport_error", message=type(exc).__name__
            )
        finally:
            await _terminate_subprocess(proc)

    async def list_tools_http(
        self,
        endpoint_url: str,
        *,
        headers: Mapping[str, str] | None = None,
        timeout_seconds: float = 30.0,
    ) -> McpToolDiscoveryResult:
        """通过 Streamable HTTP JSON-RPC 2.0 握手并分页拉取 tools/list 发现远程工具。"""
        try:
            async with HttpClientConfig.create_async_client(
                timeout_seconds=timeout_seconds
            ) as client:
                session_id, err_code, err_msg = await self._initialize_http_session(
                    client, endpoint_url, headers
                )
                if err_code is not None:
                    return McpToolDiscoveryResult(ok=False, code=err_code, message=err_msg)

                discovered: list[McpDiscoveredTool] = []
                cursor: str | None = None
                seen_cursors: set[str] = set()
                for page in range(MAX_DISCOVERY_PAGES):
                    params: dict[str, Any] = {"cursor": cursor} if cursor is not None else {}
                    payload = {
                        "jsonrpc": "2.0",
                        "id": 2 + page,
                        "method": "tools/list",
                        "params": params,
                    }
                    data, session_id, list_err = await self._post_http_rpc(
                        client,
                        endpoint_url,
                        payload,
                        headers=headers,
                        session_id=session_id,
                        expect_response=True,
                    )
                    if list_err is not None or data is None:
                        return McpToolDiscoveryResult(
                            ok=False,
                            code=list_err or "mcp_http_error",
                            message="MCP tools/list 请求失败。",
                        )
                    if "error" in data and data["error"] is not None:
                        return McpToolDiscoveryResult(
                            ok=False,
                            code="mcp_remote_error",
                            message=str(data["error"].get("message", "mcp_error")),
                        )
                    result = data.get("result") or {}
                    discovered.extend(self._parse_discovered_tools(result.get("tools") or []))
                    if len(discovered) > MAX_DISCOVERED_TOOLS:
                        return McpToolDiscoveryResult(
                            ok=False,
                            code="mcp_discovery_tool_limit",
                            message="发现工具数超出上限。",
                        )
                    next_cursor = result.get("nextCursor")
                    if not next_cursor:
                        return McpToolDiscoveryResult(
                            ok=True, code="mcp_ok", message="ok", tools=discovered
                        )
                    if not isinstance(next_cursor, str) or next_cursor in seen_cursors:
                        return McpToolDiscoveryResult(
                            ok=False, code="mcp_discovery_cursor_loop", message="分页游标循环。"
                        )
                    seen_cursors.add(next_cursor)
                    cursor = next_cursor
                return McpToolDiscoveryResult(
                    ok=False, code="mcp_discovery_page_limit", message="工具分页超出上限。"
                )
        except (TimeoutError, httpx.TimeoutException):
            return McpToolDiscoveryResult(ok=False, code="mcp_timeout", message="MCP 发现超时。")
        except Exception as exc:
            return McpToolDiscoveryResult(
                ok=False, code="mcp_transport_error", message=type(exc).__name__
            )

    async def list_tools_stdio(
        self,
        command: str,
        args: list[str],
        *,
        env: Mapping[str, str] | None = None,
        timeout_seconds: float = 30.0,
    ) -> McpToolDiscoveryResult:
        """通过 stdio JSON-RPC 2.0 完成握手并发送 tools/list 发现本地子进程工具。"""
        try:
            proc_env = _build_stdio_environment(env)
        except ValueError as exc:
            return McpToolDiscoveryResult(
                ok=False, code="mcp_stdio_environment_invalid", message=str(exc)
            )

        proc = await asyncio.create_subprocess_exec(
            command,
            *args,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            env=proc_env,
        )
        deadline = time.monotonic() + timeout_seconds
        try:
            assert proc.stdin is not None and proc.stdout is not None
            await self._stdio_handshake(proc.stdin, proc.stdout, deadline)

            list_msg = json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}})
            proc.stdin.write(f"{list_msg}\n".encode())
            await proc.stdin.drain()
            parsed = await _read_jsonrpc_response(proc.stdout, 2, deadline)
            if "error" in parsed and parsed["error"] is not None:
                return McpToolDiscoveryResult(
                    ok=False,
                    code="mcp_remote_error",
                    message=str(parsed["error"].get("message", "mcp_error")),
                )
            result = parsed.get("result") or {}
            return McpToolDiscoveryResult(
                ok=True,
                code="mcp_ok",
                message="ok",
                tools=self._parse_discovered_tools(result.get("tools") or []),
            )
        except TimeoutError:
            return McpToolDiscoveryResult(
                ok=False, code="mcp_timeout", message="MCP stdio 发现超时。"
            )
        except EOFError:
            return McpToolDiscoveryResult(
                ok=False, code="mcp_protocol_error", message="未收到有效的 tools/list 响应。"
            )
        except Exception as exc:
            return McpToolDiscoveryResult(
                ok=False, code="mcp_transport_error", message=type(exc).__name__
            )
        finally:
            await _terminate_subprocess(proc)

    @staticmethod
    async def _stdio_handshake(
        stdin: asyncio.StreamWriter,
        stdout: asyncio.StreamReader,
        deadline: float,
    ) -> None:
        """执行标准 stdio MCP 握手：initialize -> 等待响应 -> notifications/initialized。"""
        init_msg = json.dumps(
            {
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {
                    "protocolVersion": MCP_PROTOCOL_VERSION,
                    "capabilities": {},
                    "clientInfo": {"name": "athena-python", "version": "2.0.0"},
                },
            }
        )
        stdin.write(f"{init_msg}\n".encode())
        await stdin.drain()
        init_resp = await _read_jsonrpc_response(stdout, 1, deadline)
        if "error" in init_resp and init_resp["error"] is not None:
            raise RuntimeError(str(init_resp["error"].get("message", "mcp_initialize_error")))

        notif_msg = json.dumps(
            {"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}}
        )
        stdin.write(f"{notif_msg}\n".encode())
        await stdin.drain()

    @staticmethod
    def _build_call_result(data: dict[str, Any]) -> McpToolCallResult:
        if "error" in data and data["error"] is not None:
            return McpToolCallResult(
                ok=False,
                code="mcp_remote_error",
                message=str(data["error"].get("message", "mcp_error")),
            )
        result = data.get("result") or {}
        content_items = result.get("content") or []
        text_parts = [
            str(item.get("text", ""))
            for item in content_items
            if isinstance(item, dict) and item.get("type") == "text"
        ]
        is_error = bool(result.get("isError", False))
        return McpToolCallResult(
            ok=not is_error,
            code="mcp_ok" if not is_error else "mcp_tool_error",
            message="ok",
            text="\n".join(text_parts),
            structured=result.get("structuredContent"),
        )

    @staticmethod
    def _parse_discovered_tools(raw_tools: Any) -> list[McpDiscoveredTool]:
        if not isinstance(raw_tools, list):
            return []
        items: list[McpDiscoveredTool] = []
        for item in raw_tools:
            if not isinstance(item, dict):
                continue
            name = item.get("name")
            if not isinstance(name, str) or not name.strip():
                continue
            desc = item.get("description")
            schema = item.get("inputSchema")
            items.append(
                McpDiscoveredTool(
                    remote_name=name.strip(),
                    description=desc if isinstance(desc, str) else None,
                    input_schema=schema if isinstance(schema, dict) else {},
                )
            )
        return items
