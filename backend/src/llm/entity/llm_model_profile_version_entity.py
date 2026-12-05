"""LLM 模型配置版本 ORM 实体（对应 LlmModelProfileVersionEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import Boolean, DateTime, Float, Integer, LargeBinary, String, Text
from sqlalchemy.orm import Mapped, mapped_column, synonym


class LlmModelProfileVersionEntity(Base):
    __tablename__ = "llm_model_profile_versions"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    version: Mapped[int] = mapped_column(Integer, nullable=False)
    name: Mapped[str] = mapped_column(String(120), nullable=False)
    protocol: Mapped[str] = mapped_column(String(32), nullable=False, default="chat_completions")
    model: Mapped[str] = mapped_column(String(128), nullable=False)
    base_url: Mapped[str] = mapped_column(String(512), nullable=False)
    api_key_ciphertext: Mapped[bytes] = mapped_column(LargeBinary, nullable=False)
    api_key_nonce: Mapped[bytes] = mapped_column(LargeBinary, nullable=False)
    api_key_key_version: Mapped[int] = mapped_column(Integer, nullable=False, default=1)
    scenario_label: Mapped[str | None] = mapped_column(String(120), nullable=True)
    scenario_description: Mapped[str | None] = mapped_column(Text, nullable=True)
    tokenizer_encoding: Mapped[str] = mapped_column(
        String(64), nullable=False, default="cl100k_base"
    )
    context_window_tokens: Mapped[int] = mapped_column(Integer, nullable=False, default=128000)
    max_output_tokens: Mapped[int] = mapped_column(Integer, nullable=False, default=8192)
    temperature: Mapped[float | None] = mapped_column(Float, nullable=True)
    request_timeout_seconds: Mapped[float] = mapped_column(Float, nullable=False, default=120.0)
    execution_timeout_seconds: Mapped[float] = mapped_column(Float, nullable=False, default=300.0)
    max_concurrency: Mapped[int] = mapped_column(Integer, nullable=False, default=4)
    supports_stream: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    supports_tools: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    supports_parallel_tool_calls: Mapped[bool] = mapped_column(
        Boolean, nullable=False, default=True
    )
    supports_vision: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
    enabled: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    visible_to_users: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    deleted_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)

    api_key_version = synonym("api_key_key_version")
    deleted_time = synonym("deleted_at")
    profile_id = synonym("id")
