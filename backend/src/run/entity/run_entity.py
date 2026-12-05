"""Run ORM 实体（对应 RunEntity.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from config.database import Base
from sqlalchemy import BigInteger, Boolean, DateTime, Integer, String, Text
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column, synonym


class RunEntity(Base):
    __tablename__ = "runs"

    id: Mapped[str] = mapped_column(String(128), primary_key=True)
    session_id: Mapped[str] = mapped_column(String(64), nullable=False)
    owner_id: Mapped[str] = mapped_column(String(64), nullable=False)
    auth_session_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    status: Mapped[str] = mapped_column(String(32), nullable=False, default="queued")
    trigger_message_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    report_message_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    retry_of_run_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    model_config_version_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    model_snapshot_json: Mapped[dict[str, Any] | None] = mapped_column(JSONB, nullable=True)
    main_prompt_version_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    compression_policy_version_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    compression_prompt_version_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    context_cutoff_sequence: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    execution_epoch: Mapped[int] = mapped_column(BigInteger, nullable=False, default=1)
    event_sequence: Mapped[int] = mapped_column(BigInteger, nullable=False, default=0)
    llm_request_count: Mapped[int] = mapped_column(Integer, nullable=False, default=0)
    max_llm_requests: Mapped[int | None] = mapped_column(Integer, nullable=True)
    timeout_seconds: Mapped[int | None] = mapped_column(Integer, nullable=True)
    worker_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    lease_expires_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    depth: Mapped[int] = mapped_column(Integer, nullable=False, default=0)
    parent_run_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    root_run_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    parent_tool_call_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    subagent_profile_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    subagent_slug: Mapped[str | None] = mapped_column(String(64), nullable=True)
    subagent_name: Mapped[str | None] = mapped_column(String(120), nullable=True)
    subagent_system_prompt: Mapped[str | None] = mapped_column(Text, nullable=True)
    input_file_ids: Mapped[list[str]] = mapped_column(JSONB, nullable=False, default=list)
    knowledge_base_ids: Mapped[list[str] | None] = mapped_column(JSONB, nullable=True)
    skill_snapshot: Mapped[dict[str, Any] | None] = mapped_column(JSONB, nullable=True)
    tool_snapshot: Mapped[dict[str, Any] | None] = mapped_column(JSONB, nullable=True)
    usage: Mapped[dict[str, Any] | None] = mapped_column(JSONB, nullable=True)
    safe_error_code: Mapped[str | None] = mapped_column(String(128), nullable=True)
    queued_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    first_started_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    execution_started_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    execution_deadline_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    finished_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    cancel_requested_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    assistant_message_id = synonym("report_message_id")
