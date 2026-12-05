"""Skill 版本异步 Repository（对应 SkillVersionRepository.java）。"""

from __future__ import annotations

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
