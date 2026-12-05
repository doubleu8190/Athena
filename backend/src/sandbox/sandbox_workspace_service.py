"""沙盒工作区输入文件装载与产物持久化服务（对应 SandboxWorkspaceService.java）。"""

from __future__ import annotations

import logging
from collections.abc import Sequence
from pathlib import PurePath

from config.athena_properties import AthenaProperties
from file.service.session_file_service import SessionFileService
from web.domain_exception import DomainException

from sandbox.sandbox_models import SandboxArtifactFile, SandboxInputFile, SavedArtifactInfo

logger = logging.getLogger(__name__)


class SandboxWorkspaceService:
    def __init__(
        self,
        session_file_service: SessionFileService,
        properties: AthenaProperties,
    ) -> None:
        self._session_file_service = session_file_service
        self._properties = properties

    async def load_input_files(
        self, session_id: str, owner_id: str, input_file_ids: Sequence[str]
    ) -> tuple[SandboxInputFile, ...]:
        if not input_file_ids:
            return ()
        max_total = self._properties.sandbox.max_input_total_bytes
        total_read = 0
        loaded: list[SandboxInputFile] = []
        allocated_lower: set[str] = set()
        next_suffix: dict[str, int] = {}
        for fid in dict.fromkeys(f.strip() for f in input_file_ids if f and f.strip()):
            entity, content = await self._session_file_service.download_file(session_id, owner_id, fid)
            total_read += len(content)
            if total_read > max_total:
                raise DomainException(422, "sandbox_input_files_too_large")
            safe_name = self._dedupe_filename(
                self._sanitize_flat_filename(entity.filename), allocated_lower, next_suffix
            )
            loaded.append(SandboxInputFile(filename=safe_name, content=content))
        return tuple(loaded)

    async def persist_artifacts(
        self,
        session_id: str,
        owner_id: str,
        tool_call_id: str,
        artifacts: Sequence[SandboxArtifactFile],
    ) -> tuple[SavedArtifactInfo, ...]:
        if not artifacts or not tool_call_id:
            return ()
        cfg = self._properties.sandbox
        saved: list[SavedArtifactInfo] = []
        total_bytes = 0
        for idx, artifact in enumerate(artifacts[: cfg.max_artifacts]):
            size = len(artifact.content)
            if size > cfg.max_artifact_bytes or total_bytes + size > cfg.max_artifacts_total_bytes:
                continue
            try:
                res = await self._session_file_service.save_artifact(
                    session_id, owner_id, tool_call_id, idx, artifact.filename, artifact.content
                )
                total_bytes += size
                saved.append(
                    SavedArtifactInfo(
                        file_id=res.id,
                        filename=res.filename,
                        mime_type=res.mime_type,
                        size_bytes=res.size_bytes,
                        output_index=idx,
                    )
                )
            except Exception as exc:
                logger.warning("sandbox_artifact_persist_failed err=%s", type(exc).__name__)
        return tuple(saved)

    @staticmethod
    def _sanitize_flat_filename(raw: str | None) -> str:
        base = PurePath((raw or "").replace("\\", "/")).name.strip()
        return base[:255] if base and base not in {".", ".."} else "input_file"

    @staticmethod
    def _dedupe_filename(
        filename: str, allocated_lower: set[str], next_suffix: dict[str, int]
    ) -> str:
        key = filename.lower()
        if key not in allocated_lower:
            allocated_lower.add(key)
            return filename
        dot = filename.rfind(".")
        stem, ext = (filename[:dot], filename[dot:]) if dot > 0 else (filename, "")
        idx = max(2, next_suffix.get(key, 2))
        while True:
            cand = f"{stem}_{idx}{ext}"
            idx += 1
            if cand.lower() not in allocated_lower:
                allocated_lower.add(cand.lower())
                next_suffix[key] = idx
                return cand
