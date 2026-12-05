"""知识文档导入与版本管理服务（对应 KnowledgeDocumentService.java）。"""

from __future__ import annotations

import mimetypes
from datetime import datetime
from pathlib import PurePath

from config.time_config import TimeConfig
from storage.object_storage_service import ObjectStorageService
from web.domain_exception import DomainException

from common.hashes import Hashes
from common.ids import Ids
from knowledge.client.remote_embedding_client import RemoteEmbeddingClient
from knowledge.entity.knowledge_document_entity import KnowledgeDocumentEntity
from knowledge.entity.knowledge_document_version_entity import KnowledgeDocumentVersionEntity
from knowledge.entity.knowledge_job_entity import KnowledgeJobEntity
from knowledge.entity.knowledge_source_entity import KnowledgeSourceEntity
from knowledge.model.knowledge_models import (
    CreateTextDocumentRequest,
    KnowledgeDocumentListResponse,
    KnowledgeDocumentResponse,
    KnowledgeImportResponse,
    KnowledgeVersionListResponse,
    KnowledgeVersionResponse,
)
from knowledge.repository.knowledge_document_repository import KnowledgeDocumentRepository
from knowledge.repository.knowledge_document_version_repository import (
    KnowledgeDocumentVersionRepository,
)
from knowledge.repository.knowledge_job_repository import KnowledgeJobRepository
from knowledge.repository.knowledge_source_repository import KnowledgeSourceRepository
from knowledge.service.knowledge_service import KnowledgeService

MAX_KNOWLEDGE_UPLOAD_BYTES = 20 * 1024 * 1024


