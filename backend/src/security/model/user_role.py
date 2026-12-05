"""企业分权角色枚举（对应 com.athena.security.model.UserRole）。"""

from __future__ import annotations

from enum import StrEnum


class UserRole(StrEnum):
    SUPER_ADMIN = "super_admin"
    DEPT_ADMIN = "dept_admin"
    MEMBER = "member"

    @classmethod
    def from_value(cls, raw: str | None) -> UserRole:
        if raw is None:
            raise ValueError("user_role_invalid")
        try:
            return cls(raw)
        except ValueError as exc:
            raise ValueError(f"user_role_invalid: {raw}") from exc
