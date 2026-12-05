"""知识文档原件来源 ORM 实体（对应 KnowledgeSourceEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import BigInteger, DateTime, String
from sqlalchemy.orm import Mapped, mapped_column


class KnowledgeSourceEntity(Base):
    __tablename__ = "knowledge_sources"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    owner_id: Mapped[str] = mapped_column(String(64), nullable=False)
    filename: Mapped[str | None] = mapped_column(String(255), nullable=True)
    media_type: Mapped[str | None] = mapped_column(String(128), nullable=True)
    storage_key: Mapped[str | None] = mapped_column(String(512), nullable=True)
    size_bytes: Mapped[int] = mapped_column(BigInteger, nullable=False, default=0)
    sha256: Mapped[str] = mapped_column(String(64), nullable=False)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    @property
    def source_kind(self) -> str:
        return getattr(self, "_source_kind", "file")

    @source_kind.setter
    def source_kind(self, value: str) -> None:
        self._source_kind = value

    @property
    def text_content(self) -> str | None:
        return getattr(self, "_text_content", None)

    @text_content.setter
    def text_content(self, value: str | None) -> None:
        self._text_content = value
