"""知识库检索工具回调实现（对应 KnowledgeSearchHookImpl.java）。"""

from __future__ import annotations

from web.domain_exception import DomainException

from knowledge.model.knowledge_models import SearchResultResponse
from knowledge.service.knowledge_search_service import KnowledgeSearchService


class KnowledgeSearchHookImpl:
    def __init__(self, search_service: KnowledgeSearchService) -> None:
        self._search_service = search_service

    async def search(
        self,
        owner_id: str,
        base_ids: list[str] | None,
        query: str,
        limit: int = 5,
        *,
        project_id: str | None = None,
    ) -> SearchResultResponse:
        resolved_ids = await self._search_service.resolve_searchable_base_ids(
            owner_id, project_id, base_ids
        )
        if not resolved_ids:
            raise DomainException(404, "knowledge_unavailable")
        return await self._search_service.search(
            owner_id, resolved_ids, query, limit=limit, context_budget=2000
        )
