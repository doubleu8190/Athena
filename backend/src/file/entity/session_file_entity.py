"""会话文件 ORM 实体（对应 SessionFileEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import BigInteger, DateTime, Integer, String
from sqlalchemy.orm import Mapped, mapped_column, synonym


class SessionFileEntity(Base):
    __tablename__ = "session_files"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    session_id: Mapped[str] = mapped_column(String(64), nullable=False)
    owner_id: Mapped[str] = mapped_column(String(64), nullable=False)
    source: Mapped[str] = mapped_column(String(32), nullable=False, default="upload")
    filename: Mapped[str] = mapped_column(String(255), nullable=False)
    label: Mapped[str | None] = mapped_column(String(255), nullable=True)
    mime_type: Mapped[str] = mapped_column(String(128), nullable=False)
    size_bytes: Mapped[int] = mapped_column(BigInteger, nullable=False)
    sha256: Mapped[str] = mapped_column(String(64), nullable=False)
    object_key: Mapped[str] = mapped_column(String(512), nullable=False)
    extraction_status: Mapped[str] = mapped_column(String(32), nullable=False, default="none")
    extracted_text_key: Mapped[str | None] = mapped_column(String(512), nullable=True)
    extracted_text_bytes: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    extraction_error_code: Mapped[str | None] = mapped_column(String(128), nullable=True)
    source_call_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    output_index: Mapped[int | None] = mapped_column(Integer, nullable=True)
    idempotency_key: Mapped[str | None] = mapped_column(String(128), nullable=True)
    request_fingerprint: Mapped[str | None] = mapped_column(String(64), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    extracted_object_key = synonym("extracted_text_key")
    tool_call_id = synonym("source_call_id")
