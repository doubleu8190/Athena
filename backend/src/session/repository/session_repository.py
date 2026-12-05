"""会话表异步 Repository（对应 SessionRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import func, select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from session.entity.session_entity import SessionEntity


def _escape_like_pattern(keyword: str) -> str:
    """转义 LIKE 通配符，防止用户输入 % / _ 干扰模糊查询。"""
    return keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")


class SessionRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: SessionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, session_id: str) -> SessionEntity | None:
        async with self._sessions() as session:
            return await session.get(SessionEntity, session_id)

    async def select_visible(self, owner_id: str, session_id: str) -> SessionEntity | None:
        async with self._sessions() as session:
            stmt = select(SessionEntity).where(
                SessionEntity.id == session_id,
                SessionEntity.owner_id == owner_id,
                SessionEntity.deleted_time.is_(None),
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    def _apply_list_filters(
        self,
        stmt,
        owner_id: str,
        *,
        project_id: str | None = None,
        unbound: bool = False,
        q: str | None = None,
    ):
        stmt = stmt.where(
            SessionEntity.owner_id == owner_id,
            SessionEntity.deleted_time.is_(None),
        )
        if unbound:
            stmt = stmt.where(SessionEntity.project_id.is_(None))
        elif project_id is not None:
            stmt = stmt.where(SessionEntity.project_id == project_id)
        if q is not None and q.strip():
            escaped = _escape_like_pattern(q.strip())
            stmt = stmt.where(SessionEntity.title.ilike(f"%{escaped}%", escape="\\"))
        return stmt

    async def list_by_owner(
        self,
        owner_id: str,
        *,
        project_id: str | None = None,
        unbound: bool = False,
        q: str | None = None,
        offset: int = 0,
        limit: int = 50,
    ) -> list[SessionEntity]:
        async with self._sessions() as session:
            stmt = self._apply_list_filters(
                select(SessionEntity),
                owner_id,
                project_id=project_id,
                unbound=unbound,
                q=q,
            )
            stmt = stmt.order_by(SessionEntity.updated_at.desc()).offset(offset).limit(limit)
            return list((await session.execute(stmt)).scalars().all())

    async def count_by_owner(
        self,
        owner_id: str,
        *,
        project_id: str | None = None,
        unbound: bool = False,
        q: str | None = None,
    ) -> int:
        async with self._sessions() as session:
            stmt = self._apply_list_filters(
                select(func.count(SessionEntity.id)),
                owner_id,
                project_id=project_id,
                unbound=unbound,
                q=q,
            )
            return int((await session.execute(stmt)).scalar_one())

    async def update_entity(self, entity: SessionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)

    async def soft_delete(self, owner_id: str, session_id: str, deleted_at: datetime) -> bool:
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(SessionEntity)
                    .where(
                        SessionEntity.id == session_id,
                        SessionEntity.owner_id == owner_id,
                        SessionEntity.deleted_time.is_(None),
                    )
                    .values(deleted_time=deleted_at, updated_at=deleted_at)
                )
                return (res.rowcount or 0) > 0
