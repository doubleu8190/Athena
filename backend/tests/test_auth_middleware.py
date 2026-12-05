"""AuthPrecheckMiddleware 单元测试。"""

from __future__ import annotations

from fastapi import FastAPI
from fastapi.testclient import TestClient
from security.filter.auth_precheck_filter import AuthPrecheckMiddleware


def _create_test_app() -> FastAPI:
    app = FastAPI()
    app.add_middleware(AuthPrecheckMiddleware)

    @app.get("/api/v1/auth/providers")
    async def providers() -> dict[str, list[str]]:
        return {"providers": ["password"]}

    @app.get("/api/v1/auth/mock/users")
    async def mock_users() -> dict[str, list[str]]:
        return {"users": ["alice"]}

    @app.get("/api/v1/protected")
    async def protected() -> dict[str, bool]:
        return {"ok": True}

    return app


def test_auth_providers_is_public() -> None:
    """未登录用户访问 /api/v1/auth/providers 应直接放行，不返回 401。"""
    client = TestClient(_create_test_app())
    response = client.get("/api/v1/auth/providers")
    assert response.status_code == 200
    assert response.json() == {"providers": ["password"]}


def test_auth_mock_users_is_public() -> None:
    """未登录用户访问 /api/v1/auth/mock/users 应直接放行，不返回 401。"""
    client = TestClient(_create_test_app())
    response = client.get("/api/v1/auth/mock/users")
    assert response.status_code == 200
    assert response.json() == {"users": ["alice"]}


def test_protected_endpoint_requires_auth() -> None:
    """未登录用户访问非公开 /api/v1/ 接口应返回 401 not_authenticated。"""
    client = TestClient(_create_test_app())
    response = client.get("/api/v1/protected")
    assert response.status_code == 401
    assert response.json() == {"detail": "not_authenticated"}
