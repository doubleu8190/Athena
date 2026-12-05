"""子智能体 ORM 实体（对应 SubagentEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import Boolean, DateTime, Integer, String, Text
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column, synonym


class SubagentEntity(Base):
    __tablename__ = "subagents"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    slug: Mapped[str] = mapped_column(String(64), nullable=False)
    name: Mapped[str] = mapped_column(String(120), nullable=False)
    description: Mapped[str] = mapped_column(Text, nullable=False)
    system_prompt: Mapped[str] = mapped_column(Text, nullable=False)
    model_profile_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    allowed_tool_ids: Mapped[list[str]] = mapped_column(JSONB, nullable=False, default=list)
    max_llm_requests: Mapped[int] = mapped_column(Integer, nullable=False, default=8)
    timeout_seconds: Mapped[int] = mapped_column(Integer, nullable=False, default=120)
    version: Mapped[int] = mapped_column(Integer, nullable=False, default=1)
    enabled: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    visibility_scope: Mapped[str] = mapped_column(String(32), nullable=False, default="company")
    created_by: Mapped[str | None] = mapped_column(String(64), nullable=True)
    owner_department_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    deleted_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)

    max_rounds = synonym("max_llm_requests")
    owner_id = synonym("created_by")
    deleted_time = synonym("deleted_at")

    @property
    def allowed_skill_ids(self) -> list[str]:
        return getattr(self, "_allowed_skill_ids", [])

    @allowed_skill_ids.setter
    def allowed_skill_ids(self, value: list[str] | None) -> None:
        self._allowed_skill_ids = list(value or [])
