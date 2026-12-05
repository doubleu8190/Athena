"""Skill 版本 ORM 实体（对应 SkillVersionEntity.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from config.database import Base
from sqlalchemy import DateTime, Integer, String, Text
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column, synonym


class SkillVersionEntity(Base):
    __tablename__ = "skill_versions"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    skill_id: Mapped[str] = mapped_column(String(64), nullable=False)
    ordinal: Mapped[int] = mapped_column(Integer, nullable=False, default=1)
    label: Mapped[str] = mapped_column(String(64), nullable=False)
    guide: Mapped[str] = mapped_column(Text, nullable=False)
    manifest: Mapped[dict[str, Any]] = mapped_column(JSONB, nullable=False, default=dict)
    object_key: Mapped[str | None] = mapped_column(String(512), nullable=True)
    package_sha256: Mapped[str] = mapped_column(String(64), nullable=False, default="")
    dependency_requirements: Mapped[dict[str, Any]] = mapped_column(
        JSONB, nullable=False, default=dict
    )
    dependency_check: Mapped[dict[str, Any]] = mapped_column(JSONB, nullable=False, default=dict)
    idempotency_key: Mapped[str] = mapped_column(String(128), nullable=False, default="")
    request_fingerprint: Mapped[str] = mapped_column(String(64), nullable=False, default="")
    request_operation: Mapped[str] = mapped_column(
        String(32), nullable=False, default="personal_create"
    )
    request_target_skill_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    created_by: Mapped[str | None] = mapped_column(String(64), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)

    version_label = synonym("label")
    guide_markdown = synonym("guide")
    package_object_key = synonym("object_key")
