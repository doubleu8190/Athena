"""授权目标类型枚举（对应 GrantTargetType.java）。"""

from __future__ import annotations

from enum import StrEnum


class GrantTargetType(StrEnum):
    DEPARTMENT = "department"
    USER = "user"
