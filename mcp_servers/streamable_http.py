"""纯标准库 MCP Streamable HTTP 传输层（兼容 2024-11-05 ~ 2026-07-28）。"""

from __future__ import annotations

import asyncio
import hmac
import json
import logging
import ssl
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, HTTPServer
from typing import TYPE_CHECKING, Any
from urllib.parse import urlsplit

from mcp_servers.auth_core import (
    DEFAULT_TIMESTAMP_WINDOW_SECONDS,
    HEADER_IDEMPOTENCY_KEY,
    HEADER_OPERATOR_ID,
    HEADER_SIGNATURE,
    HEADER_TIMESTAMP,
    SignatureVerificationError,
    reset_request_idempotency_key,
    reset_request_operator,
    set_request_idempotency_key,
    set_request_operator,
    verify_operator_signature,
)

if TYPE_CHECKING:
    from mcp_servers.common import MCPServer


@dataclass(frozen=True)
class _SessionState:
    route_path: str
    protocol_version: str


def normalize_route_path(raw_path: str) -> str:
    """规范化 HTTP 端点路径：确保以 / 开头并移除尾部多余 /（根路径除外）。"""
    stripped = (raw_path or "").strip()
    if not stripped:
        return "/"
    if not stripped.startswith("/"):
        stripped = "/" + stripped
    if len(stripped) > 1:
        stripped = stripped.rstrip("/") or "/"
    return stripped


def _parse_media_type(content_type: str | None) -> str:
    if not content_type:
        return ""
    return content_type.split(";", 1)[0].strip().lower()


def _parse_accept_tokens(accept_header: str | None) -> set[str]:
    if not accept_header:
        return set()
    tokens: set[str] = set()
    for part in accept_header.split(","):
        media = part.split(";", 1)[0].strip().lower()
        if media:
            tokens.add(media)
    return tokens


def _accepts_mcp_response(accept_tokens: set[str]) -> bool:
    if not accept_tokens:
        return True
    allowed = {
        "application/json",
        "text/event-stream",
        "*/*",
        "application/*",
        "text/*",
    }
    return bool(accept_tokens.intersection(allowed))


def _prefers_sse_only(accept_tokens: set[str]) -> bool:
    if not accept_tokens:
        return False
    has_sse = "text/event-stream" in accept_tokens
    has_json = (
        "application/json" in accept_tokens
        or "application/*" in accept_tokens
        or "*/*" in accept_tokens
    )
    return has_sse and not has_json


def _jsonrpc_error(req_id: Any, code: int, message: str) -> dict[str, Any]:
    return {
        "jsonrpc": "2.0",
        "id": req_id,
        "error": {"code": code, "message": message},
    }


def _dispatch_message(
    server: MCPServer, request: dict[str, Any]
) -> dict[str, Any] | None:
    return asyncio.run(server._dispatch_request(request))


class _PooledHTTPServer(HTTPServer):
    """基于固定线程池复用工作线程的 HTTPServer，避免每请求销毁线程造成 SQLite 连接泄漏。"""

    allow_reuse_address = True
    daemon_threads = True

    def __init__(
        self,
        server_address: tuple[str, int],
        request_handler_class: type[BaseHTTPRequestHandler],
        *,
        max_workers: int,
    ) -> None:
        self._executor = ThreadPoolExecutor(
            max_workers=max_workers,
            thread_name_prefix="mcp-http-worker",
        )
        super().__init__(server_address, request_handler_class)

    def process_request(self, request: Any, client_address: Any) -> None:
        self._executor.submit(self._process_request_worker, request, client_address)

    def _process_request_worker(self, request: Any, client_address: Any) -> None:
        try:
            self.finish_request(request, client_address)
        except Exception:
            self.handle_error(request, client_address)
        finally:
            self.shutdown_request(request)

    def server_close(self) -> None:
        super().server_close()
        self._executor.shutdown(wait=True, cancel_futures=False)


