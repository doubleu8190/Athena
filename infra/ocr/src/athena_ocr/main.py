"""FastAPI 应用入口、生命周期管理与 REST API 路由定义。"""

from __future__ import annotations

import asyncio
import base64
import binascii
import uuid
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI, File, Form, Request, UploadFile
from fastapi.responses import JSONResponse

from athena_ocr.auth import SlidingWindowRateLimiter, verify_api_key_and_rate_limit
from athena_ocr.config import OcrSettings
from athena_ocr.engine import OcrBackend, OcrEngine
from athena_ocr.schemas import (
    OcrApiError,
    OcrBase64Request,
    OcrRecognizeResponse,
    base64_char_limit,
)
from athena_ocr.service import recognize_bytes

_UPLOAD_CHUNK_BYTES = 1024 * 1024
_MULTIPART_OVERHEAD_BYTES = 1024 * 1024
_BASE64_JSON_OVERHEAD_BYTES = 64 * 1024


class _RequestBodyTooLarge(Exception):
    """ASGI 流式请求体字节超限内部异常。"""


class _BodySizeLimitMiddleware:
    """ASGI 层流式请求体字节限流，在框架解析 multipart/JSON 前拦截超大请求体。"""

    def __init__(self, app: object, *, max_file_bytes: int) -> None:
        self._app = app
        self._path_limits = {
            "/v1/ocr/recognize": max_file_bytes + _MULTIPART_OVERHEAD_BYTES,
            "/v1/ocr/recognize/base64": base64_char_limit(max_file_bytes)
            + _BASE64_JSON_OVERHEAD_BYTES,
        }
        self._max_file_bytes = max_file_bytes

    async def __call__(self, scope: dict, receive: object, send: object) -> None:
        if scope.get("type") != "http" or scope.get("method") != "POST":
            await self._app(scope, receive, send)  # type: ignore[operator]
            return

        limit = self._path_limits.get(scope.get("path", ""))
        if limit is None:
            await self._app(scope, receive, send)  # type: ignore[operator]
            return

        for key, value in scope.get("headers") or ():
            if key.lower() == b"content-length":
                try:
                    content_length = int(value.decode("ascii").strip())
                except (ValueError, UnicodeDecodeError):
                    content_length = -1
                if content_length > limit:
                    await self._send_413(send)
                    return

        bytes_read = 0
        response_started = False

        async def limited_receive() -> dict:
            nonlocal bytes_read
            message = await receive()  # type: ignore[operator]
            if message.get("type") == "http.request":
                body = message.get("body") or b""
                bytes_read += len(body)
                if bytes_read > limit:
                    raise _RequestBodyTooLarge()
            return message

        async def tracking_send(message: dict) -> None:
            nonlocal response_started
            if message.get("type") == "http.response.start":
                response_started = True
            await send(message)  # type: ignore[operator]

        try:
            await self._app(scope, limited_receive, tracking_send)  # type: ignore[operator]
        except _RequestBodyTooLarge:
            if not response_started:
                await self._send_413(send)

    async def _send_413(self, send: object) -> None:
        req_id = f"ocr_{uuid.uuid4().hex[:16]}"
        response = JSONResponse(
            status_code=413,
            content={
                "error": {
                    "code": "ocr_file_too_large",
                    "message": f"文件大小超过上限 ({self._max_file_bytes} 字节)",
                    "request_id": req_id,
                }
            },
        )
        await response(
            {"type": "http"},
            self._noop_receive,
            send,  # type: ignore[arg-type]
        )

    @staticmethod
    async def _noop_receive() -> dict:
        return {"type": "http.request", "body": b"", "more_body": False}


async def _read_upload_limited(file: UploadFile, max_bytes: int) -> bytes:
    """分块读取上传体，累计字节数超限时立即中断，避免一次性将超大文件读入内存。"""
    if file.size is not None and file.size > max_bytes:
        raise OcrApiError(
            413, "ocr_file_too_large", f"文件大小超过上限 ({max_bytes} 字节)"
        )

    buffer = bytearray()
    while True:
        remaining = max_bytes + 1 - len(buffer)
        chunk = await file.read(min(_UPLOAD_CHUNK_BYTES, remaining))
        if not chunk:
            return bytes(buffer)
        buffer.extend(chunk)
        if len(buffer) > max_bytes:
            raise OcrApiError(
                413, "ocr_file_too_large", f"文件大小超过上限 ({max_bytes} 字节)"
            )


