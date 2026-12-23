"""Athena Mock stdio MCP Server 共享纯标准库运行底座与并发安全状态仓储。

提供：
1. ``MCPServer`` / ``ToolError``：优先加载官方 ``mcp`` SDK，缺失时自动回退至纯标准库 JSON-RPC 2.0 实现；
2. ``LockedOverlayStore``：基于 ``fcntl.flock`` 排他/共享锁与同目录临时文件 + ``os.replace`` 原子写回的增量 JSON 叠加层；
3. ``configure_stderr_logging`` / ``resolve_state_path`` / ``call_store`` / ``parse_iso_date`` / ``now_iso`` 等通用工具。
"""

from __future__ import annotations

import asyncio
import fcntl
import inspect
import json
import logging
import os
import sys
import tempfile
import typing
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from datetime import date, datetime, timezone
from pathlib import Path
from typing import Any, cast, get_args, get_origin

try:
    from mcp.server import MCPServer as _SdkMCPServer  # type: ignore[import-not-found]
    from mcp.server.mcpserver.exceptions import ToolError as _SdkToolError  # type: ignore[import-not-found]
except ImportError:
    _SdkMCPServer = None
    _SdkToolError = None

_DEFAULT_PROTOCOL_VERSION = "2025-06-18"
_MODERN_PROTOCOL_VERSION = "2026-07-28"
_SUPPORTED_PROTOCOL_VERSIONS = (
    "2024-11-05",
    "2025-03-26",
    _DEFAULT_PROTOCOL_VERSION,
    "2025-11-25",
    _MODERN_PROTOCOL_VERSION,
)


def _is_modern_request(params: Any) -> bool:
    if not isinstance(params, dict):
        return False
    meta = params.get("_meta")
    return isinstance(meta, dict) and meta.get("io.modelcontextprotocol/protocolVersion") == _MODERN_PROTOCOL_VERSION


class ToolError(Exception):
    """纯标准库兜底 ToolError：向 MCP 调用方透传业务错误码与说明。"""

def _type_name_to_schema(type_name: str) -> dict[str, Any]:
    """将基础类型名或 PEP 604 字符串注解转换为 JSON Schema。"""
    cleaned = type_name.strip()
    if cleaned.startswith("Annotated[") and cleaned.endswith("]"):
        inner = cleaned[len("Annotated[") : -1]
        return _type_name_to_schema(inner.split(",", 1)[0].strip())
    if "|" in cleaned:
        parts = [p.strip() for p in cleaned.split("|") if p.strip()]
        non_none = [p for p in parts if p != "None"]
        has_none = len(non_none) < len(parts)
        if len(non_none) == 1:
            base = _type_name_to_schema(non_none[0])
            return {"anyOf": [base, {"type": "null"}]} if has_none else base
        return {"anyOf": [_type_name_to_schema(p) for p in parts]}
    if cleaned.startswith("Optional[") and cleaned.endswith("]"):
        inner = cleaned[len("Optional[") : -1].strip()
        return {"anyOf": [_type_name_to_schema(inner), {"type": "null"}]}
    mapping: dict[str, dict[str, Any]] = {
        "str": {"type": "string"},
        "int": {"type": "integer"},
        "float": {"type": "number"},
        "bool": {"type": "boolean"},
        "None": {"type": "null"},
        "dict": {"type": "object"},
        "list": {"type": "array"},
    }
    return mapping.get(cleaned, {"type": "string"})

