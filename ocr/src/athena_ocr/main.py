"""FastAPI 应用入口、生命周期管理与 REST API 路由定义。"""

from __future__ import annotations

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
from athena_ocr.schemas import OcrApiError, OcrBase64Request, OcrRecognizeResponse
from athena_ocr.service import recognize_bytes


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

        content = await file.read()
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

        try:
            content = base64.b64decode(payload.content_base64, validate=True)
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
