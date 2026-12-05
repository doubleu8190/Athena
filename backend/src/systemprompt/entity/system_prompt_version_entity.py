"""系统提示词历史版本 ORM 实体（对应 SystemPromptVersionEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import DateTime, String, Text
from sqlalchemy.orm import Mapped, mapped_column


class SystemPromptVersionEntity(Base):
    __tablename__ = "system_prompt_versions"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    kind: Mapped[str] = mapped_column(String(64), nullable=False)
    content: Mapped[str] = mapped_column(Text, nullable=False)
    restored_from_version_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    created_by: Mapped[str | None] = mapped_column(String(64), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    @property
    def version(self) -> int:
        return getattr(self, "_version", 1)

    @version.setter
    def version(self, value: int) -> None:
        self._version = value

    @property
    def note(self) -> str | None:
        return getattr(self, "_note", None)

    @note.setter
    def note(self, value: str | None) -> None:
        self._note = value