def _annotation_to_schema(annotation: Any) -> dict[str, Any]:
    """将运行时类型注解转换为 JSON Schema。"""
    if annotation is inspect.Parameter.empty:
        return {"type": "string"}
    if isinstance(annotation, str):
        return _type_name_to_schema(annotation)

    origin = get_origin(annotation)
    if origin is not None:
        if getattr(typing, "Annotated", None) is origin:
            args = get_args(annotation)
            if args:
                return _annotation_to_schema(args[0])
        if origin in (dict,):
            return {"type": "object"}
        if origin in (list, tuple, set):
            return {"type": "array"}
        args = get_args(annotation)
        if args:
            non_none = [a for a in args if a is not type(None)]
            has_none = len(non_none) < len(args)
            if len(non_none) == 1:
                base = _annotation_to_schema(non_none[0])
                return {"anyOf": [base, {"type": "null"}]} if has_none else base
            return {"anyOf": [_annotation_to_schema(a) for a in args]}

    if annotation is bool:
        return {"type": "boolean"}
    if annotation is int:
        return {"type": "integer"}
    if annotation is float:
        return {"type": "number"}
    if annotation is str:
        return {"type": "string"}
    if annotation is dict:
        return {"type": "object"}
    if annotation is list:
        return {"type": "array"}
    if annotation is type(None):
        return {"type": "null"}
    return {"type": "string"}

def _merge_schema_overrides(schema: dict[str, Any], override: dict[str, Any]) -> dict[str, Any]:
    """将参数级描述与 enum 等约束合并进按类型注解生成的 Schema。"""
    merged = dict(schema)
    branches = merged.get("anyOf")
    if isinstance(branches, list):
        for key in ("description", "title"):
            if key in override:
                merged[key] = override[key]
        branch_override = {k: v for k, v in override.items() if k not in ("description", "title")}
        new_branches = []
        for branch in branches:
            if isinstance(branch, dict) and branch.get("type") == "null":
                new_branches.append(branch)
            elif isinstance(branch, dict):
                new_branches.append(_merge_schema_overrides(branch, branch_override))
            else:
                new_branches.append(branch)
        merged["anyOf"] = new_branches
        return merged
    for key, value in override.items():
        existing = merged.get(key)
        if key == "items" and isinstance(value, dict) and isinstance(existing, dict):
            merged[key] = _merge_schema_overrides(existing, value)
        elif isinstance(value, dict) and isinstance(existing, dict):
            merged[key] = _merge_schema_overrides(existing, value)
        else:
            merged[key] = value
    return merged

def _build_input_schema(
    fn: Callable[..., Any], parameter_schemas: dict[str, dict[str, Any]] | None = None
) -> dict[str, Any]:
    """基于函数签名与类型注解生成合规 MCP inputSchema。"""
    sig = inspect.signature(fn)
    try:
        hints = typing.get_type_hints(fn, include_extras=True)
    except (TypeError, NameError):
        hints = {}

    properties: dict[str, Any] = {}
    required: list[str] = []
    for param_name, param in sig.parameters.items():
        ann = hints.get(param_name, param.annotation)
        prop_schema = _annotation_to_schema(ann)
        if param.default is inspect.Parameter.empty:
            required.append(param_name)
        else:
            prop_schema["default"] = param.default
        override = (parameter_schemas or {}).get(param_name)
        if override:
            prop_schema = _merge_schema_overrides(prop_schema, override)
        properties[param_name] = prop_schema

    return {
        "type": "object",
        "properties": properties,
        "required": required,
        "additionalProperties": False,
    }