def create_app(
    *,
    settings: OcrSettings | None = None,
    backend: OcrBackend | None = None,
) -> FastAPI:
    """构建 Athena_OCR FastAPI 实例（支持注入自定义配置与 Mock 推理后端）。"""
    resolved_settings = settings or OcrSettings.from_env()
    engine = OcrEngine(resolved_settings, backend=backend)
    limiter = SlidingWindowRateLimiter(resolved_settings.rate_limit_per_minute)

    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        if resolved_settings.preload_on_startup and not engine.is_ready:
            engine.startup()
        try:
            yield
        finally:
            engine.shutdown()

    app = FastAPI(
        title="Athena OCR Service",
        version="0.1.0",
        description="独立无状态 PaddleOCR 识别微服务（支持图片与混合型 PDF 按页识别）",
        lifespan=lifespan,
    )
    app.add_middleware(
        _BodySizeLimitMiddleware,
        max_file_bytes=resolved_settings.max_file_bytes,
    )
    app.state.settings = resolved_settings
    app.state.engine = engine
    app.state.limiter = limiter

    @app.exception_handler(OcrApiError)
    async def handle_ocr_api_error(request: Request, exc: OcrApiError) -> JSONResponse:
        req_id = getattr(request.state, "request_id", None) or f"ocr_{uuid.uuid4().hex[:16]}"
        return JSONResponse(
            status_code=exc.status_code,
            content={
                "error": {
                    "code": exc.code,
                    "message": exc.message,
                    "request_id": req_id,
                }
            },
        )

    @app.get("/healthz")
    async def healthz() -> dict[str, str]:
        return {"status": "ok"}

    @app.get("/readyz")
    async def readyz() -> JSONResponse:
        if not engine.is_ready:
            return JSONResponse(
                status_code=503,
                content={"status": "not_ready"},
            )
        return JSONResponse(status_code=200, content={"status": "ready"})

    @app.post(
        "/v1/ocr/recognize",
        response_model=OcrRecognizeResponse,
        response_model_exclude_none=True,
    )
    async def recognize_multipart(
        request: Request,
        file: UploadFile = File(...),  # noqa: B008
        pages: str | None = Form(default=None),
        skip_text_pages: bool = Form(default=True),
        min_text_chars: int | None = Form(default=None),
        dpi: int | None = Form(default=None),
        include_details: bool = Form(default=False),
    ) -> OcrRecognizeResponse:
        req_id = f"ocr_{uuid.uuid4().hex[:16]}"
        request.state.request_id = req_id
        verify_api_key_and_rate_limit(request, resolved_settings, limiter)

        content = await _read_upload_limited(file, resolved_settings.max_file_bytes)
        filename = file.filename or "upload.bin"
        return await recognize_bytes(
            engine=engine,
            settings=resolved_settings,
            filename=filename,
            content=content,
            pages_spec=pages,
            skip_text_pages=skip_text_pages,
            min_text_chars=min_text_chars,
            dpi=dpi,
            include_details=include_details,
            request_id=req_id,
        )

    @app.post(
        "/v1/ocr/recognize/base64",
        response_model=OcrRecognizeResponse,
        response_model_exclude_none=True,
    )
    async def recognize_base64(
        request: Request,
        payload: OcrBase64Request,
    ) -> OcrRecognizeResponse:
        req_id = f"ocr_{uuid.uuid4().hex[:16]}"
        request.state.request_id = req_id
        verify_api_key_and_rate_limit(request, resolved_settings, limiter)

        if len(payload.content_base64) > base64_char_limit(resolved_settings.max_file_bytes):
            raise OcrApiError(
                413,
                "ocr_file_too_large",
                f"文件大小超过上限 ({resolved_settings.max_file_bytes} 字节)",
            )

        try:
            content = await asyncio.to_thread(
                base64.b64decode, payload.content_base64, validate=True
            )
        except (binascii.Error, ValueError) as exc:
            raise OcrApiError(
                422, "ocr_invalid_file", "content_base64 不是有效的 Base64 编码"
            ) from exc

        return await recognize_bytes(
            engine=engine,
            settings=resolved_settings,
            filename=payload.filename,
            content=content,
            pages_spec=payload.pages,
            skip_text_pages=payload.skip_text_pages,
            min_text_chars=payload.min_text_chars,
            dpi=payload.dpi,
            include_details=payload.include_details,
            request_id=req_id,
        )

    return app


app = create_app()
