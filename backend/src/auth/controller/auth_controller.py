"""认证 HTTP 控制器（对应 AuthController.java）。"""

from __future__ import annotations

from config.athena_properties import AthenaProperties
from fastapi import APIRouter, Query, Request, Response
from fastapi.responses import RedirectResponse
from security.filter.auth_precheck_filter import DEFAULT_SESSION_COOKIE_NAME, require_auth

from auth.model.auth_models import (
    AuthProvidersResponse,
    ChangePasswordRequest,
    LoginRequest,
    MockLoginRequest,
    MockUserListResponse,
    UpdateMeRequest,
    UserResponse,
)
from auth.service.auth_service import AuthService


def build_auth_router(auth_service: AuthService, properties: AthenaProperties) -> APIRouter:
    router = APIRouter(prefix="/api/v1/auth", tags=["auth"])

    def _set_session_cookie(response: Response, token: str) -> None:
        response.set_cookie(
            key=DEFAULT_SESSION_COOKIE_NAME,
            value=token,
            httponly=True,
            secure=properties.cookie_secure,
            samesite="lax",
            path="/",
            max_age=AuthService.SESSION_TTL_DAYS * 86400,
        )

    @router.get("/providers", response_model=AuthProvidersResponse)
    async def providers() -> AuthProvidersResponse:
        return auth_service.providers()

    @router.post("/login", response_model=UserResponse)
    async def login(request: Request, body: LoginRequest, response: Response) -> UserResponse:
        client_ip = request.client.host if request.client else "unknown"
        user, token = await auth_service.login(body, client_ip)
        _set_session_cookie(response, token)
        return user

    @router.get("/feishu/authorize")
    async def feishu_authorize() -> RedirectResponse:
        url = await auth_service.feishu_authorize_url()
        return RedirectResponse(url=url, status_code=302)

    @router.get("/feishu/callback")
    async def feishu_callback(
        code: str = Query(min_length=1),
        state: str = Query(min_length=1),
    ) -> RedirectResponse:
        token = await auth_service.feishu_callback(code, state)
        resp = RedirectResponse(url="/", status_code=302)
        _set_session_cookie(resp, token)
        return resp

    @router.post("/logout", status_code=204)
    async def logout(request: Request, response: Response) -> None:
        await auth_service.logout(require_auth(request))
        response.delete_cookie(
            key=DEFAULT_SESSION_COOKIE_NAME,
            path="/",
            httponly=True,
            secure=properties.cookie_secure,
            samesite="lax",
        )

    @router.get("/me", response_model=UserResponse)
    async def me(request: Request) -> UserResponse:
        return await auth_service.get_me(require_auth(request))

    @router.patch("/me", response_model=UserResponse)
    async def update_me(request: Request, body: UpdateMeRequest) -> UserResponse:
        return await auth_service.update_me(require_auth(request), body)

    @router.post("/password", status_code=204)
    async def change_password(request: Request, body: ChangePasswordRequest) -> None:
        await auth_service.change_password(require_auth(request), body)

    @router.get("/mock/users", response_model=MockUserListResponse)
    async def mock_users() -> MockUserListResponse:
        return await auth_service.list_mock_users()

    @router.post("/mock/login", response_model=UserResponse)
    async def mock_login(body: MockLoginRequest, response: Response) -> UserResponse:
        user, token = await auth_service.mock_login(body)
        _set_session_cookie(response, token)
        return user

    return router