class MCPServer:
    """纯标准库兜底 MCPServer：支持 @tool() 注册与 stdio JSON-RPC 2.0 协议。"""

    def __init__(self, name: str) -> None:
        self.name = name
        self._tools: dict[str, dict[str, Any]] = {}
        self._logger = logging.getLogger(f"athena.mcp.{name}")

    def tool(
        self,
        *,
        parameters: dict[str, dict[str, Any]] | None = None,
        output_schema: dict[str, Any] | None = None,
    ) -> Callable[[Callable[..., Any]], Callable[..., Any]]:
        """注册 MCP 工具函数并提取名称、描述、入参及出参 Schema。"""
        if not isinstance(output_schema, dict) or output_schema.get("type") != "object":
            raise ValueError("MCP tool must declare an object output_schema")

        def decorator(fn: Callable[..., Any]) -> Callable[..., Any]:
            description = inspect.getdoc(fn) or ""
            self._tools[fn.__name__] = {
                "name": fn.__name__,
                "description": description,
                "inputSchema": _build_input_schema(fn, parameters),
                "outputSchema": output_schema,
                "fn": fn,
            }
            return fn

        return decorator

    async def _dispatch_request(self, request: dict[str, Any]) -> dict[str, Any] | None:
        """处理单条 JSON-RPC 2.0 请求；通知类消息返回 None。"""
        req_id = request.get("id")
        method = request.get("method")
        params = request.get("params") or {}

        if req_id is None and "id" not in request:
            return None

        if method == "server/discover":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "resultType": "complete",
                    "supportedVersions": list(_SUPPORTED_PROTOCOL_VERSIONS),
                    "capabilities": {"tools": {}},
                    "_meta": {
                        "io.modelcontextprotocol/serverInfo": {
                            "name": self.name,
                            "version": "1.0.0",
                        }
                    },
                    "ttlMs": 0,
                    "cacheScope": "private",
                },
            }

        if method == "initialize":
            requested_version = params.get("protocolVersion") if isinstance(params, dict) else None
            protocol_version = (
                requested_version if requested_version in _SUPPORTED_PROTOCOL_VERSIONS
                else _DEFAULT_PROTOCOL_VERSION
            )
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "protocolVersion": protocol_version,
                    "capabilities": {"tools": {}},
                    "serverInfo": {"name": self.name, "version": "1.0.0"},
                },
            }

        if method == "ping":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {},
            }

        if method == "tools/list":
            tools_payload = [
                {
                    "name": entry["name"],
                    "description": entry["description"],
                    "inputSchema": entry["inputSchema"],
                    "outputSchema": entry["outputSchema"],
                }
                for entry in self._tools.values()
            ]
            result_obj: dict[str, Any] = {"tools": tools_payload}
            if _is_modern_request(params):
                result_obj["resultType"] = "complete"
                result_obj["ttlMs"] = 0
                result_obj["cacheScope"] = "private"
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": result_obj,
            }

        if method == "tools/call":
            is_modern = _is_modern_request(params)
            tool_name = params.get("name")
            arguments = params.get("arguments") or {}
            entry = self._tools.get(tool_name) if isinstance(tool_name, str) else None
            if entry is None:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "error": {"code": -32602, "message": f"Unknown tool: {tool_name!r}"},
                }
            fn = entry["fn"]
            call_args = dict(arguments) if isinstance(arguments, dict) else {}
            from mcp_servers.auth_core import get_request_operator

            req_op = get_request_operator()
            if req_op and "operator_id" in (entry["inputSchema"].get("properties") or {}):
                provided_op = call_args.get("operator_id")
                if provided_op is None or (isinstance(provided_op, str) and not provided_op.strip()):
                    call_args["operator_id"] = req_op
            try:
                res = await fn(**call_args) if inspect.iscoroutinefunction(fn) else fn(**call_args)
                text = json.dumps(res, ensure_ascii=False)
                result_payload: dict[str, Any] = {"content": [{"type": "text", "text": text}]}
                if isinstance(res, dict):
                    result_payload["structuredContent"] = res
                if is_modern:
                    result_payload["resultType"] = "complete"
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": result_payload,
                }
            except ToolError as exc:
                err_payload: dict[str, Any] = {
                    "content": [{"type": "text", "text": str(exc)}],
                    "isError": True,
                }
                if is_modern:
                    err_payload["resultType"] = "complete"
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": err_payload,
                }
            except Exception as exc:
                self._logger.exception("tool_call_failed tool=%s", tool_name)
                err_payload = {
                    "content": [{"type": "text", "text": f"internal_error: {exc}"}],
                    "isError": True,
                }
                if is_modern:
                    err_payload["resultType"] = "complete"
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": err_payload,
                }

        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "error": {"code": -32601, "message": f"Method not found: {method!r}"},
        }

    async def run_stdio_async(self) -> None:
        """逐行读取 stdin 并向 stdout 输出单行 JSON-RPC 2.0 响应。"""
        while True:
            raw_line = await asyncio.to_thread(sys.stdin.readline)
            if raw_line == "":
                break
            line = raw_line.strip()
            if not line:
                continue
            try:
                request = json.loads(line)
            except json.JSONDecodeError as exc:
                err_resp = {
                    "jsonrpc": "2.0",
                    "id": None,
                    "error": {"code": -32700, "message": f"Parse error: {exc}"},
                }
                sys.stdout.write(json.dumps(err_resp, ensure_ascii=False) + "\n")
                sys.stdout.flush()
                continue

            if not isinstance(request, dict):
                err_resp = {
                    "jsonrpc": "2.0",
                    "id": None,
                    "error": {"code": -32600, "message": "Invalid Request"},
                }
                sys.stdout.write(json.dumps(err_resp, ensure_ascii=False) + "\n")
                sys.stdout.flush()
                continue

            response = await self._dispatch_request(request)
            if response is not None:
                sys.stdout.write(json.dumps(response, ensure_ascii=False) + "\n")
                sys.stdout.flush()

    def run_streamable_http(
        self,
        *,
        host: str = "127.0.0.1",
        port: int = 8000,
        path: str = "/mcp",
        auth_token: str | None = None,
        identity_signing_secret: str,
        identity_timestamp_window_seconds: int = 300,
        tls_cert: str | None = None,
        tls_key: str | None = None,
        max_body_bytes: int = 4 * 1024 * 1024,
        max_workers: int = 16,
    ) -> None:
        """以原生 Streamable HTTP 模式运行当前 MCPServer。"""
        from mcp_servers.streamable_http import StreamableHttpMCPServer

        http_server = StreamableHttpMCPServer(
            routes={path: self},
            host=host,
            port=port,
            auth_token=auth_token,
            identity_signing_secret=identity_signing_secret,
            identity_timestamp_window_seconds=identity_timestamp_window_seconds,
            tls_cert=tls_cert,
            tls_key=tls_key,
            max_body_bytes=max_body_bytes,
            max_workers=max_workers,
            logger=self._logger,
        )
        try:
            http_server.serve_forever()
        finally:
            http_server.server_close()


