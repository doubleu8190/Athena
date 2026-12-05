"""知识库 HTTP 控制器（对应 KnowledgeController.java，共 18 个端点）。"""

from __future__ import annotations

from typing import Annotated
from urllib.parse import quote

from fastapi import APIRouter, File, Form, Query, Request, Response, UploadFile
from security.filter.auth_precheck_filter import require_auth

from knowledge.model.knowledge_models import (
    CreateKnowledgeBaseRequest,
    CreateTextDocumentRequest,
    KnowledgeBaseListResponse,
    KnowledgeBaseResponse,
    KnowledgeDocumentListResponse,
    KnowledgeDocumentPatchRequest,
    KnowledgeDocumentResponse,
    KnowledgeImportResponse,
    KnowledgeVersionListResponse,
    KnowledgeVersionResponse,
    SearchHitResponse,
    SearchKnowledgeRequest,
    SearchResultResponse,
    UpdateKnowledgeBaseRequest,
)
from knowledge.service.knowledge_document_service import KnowledgeDocumentService
from knowledge.service.knowledge_search_service import KnowledgeSearchService
from knowledge.service.knowledge_service import KnowledgeService


def build_knowledge_router(
    knowledge_service: KnowledgeService,
    document_service: KnowledgeDocumentService,
    search_service: KnowledgeSearchService,
) -> APIRouter:
    router = APIRouter(prefix="/api/v1/knowledge-bases", tags=["knowledge"])

    @router.post("", response_model=KnowledgeBaseResponse, status_code=201)
    async def create_base(
        request: Request, body: CreateKnowledgeBaseRequest
    ) -> KnowledgeBaseResponse:
        return await knowledge_service.create_base(require_auth(request).user.id, body)

    @router.get("", response_model=KnowledgeBaseListResponse)
    async def list_bases(
        request: Request,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=20, ge=1, le=100),
        visibility_scope: str | None = Query(default=None),
        owner_department_id: str | None = Query(default=None, min_length=1, max_length=64),
    ) -> KnowledgeBaseListResponse:
        return await knowledge_service.list_bases(
            require_auth(request).user.id,
            page=page,
            page_size=page_size,
            visibility_scope=visibility_scope,
            owner_department_id=owner_department_id,
        )

    @router.get("/{base_id}", response_model=KnowledgeBaseResponse)
    async def get_base(request: Request, base_id: str) -> KnowledgeBaseResponse:
        return await knowledge_service.get_base(require_auth(request).user.id, base_id)

    @router.patch("/{base_id}", response_model=KnowledgeBaseResponse)
    async def update_base(
        request: Request, base_id: str, body: UpdateKnowledgeBaseRequest
    ) -> KnowledgeBaseResponse:
        return await knowledge_service.update_base(require_auth(request).user.id, base_id, body)

    @router.delete("/{base_id}", status_code=204)
    async def delete_base(request: Request, base_id: str) -> None:
        await knowledge_service.delete_base(require_auth(request).user.id, base_id)

    @router.post(
        "/{base_id}/documents/text",
        response_model=KnowledgeImportResponse,
        status_code=201,
    )
    async def create_text_document(
        request: Request, base_id: str, body: CreateTextDocumentRequest
    ) -> KnowledgeImportResponse:
        return await document_service.create_text_document(
            require_auth(request).user.id, base_id, body
        )

    @router.post(
        "/{base_id}/documents/upload",
        response_model=KnowledgeImportResponse,
        status_code=201,
    )
    async def upload_document(
        request: Request,
        base_id: str,
        file: Annotated[UploadFile, File()],
        title: Annotated[str | None, Form()] = None,
    ) -> KnowledgeImportResponse:
        content = await file.read()
        return await document_service.upload_document(
            require_auth(request).user.id,
            base_id,
            title=title,
            filename=file.filename or "document.bin",
            content=content,
            media_type=file.content_type,
        )

    @router.get("/{base_id}/documents", response_model=KnowledgeDocumentListResponse)
    async def list_documents(
        request: Request,
        base_id: str,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=20, ge=1, le=100),
    ) -> KnowledgeDocumentListResponse:
        return await document_service.list_documents(
            require_auth(request).user.id, base_id, page=page, page_size=page_size
        )

    @router.get("/{base_id}/documents/{document_id}", response_model=KnowledgeDocumentResponse)
    async def get_document(
        request: Request, base_id: str, document_id: str
    ) -> KnowledgeDocumentResponse:
        return await document_service.get_document(
            require_auth(request).user.id, base_id, document_id
        )

    @router.patch("/{base_id}/documents/{document_id}", response_model=KnowledgeDocumentResponse)
    async def patch_document(
        request: Request, base_id: str, document_id: str, body: KnowledgeDocumentPatchRequest
    ) -> KnowledgeDocumentResponse:
        return await document_service.rename_document(
            require_auth(request).user.id, base_id, document_id, body.title
        )

    @router.delete("/{base_id}/documents/{document_id}", status_code=204)
    async def delete_document(request: Request, base_id: str, document_id: str) -> None:
        await document_service.delete_document(require_auth(request).user.id, base_id, document_id)

    @router.get(
        "/{base_id}/documents/{document_id}/versions",
        response_model=KnowledgeVersionListResponse,
    )
    async def list_versions(
        request: Request, base_id: str, document_id: str
    ) -> KnowledgeVersionListResponse:
        return await document_service.list_versions(
            require_auth(request).user.id, base_id, document_id
        )

    @router.post(
        "/{base_id}/documents/{document_id}/versions/text",
        response_model=KnowledgeImportResponse,
        status_code=201,
    )
    async def add_text_version(
        request: Request, base_id: str, document_id: str, body: CreateTextDocumentRequest
    ) -> KnowledgeImportResponse:
        return await document_service.add_text_version(
            require_auth(request).user.id, base_id, document_id, body
        )

    @router.post(
        "/{base_id}/documents/{document_id}/versions/upload",
        response_model=KnowledgeImportResponse,
        status_code=201,
    )
    async def add_upload_version(
        request: Request,
        base_id: str,
        document_id: str,
        file: Annotated[UploadFile, File()],
    ) -> KnowledgeImportResponse:
        content = await file.read()
        return await document_service.add_upload_version(
            require_auth(request).user.id,
            base_id,
            document_id,
            filename=file.filename or "document.bin",
            content=content,
            media_type=file.content_type,
        )

    @router.post(
        "/{base_id}/documents/{document_id}/versions/{version_id}/retry",
        response_model=KnowledgeVersionResponse,
        status_code=202,
    )
    async def retry_version(
        request: Request, base_id: str, document_id: str, version_id: str
    ) -> KnowledgeVersionResponse:
        return await document_service.retry_version(
            require_auth(request).user.id, base_id, document_id, version_id
        )

    @router.get("/{base_id}/documents/{document_id}/versions/{version_id}/source")
    async def download_source(
        request: Request, base_id: str, document_id: str, version_id: str
    ) -> Response:
        filename, media_type, content = await document_service.download_source(
            require_auth(request).user.id, base_id, document_id, version_id
        )
        encoded = quote(filename, safe="")
        return Response(
            content=content,
            media_type=media_type,
            headers={
                "Content-Disposition": f"attachment; filename*=UTF-8''{encoded}",
                "X-Content-Type-Options": "nosniff",
            },
        )

    @router.post("/{base_id}/search", response_model=SearchResultResponse)
    async def search(
        request: Request, base_id: str, body: SearchKnowledgeRequest
    ) -> SearchResultResponse:
        return await search_service.search(
            require_auth(request).user.id,
            [base_id],
            body.query,
            limit=body.limit,
            context_budget=body.context_budget,
        )

    @router.get("/{base_id}/chunks/{chunk_id}", response_model=SearchHitResponse)
    async def get_chunk(request: Request, base_id: str, chunk_id: str) -> SearchHitResponse:
        return await search_service.get_chunk(require_auth(request).user.id, base_id, chunk_id)

    return router
