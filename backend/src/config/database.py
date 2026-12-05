"""SQLAlchemy 2.0 异步数据库引擎与会话工厂（基于 asyncpg）。"""

from __future__ import annotations

from sqlalchemy.ext.asyncio import (
    AsyncEngine,
    AsyncSession,
    async_sessionmaker,
    create_async_engine,
)
from sqlalchemy.orm import DeclarativeBase

from config.athena_properties import DatabaseProperties


class Base(DeclarativeBase):
    """全项目共享的 SQLAlchemy 声明式 ORM 基类。"""


class DatabaseManager:
    """管理异步 PostgreSQL 连接池与 async_sessionmaker 生命周期。"""

    def __init__(self, props: DatabaseProperties) -> None:
        self._engine: AsyncEngine = create_async_engine(
            props.url,
            pool_size=max(1, props.pool_size),
            max_overflow=max(0, props.max_overflow),
            pool_pre_ping=True,
        )
        self._session_factory: async_sessionmaker[AsyncSession] = async_sessionmaker(
            self._engine,
            expire_on_commit=False,
        )

    @property
    def engine(self) -> AsyncEngine:
        return self._engine

    @property
    def session_factory(self) -> async_sessionmaker[AsyncSession]:
        return self._session_factory

    async def aclose(self) -> None:
        await self._engine.dispose()