# 保持自定义纯标准库 MCPServer（支持 parameters 与 output_schema 声明及 structuredContent 返回）
if _SdkToolError is not None:
    ToolError = _SdkToolError


def configure_stderr_logging(logger_name: str, tag: str) -> logging.Logger:
    """将诊断日志严格绑定到 stderr，防止污染 stdout MCP 协议流。"""
    log = logging.getLogger(logger_name)
    handler = logging.StreamHandler(sys.stderr)
    handler.setFormatter(logging.Formatter(f"%(asctime)s %(levelname)s [{tag}] %(message)s"))
    log.handlers.clear()
    log.addHandler(handler)
    log.setLevel(logging.INFO)
    log.propagate = False
    return log


def resolve_state_path(
    cli_state_file: str | None, *, env_var: str, default_dir: str
) -> Path:
    """按 CLI 参数 > 环境变量 > 临时兜底目录顺序解析状态文件路径。"""
    if cli_state_file and cli_state_file.strip():
        return Path(cli_state_file.strip()).expanduser().resolve()
    env_value = os.environ.get(env_var, "").strip()
    if env_value:
        return Path(env_value).expanduser().resolve()
    return (Path(tempfile.gettempdir()) / default_dir / "state.json").resolve()


def call_store(action: Callable[[], dict[str, object]]) -> dict[str, object]:
    """执行仓储业务动作，将业务 ValueError 转译为 MCP ToolError（isError=true）。"""
    try:
        return action()
    except ValueError as error:
        raise ToolError(str(error)) from error


def parse_iso_date(value: str, field_name: str) -> date:
    """严格校验 YYYY-MM-DD 格式日期。"""
    normalized = value.strip()
    if not normalized:
        raise ValueError(f"{field_name}_invalid: {field_name} 不能为空。")
    try:
        return date.fromisoformat(normalized)
    except ValueError as error:
        raise ValueError(
            f"{field_name}_invalid: 日期格式须为 YYYY-MM-DD（收到 {value!r}）。"
        ) from error


