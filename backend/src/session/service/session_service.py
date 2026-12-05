"""会话管理服务（对应 SessionService.java）。"""

from __future__ import annotations

from config.time_config import TimeConfig
from project.repository.project_repository import ProjectRepository
from web.domain_exception import DomainException

from common.ids import Ids
from session.entity.session_entity import SessionEntity
from session.model.session_models import (
    CreateSessionRequest,
    SessionListResponse,
    SessionResponse,
    UpdateSessionRequest,
)
from session.repository.session_repository import SessionRepository


class SessionService:
    def __init__(
        self,
        session_repository: SessionRepository,
        project_repository: ProjectRepository | None = None,
    ) -> None:
        self._session_repository = session_repository
        self._project_repository = project_repository

    async def create_session(self, owner_id: str, req: CreateSessionRequest) -> SessionResponse:
        project_id = req.project_id.strip() if req.project_id else None
        if project_id and self._project_repository is not None:
            if await self._project_repository.select_visible(owner_id, project_id) is None:
                raise DomainException(404, "project_not_found")
        now = TimeConfig.utc_now()
        title = req.title.strip() if req.title and req.title.strip() else "新对话"
        title_source = "user" if req.title and req.title.strip() else "default"
        entity = SessionEntity(
            id=Ids.new_id("sess"),
            owner_id=owner_id,
            project_id=project_id,
            title=title,
            title_source=title_source,
            next_message_sequence=1,
            created_at=now,
            updated_at=now,
        )
        await self._session_repository.insert(entity)
        return self._to_response(entity)

    async def list_sessions(
        self,
        owner_id: str,
        *,
        project_id: str | None = None,
        unbound: bool = False,
        q: str | None = None,
        page: int = 1,
        page_size: int = 50,
    ) -> SessionListResponse:
        bounded_size = max(1, min(100, page_size))
        normalized_q = q.strip() if q and q.strip() else None
        rows = await self._session_repository.list_by_owner(
            owner_id,
            project_id=project_id,
            unbound=unbound,
            q=normalized_q,
            offset=max(0, (page - 1) * bounded_size),
            limit=bounded_size,
        )
        total = (
            await self._session_repository.count_by_owner(
                owner_id,
                project_id=project_id,
                unbound=unbound,
                q=normalized_q,
            )
            if hasattr(self._session_repository, "count_by_owner")
            else len(rows)
        )
        return SessionListResponse(
            items=[self._to_response(r) for r in rows],
            page=page,
            page_size=bounded_size,
            total=total,
        )

    async def get_session(self, owner_id: str, session_id: str) -> SessionResponse:
        entity = await self._session_repository.select_visible(owner_id, session_id)
        if entity is None:
            raise DomainException(404, "session_not_found")
        return self._to_response(entity)

    async def update_session(
        self, owner_id: str, session_id: str, req: UpdateSessionRequest
    ) -> SessionResponse:
        entity = await self._session_repository.select_visible(owner_id, session_id)
        if entity is None:
            raise DomainException(404, "session_not_found")
        fields = req.model_fields_set
        if "title" in fields and req.title is not None:
            entity.title = req.title.strip()
            entity.title_source = "user"
        if "project_id" in fields:
            pid = req.project_id.strip() if req.project_id else None
            if pid and self._project_repository is not None:
                if await self._project_repository.select_visible(owner_id, pid) is None:
                    raise DomainException(404, "project_not_found")
            entity.project_id = pid
        entity.updated_at = TimeConfig.utc_now()
        await self._session_repository.update_entity(entity)
        return self._to_response(entity)

    async def delete_session(self, owner_id: str, session_id: str) -> None:
        deleted = await self._session_repository.soft_delete(owner_id, session_id, TimeConfig.utc_now())
        if not deleted:
            raise DomainException(404, "session_not_found")

    @staticmethod
    def _to_response(entity: SessionEntity) -> SessionResponse:
        return SessionResponse(
            id=entity.id,
            owner_id=entity.owner_id,
            project_id=entity.project_id,
            title=entity.title,
            title_source=entity.title_source,
            created_at=entity.created_at,
            updated_at=entity.updated_at,
        )
