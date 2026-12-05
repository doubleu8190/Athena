"""项目关联知识库 ORM 实体（对应 ProjectKnowledgeBaseEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import DateTime, String
from sqlalchemy.orm import Mapped, mapped_column


class ProjectKnowledgeBaseEntity(Base):
    __tablename__ = "project_knowledge_bases"

    project_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    knowledge_base_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    owner_id: Mapped[str] = mapped_column(String(128), nullable=False)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
