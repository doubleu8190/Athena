"""认证会话 ORM 实体（对应 AuthSessionEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import DateTime, String
from sqlalchemy.orm import Mapped, mapped_column, synonym


class AuthSessionEntity(Base):
    __tablename__ = "auth_sessions"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    user_id: Mapped[str] = mapped_column(String(64), nullable=False)
    token_hash: Mapped[str] = mapped_column(String(128), nullable=False, unique=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    revoked_time: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)

    revoked_at = synonym("revoked_time")

    @property
    def last_seen_at(self) -> datetime | None:
        return getattr(self, "_last_seen_at", None)

    @last_seen_at.setter
    def last_seen_at(self, value: datetime | None) -> None:
        self._last_seen_at = value
