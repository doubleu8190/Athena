"""Run 工具调用 ORM 实体（对应 RunToolCallEntity.java，含 approved_payload_sha256）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from config.database import Base
from sqlalchemy import BigInteger, Boolean, DateTime, String
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column


class RunToolCallEntity(Base):
    __tablename__ = "run_tool_calls"

    id: Mapped[str] = mapped_column(String(128), primary_key=True)
    run_id: Mapped[str] = mapped_column(String(128), nullable=False)
    session_id: Mapped[str] = mapped_column(String(64), nullable=False)
    tool_call_id: Mapped[str] = mapped_column(String(256), nullable=False)
    call_message_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    result_message_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    ordinal: Mapped[int] = mapped_column(BigInteger, nullable=False)
    tool_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    tool_kind: Mapped[str | None] = mapped_column(String(16), nullable=True)
    model_name: Mapped[str] = mapped_column(String(256), nullable=False)
    execution_epoch: Mapped[int] = mapped_column(BigInteger, nullable=False, default=1)
    status: Mapped[str] = mapped_column(String(32), nullable=False)
    requires_approval: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
    approval_decision: Mapped[str | None] = mapped_column(String(16), nullable=True)
    approval_decided_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    approved_payload_sha256: Mapped[str | None] = mapped_column(String(64), nullable=True)
    safe_error_code: Mapped[str | None] = mapped_column(String(128), nullable=True)
    outcome: Mapped[dict[str, Any] | None] = mapped_column(JSONB, nullable=True)
    safe_skill_projection: Mapped[dict[str, Any] | None] = mapped_column(JSONB, nullable=True)
    round: Mapped[int] = mapped_column(BigInteger, nullable=False, default=0)
    requested_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    started_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    finished_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
