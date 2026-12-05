"""系统提示词管理服务（对应 SystemPromptService.java）。"""

from __future__ import annotations

from config.time_config import TimeConfig
from security.model.auth_context import AuthContext
from security.model.user_role import UserRole
from web.domain_exception import DomainException

from common.ids import Ids
from systemprompt.entity.system_prompt_setting_entity import SystemPromptSettingEntity
from systemprompt.entity.system_prompt_version_entity import SystemPromptVersionEntity
from systemprompt.model.system_prompt_models import (
    RestoreSystemPromptRequest,
    SaveSystemPromptRequest,
    SystemPromptVersionListResponse,
    SystemPromptVersionResponse,
)
from systemprompt.repository.system_prompt_setting_repository import SystemPromptSettingRepository
from systemprompt.repository.system_prompt_version_repository import SystemPromptVersionRepository

DEFAULT_MAIN_SYSTEM_PROMPT = "你是 Athena 企业级智能助手，请准确、简洁、安全地协助用户完成任务。"
DEFAULT_COMPRESSION_SYSTEM_PROMPT = (
    "请将历史对话压缩为简洁、准确的事实摘要，保留关键约束、已确认结论与未完成事项。"
)


class SystemPromptService:
    ALLOWED_KINDS = frozenset({"main", "compression", "auto_title", "safe_stop"})

    def __init__(
        self,
        setting_repository: SystemPromptSettingRepository,
        version_repository: SystemPromptVersionRepository,
    ) -> None:
        self._setting_repository = setting_repository
        self._version_repository = version_repository

    @classmethod
    def _default_content_for_kind(cls, kind: str) -> str:
        if kind == "compression":
            return DEFAULT_COMPRESSION_SYSTEM_PROMPT
        return DEFAULT_MAIN_SYSTEM_PROMPT

    async def _ensure_initialized(self, kind: str) -> SystemPromptVersionEntity:
        """首次访问空库时自动初始化默认基线版本，避免管理端系统提示词页返回 404。"""
        setting = await self._setting_repository.select_by_kind(kind)
        if setting is not None:
            ver = await self._version_repository.select_by_id(setting.current_version_id)
            if ver is not None:
                return ver
        now = TimeConfig.utc_now()
        entity = SystemPromptVersionEntity(
            id=Ids.new_id("spv"),
            kind=kind,
            version=1,
            content=self._default_content_for_kind(kind),
            restored_from_version_id=None,
            created_by=None,
            created_at=now,
        )
        await self._version_repository.insert(entity)
        await self._setting_repository.upsert(
            SystemPromptSettingEntity(kind=kind, current_version_id=entity.id, updated_at=now)
        )
        return entity

    async def resolve_active_content(self, kind: str) -> str:
        setting = await self._setting_repository.select_by_kind(kind)
        if setting is None:
            return self._default_content_for_kind(kind) if kind in {"main", "compression"} else ""
        ver = await self._version_repository.select_by_id(setting.current_version_id)
        return ver.content if ver is not None else self._default_content_for_kind(kind)

    async def resolve_active_version_id(self, kind: str) -> str:
        """获取指定系统提示词的当前生效版本 ID；空库时自动初始化基线版本。"""
        ver = await self._ensure_initialized(kind)
        return ver.id

    async def get_current(self, ctx: AuthContext, kind: str) -> SystemPromptVersionResponse:
        self._require_super_admin(ctx)
        self._validate_kind(kind)
        ver = await self._ensure_initialized(kind)
        return self._to_response(ver)

    async def list_versions(
        self, ctx: AuthContext, kind: str, *, page: int = 1, page_size: int = 20
    ) -> SystemPromptVersionListResponse:
        self._require_super_admin(ctx)
        self._validate_kind(kind)
        await self._ensure_initialized(kind)
        rows = await self._version_repository.list_by_kind(kind)
        bounded_size = max(1, min(100, page_size))
        start = max(0, (page - 1) * bounded_size)
        sliced = rows[start : start + bounded_size]
        return SystemPromptVersionListResponse(
            items=[self._to_response(r) for r in sliced],
            page=page,
            page_size=bounded_size,
            total=len(rows),
        )

    async def get_version(
        self, ctx: AuthContext, kind: str, version_id: str
    ) -> SystemPromptVersionResponse:
        self._require_super_admin(ctx)
        self._validate_kind(kind)
        ver = await self._version_repository.select_by_id(version_id)
        if ver is None or ver.kind != kind:
            raise DomainException(404, "system_prompt_version_not_found")
        return self._to_response(ver)

    async def save_version(
        self, ctx: AuthContext, kind: str, req: SaveSystemPromptRequest
    ) -> SystemPromptVersionResponse:
        self._require_super_admin(ctx)
        self._validate_kind(kind)
        if req.expected_current_version_id is not None:
            setting = await self._setting_repository.select_by_kind(kind)
            current_id = setting.current_version_id if setting is not None else None
            if current_id != req.expected_current_version_id:
                raise DomainException(409, "system_prompt_version_conflict")
        now = TimeConfig.utc_now()
        next_ver = await self._version_repository.next_version(kind)
        entity = SystemPromptVersionEntity(
            id=Ids.new_id("spv"),
            kind=kind,
            version=next_ver,
            content=req.content.strip(),
            note=req.note.strip() if req.note else None,
            restored_from_version_id=None,
            created_by=ctx.user.id,
            created_at=now,
        )
        await self._version_repository.insert(entity)
        await self._setting_repository.upsert(
            SystemPromptSettingEntity(kind=kind, current_version_id=entity.id, updated_at=now)
        )
        return self._to_response(entity)

    async def restore_version(
        self, ctx: AuthContext, kind: str, req: RestoreSystemPromptRequest
    ) -> SystemPromptVersionResponse:
        self._require_super_admin(ctx)
        self._validate_kind(kind)
        if req.expected_current_version_id is not None:
            setting = await self._setting_repository.select_by_kind(kind)
            current_id = setting.current_version_id if setting is not None else None
            if current_id != req.expected_current_version_id:
                raise DomainException(409, "system_prompt_version_conflict")
        source_id = req.resolved_source_version_id()
        if not source_id:
            raise DomainException(422, "system_prompt_version_invalid")
        source = await self._version_repository.select_by_id(source_id)
        if source is None or source.kind != kind:
            raise DomainException(404, "system_prompt_version_not_found")
        now = TimeConfig.utc_now()
        next_ver = await self._version_repository.next_version(kind)
        restored = SystemPromptVersionEntity(
            id=Ids.new_id("spv"),
            kind=kind,
            version=next_ver,
            content=source.content,
            restored_from_version_id=source.id,
            created_by=ctx.user.id,
            created_at=now,
        )
        await self._version_repository.insert(restored)
        await self._setting_repository.upsert(
            SystemPromptSettingEntity(kind=kind, current_version_id=restored.id, updated_at=now)
        )
        return self._to_response(restored)

    @classmethod
    def _validate_kind(cls, kind: str) -> None:
        if kind not in cls.ALLOWED_KINDS:
            raise DomainException(422, "system_prompt_kind_invalid")

    @staticmethod
    def _require_super_admin(ctx: AuthContext) -> None:
        if ctx.user.role is not UserRole.SUPER_ADMIN:
            raise DomainException(403, "super_admin_required")

    @staticmethod
    def _to_response(entity: SystemPromptVersionEntity) -> SystemPromptVersionResponse:
        return SystemPromptVersionResponse(
            id=entity.id,
            kind=entity.kind,
            version=entity.version,
            content=entity.content,
            note=entity.note,
            restored_from_version_id=entity.restored_from_version_id,
            created_by=entity.created_by,
            created_at=entity.created_at,
        )
