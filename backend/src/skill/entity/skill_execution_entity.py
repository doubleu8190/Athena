"""Skill 脚本执行记录 ORM 实体（对应 SkillExecutionEntity.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from config.database import Base
from sqlalchemy import Boolean, DateTime, String
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column, synonym


class SkillExecutionEntity(Base):
    __tablename__ = "skill_executions"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    run_id: Mapped[str] = mapped_column(String(128), nullable=False)
    session_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    tool_call_record_id: Mapped[str] = mapped_column(String(128), nullable=False)
    skill_id: Mapped[str] = mapped_column(String(64), nullable=False)
    skill_version_id: Mapped[str] = mapped_column(String(64), nullable=False)
    script_path: Mapped[str] = mapped_column(String(512), nullable=False)
    parameters_sha256: Mapped[str | None] = mapped_column(String(64), nullable=True)
    input_file_ids: Mapped[list[str]] = mapped_column(JSONB, nullable=False, default=list)
    status: Mapped[str] = mapped_column(String(32), nullable=False)
    python_version: Mapped[str | None] = mapped_column(String(64), nullable=True)
    dependency_check: Mapped[dict[str, Any] | None] = mapped_column(JSONB, nullable=True)
    log_object_key: Mapped[str | None] = mapped_column(String(512), nullable=True)
    log_truncated: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
    log_error_code: Mapped[str | None] = mapped_column(String(128), nullable=True)
    error_code: Mapped[str | None] = mapped_column(String(128), nullable=True)
    cleanup_error_code: Mapped[str | None] = mapped_column(String(128), nullable=True)
    result_artifacts: Mapped[list[dict[str, Any]]] = mapped_column(JSONB, nullable=False, default=list)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    finished_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)

    tool_call_id = synonym("tool_call_record_id")

    @property
    def exit_code(self) -> int | None:
        return getattr(self, "_exit_code", None)

    @exit_code.setter
    def exit_code(self, value: int | None) -> None:
        self._exit_code = value
