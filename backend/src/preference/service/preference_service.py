"""用户偏好与显式记忆业务服务（对应 PreferenceService.java）。"""

from __future__ import annotations

from config.time_config import TimeConfig
from web.domain_exception import DomainException

from common.ids import Ids
from common.prompt_boundary_sanitizer import PromptBoundarySanitizer
from preference.entity.user_memory_entity import UserMemoryEntity
from preference.entity.user_work_profile_entity import UserWorkProfileEntity
from preference.model.preference_models import (
    CreateMemoryRequest,
    UpdateMemoryRequest,
    UpdateWorkProfileRequest,
    UserMemoryListResponse,
    UserMemoryResponse,
    UserWorkProfileResponse,
)
from preference.model.user_memory_source import UserMemorySource
from preference.repository.user_memory_repository import UserMemoryRepository
from preference.repository.user_work_profile_repository import UserWorkProfileRepository


class PreferenceService:
    MAX_MEMORIES = 50

    def __init__(
        self,
        profile_repository: UserWorkProfileRepository,
        memory_repository: UserMemoryRepository,
    ) -> None:
        self._profile_repository = profile_repository
        self._memory_repository = memory_repository

    async def get_profile(self, user_id: str) -> UserWorkProfileResponse:
        row = await self._profile_repository.select_by_user_id(user_id)
        if row is None:
            return UserWorkProfileResponse(
                custom_instructions="", memory_enabled=True, updated_at=None
            )
        return UserWorkProfileResponse(
            custom_instructions=row.custom_instructions or "",
            memory_enabled=row.memory_enabled,
            updated_at=row.updated_at,
        )

    async def update_profile(
        self, user_id: str, req: UpdateWorkProfileRequest
    ) -> UserWorkProfileResponse:
        now = TimeConfig.utc_now()
        entity = UserWorkProfileEntity(
            user_id=user_id,
            custom_instructions=req.custom_instructions.strip(),
            memory_enabled=req.memory_enabled,
            updated_at=now,
        )
        await self._profile_repository.upsert(entity)
        return await self.get_profile(user_id)

    async def is_memory_enabled(self, user_id: str) -> bool:
        row = await self._profile_repository.select_by_user_id(user_id)
        return True if row is None else bool(row.memory_enabled)

    async def list_memories(self, user_id: str) -> UserMemoryListResponse:
        rows = await self._memory_repository.list_by_user_id(user_id)
        items = [self._to_memory_response(r) for r in rows]
        return UserMemoryListResponse(items=items, total=len(items), limit=self.MAX_MEMORIES)

    async def create_memory(
        self,
        user_id: str,
        req: CreateMemoryRequest,
        *,
        source: UserMemorySource = UserMemorySource.MANUAL,
    ) -> UserMemoryResponse:
        if not await self.is_memory_enabled(user_id):
            raise DomainException(409, "user_memory_disabled")
        existing = await self._memory_repository.list_by_user_id(user_id)
        if len(existing) >= self.MAX_MEMORIES:
            raise DomainException(409, "user_memory_limit_reached")
        now = TimeConfig.utc_now()
        entity = UserMemoryEntity(
            id=Ids.new_id("mem"),
            user_id=user_id,
            content=req.content.strip(),
            source=source.value,
            created_at=now,
            updated_at=now,
        )
        await self._memory_repository.insert(entity)
        return self._to_memory_response(entity)

    async def update_memory(
        self, user_id: str, memory_id: str, req: UpdateMemoryRequest
    ) -> UserMemoryResponse:
        entity = await self._memory_repository.select_visible(user_id, memory_id)
        if entity is None:
            raise DomainException(404, "user_memory_not_found")
        entity.content = req.content.strip()
        entity.updated_at = TimeConfig.utc_now()
        await self._memory_repository.update_entity(entity)
        return self._to_memory_response(entity)

    async def delete_memory(self, user_id: str, memory_id: str) -> None:
        deleted = await self._memory_repository.soft_delete(user_id, memory_id, TimeConfig.utc_now())
        if not deleted:
            raise DomainException(404, "user_memory_not_found")

    async def build_preference_prompt_context(self, user_id: str) -> str | None:
        """构建经边界标签包裹的用户工作偏好与显式记忆文本块。"""
        blocks: list[str] = []
        profile = await self._profile_repository.select_by_user_id(user_id)
        if (
            profile is not None
            and profile.custom_instructions
            and profile.custom_instructions.strip()
        ):
            wrapped = PromptBoundarySanitizer.wrap_tag(
                PromptBoundarySanitizer.USER_WORK_PROFILE_TAG,
                profile.custom_instructions.strip(),
            )
            if wrapped:
                blocks.append(wrapped)
        if profile is None or profile.memory_enabled:
            memories = await self._memory_repository.list_by_user_id(user_id)
            if memories:
                mem_lines = [f"- {m.content}" for m in memories]
                wrapped_mem = PromptBoundarySanitizer.wrap_tag(
                    PromptBoundarySanitizer.USER_EXPLICIT_MEMORIES_TAG,
                    "\n".join(mem_lines),
                )
                if wrapped_mem:
                    blocks.append(wrapped_mem)
        return "\n\n".join(blocks) if blocks else None

    @staticmethod
    def _to_memory_response(entity: UserMemoryEntity) -> UserMemoryResponse:
        return UserMemoryResponse(
            id=entity.id,
            content=entity.content,
            source=entity.source,
            created_at=entity.created_at,
            updated_at=entity.updated_at,
        )
