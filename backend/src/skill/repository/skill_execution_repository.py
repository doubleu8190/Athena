"""Skill 执行记录异步 Repository（对应 SkillExecutionRepository.java）。"""

from __future__ import annotations

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from skill.entity.skill_execution_entity import SkillExecutionEntity


class SkillExecutionRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: SkillExecutionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def update_entity(self, entity: SkillExecutionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def select_by_call_id(self, call_id: str) -> SkillExecutionEntity | None:
        """按 tool_call_id 或执行 ID 查询 Skill 脚本执行记录。"""
        async with self._sessions() as session:
            stmt = (
                select(SkillExecutionEntity)
                .where(
                    (SkillExecutionEntity.tool_call_id == call_id)
                    | (SkillExecutionEntity.id == call_id)
                )
                .order_by(SkillExecutionEntity.created_at.desc())
                .limit(1)
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def list_all_object_keys(self) -> set[str]:
        """返回所有 Skill 执行日志引用的对象存储键，供离线维护任务防误删校验。"""
        async with self._sessions() as session:
            stmt = select(SkillExecutionEntity.log_object_key).where(
                SkillExecutionEntity.log_object_key.is_not(None)
            )
            return {k for k in (await session.execute(stmt)).scalars().all() if k}
