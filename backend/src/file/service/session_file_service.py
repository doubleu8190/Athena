"""会话文件管理服务（对应 SessionFileService.java，含幂等去重与文档正文自动提取）。"""

from __future__ import annotations

import asyncio
import mimetypes
from pathlib import PurePath
from typing import Literal

from config.time_config import TimeConfig
from knowledge.pipeline.document_parser_service import DocumentParserService
from session.repository.session_repository import SessionRepository
from storage.object_storage_service import ObjectStorageService
from web.domain_exception import DomainException

from common.hashes import Hashes
from common.ids import Ids
from file.entity.session_file_entity import SessionFileEntity
from file.model.file_models import (
    SessionFileContentResponse,
    SessionFileListResponse,
    SessionFileResponse,
)
from file.repository.session_file_repository import SessionFileRepository

_EXTRACTABLE_EXTS = frozenset(
    {".txt", ".md", ".markdown", ".csv", ".tsv", ".json", ".xml", ".html", ".htm", ".pdf", ".docx", ".xlsx", ".pptx"}
)


class SessionFileService:
    MAX_FILE_BYTES = 20 * 1024 * 1024

    def __init__(
        self,
        file_repository: SessionFileRepository,
        session_repository: SessionRepository,
        storage: ObjectStorageService,
        *,
        document_parser: DocumentParserService | None = None,
    ) -> None:
        self._file_repository = file_repository
        self._session_repository = session_repository
        self._storage = storage
        self._document_parser = document_parser or DocumentParserService()

    async def upload_file(
        self,
        session_id: str,
        owner_id: str,
        filename: str,
        content: bytes,
        *,
        mime_type: str | None = None,
        label: str | None = None,
        idempotency_key: str | None = None,
    ) -> SessionFileResponse:
        if await self._session_repository.select_visible(owner_id, session_id) is None:
            raise DomainException(404, "session_not_found")
        if not content or len(content) > self.MAX_FILE_BYTES:
            raise DomainException(422, "file_size_invalid")
        safe_name = PurePath(filename.replace("\\", "/")).name.strip() or "upload.bin"
        resolved_mime = (
            mime_type or mimetypes.guess_type(safe_name)[0] or "application/octet-stream"
        )
        sha256 = Hashes.sha256_hex(content)
        norm_idem = idempotency_key.strip() if idempotency_key and idempotency_key.strip() else None
        fingerprint = Hashes.sha256_hex(
            f"{safe_name}|{resolved_mime}|{len(content)}|{sha256}".encode()
        )
        if norm_idem is not None and hasattr(self._file_repository, "select_by_idempotency_key"):
            existing = await self._file_repository.select_by_idempotency_key(
                session_id, owner_id, norm_idem
            )
            if existing is not None:
                existing_fp = getattr(existing, "request_fingerprint", None)
                if existing_fp and existing_fp != fingerprint:
                    raise DomainException(409, "session_file_idempotency_conflict")
                return self._to_response(existing)

        file_id = Ids.new_id("file")
        object_key = f"session-files/{session_id}/{file_id}/{safe_name}"
        await self._storage.put_bytes(object_key, content, resolved_mime)

        extraction_status, extracted_key, extracted_bytes, extraction_err = (
            await self._extract_text_if_supported(
                session_id, file_id, safe_name, resolved_mime, content
            )
        )

        entity = SessionFileEntity(
            id=file_id,
            session_id=session_id,
            owner_id=owner_id,
            source="upload",
            filename=safe_name,
            label=label.strip() if label else None,
            mime_type=resolved_mime,
            size_bytes=len(content),
            sha256=sha256,
            object_key=object_key,
            extraction_status=extraction_status,
            extracted_text_key=extracted_key,
            extracted_text_bytes=extracted_bytes,
            extraction_error_code=extraction_err,
            created_at=TimeConfig.utc_now(),
        )
        if norm_idem is not None and hasattr(entity, "idempotency_key"):
            entity.idempotency_key = norm_idem
        if hasattr(entity, "request_fingerprint"):
            entity.request_fingerprint = fingerprint
        await self._file_repository.insert(entity)
        return self._to_response(entity)

    async def _extract_text_if_supported(
        self,
        session_id: str,
        file_id: str,
        filename: str,
        mime_type: str,
        content: bytes,
    ) -> tuple[str, str | None, int | None, str | None]:
        ext = PurePath(filename).suffix.lower()
        if ext not in _EXTRACTABLE_EXTS and not mime_type.startswith("text/"):
            return "none", None, None, None
        try:
            if ext in {".pdf", ".docx", ".xlsx", ".pptx", ".html", ".htm"}:
                # DocumentParserService.parse 可能触发同步远程 OCR，卸载到线程池避免阻塞事件循环
                text = await asyncio.to_thread(self._document_parser.parse, filename, content)
            else:
                text = content.decode("utf-8", errors="replace")
            encoded = text.encode("utf-8")
            extracted_key = f"session-files-extracted/{session_id}/{file_id}.txt"
            await self._storage.put_bytes(extracted_key, encoded, "text/plain; charset=utf-8")
            return "ready", extracted_key, len(encoded), None
        except Exception:
            return "failed", None, None, "file_text_extraction_failed"

    async def save_artifact(
        self,
        session_id: str,
        owner_id: str,
        tool_call_id: str,
        output_index: int,
        filename: str,
        content: bytes,
    ) -> SessionFileResponse:
        safe_name = PurePath(filename.replace("\\", "/")).name.strip() or f"artifact_{output_index}"
        resolved_mime = mimetypes.guess_type(safe_name)[0] or "application/octet-stream"
        file_id = Ids.new_id("file")
        sha256 = Hashes.sha256_hex(content)
        object_key = f"session-artifacts/{session_id}/{tool_call_id}/{output_index}/{safe_name}"
        await self._storage.put_bytes(object_key, content, resolved_mime)
        entity = SessionFileEntity(
            id=file_id,
            session_id=session_id,
            owner_id=owner_id,
            source="artifact",
            filename=safe_name,
            mime_type=resolved_mime,
            size_bytes=len(content),
            sha256=sha256,
            object_key=object_key,
            extraction_status="none",
            tool_call_id=tool_call_id,
            output_index=output_index,
            created_at=TimeConfig.utc_now(),
        )
        await self._file_repository.insert(entity)
        return self._to_response(entity)

    async def list_files(
        self,
        session_id: str,
        owner_id: str,
        *,
        after_file_id: str | None = None,
        limit: int = 50,
    ) -> SessionFileListResponse:
        if await self._session_repository.select_visible(owner_id, session_id) is None:
            raise DomainException(404, "session_not_found")
        rows = await self._file_repository.list_visible(
            session_id, owner_id, after_file_id=after_file_id, limit=limit + 1
        )
        has_more = len(rows) > limit
        page_rows = rows[:limit]
        next_cursor = page_rows[-1].id if has_more and page_rows else None
        return SessionFileListResponse(
            items=[self._to_response(r) for r in page_rows], next_after_file_id=next_cursor
        )

    async def get_file(self, session_id: str, owner_id: str, file_id: str) -> SessionFileResponse:
        """查询单个会话文件元数据（校验会话与文件归属）。"""
        entity = await self._file_repository.get_visible(session_id, owner_id, file_id)
        if entity is None:
            raise DomainException(404, "session_file_not_found")
        return self._to_response(entity)

    async def download_file(
        self, session_id: str, owner_id: str, file_id: str
    ) -> tuple[SessionFileEntity, bytes]:
        entity = await self._file_repository.get_visible(session_id, owner_id, file_id)
        if entity is None:
            raise DomainException(404, "session_file_not_found")
        content = await self._storage.get_bytes(entity.object_key)
        return entity, content

    async def open_preview(
        self, session_id: str, owner_id: str, file_id: str
    ) -> tuple[SessionFileEntity, bytes]:
        """安全内联预览（配合控制器 CSP sandbox 与 nosniff 响应头隔离）。"""
        return await self.download_file(session_id, owner_id, file_id)

    async def read_text(
        self,
        session_id: str,
        owner_id: str,
        file_id: str,
        *,
        offset: int = 0,
        limit_bytes: int = 65536,
    ) -> SessionFileContentResponse:
        """按字节偏移分片读取文件文本内容（优先读取已提取的 extracted_text_key）。"""
        entity = await self._file_repository.get_visible(session_id, owner_id, file_id)
        if entity is None:
            raise DomainException(404, "session_file_not_found")
        extracted_key = getattr(entity, "extracted_text_key", None)
        source_kind: Literal["raw_text", "extracted_document"]
        if entity.extraction_status == "ready" and extracted_key:
            raw = await self._storage.get_bytes(extracted_key)
            source_kind = "extracted_document"
        else:
            raw = await self._storage.get_bytes(entity.object_key)
            source_kind = "raw_text"
        total_bytes = len(raw)
        start = min(max(offset, 0), total_bytes)
        end = min(start + max(limit_bytes, 1), total_bytes)
        text = raw[start:end].decode("utf-8", errors="replace")
        eof = end >= total_bytes
        return SessionFileContentResponse(
            file=self._to_response(entity),
            content=text,
            offset=start,
            next_offset=end,
            eof=eof,
            truncated=not eof,
            source_kind=source_kind,
        )

    async def delete_file(self, session_id: str, owner_id: str, file_id: str) -> None:
        deleted = await self._file_repository.soft_delete(
            session_id, owner_id, file_id, TimeConfig.utc_now()
        )
        if not deleted:
            raise DomainException(404, "session_file_not_found")

    @staticmethod
    def _to_response(entity: SessionFileEntity) -> SessionFileResponse:
        return SessionFileResponse(
            id=entity.id,
            session_id=entity.session_id,
            filename=entity.filename,
            label=entity.label,
            mime_type=entity.mime_type,
            size_bytes=entity.size_bytes,
            source=entity.source,
            extraction_status=entity.extraction_status,
            extracted_text_bytes=entity.extracted_text_bytes,
            extraction_error_code=entity.extraction_error_code,
            created_at=entity.created_at,
        )
