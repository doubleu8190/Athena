"""服务端验证通过的登录上下文（对应 com.athena.security.model.AuthContext）。"""

from __future__ import annotations

from dataclasses import dataclass

from security.model.auth_user import AuthUser


@dataclass(frozen=True, slots=True)
class AuthContext:
    user: AuthUser
    session_id: str
