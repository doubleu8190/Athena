"""认证前置检查与写请求 Origin 校验中间件（对应 com.athena.security.filter.AuthPrecheckFilter）。"""

from __future__ import annotations

from starlette.middleware.base import BaseHTTPMiddleware, RequestResponseEndpoint
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.types import ASGIApp
from web.domain_exception import DomainException

from security.filter.origin_validator import OriginValidator
from security.model.auth_context import AuthContext
from security.model.authenticator import Authenticator

DEFAULT_SESSION_COOKIE_NAME = "athena_session"
_MUTATING_METHODS = frozenset({"POST", "PUT", "PATCH", "DELETE"})
_PUBLIC_PATHS = frozenset(
    {
        "/health",
        "/api/v1/auth/providers",
        "/api/v1/auth/login",
        "/api/v1/auth/register",
        "/api/v1/auth/feishu/authorize",
        "/api/v1/auth/feishu/callback",
        "/api/v1/auth/mock/personas",
        "/api/v1/auth/mock/users",
        "/api/v1/auth/mock/login",
    }
)


def require_auth(request: Request) -> AuthContext:
    """从请求状态读取已认证上下文；未认证抛出 401。"""
    ctx = getattr(request.state, "auth_context", None)
    if not isinstance(ctx, AuthContext):
        raise DomainException(401, "not_authenticated")
    return ctx


class AuthPrecheckMiddleware(BaseHTTPMiddleware):
    """统一执行写请求 Origin 校验及 Cookie 会话解析。"""

    def __init__(
        self,
        app: ASGIApp,
        *,
        authenticator: Authenticator | None = None,
        origin_validator: OriginValidator | None = None,
        cookie_name: str = DEFAULT_SESSION_COOKIE_NAME,
    ) -> None:
        super().__init__(app)
        self._authenticator = authenticator
        self._origin_validator = origin_validator or OriginValidator()
        self._cookie_name = cookie_name

    async def dispatch(self, request: Request, call_next: RequestResponseEndpoint) -> Response:
        path = request.url.path
        if request.method in _MUTATING_METHODS and path.startswith("/api/v1/"):
            if not self._origin_validator.is_allowed(request):
                return JSONResponse(status_code=403, content={"detail": "origin_not_allowed"})

        token = request.cookies.get(self._cookie_name)
        if token and self._authenticator is not None:
            ctx = await self._authenticator.authenticate(token)
            if ctx is not None:
                request.state.auth_context = ctx

        if path.startswith("/api/v1/") and path not in _PUBLIC_PATHS:
            if getattr(request.state, "auth_context", None) is None:
                return JSONResponse(status_code=401, content={"detail": "not_authenticated"})

        return await call_next(request)
