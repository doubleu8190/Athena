"""Skill 版本异步 Repository（对应 SkillVersionRepository.java）。"""

from __future__ import annotations

from typing import Any

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from skill.entity.skill_version_entity import SkillVersionEntity


class SkillVersionRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: SkillVersionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def update_entity(self, entity: SkillVersionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def select_by_id(self, version_id: str) -> SkillVersionEntity | None:
        async with self._sessions() as session:
            return await session.get(SkillVersionEntity, version_id)

    async def list_by_skill(self, skill_id: str) -> list[SkillVersionEntity]:
        async with self._sessions() as session:
            stmt = (
                select(SkillVersionEntity)
                .where(SkillVersionEntity.skill_id == skill_id)
                .order_by(SkillVersionEntity.created_at.desc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def list_all_object_keys(self) -> set[str]:
        """返回所有 Skill 版本引用的对象存储键，供离线维护任务防误删校验。"""
        async with self._sessions() as session:
            stmt = select(SkillVersionEntity.package_object_key).where(
                SkillVersionEntity.package_object_key.is_not(None)
            )
            result: Any = await session.execute(stmt)
            return {str(k) for k in result.scalars().all() if k}
