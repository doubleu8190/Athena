"""HTTP 鉴权会话 Token 验证端口（对应 com.athena.security.model.Authenticator）。"""

from __future__ import annotations

from typing import Protocol

from security.model.auth_context import AuthContext


class Authenticator(Protocol):
    """验证原始 Cookie Token 并返回登录上下文；无效或过期返回 None。"""

    async def authenticate(self, token: str) -> AuthContext | None: ...