def now_iso() -> str:
    """返回标准 UTC ISO 时间戳。"""
    return datetime.now(tz=timezone.utc).isoformat()  # noqa: UP017


class LockedOverlayStore:
    """基于文件锁与原子写回的 JSON 状态叠加层基类。"""

    def __init__(
        self,
        state_path: Path,
        empty_overlay_factory: Callable[[], dict[str, object]],
        corrupted_error_code: str,
    ) -> None:
        self._state_path = state_path.expanduser().resolve()
        self._lock_path = self._state_path.with_name(f"{self._state_path.name}.lock")
        self._empty_overlay_factory = empty_overlay_factory
        self._corrupted_error_code = corrupted_error_code

    @property
    def state_path(self) -> Path:
        return self._state_path

    @contextmanager
    def locked(self, *, exclusive: bool) -> Iterator[None]:
        """对同级锁文件施加 flock 共享锁或排他锁。"""
        self._state_path.parent.mkdir(parents=True, exist_ok=True)
        lock_mode = fcntl.LOCK_EX if exclusive else fcntl.LOCK_SH
        with self._lock_path.open("a+b") as lock_file:
            fcntl.flock(lock_file.fileno(), lock_mode)
            try:
                yield
            finally:
                fcntl.flock(lock_file.fileno(), fcntl.LOCK_UN)

    def read_overlay_unlocked(self) -> dict[str, object]:
        """在已持锁状态下读取叠加层 JSON；不存在时返回空叠加结构。"""
        if not self._state_path.is_file():
            return self._empty_overlay_factory()
        raw_text = self._state_path.read_text(encoding="utf-8").strip()
        if not raw_text:
            return self._empty_overlay_factory()
        parsed = json.loads(raw_text)
        if not isinstance(parsed, dict):
            raise ValueError(self._corrupted_error_code)
        overlay = self._empty_overlay_factory()
        overlay.update(cast(dict[str, object], parsed))
        return overlay

    def write_overlay_unlocked(self, overlay: dict[str, object]) -> None:
        """在已持排他锁状态下以临时文件 + os.replace 原子写回 JSON。"""
        self._state_path.parent.mkdir(parents=True, exist_ok=True)
        encoded = json.dumps(overlay, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
        tmp_path: Path | None = None
        try:
            with tempfile.NamedTemporaryFile(
                mode="w",
                encoding="utf-8",
                dir=self._state_path.parent,
                prefix=f".{self._state_path.name}.",
                suffix=".tmp",
                delete=False,
            ) as tmp_file:
                tmp_path = Path(tmp_file.name)
                tmp_file.write(encoded)
                tmp_file.flush()
                os.fsync(tmp_file.fileno())
            os.replace(tmp_path, self._state_path)
            tmp_path = None
        finally:
            if tmp_path is not None and tmp_path.exists():
                tmp_path.unlink(missing_ok=True)

    def reset_state(self, *, baseline_date: str) -> dict[str, object]:
        """清空叠加状态并重置为基线快照。"""
        with self.locked(exclusive=True):
            self.write_overlay_unlocked(self._empty_overlay_factory())
        return {
            "status": "reset",
            "state_file": str(self._state_path),
            "baseline_date": baseline_date,
        }


__all__ = [
    "LockedOverlayStore",
    "MCPServer",
    "StreamableHttpMCPServer",
    "ToolError",
    "call_store",
    "configure_stderr_logging",
    "now_iso",
    "parse_iso_date",
    "resolve_state_path",
]


def __getattr__(name: str) -> Any:
    if name == "StreamableHttpMCPServer":
        from mcp_servers.streamable_http import StreamableHttpMCPServer

        return StreamableHttpMCPServer
    raise AttributeError(f"module {__name__!r} has no attribute {name!r}")
