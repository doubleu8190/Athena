"""系统提示词当前指针 ORM 实体（对应 SystemPromptSettingEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import String
from sqlalchemy.orm import Mapped, mapped_column


class SystemPromptSettingEntity(Base):
    __tablename__ = "system_prompt_settings"

    kind: Mapped[str] = mapped_column(String(64), primary_key=True)
    current_version_id: Mapped[str] = mapped_column(String(64), nullable=False)

    @property
    def updated_at(self) -> datetime | None:
        return getattr(self, "_updated_at", None)

    @updated_at.setter
    def updated_at(self, value: datetime | None) -> None:
        self._updated_at = value
