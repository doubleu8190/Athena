"""知识切片 ORM 实体（对应 KnowledgeChunkEntity.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from config.database import Base
from pgvector.sqlalchemy import Vector
from sqlalchemy import Integer, String, Text
from sqlalchemy.dialects.postgresql import JSONB, TSVECTOR
from sqlalchemy.orm import Mapped, mapped_column, synonym


class KnowledgeChunkEntity(Base):
    __tablename__ = "knowledge_chunks"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    document_id: Mapped[str] = mapped_column(String(64), nullable=False)
    version_id: Mapped[str] = mapped_column(String(64), nullable=False)
    ordinal: Mapped[int] = mapped_column(Integer, nullable=False)
    content: Mapped[str] = mapped_column(Text, nullable=False)
    token_count: Mapped[int] = mapped_column(Integer, nullable=False)
    locator: Mapped[dict[str, Any]] = mapped_column(JSONB, nullable=False, default=dict)
    search_document: Mapped[Any | None] = mapped_column(TSVECTOR, nullable=True)
    embedding: Mapped[list[float] | None] = mapped_column(Vector(1024), nullable=True)

    chunk_ordinal = synonym("ordinal")
    text = synonym("content")

    @property
    def knowledge_base_id(self) -> str:
        return getattr(self, "_knowledge_base_id", "")

    @knowledge_base_id.setter
    def knowledge_base_id(self, value: str) -> None:
        self._knowledge_base_id = value

    @property
    def tokens_text(self) -> str:
        return getattr(self, "_tokens_text", "")

    @tokens_text.setter
    def tokens_text(self, value: str) -> None:
        self._tokens_text = value

    @property
    def profile_id(self) -> str:
        return getattr(self, "_profile_id", "")

    @profile_id.setter
    def profile_id(self, value: str) -> None:
        self._profile_id = value

    @property
    def created_at(self) -> datetime | None:
        return getattr(self, "_created_at", None)

    @created_at.setter
    def created_at(self, value: datetime | None) -> None:
        self._created_at = value
