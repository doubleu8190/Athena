"""文件上传准入控制中间件（对应 com.athena.security.filter.UploadAdmissionFilter）。"""

from __future__ import annotations

import json
from dataclasses import dataclass
from typing import Any

from starlette.types import ASGIApp, Message, Receive, Scope, Send
from web.domain_exception import DomainException

DEFAULT_MAX_UPLOAD_BYTES = 50 * 1024 * 1024


@dataclass(frozen=True, slots=True)
class UploadPolicy:
    """按上传路径匹配的准入策略。"""

    kind: str
    maximum_bytes: int
    overflow_code: str


_UPLOAD_POLICIES: dict[str, UploadPolicy] = {
    "knowledge": UploadPolicy("knowledge", 22 * 1024 * 1024, "document_file_too_large"),
    "skill": UploadPolicy("skill", 26 * 1024 * 1024, "skill_zip_too_large"),
    "session_file": UploadPolicy("session_file", 52 * 1024 * 1024, "document_file_too_large"),
    "personal_markdown": UploadPolicy(
        "personal_markdown", 1024 * 1024 + 64 * 1024, "skill_markdown_too_large"
    ),
    "personal_json": UploadPolicy(
        "personal_json", 2 * 1024 * 1024, "skill_personal_request_too_large"
    ),
}


def match_upload_policy(method: str, path: str) -> UploadPolicy | None:
    """匹配上传准入策略；startsWith/endsWith 语义与 Java UploadAdmissionFilter 完全一致。"""
    if method.upper() != "POST" or not path:
        return None
    if path.startswith("/api/v1/knowledge-bases/") and (
        path.endswith("/documents/upload") or path.endswith("/versions/upload")
    ):
        return _UPLOAD_POLICIES["knowledge"]
    if path == "/api/v1/admin/skills/import" or (
        path.startswith("/api/v1/admin/skills/") and path.endswith("/versions")
    ):
        return _UPLOAD_POLICIES["skill"]
    if path.startswith("/api/v1/sessions/") and path.endswith("/files"):
        return _UPLOAD_POLICIES["session_file"]
    if path in {"/api/v1/me/skills/parse", "/api/v1/admin/skills/parse-markdown"}:
        return _UPLOAD_POLICIES["personal_markdown"]
    if (
        path in {"/api/v1/me/skills", "/api/v1/admin/skills/markdown"}
        or (path.startswith("/api/v1/me/skills/") and path.endswith("/versions"))
        or (path.startswith("/api/v1/admin/skills/") and path.endswith("/versions/markdown"))
    ):
        return _UPLOAD_POLICIES["personal_json"]
    return None


class _PayloadTooLargeError(DomainException):
    """Chunked 流式读取累计字节超限时抛出的 413 异常。"""

    def __init__(self, overflow_code: str) -> None:
        super().__init__(413, overflow_code)


async def _send_json_error(
    send: Send, status_code: int, detail: str, *, code: str | None = None
) -> None:
    payload: dict[str, Any] = {"detail": detail}
    if code is not None:
        payload["code"] = code
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    await send(
        {
            "type": "http.response.start",
            "status": status_code,
            "headers": [
                (b"content-type", b"application/json; charset=utf-8"),
                (b"content-length", str(len(body)).encode("ascii")),
            ],
        }
    )
    await send({"type": "http.response.body", "body": body, "more_body": False})


class UploadAdmissionMiddleware:
    """ASGI 上传准入中间件：按路径区分体积上限、并发槽位限流与 Chunked 流式字节计数拦截。"""

    def __init__(
        self,
        app: ASGIApp,
        *,
        max_upload_bytes: int | None = None,
    ) -> None:
        self.app = app
        self._max_upload_bytes_override = max_upload_bytes

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return

        method = str(scope.get("method") or "")
        path = str(scope.get("path") or "")
        policy = match_upload_policy(method, path)
        if policy is None:
            await self.app(scope, receive, send)
            return

        effective_max_bytes = (
            min(policy.maximum_bytes, self._max_upload_bytes_override)
            if self._max_upload_bytes_override is not None
            else policy.maximum_bytes
        )

        # 有意差异说明：Java 无并发槽位限流，此处同样不做 429，保持行为一致
        headers = {
            k.decode("latin-1").lower(): v.decode("latin-1") for k, v in scope.get("headers", ())
        }
        raw_len = headers.get("content-length")
        if raw_len is not None:
            try:
                content_length = int(raw_len)
            except ValueError:
                await _send_json_error(send, 400, "invalid_content_length")
                return
            if content_length < 0:
                await _send_json_error(send, 400, "invalid_content_length")
                return
            if content_length > effective_max_bytes:
                await _send_json_error(send, 413, "payload_too_large", code=policy.overflow_code)
                return
            await self.app(scope, receive, send)
            return

        # 未带 Content-Length（Chunked 上传流）时包装 ASGI receive 实时计数阻断
        received_bytes = 0
        response_started = False

        async def counting_receive() -> Message:
            nonlocal received_bytes
            message = await receive()
            if message.get("type") == "http.request":
                chunk = message.get("body") or b""
                received_bytes += len(chunk)
                if received_bytes > effective_max_bytes:
                    raise _PayloadTooLargeError(policy.overflow_code)
            return message

        async def tracking_send(message: Message) -> None:
            nonlocal response_started
            if message.get("type") == "http.response.start":
                response_started = True
            await send(message)

        try:
            await self.app(scope, counting_receive, tracking_send)
        except _PayloadTooLargeError as exc:
            if not response_started:
                await _send_json_error(send, 413, "payload_too_large", code=exc.code)
