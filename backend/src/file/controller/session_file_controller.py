"""会话文件 HTTP 控制器（对应 SessionFileController.java，共 6 个端点）。"""

from __future__ import annotations

from typing import Annotated
from urllib.parse import quote

from fastapi import APIRouter, File, Form, Query, Request, Response, UploadFile
from security.filter.auth_precheck_filter import require_auth

from file.model.file_models import (
    SessionFileContentResponse,
    SessionFileListResponse,
    SessionFileResponse,
)
from file.service.session_file_service import SessionFileService


def _build_content_disposition(disposition: str, filename: str) -> str:
    ascii_fallback = "".join(
        ch if (ord(ch) < 128 and (ch.isalnum() or ch in "._- ")) else "_" for ch in filename
    ).strip()
    if not ascii_fallback:
        ascii_fallback = "preview" if disposition == "inline" else "download"
    encoded = quote(filename, safe="")
    return f"{disposition}; filename=\"{ascii_fallback}\"; filename*=UTF-8''{encoded}"


def build_session_file_router(service: SessionFileService) -> APIRouter:
    router = APIRouter(prefix="/api/v1/sessions/{session_id}/files", tags=["files"])

    @router.post("", response_model=SessionFileResponse, status_code=201)
    async def upload_file(
        request: Request,
        session_id: str,
        file: Annotated[UploadFile, File()],
        label: Annotated[str | None, Form()] = None,
    ) -> SessionFileResponse:
        content = await file.read()
        idempotency_key = request.headers.get("idempotency-key")
        return await service.upload_file(
            session_id,
            require_auth(request).user.id,
            file.filename or "upload.bin",
            content,
            mime_type=file.content_type,
            label=label,
            idempotency_key=idempotency_key,
        )

    @router.get("", response_model=SessionFileListResponse)
    async def list_files(
        request: Request,
        session_id: str,
        after_file_id: str | None = Query(default=None, max_length=128),
        limit: int = Query(default=50, ge=1, le=100),
    ) -> SessionFileListResponse:
        return await service.list_files(
            session_id,
            require_auth(request).user.id,
            after_file_id=after_file_id,
            limit=limit,
        )

    @router.get("/{file_id}", response_model=SessionFileResponse)
    async def get_file(request: Request, session_id: str, file_id: str) -> SessionFileResponse:
        return await service.get_file(session_id, require_auth(request).user.id, file_id)

    @router.get("/{file_id}/download")
    async def download_file(request: Request, session_id: str, file_id: str) -> Response:
        entity, content = await service.download_file(
            session_id, require_auth(request).user.id, file_id
        )
        return Response(
            content=content,
            media_type=entity.mime_type,
            headers={
                "Content-Disposition": _build_content_disposition("attachment", entity.filename),
                "X-Content-Type-Options": "nosniff",
                "Cache-Control": "private, no-store",
            },
        )

    @router.get("/{file_id}/preview")
    async def preview_file(request: Request, session_id: str, file_id: str) -> Response:
        entity, content = await service.open_preview(
            session_id, require_auth(request).user.id, file_id
        )
        return Response(
            content=content,
            media_type=entity.mime_type,
            headers={
                "Content-Disposition": _build_content_disposition("inline", entity.filename),
                "X-Content-Type-Options": "nosniff",
                "Content-Security-Policy": "default-src 'none'; sandbox",
                "Cache-Control": "private, no-store",
            },
        )

    @router.get("/{file_id}/content", response_model=SessionFileContentResponse)
    async def get_file_content(
        request: Request,
        session_id: str,
        file_id: str,
        response: Response,
        offset: int = Query(default=0, ge=0),
        limit_bytes: int = Query(default=65536, ge=1, le=65536),
    ) -> SessionFileContentResponse:
        response.headers["Cache-Control"] = "private, no-store"
        return await service.read_text(
            session_id,
            require_auth(request).user.id,
            file_id,
            offset=offset,
            limit_bytes=limit_bytes,
        )

    return router
