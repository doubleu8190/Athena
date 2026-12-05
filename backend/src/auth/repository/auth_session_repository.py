"""认证会话异步 Repository（对应 AuthSessionRepository.java）。"""

from __future__ import annotations

from datetime import datetime

from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from auth.entity.auth_session_entity import AuthSessionEntity


class AuthSessionRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: AuthSessionEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_active_by_token_hash(
        self, token_hash: str, now: datetime
    ) -> AuthSessionEntity | None:
        async with self._sessions() as session:
            stmt = select(AuthSessionEntity).where(
                AuthSessionEntity.token_hash == token_hash,
                AuthSessionEntity.revoked_at.is_(None),
                AuthSessionEntity.expires_at > now,
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def select_by_id(self, session_id: str) -> AuthSessionEntity | None:
        async with self._sessions() as session:
            return await session.get(AuthSessionEntity, session_id)

    async def revoke_by_id(self, session_id: str, revoked_at: datetime) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    update(AuthSessionEntity)
                    .where(AuthSessionEntity.id == session_id)
                    .values(revoked_at=revoked_at)
                )

    async def revoke_all_for_user(self, user_id: str, revoked_at: datetime) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    update(AuthSessionEntity)
                    .where(
                        AuthSessionEntity.user_id == user_id,
                        AuthSessionEntity.revoked_at.is_(None),
                    )
                    .values(revoked_at=revoked_at)
                )
