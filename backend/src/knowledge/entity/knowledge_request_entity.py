"""知识库导入幂等请求 ORM 实体（对应 KnowledgeRequestEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import DateTime, String
from sqlalchemy.orm import Mapped, mapped_column, synonym


class KnowledgeRequestEntity(Base):
    __tablename__ = "knowledge_requests"

    owner_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    operation: Mapped[str] = mapped_column(String(64), primary_key=True, default="ingest")
    request_key: Mapped[str] = mapped_column(String(128), primary_key=True)
    request_hash: Mapped[str] = mapped_column(String(64), nullable=False)
    document_id: Mapped[str] = mapped_column(String(64), nullable=False)
    version_id: Mapped[str] = mapped_column(String(64), nullable=False)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    id = synonym("request_key")
