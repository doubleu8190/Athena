"""部门管理员管辖范围 ORM 实体（对应 DeptAdminScopeEntity.java）。"""

from __future__ import annotations

from datetime import datetime

from config.database import Base
from sqlalchemy import Boolean, DateTime, String
from sqlalchemy.orm import Mapped, mapped_column


class DeptAdminScopeEntity(Base):
    __tablename__ = "dept_admin_scopes"

    user_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    department_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    include_subdepartments: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    granted_by: Mapped[str | None] = mapped_column(String(64), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
