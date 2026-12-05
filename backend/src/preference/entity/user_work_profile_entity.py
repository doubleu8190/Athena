"""用户工作偏好 ORM 实体（对应 UserWorkProfileEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import Boolean, DateTime, String, Text
from sqlalchemy.orm import Mapped, mapped_column, synonym


class UserWorkProfileEntity(Base):
    __tablename__ = "user_work_profiles"

    user_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    custom_instructions: Mapped[str | None] = mapped_column(Text, nullable=True)
    memory_enabled: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    role_summary = synonym("custom_instructions")
    created_at = synonym("updated_at")

    @property
    def communication_style(self) -> str | None:
        return getattr(self, "_communication_style", None)

    @communication_style.setter
    def communication_style(self, value: str | None) -> None:
        self._communication_style = value
