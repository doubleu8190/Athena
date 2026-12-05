"""会话 HTTP 控制器（对应 SessionController.java）。"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request
from security.filter.auth_precheck_filter import require_auth

from session.model.session_models import (
    CreateSessionRequest,
    SessionListResponse,
    SessionResponse,
    UpdateSessionRequest,
)
from session.service.session_service import SessionService


def build_session_router(session_service: SessionService) -> APIRouter:
    router = APIRouter(prefix="/api/v1/sessions", tags=["sessions"])

    @router.post("", response_model=SessionResponse, status_code=201)
    async def create_session(request: Request, body: CreateSessionRequest) -> SessionResponse:
        return await session_service.create_session(require_auth(request).user.id, body)

    @router.get("", response_model=SessionListResponse)
    async def list_sessions(
        request: Request,
        project_id: str | None = None,
        unbound: bool = False,
        q: str | None = None,
        page: int = Query(default=1, ge=1),
        page_size: int = Query(default=50, ge=1, le=100),
    ) -> SessionListResponse:
        return await session_service.list_sessions(
            require_auth(request).user.id,
            project_id=project_id,
            unbound=unbound,
            q=q,
            page=page,
            page_size=page_size,
        )

    @router.get("/{session_id}", response_model=SessionResponse)
    async def get_session(request: Request, session_id: str) -> SessionResponse:
        return await session_service.get_session(require_auth(request).user.id, session_id)

    @router.patch("/{session_id}", response_model=SessionResponse)
    async def update_session(
        request: Request, session_id: str, body: UpdateSessionRequest
    ) -> SessionResponse:
        return await session_service.update_session(require_auth(request).user.id, session_id, body)

    @router.delete("/{session_id}", status_code=204)
    async def delete_session(request: Request, session_id: str) -> None:
        await session_service.delete_session(require_auth(request).user.id, session_id)

    return router
