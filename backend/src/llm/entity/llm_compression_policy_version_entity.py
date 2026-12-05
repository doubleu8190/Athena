"""上下文压缩策略版本 ORM 实体（对应 LlmCompressionPolicyVersionEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import DateTime, Float, Integer, String
from sqlalchemy.orm import Mapped, mapped_column, synonym


class LlmCompressionPolicyVersionEntity(Base):
    __tablename__ = "llm_compression_policy_versions"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    compression_model_profile_id: Mapped[str] = mapped_column(String(64), nullable=False)
    trigger_tokens: Mapped[int] = mapped_column(Integer, nullable=False, default=80000)
    recent_ratio: Mapped[float] = mapped_column(Float, nullable=False, default=0.35)
    recent_token_cap: Mapped[int] = mapped_column(Integer, nullable=False, default=24000)
    summary_ratio: Mapped[float] = mapped_column(Float, nullable=False, default=0.15)
    summary_token_cap: Mapped[int] = mapped_column(Integer, nullable=False, default=8000)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    summary_max_tokens = synonym("summary_token_cap")

    @property
    def version(self) -> int:
        return getattr(self, "_version", 1)

    @version.setter
    def version(self, value: int) -> None:
        self._version = value

    @property
    def trigger_ratio(self) -> float:
        return getattr(self, "_trigger_ratio", 0.75)

    @trigger_ratio.setter
    def trigger_ratio(self, value: float) -> None:
        self._trigger_ratio = value

    @property
    def target_ratio(self) -> float:
        return getattr(self, "_target_ratio", 0.45)

    @target_ratio.setter
    def target_ratio(self, value: float) -> None:
        self._target_ratio = value

    @property
    def keep_recent_turns(self) -> int:
        return getattr(self, "_keep_recent_turns", 4)

    @keep_recent_turns.setter
    def keep_recent_turns(self, value: int) -> None:
        self._keep_recent_turns = value
