"""已认证用户视图（对应 com.athena.security.model.AuthUser）。"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime

from security.model.user_role import UserRole


@dataclass(frozen=True, slots=True)
class AuthUser:
    id: str
    email: str
    display_name: str
    status: str
    role: UserRole
    auth_provider: str
    avatar_url: str | None
    job_title: str | None
    created_at: datetime
    updated_at: datetime
    employee_no: str | None = None
