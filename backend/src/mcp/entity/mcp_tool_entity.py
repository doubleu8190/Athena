"""MCP Tool ORM 实体（对应 McpToolEntity.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from config.database import Base
from sqlalchemy import Boolean, DateTime, String, Text
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column, synonym


class McpToolEntity(Base):
    __tablename__ = "mcp_tools"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    server_id: Mapped[str] = mapped_column(String(64), nullable=False)
    remote_name: Mapped[str] = mapped_column(String(256), nullable=False)
    model_name: Mapped[str] = mapped_column(String(256), nullable=False, default="")
    display_name: Mapped[str | None] = mapped_column(String(256), nullable=True)
    description: Mapped[str | None] = mapped_column(Text, nullable=True)
    input_schema_json: Mapped[dict[str, Any]] = mapped_column(JSONB, nullable=False, default=dict)
    approval_summary_template: Mapped[str | None] = mapped_column(Text, nullable=True)
    parameter_labels_json: Mapped[dict[str, str]] = mapped_column(JSONB, nullable=False, default=dict)
    result_labels_json: Mapped[dict[str, str]] = mapped_column(JSONB, nullable=False, default=dict)
    requires_approval: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    input_schema = synonym("input_schema_json")
    updated_at = synonym("created_at")

    @property
    def enabled(self) -> bool:
        return getattr(self, "_enabled", True)

    @enabled.setter
    def enabled(self, value: bool) -> None:
        self._enabled = bool(value)
