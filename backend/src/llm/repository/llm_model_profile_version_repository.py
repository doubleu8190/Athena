"""LLM 模型配置版本异步 Repository（对应 LlmModelProfileVersionRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from llm.entity.llm_model_profile_version_entity import LlmModelProfileVersionEntity


class LlmModelProfileVersionRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: LlmModelProfileVersionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def update_entity(self, entity: LlmModelProfileVersionEntity) -> None:
        """原地合并更新模型配置版本，避免单主键 llm_model_profile_versions_pkey 冲突。"""
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def select_by_id(self, version_id: str) -> LlmModelProfileVersionEntity | None:
        async with self._sessions() as session:
            return await session.get(LlmModelProfileVersionEntity, version_id)

    async def select_latest_by_profile_id(
        self, profile_id: str
    ) -> LlmModelProfileVersionEntity | None:
        async with self._sessions() as session:
            stmt = (
                select(LlmModelProfileVersionEntity)
                .where(
                    LlmModelProfileVersionEntity.profile_id == profile_id,
                    LlmModelProfileVersionEntity.deleted_time.is_(None),
                )
                .order_by(LlmModelProfileVersionEntity.version.desc())
                .limit(1)
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def list_latest_all(self) -> list[LlmModelProfileVersionEntity]:
        async with self._sessions() as session:
            stmt = (
                select(LlmModelProfileVersionEntity)
                .where(LlmModelProfileVersionEntity.deleted_time.is_(None))
                .order_by(
                    LlmModelProfileVersionEntity.profile_id.asc(),
                    LlmModelProfileVersionEntity.version.desc(),
                )
            )
            rows = list((await session.execute(stmt)).scalars().all())
            latest: dict[str, LlmModelProfileVersionEntity] = {}
            for r in rows:
                latest.setdefault(r.profile_id, r)
            return list(latest.values())

    async def soft_delete_by_profile_id(self, profile_id: str, deleted_at: datetime) -> bool:
        """按 profile_id 软删除全部未删除版本并同步停用。"""
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(LlmModelProfileVersionEntity)
                    .where(
                        LlmModelProfileVersionEntity.profile_id == profile_id,
                        LlmModelProfileVersionEntity.deleted_time.is_(None),
                    )
                    .values(deleted_time=deleted_at, enabled=False)
                )
                return (res.rowcount or 0) > 0
