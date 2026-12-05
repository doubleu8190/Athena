"""三层资源可见性范围枚举（对应 VisibilityScope.java）。"""

from __future__ import annotations

from enum import StrEnum


class VisibilityScope(StrEnum):
    COMPANY = "company"
    DEPARTMENT = "department"
    PERSONAL = "personal"
