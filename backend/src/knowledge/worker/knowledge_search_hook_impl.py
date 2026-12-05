"""知识库检索工具回调实现（对应 KnowledgeSearchHookImpl.java）。"""

from __future__ import annotations

from knowledge.model.knowledge_models import SearchResultResponse
from knowledge.service.knowledge_search_service import KnowledgeSearchService


class KnowledgeSearchHookImpl:
    def __init__(self, search_service: KnowledgeSearchService) -> None:
        self._search_service = search_service

    async def search(
        self, owner_id: str, base_ids: list[str], query: str, limit: int = 5
    ) -> SearchResultResponse:
        return await self._search_service.search(
            owner_id, base_ids, query, limit=limit, context_budget=2000
        )
