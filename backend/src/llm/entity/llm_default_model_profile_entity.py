"""默认模型配置指针 ORM 实体（对应 LlmDefaultModelProfileEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import Integer, String
from sqlalchemy.orm import Mapped, mapped_column, synonym


class LlmDefaultModelProfileEntity(Base):
    __tablename__ = "llm_default_model_profile"

    singleton_id: Mapped[int] = mapped_column(Integer, primary_key=True, default=1)
    profile_id: Mapped[str] = mapped_column(String(64), nullable=False)

    singleton_key = synonym("singleton_id")

    @property
    def updated_at(self) -> datetime | None:
        return getattr(self, "_updated_at", None)

    @updated_at.setter
    def updated_at(self, value: datetime | None) -> None:
        self._updated_at = value
