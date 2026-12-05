"""用户与部门归属 ORM 实体（对应 UserDepartmentEntity.java）。"""

from __future__ import annotations

from config.database import Base
from sqlalchemy import Boolean, String
from sqlalchemy.orm import Mapped, mapped_column


class UserDepartmentEntity(Base):
    __tablename__ = "user_departments"

    user_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    department_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    is_primary: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
