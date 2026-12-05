"""会话文件异步 Repository（对应 SessionFileRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import delete, select, tuple_
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from file.entity.session_file_entity import SessionFileEntity


class SessionFileRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: SessionFileEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def get_visible(
        self, session_id: str, owner_id: str, file_id: str
    ) -> SessionFileEntity | None:
        async with self._sessions() as session:
            stmt = select(SessionFileEntity).where(
                SessionFileEntity.id == file_id,
                SessionFileEntity.session_id == session_id,
                SessionFileEntity.owner_id == owner_id,
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def list_visible(
        self,
        session_id: str,
        owner_id: str,
        *,
        after_file_id: str | None = None,
        limit: int = 50,
    ) -> list[SessionFileEntity]:
        async with self._sessions() as session:
            stmt = select(SessionFileEntity).where(
                SessionFileEntity.session_id == session_id,
                SessionFileEntity.owner_id == owner_id,
            )
            if after_file_id:
                anchor = await session.get(SessionFileEntity, after_file_id)
                if anchor is not None and anchor.session_id == session_id:
                    stmt = stmt.where(
                        tuple_(SessionFileEntity.created_at, SessionFileEntity.id)
                        > (anchor.created_at, anchor.id)
                    )
            stmt = stmt.order_by(
                SessionFileEntity.created_at.asc(), SessionFileEntity.id.asc()
            ).limit(limit)
            return list((await session.execute(stmt)).scalars().all())

    async def soft_delete(
        self, session_id: str, owner_id: str, file_id: str, deleted_at: datetime
    ) -> bool:
        del deleted_at
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    delete(SessionFileEntity).where(
                        SessionFileEntity.id == file_id,
                        SessionFileEntity.session_id == session_id,
                        SessionFileEntity.owner_id == owner_id,
                    )
                )
                return (res.rowcount or 0) > 0

    async def select_by_idempotency_key(
        self, session_id: str, owner_id: str, idempotency_key: str
    ) -> SessionFileEntity | None:
        async with self._sessions() as session:
            stmt = select(SessionFileEntity).where(
                SessionFileEntity.session_id == session_id,
                SessionFileEntity.owner_id == owner_id,
                SessionFileEntity.idempotency_key == idempotency_key,
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def list_all_object_keys(self) -> set[str]:
        async with self._sessions() as session:
            stmt = select(SessionFileEntity.object_key, SessionFileEntity.extracted_text_key)
            keys: set[str] = set()
            for obj_key, ext_key in (await session.execute(stmt)).all():
                if obj_key:
                    keys.add(obj_key)
                if ext_key:
                    keys.add(ext_key)
            return keys