class KnowledgeDocumentService:
    def __init__(
        self,
        knowledge_service: KnowledgeService,
        document_repository: KnowledgeDocumentRepository,
        version_repository: KnowledgeDocumentVersionRepository,
        source_repository: KnowledgeSourceRepository,
        job_repository: KnowledgeJobRepository,
        embedding_client: RemoteEmbeddingClient,
        storage: ObjectStorageService,
    ) -> None:
        self._knowledge_service = knowledge_service
        self._document_repository = document_repository
        self._version_repository = version_repository
        self._source_repository = source_repository
        self._job_repository = job_repository
        self._embedding_client = embedding_client
        self._storage = storage

    async def create_text_document(
        self, owner_id: str, base_id: str, req: CreateTextDocumentRequest
    ) -> KnowledgeImportResponse:
        """创建文本文档并入队首个异步切片向量化版本。"""
        await self._knowledge_service.require_manageable_base(owner_id, base_id)
        now = TimeConfig.utc_now()
        doc_id = Ids.new_id("kdoc")
        source = await self._create_text_source(
            owner_id, base_id, doc_id, req.title.strip(), req.text.strip(), now
        )
        doc = KnowledgeDocumentEntity(
            id=doc_id,
            owner_id=owner_id,
            knowledge_base_id=base_id,
            title=req.title.strip(),
            created_at=now,
            updated_at=now,
        )
        await self._document_repository.insert(doc)
        version = await self._enqueue_version(owner_id, doc, source.id, now, source.sha256)
        return self._to_import_response(base_id, doc, version)

    async def upload_document(
        self,
        owner_id: str,
        base_id: str,
        *,
        title: str | None,
        filename: str,
        content: bytes,
        media_type: str | None = None,
    ) -> KnowledgeImportResponse:
        """上传原件创建知识文档并入队首个异步解析版本。"""
        await self._knowledge_service.require_manageable_base(owner_id, base_id)
        now = TimeConfig.utc_now()
        doc_id = Ids.new_id("kdoc")
        safe_name = PurePath(filename.replace("\\", "/")).name.strip() or "document.bin"
        resolved_title = title.strip() if title and title.strip() else safe_name
        source = await self._create_upload_source(
            owner_id, base_id, doc_id, safe_name, content, media_type, now
        )
        doc = KnowledgeDocumentEntity(
            id=doc_id,
            owner_id=owner_id,
            knowledge_base_id=base_id,
            title=resolved_title,
            created_at=now,
            updated_at=now,
        )
        await self._document_repository.insert(doc)
        version = await self._enqueue_version(owner_id, doc, source.id, now, source.sha256)
        return self._to_import_response(base_id, doc, version)

    async def list_documents(
        self, owner_id: str, base_id: str, *, page: int = 1, page_size: int = 20
    ) -> KnowledgeDocumentListResponse:
        await self._knowledge_service.require_readable_base(owner_id, base_id)
        offset = max(page - 1, 0) * page_size
        all_rows = await self._document_repository.list_by_base(base_id, offset=0, limit=10000)
        paged = all_rows[offset : offset + page_size]
        items = [
            self._to_response(r, await self._resolve_latest_version(r))
            for r in paged
        ]
        return KnowledgeDocumentListResponse(
            items=items,
            total=len(all_rows),
            page=page,
            page_size=page_size,
        )

    async def get_document(
        self, owner_id: str, base_id: str, doc_id: str
    ) -> KnowledgeDocumentResponse:
        await self._knowledge_service.require_readable_base(owner_id, base_id)
        doc = await self._require_active_document(base_id, doc_id)
        latest = await self._resolve_latest_version(doc)
        return self._to_response(doc, latest)

    async def rename_document(
        self, owner_id: str, base_id: str, doc_id: str, title: str
    ) -> KnowledgeDocumentResponse:
        await self._knowledge_service.require_manageable_base(owner_id, base_id)
        doc = await self._require_active_document(base_id, doc_id)
        doc.title = title.strip()
        doc.updated_at = TimeConfig.utc_now()
        await self._document_repository.update_entity(doc)
        latest = await self._resolve_latest_version(doc)
        return self._to_response(doc, latest)

    async def delete_document(self, owner_id: str, base_id: str, doc_id: str) -> None:
        await self._knowledge_service.require_manageable_base(owner_id, base_id)
        await self._require_active_document(base_id, doc_id)
        deleted = await self._document_repository.soft_delete(doc_id, TimeConfig.utc_now())
        if not deleted:
            raise DomainException(404, "document_not_found")

    async def list_versions(
        self, owner_id: str, base_id: str, doc_id: str
    ) -> KnowledgeVersionListResponse:
        await self._knowledge_service.require_readable_base(owner_id, base_id)
        await self._require_active_document(base_id, doc_id)
        versions = await self._version_repository.list_by_document(doc_id)
        return KnowledgeVersionListResponse(items=[self._to_version_response(v) for v in versions])

    async def add_text_version(
        self, owner_id: str, base_id: str, doc_id: str, req: CreateTextDocumentRequest
    ) -> KnowledgeImportResponse:
        await self._knowledge_service.require_manageable_base(owner_id, base_id)
        doc = await self._require_active_document(base_id, doc_id)
        now = TimeConfig.utc_now()
        doc.title = req.title.strip()
        source = await self._create_text_source(
            owner_id, base_id, doc_id, doc.title, req.text.strip(), now
        )
        version = await self._enqueue_version(owner_id, doc, source.id, now, source.sha256)
        return self._to_import_response(base_id, doc, version)

    async def add_upload_version(
        self,
        owner_id: str,
        base_id: str,
        doc_id: str,
        *,
        filename: str,
        content: bytes,
        media_type: str | None = None,
    ) -> KnowledgeImportResponse:
        await self._knowledge_service.require_manageable_base(owner_id, base_id)
        doc = await self._require_active_document(base_id, doc_id)
        now = TimeConfig.utc_now()
        safe_name = PurePath(filename.replace("\\", "/")).name.strip() or "document.bin"
        source = await self._create_upload_source(
            owner_id, base_id, doc_id, safe_name, content, media_type, now
        )
        version = await self._enqueue_version(owner_id, doc, source.id, now, source.sha256)
        return self._to_import_response(base_id, doc, version)

    async def retry_version(
        self, owner_id: str, base_id: str, doc_id: str, version_id: str
    ) -> KnowledgeVersionResponse:
        """重新入队失败的文档版本解析任务。"""
        await self._knowledge_service.require_manageable_base(owner_id, base_id)
        doc = await self._require_active_document(base_id, doc_id)
        ver = await self._version_repository.select_by_id(version_id)
        if ver is None or ver.document_id != doc.id:
            raise DomainException(404, "document_version_not_found")
        if ver.state not in {"failed", "queued"}:
            raise DomainException(409, "document_version_not_retryable")

        now = TimeConfig.utc_now()
        ver.state = "queued"
        ver.error_code = None
        await self._version_repository.update_entity(ver)
        doc.pending_version_id = ver.id
        doc.updated_at = now
        await self._document_repository.update_entity(doc)
        await self._job_repository.insert(self._build_ingestion_job(owner_id, doc.id, ver.id, now))
        return self._to_version_response(ver)

    async def download_source(
        self, owner_id: str, base_id: str, doc_id: str, version_id: str
    ) -> tuple[str, str, bytes]:
        """下载指定历史版本的原文或原件二进制内容。"""
        await self._knowledge_service.require_readable_base(owner_id, base_id)
        doc = await self._require_active_document(base_id, doc_id)
        ver = await self._version_repository.select_by_id(version_id)
        if ver is None or ver.document_id != doc.id:
            raise DomainException(404, "document_version_not_found")
        source = await self._source_repository.select_by_id(ver.source_id)
        if source is None:
            raise DomainException(404, "document_source_not_found")
        if source.source_kind == "text":
            filename = f"{doc.title}.txt"
            return (
                filename,
                "text/plain; charset=utf-8",
                (source.text_content or "").encode("utf-8"),
            )
        if not source.storage_key:
            raise DomainException(404, "document_source_not_found")
        content = await self._storage.get_bytes(source.storage_key)
        return (
            source.filename or f"{doc.title}.bin",
            source.media_type or "application/octet-stream",
            content,
        )

    async def _create_text_source(
        self,
        owner_id: str,
        base_id: str,
        doc_id: str,
        title: str,
        text: str,
        now: object,
    ) -> KnowledgeSourceEntity:
        src_id = Ids.new_id("ksrc")
        # 文本来源同样写入对象存储并生成非空 storage_key/filename/media_type，
        # 既满足数据库 NOT NULL 约束，也保证异步解析 Worker 可跨进程读取原文
        safe_stem = (
            PurePath(title.replace("\\", "/").replace("/", "_")).name.strip()[:64] or "document"
        )
        filename = f"{safe_stem}.txt"
        media_type = "text/plain; charset=utf-8"
        content_bytes = text.encode("utf-8")
        storage_key = f"knowledge/{base_id}/{doc_id}/{src_id}/{filename}"
        await self._storage.put_bytes(storage_key, content_bytes, media_type)
        src = KnowledgeSourceEntity(
            id=src_id,
            owner_id=owner_id,
            source_kind="text",
            filename=filename,
            media_type=media_type,
            storage_key=storage_key,
            text_content=text,
            size_bytes=len(content_bytes),
            sha256=Hashes.sha256_hex(content_bytes),
            created_at=now,
        )
        await self._source_repository.insert(src)
        return src

    async def _create_upload_source(
        self,
        owner_id: str,
        base_id: str,
        doc_id: str,
        filename: str,
        content: bytes,
        media_type: str | None,
        now: object,
    ) -> KnowledgeSourceEntity:
        if not content or len(content) > MAX_KNOWLEDGE_UPLOAD_BYTES:
            raise DomainException(422, "knowledge_file_size_invalid")
        src_id = Ids.new_id("ksrc")
        resolved_media = (
            media_type or mimetypes.guess_type(filename)[0] or "application/octet-stream"
        )
        storage_key = f"knowledge/{base_id}/{doc_id}/{src_id}/{filename}"
        await self._storage.put_bytes(storage_key, content, resolved_media)
        src = KnowledgeSourceEntity(
            id=src_id,
            owner_id=owner_id,
            source_kind="upload",
            filename=filename,
            media_type=resolved_media,
            storage_key=storage_key,
            size_bytes=len(content),
            sha256=Hashes.sha256_hex(content),
            created_at=now,
        )
        await self._source_repository.insert(src)
        return src

    async def _enqueue_version(
        self,
        owner_id: str,
        doc: KnowledgeDocumentEntity,
        source_id: str,
        now: datetime,
        content_hash: str = "",
    ) -> KnowledgeDocumentVersionEntity:
        ver = KnowledgeDocumentVersionEntity(
            id=Ids.new_id("kver"),
            owner_id=owner_id,
            document_id=doc.id,
            source_id=source_id,
            content_hash=content_hash,
            state="queued",
            profile_id=self._embedding_client.profile_id,
            created_at=now,
        )
        await self._version_repository.insert(ver)
        doc.pending_version_id = ver.id
        doc.updated_at = now
        await self._document_repository.update_entity(doc)
        await self._job_repository.insert(self._build_ingestion_job(owner_id, doc.id, ver.id, now))
        return ver

    @staticmethod
    def _build_ingestion_job(
        owner_id: str, doc_id: str, version_id: str, now: datetime
    ) -> KnowledgeJobEntity:
        return KnowledgeJobEntity(
            id=Ids.new_id("kjob"),
            owner_id=owner_id,
            kind="ingestion",
            document_id=doc_id,
            version_id=version_id,
            status="queued",
            attempt=0,
            fencing_token=0,
            next_attempt_at=now,
            created_at=now,
            updated_at=now,
        )

    async def _require_active_document(self, base_id: str, doc_id: str) -> KnowledgeDocumentEntity:
        doc = await self._document_repository.select_by_id(doc_id)
        if doc is None or doc.deleted_time is not None or doc.knowledge_base_id != base_id:
            raise DomainException(404, "document_not_found")
        return doc

    @staticmethod
    def _to_import_response(
        base_id: str,
        doc: KnowledgeDocumentEntity,
        ver: KnowledgeDocumentVersionEntity,
    ) -> KnowledgeImportResponse:
        return KnowledgeImportResponse(
            document_id=doc.id,
            version_id=ver.id,
            state=ver.state,
            status_url=f"/api/v1/knowledge-bases/{base_id}/documents/{doc.id}",
        )

    async def _resolve_latest_version(
        self, doc: KnowledgeDocumentEntity
    ) -> KnowledgeDocumentVersionEntity | None:
        versions = await self._version_repository.list_by_document(doc.id)
        if not versions:
            return None
        return max(versions, key=lambda v: v.created_at)

    @classmethod
    def _to_response(
        cls,
        doc: KnowledgeDocumentEntity,
        latest: KnowledgeDocumentVersionEntity | None = None,
    ) -> KnowledgeDocumentResponse:
        return KnowledgeDocumentResponse(
            id=doc.id,
            knowledge_base_id=doc.knowledge_base_id,
            title=doc.title,
            active_version_id=doc.active_version_id,
            pending_version_id=doc.pending_version_id,
            latest_version=cls._to_version_response(latest) if latest is not None else None,
            created_at=doc.created_at,
            updated_at=doc.updated_at,
        )

    @staticmethod
    def _to_version_response(ver: KnowledgeDocumentVersionEntity) -> KnowledgeVersionResponse:
        return KnowledgeVersionResponse(
            id=ver.id,
            document_id=ver.document_id,
            source_id=ver.source_id,
            state=ver.state,
            profile_id=ver.profile_id,
            chunk_count=ver.chunk_count,
            error_code=ver.error_code,
            warnings=list(ver.warnings or []),
            created_at=ver.created_at,
            completed_at=ver.completed_at,
            activated_at=getattr(ver, "activated_at", None) or ver.completed_at,
        )
