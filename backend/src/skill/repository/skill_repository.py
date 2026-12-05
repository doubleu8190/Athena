"""Skill 异步 Repository（对应 SkillRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from skill.entity.skill_entity import SkillEntity
from skill.entity.skill_version_entity import SkillVersionEntity


class SkillRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: SkillEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def insert_with_initial_version(
        self, skill: SkillEntity, version: SkillVersionEntity
    ) -> None:
        """同事务两阶段落库：先写 skills(current_version_id=None)，flush 后写版本再回填指针。"""
        target_ver_id = skill.active_version_id or version.id
        skill.active_version_id = None
        async with self._sessions() as session:
            async with session.begin():
                session.add(skill)
                await session.flush()
                session.add(version)
                await session.flush()
                skill.active_version_id = target_ver_id

    async def select_by_id(self, skill_id: str) -> SkillEntity | None:
        async with self._sessions() as session:
            return await session.get(SkillEntity, skill_id)

    async def list_active(self, *, enabled_only: bool = False) -> list[SkillEntity]:
        async with self._sessions() as session:
            stmt = select(SkillEntity).where(SkillEntity.deleted_time.is_(None))
            if enabled_only:
                stmt = stmt.where(SkillEntity.enabled.is_(True))
            stmt = stmt.order_by(SkillEntity.updated_at.desc())
            return list((await session.execute(stmt)).scalars().all())

    async def update_entity(self, entity: SkillEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def soft_delete(self, skill_id: str, deleted_at: datetime) -> bool:
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(SkillEntity)
                    .where(SkillEntity.id == skill_id, SkillEntity.deleted_time.is_(None))
                    .values(deleted_time=deleted_at, updated_at=deleted_at)
                )
                return int(getattr(res, "rowcount", 0) or 0) > 0
