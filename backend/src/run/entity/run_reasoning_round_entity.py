"""Run 输入澄清、幂等请求、上下文摘要与推理轮次 ORM 实体。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from config.database import Base
from sqlalchemy import BigInteger, DateTime, Integer, String, Text
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column


class RunInputRequestEntity(Base):
    __tablename__ = "run_input_requests"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    run_id: Mapped[str] = mapped_column(String(128), nullable=False)
    session_id: Mapped[str] = mapped_column(String(64), nullable=False)
    question_message_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    answer_message_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    status: Mapped[str] = mapped_column(String(32), nullable=False, default="pending")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    answered_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    closed_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)

    @property
    def question_text(self) -> str:
        return getattr(self, "_question_text", "")

    @question_text.setter
    def question_text(self, value: str) -> None:
        self._question_text = value

    @property
    def answer_text(self) -> str | None:
        return getattr(self, "_answer_text", None)

    @answer_text.setter
    def answer_text(self, value: str | None) -> None:
        self._answer_text = value


class RunRequestEntity(Base):
    __tablename__ = "run_requests"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    session_id: Mapped[str] = mapped_column(String(64), nullable=False)
    owner_id: Mapped[str] = mapped_column(String(64), nullable=False)
    operation: Mapped[str] = mapped_column(String(64), nullable=False, default="submit")
    request_id: Mapped[str] = mapped_column(String(128), nullable=False)
    fingerprint: Mapped[str] = mapped_column(String(64), nullable=False, default="")
    result: Mapped[dict[str, Any]] = mapped_column(JSONB, nullable=False, default=dict)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    @property
    def run_id(self) -> str:
        if isinstance(self.result, dict) and self.result.get("run_id"):
            return str(self.result["run_id"])
        return getattr(self, "_run_id", "")

    @run_id.setter
    def run_id(self, value: str) -> None:
        self._run_id = value
        res = dict(self.result or {})
        res["run_id"] = value
        self.result = res


class SessionContextSummaryEntity(Base):
    __tablename__ = "session_context_summaries"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    session_id: Mapped[str] = mapped_column(String(64), nullable=False)
    owner_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    run_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    parent_summary_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    operation_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    execution_epoch: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    policy_version_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    compression_model_version_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    compression_prompt_version_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    covered_through_sequence: Mapped[int] = mapped_column(BigInteger, nullable=False)
    text: Mapped[str] = mapped_column(Text, nullable=False)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)


class RunReasoningRoundEntity(Base):
    __tablename__ = "run_reasoning_rounds"

    run_id: Mapped[str] = mapped_column(String(128), primary_key=True)
    round_no: Mapped[int] = mapped_column(Integer, primary_key=True)
    text: Mapped[str] = mapped_column(Text, nullable=False)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
