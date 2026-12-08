"""知识库混合检索服务（对应 KnowledgeSearchService.java，含全文、向量与 Rerank）。"""

from __future__ import annotations

import logging
import math

from config.athena_properties import AthenaProperties
from llm.client.token_counter import TokenCounter
from web.domain_exception import DomainException

from knowledge.client.remote_embedding_client import RemoteEmbeddingClient
from knowledge.client.remote_rerank_client import RemoteRerankClient
from knowledge.model.knowledge_models import SearchHitResponse, SearchResultResponse
from knowledge.pipeline.chinese_tokenizer import ChineseTokenizer
from knowledge.pipeline.text_chunker import TextChunker
from knowledge.repository.knowledge_chunk_repository import KnowledgeChunkRepository
from knowledge.service.knowledge_service import KnowledgeService

logger = logging.getLogger(__name__)


class KnowledgeSearchService:
    """混合检索（全文 + pgvector 语义 + RRF 融合 + 可选远程 Rerank + 上下文预算裁剪）。"""

    def __init__(
        self,
        knowledge_service: KnowledgeService,
        chunk_repository: KnowledgeChunkRepository,
        tokenizer: ChineseTokenizer,
        embedding_client: RemoteEmbeddingClient,
        rerank_client: RemoteRerankClient | None,
        token_counter: TokenCounter,
        properties: AthenaProperties,
    ) -> None:
        self._knowledge_service = knowledge_service
        self._chunk_repository = chunk_repository
        self._tokenizer = tokenizer
        self._embedding_client = embedding_client
        self._rerank_client = rerank_client
        self._token_counter = token_counter
        self._semantic_min_score = properties.workers.knowledge.semantic_min_score

    async def resolve_searchable_base_ids(
        self,
        owner_id: str,
        project_id: str | None,
        requested_base_ids: list[str] | None,
    ) -> list[str]:
        """解析实际可检索的知识库 ID 列表（[] 关闭；None 按项目库 > 部门库 > 公司库推导）。"""
        ordered: list[str] = []
        seen: set[str] = set()

        if requested_base_ids is not None:
            if not requested_base_ids:
                return []
            for bid in requested_base_ids:
                if not bid or bid in seen:
                    continue
                try:
                    await self._knowledge_service.require_readable_base(owner_id, bid)
                except DomainException:
                    continue
                seen.add(bid)
                ordered.append(bid)
            return ordered

        # 未显式指定知识库时：优先项目关联库（含项目绑定的个人库）
        if project_id:
            try:
                project_bases = await self._knowledge_service.list_project_bases(
                    owner_id, project_id
                )
            except DomainException:
                project_bases = []
            for base in project_bases:
                if base.id not in seen:
                    seen.add(base.id)
                    ordered.append(base.id)

        # 追加当前用户可读的部门库与公司公共库，不自动混入未绑项目的个人库
        readable = (await self._knowledge_service.list_bases(owner_id, page=1, page_size=500)).items
        for scope in ("department", "company"):
            for base in readable:
                if base.visibility_scope == scope and base.id not in seen:
                    seen.add(base.id)
                    ordered.append(base.id)
        return ordered

    async def search(
        self,
        owner_id: str,
        base_ids: list[str],
        query: str,
        *,
        limit: int = 8,
        context_budget: int = 4000,
    ) -> SearchResultResponse:
        for bid in base_ids:
            await self._knowledge_service.require_readable_base(owner_id, bid)

        channels: list[str] = []
        degraded: list[str] = []
        hits_by_id: dict[str, SearchHitResponse] = {}
        rrf_scores: dict[str, float] = {}

        # 1. 全文关键词检索通道
        tokens = self._tokenizer.tokenize(query)
        if tokens:
            kw_rows = await self._chunk_repository.search_keyword(base_ids, tokens, limit=40)
            channels.append("keyword")
            for pos, (chunk, title) in enumerate(kw_rows, start=1):
                hits_by_id.setdefault(
                    chunk.id,
                    SearchHitResponse(
                        chunk_id=chunk.id,
                        knowledge_base_id=chunk.knowledge_base_id,
                        document_id=chunk.document_id,
                        version_id=chunk.version_id,
                        title=title,
                        text=chunk.text,
                        locators=[chunk.locator] if chunk.locator else [],
                        channels=["keyword"],
                        chunk_ordinal=chunk.chunk_ordinal,
                    ),
                )
                rrf_scores[chunk.id] = rrf_scores.get(chunk.id, 0.0) + 1.0 / (60.0 + pos)

        # 2. pgvector 语义检索通道
        if self._embedding_client.is_configured:
            try:
                vectors = await self._embedding_client.embed([query])
                sem_rows = await self._chunk_repository.search_semantic(
                    base_ids, vectors[0], limit=40, min_score=self._semantic_min_score
                )
                channels.append("semantic")
                for pos, (chunk, title, _score) in enumerate(sem_rows, start=1):
                    existing = hits_by_id.get(chunk.id)
                    if existing is None:
                        hits_by_id[chunk.id] = SearchHitResponse(
                            chunk_id=chunk.id,
                            knowledge_base_id=chunk.knowledge_base_id,
                            document_id=chunk.document_id,
                            version_id=chunk.version_id,
                            title=title,
                            text=chunk.text,
                            locators=[chunk.locator] if chunk.locator else [],
                            channels=["semantic"],
                            chunk_ordinal=chunk.chunk_ordinal,
                        )
                    elif "semantic" not in existing.channels:
                        existing.channels.append("semantic")
                    rrf_scores[chunk.id] = rrf_scores.get(chunk.id, 0.0) + 1.0 / (60.0 + pos)
            except Exception:
                degraded.append("semantic_unavailable")

        ordered = sorted(
            hits_by_id.values(),
            key=lambda h: (-rrf_scores.get(h.chunk_id, 0.0), h.document_id, h.chunk_ordinal),
        )
        if ordered:
            active_ids = await self._chunk_repository.filter_active_chunk_ids(
                [h.chunk_id for h in ordered]
            )
            ordered = [h for h in ordered if h.chunk_id in active_ids]

        # 3. 可选远程 Rerank 精排阶段
        effective_scores = rrf_scores
        if self._rerank_client is not None and self._rerank_client.is_configured and ordered:
            cand_count = min(len(ordered), max(limit, self._rerank_client.candidate_limit))
            candidates = ordered[:cand_count]
            docs = [
                TextChunker.build_index_text(h.text, h.locators[0] if h.locators else None, h.title)
                for h in candidates
            ]
            try:
                reranked = await self._rerank_client.rerank(query, docs, len(candidates))
                channels.append("rerank")
                min_score = self._rerank_client.min_score
                new_ordered: list[SearchHitResponse] = []
                new_scores: dict[str, float] = {}
                for item in reranked:
                    if item.index < 0 or item.index >= len(candidates):
                        continue
                    if (
                        min_score is not None
                        and math.isfinite(min_score)
                        and item.relevance_score < min_score
                    ):
                        continue
                    hit = candidates[item.index]
                    hit.rank = item.relevance_score
                    new_ordered.append(hit)
                    new_scores[hit.chunk_id] = item.relevance_score
                ordered = new_ordered
                effective_scores = new_scores
            except Exception as exc:
                logger.warning("knowledge_rerank_failed err=%s", type(exc).__name__)
                degraded.append("rerank_unavailable")

        # 4. 上下文预算裁剪
        bounded: list[SearchHitResponse] = []
        remaining = context_budget
        for hit in ordered:
            hit.rank = effective_scores.get(hit.chunk_id, hit.rank)
            tokens_used = self._token_counter.count_tokens(hit.text)
            if tokens_used <= remaining:
                bounded.append(hit)
                remaining -= tokens_used
            if len(bounded) >= limit or remaining <= 0:
                break

        return SearchResultResponse(
            hits=bounded,
            channels=list(dict.fromkeys(channels)),
            degraded_reasons=list(dict.fromkeys(degraded)),
        )

    async def get_chunk(self, owner_id: str, base_id: str, chunk_id: str) -> SearchHitResponse:
        """读取单个知识切片详情（校验知识库可读权限）。"""
        await self._knowledge_service.require_readable_base(owner_id, base_id)
        row = await self._chunk_repository.select_chunk_detail(base_id, chunk_id)
        if row is None:
            raise DomainException(404, "knowledge_chunk_not_found")
        chunk, title = row
        return SearchHitResponse(
            chunk_id=chunk.id,
            knowledge_base_id=chunk.knowledge_base_id,
            document_id=chunk.document_id,
            version_id=chunk.version_id,
            title=title,
            text=chunk.text,
            locators=[chunk.locator] if chunk.locator else [],
            channels=[],
            rank=0.0,
            chunk_ordinal=chunk.chunk_ordinal,
        )