class StreamableHttpMCPServer:
    """将单个或多个 MCPServer 实例挂载到原生 Streamable HTTP 端点。"""

    def __init__(
        self,
        *,
        routes: dict[str, MCPServer],
        host: str,
        port: int,
        auth_token: str | None,
        identity_signing_secret: str,
        identity_timestamp_window_seconds: int = DEFAULT_TIMESTAMP_WINDOW_SECONDS,
        tls_cert: str | None,
        tls_key: str | None,
        max_body_bytes: int,
        max_workers: int,
        logger: logging.Logger,
    ) -> None:
        if not routes:
            raise ValueError("routes 不能为空")
        if max_body_bytes <= 0:
            raise ValueError("max_body_bytes 须大于 0")
        if max_workers <= 0:
            raise ValueError("max_workers 须大于 0")
        if not identity_signing_secret or not identity_signing_secret.strip():
            raise ValueError("identity_signing_secret 不能为空")
        if identity_timestamp_window_seconds <= 0:
            raise ValueError("identity_timestamp_window_seconds 须大于 0")
        if bool(tls_cert) != bool(tls_key):
            raise ValueError("tls_cert 与 tls_key 须同时提供")

        normalized_routes: dict[str, MCPServer] = {}
        for raw_path, srv in routes.items():
            path = normalize_route_path(raw_path)
            if path == "/healthz":
                raise ValueError("端点路径不能使用保留路径 /healthz")
            normalized_routes[path] = srv

        self._routes = normalized_routes
        self._auth_token = auth_token if auth_token else None
        self._identity_signing_secret = identity_signing_secret.strip()
        self._identity_timestamp_window_seconds = identity_timestamp_window_seconds
        self._max_body_bytes = max_body_bytes
        self._logger = logger
        self._sessions_lock = threading.Lock()
        self._sessions: dict[str, _SessionState] = {}

        handler_cls = self._build_handler_class()
        self._httpd = _PooledHTTPServer(
            (host, port),
            handler_cls,
            max_workers=max_workers,
        )
        if tls_cert and tls_key:
            ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ssl_ctx.load_cert_chain(certfile=tls_cert, keyfile=tls_key)
            self._httpd.socket = ssl_ctx.wrap_socket(
                self._httpd.socket, server_side=True
            )

    @property
    def routes(self) -> dict[str, MCPServer]:
        return dict(self._routes)

    @property
    def server_address(self) -> tuple[str, int]:
        addr = self._httpd.server_address
        return (str(addr[0]), int(addr[1]))

    def serve_forever(self) -> None:
        self._httpd.serve_forever()

    def shutdown(self) -> None:
        self._httpd.shutdown()

    def server_close(self) -> None:
        self._httpd.server_close()

    def _create_session(self, route_path: str, protocol_version: str) -> str:
        session_id = uuid.uuid4().hex
        with self._sessions_lock:
            self._sessions[session_id] = _SessionState(
                route_path=route_path,
                protocol_version=protocol_version,
            )
        return session_id

    def _get_session(self, session_id: str, route_path: str) -> _SessionState | None:
        with self._sessions_lock:
            state = self._sessions.get(session_id)
        if state is None or state.route_path != route_path:
            return None
        return state

    def _delete_session(self, session_id: str, route_path: str) -> bool:
        with self._sessions_lock:
            state = self._sessions.get(session_id)
            if state is None or state.route_path != route_path:
                return False
            del self._sessions[session_id]
            return True

    def _is_authorized(self, auth_header: str | None) -> bool:
        if self._auth_token is None:
            return True
        if not auth_header:
            return False
        scheme, _, token = auth_header.partition(" ")
        if scheme.lower() != "bearer" or not token:
            return False
        return hmac.compare_digest(token.strip(), self._auth_token)

    def _build_handler_class(self) -> type[BaseHTTPRequestHandler]:
        owner = self

        class _StreamableHttpHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                owner._logger.info(
                    "http_access client=%s message=%s",
                    self.address_string(),
                    format % args,
                )

            def _send_bytes(
                self,
                status: int,
                body: bytes,
                *,
                content_type: str | None = None,
                extra_headers: dict[str, str] | None = None,
            ) -> None:
                self.send_response(status)
                if content_type:
                    self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                if extra_headers:
                    for key, value in extra_headers.items():
                        self.send_header(key, value)
                self.end_headers()
                if body:
                    self.wfile.write(body)

            def _send_json(
                self,
                status: int,
                payload: Any,
                *,
                extra_headers: dict[str, str] | None = None,
            ) -> None:
                body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
                self._send_bytes(
                    status,
                    body,
                    content_type="application/json; charset=utf-8",
                    extra_headers=extra_headers,
                )

            def _resolve_route(self) -> tuple[str, MCPServer | None]:
                route_path = normalize_route_path(urlsplit(self.path).path)
                return route_path, owner._routes.get(route_path)

            def _require_auth(self) -> bool:
                if owner._is_authorized(self.headers.get("Authorization")):
                    return True
                self._send_json(
                    401,
                    {"error": "unauthorized"},
                    extra_headers={"WWW-Authenticate": "Bearer"},
                )
                return False

            def _reject_method(self) -> None:
                route_path, server = self._resolve_route()
                if route_path != "/healthz" and not self._require_auth():
                    return
                if server is None and route_path != "/healthz":
                    self._send_json(404, {"error": "not_found"})
                    return
                self._send_bytes(
                    405,
                    b"",
                    extra_headers={"Allow": "POST, DELETE"},
                )

            def do_GET(self) -> None:  # noqa: N802
                route_path, server = self._resolve_route()
                if route_path == "/healthz":
                    endpoints = [
                        {"path": path, "server": srv.name}
                        for path, srv in sorted(owner._routes.items())
                    ]
                    self._send_json(200, {"status": "ok", "endpoints": endpoints})
                    return
                if not self._require_auth():
                    return
                if server is None:
                    self._send_json(404, {"error": "not_found"})
                    return
                self._send_bytes(
                    405,
                    b"",
                    extra_headers={"Allow": "POST, DELETE"},
                )

            def do_DELETE(self) -> None:  # noqa: N802
                route_path, server = self._resolve_route()
                if not self._require_auth():
                    return
                if server is None:
                    self._send_json(404, {"error": "not_found"})
                    return
                session_id = (self.headers.get("Mcp-Session-Id") or "").strip()
                if not session_id:
                    self._send_json(400, {"error": "missing_session_id"})
                    return
                if not owner._delete_session(session_id, route_path):
                    self._send_json(404, {"error": "session_not_found"})
                    return
                self._send_bytes(204, b"")

            def do_POST(self) -> None:  # noqa: N802
                route_path, server = self._resolve_route()
                if not self._require_auth():
                    return
                if server is None:
                    self._send_json(404, {"error": "not_found"})
                    return

                media_type = _parse_media_type(self.headers.get("Content-Type"))
                if media_type != "application/json":
                    self._send_json(415, {"error": "unsupported_media_type"})
                    return

                accept_tokens = _parse_accept_tokens(self.headers.get("Accept"))
                if not _accepts_mcp_response(accept_tokens):
                    self._send_json(406, {"error": "not_acceptable"})
                    return

                raw_length = self.headers.get("Content-Length")
                if raw_length is None:
                    self._send_json(411, {"error": "length_required"})
                    return
                try:
                    content_length = int(raw_length)
                except ValueError:
                    self._send_json(
                        400, _jsonrpc_error(None, -32600, "Invalid Content-Length")
                    )
                    return
                if content_length < 0:
                    self._send_json(
                        400, _jsonrpc_error(None, -32600, "Invalid Content-Length")
                    )
                    return
                if content_length > owner._max_body_bytes:
                    self._send_json(413, {"error": "payload_too_large"})
                    return

                raw_body = self.rfile.read(content_length)
                if len(raw_body) > owner._max_body_bytes:
                    self._send_json(413, {"error": "payload_too_large"})
                    return

                try:
                    parsed = json.loads(raw_body.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                    self._send_json(
                        400, _jsonrpc_error(None, -32700, f"Parse error: {exc}")
                    )
                    return

                is_batch = isinstance(parsed, list)
                if is_batch:
                    if not parsed or not all(isinstance(item, dict) for item in parsed):
                        self._send_json(
                            400, _jsonrpc_error(None, -32600, "Invalid Request")
                        )
                        return
                    messages: list[dict[str, Any]] = parsed
                elif isinstance(parsed, dict):
                    messages = [parsed]
                else:
                    self._send_json(
                        400, _jsonrpc_error(None, -32600, "Invalid Request")
                    )
                    return

                def _is_modern_message(msg: dict[str, Any]) -> bool:
                    if msg.get("method") == "server/discover":
                        return True
                    params = msg.get("params")
                    if not isinstance(params, dict):
                        return False
                    meta = params.get("_meta")
                    return (
                        isinstance(meta, dict)
                        and meta.get("io.modelcontextprotocol/protocolVersion")
                        == "2026-07-28"
                    )

                has_initialize = any(
                    msg.get("method") == "initialize" for msg in messages
                )
                has_tool_call = any(
                    msg.get("method") == "tools/call" for msg in messages
                )
                is_modern = any(_is_modern_message(msg) for msg in messages)
                incoming_session_id = (self.headers.get("Mcp-Session-Id") or "").strip()
                active_session: _SessionState | None = None
                if not has_initialize and not is_modern and incoming_session_id:
                    active_session = owner._get_session(incoming_session_id, route_path)
                    if active_session is None:
                        self._send_json(404, {"error": "session_not_found"})
                        return

                verified_operator: str | None = None
                if has_tool_call:
                    try:
                        verified_operator = verify_operator_signature(
                            owner._identity_signing_secret,
                            operator_id=self.headers.get(HEADER_OPERATOR_ID),
                            timestamp_raw=self.headers.get(HEADER_TIMESTAMP),
                            signature=self.headers.get(HEADER_SIGNATURE),
                            method="POST",
                            route_path=route_path,
                            window_seconds=owner._identity_timestamp_window_seconds,
                        )
                    except SignatureVerificationError as exc:
                        owner._logger.warning(
                            "operator_signature_rejected path=%s client=%s reason=%s",
                            route_path,
                            self.address_string(),
                            exc,
                        )
                        self._send_json(
                            401,
                            {"error": "invalid_operator_signature", "detail": str(exc)},
                        )
                        return

                responses: list[dict[str, Any]] = []
                new_session_id: str | None = None
                protocol_version: str | None = (
                    "2026-07-28"
                    if is_modern
                    else (
                        active_session.protocol_version
                        if active_session is not None
                        else None
                    )
                )

                op_token = (
                    set_request_operator(verified_operator)
                    if verified_operator is not None
                    else None
                )
                idempotency_key = (
                    self.headers.get(HEADER_IDEMPOTENCY_KEY) or ""
                ).strip()
                tool_call_count = sum(
                    1
                    for msg in messages
                    if isinstance(msg, dict) and msg.get("method") == "tools/call"
                )
                if is_batch and idempotency_key and tool_call_count > 1:
                    if op_token is not None:
                        reset_request_operator(op_token)
                    self._send_json(
                        400,
                        {
                            "error": "batch_idempotency_key_unsupported",
                            "message": "X-Idempotency-Key cannot be shared across multiple tools/call entries in a JSON-RPC batch",
                        },
                    )
                    return
                idem_token = (
                    set_request_idempotency_key(idempotency_key)
                    if has_tool_call
                    else None
                )
                try:
                    for msg in messages:
                        resp = _dispatch_message(server, msg)
                        if resp is None:
                            continue
                        responses.append(resp)
                        if (
                            msg.get("method") == "initialize"
                            and isinstance(resp.get("result"), dict)
                            and "error" not in resp
                        ):
                            negotiated = resp["result"].get("protocolVersion")
                            if isinstance(negotiated, str) and negotiated:
                                protocol_version = negotiated
                                new_session_id = owner._create_session(
                                    route_path, negotiated
                                )
                finally:
                    if idem_token is not None:
                        reset_request_idempotency_key(idem_token)
                    if op_token is not None:
                        reset_request_operator(op_token)

                extra_headers: dict[str, str] = {}
                if new_session_id is not None:
                    extra_headers["Mcp-Session-Id"] = new_session_id
                elif incoming_session_id and active_session is not None:
                    extra_headers["Mcp-Session-Id"] = incoming_session_id
                if protocol_version is not None:
                    extra_headers["MCP-Protocol-Version"] = protocol_version

                if not responses:
                    self._send_bytes(202, b"", extra_headers=extra_headers)
                    return

                payload: Any = responses if is_batch else responses[0]
                if _prefers_sse_only(accept_tokens):
                    sse_data = json.dumps(payload, ensure_ascii=False)
                    sse_body = f"event: message\ndata: {sse_data}\n\n".encode("utf-8")
                    self._send_bytes(
                        200,
                        sse_body,
                        content_type="text/event-stream; charset=utf-8",
                        extra_headers=extra_headers,
                    )
                    return

                self._send_json(200, payload, extra_headers=extra_headers)

            def do_PUT(self) -> None:  # noqa: N802
                self._reject_method()

            def do_PATCH(self) -> None:  # noqa: N802
                self._reject_method()

            def do_OPTIONS(self) -> None:  # noqa: N802
                self._reject_method()

            def do_HEAD(self) -> None:  # noqa: N802
                self._reject_method()

        return _StreamableHttpHandler


__all__ = ["StreamableHttpMCPServer", "normalize_route_path"]
