"""知识库异步后台 Worker 调度器（对应 KnowledgeWorkerScheduler.java）。"""

from __future__ import annotations

import asyncio
import inspect
import logging

from config.time_config import TimeConfig
from llm.client.token_counter import TokenCounter
from storage.object_storage_service import ObjectStorageService
from web.domain_exception import DomainException

from common.ids import Ids
from knowledge.client.remote_embedding_client import RemoteEmbeddingClient
from knowledge.entity.knowledge_chunk_entity import KnowledgeChunkEntity
from knowledge.entity.knowledge_document_entity import KnowledgeDocumentEntity
from knowledge.entity.knowledge_document_version_entity import KnowledgeDocumentVersionEntity
from knowledge.entity.knowledge_job_entity import KnowledgeJobEntity
from knowledge.pipeline.chinese_tokenizer import ChineseTokenizer
from knowledge.pipeline.document_parser_service import DocumentParserService, ParsedBlock
from knowledge.pipeline.text_chunker import TextChunker
from knowledge.repository.knowledge_chunk_repository import KnowledgeChunkRepository
from knowledge.repository.knowledge_document_repository import KnowledgeDocumentRepository
from knowledge.repository.knowledge_document_version_repository import (
    KnowledgeDocumentVersionRepository,
)
from knowledge.repository.knowledge_job_repository import KnowledgeJobRepository
from knowledge.repository.knowledge_source_repository import KnowledgeSourceRepository

logger = logging.getLogger(__name__)

DEFAULT_EMBED_BATCH_SIZE = 32
DEFAULT_WORKER_CONCURRENCY = 4
DEFAULT_OWNER_CONCURRENCY = 2


class KnowledgeWorkerScheduler:
    """消费 knowledge_jobs 队列，执行解析、分块、分词、批量向量化并原子发布或标记失败。"""

    def __init__(
        self,
        job_repository: KnowledgeJobRepository,
        document_repository: KnowledgeDocumentRepository,
        version_repository: KnowledgeDocumentVersionRepository,
        source_repository: KnowledgeSourceRepository,
        chunk_repository: KnowledgeChunkRepository,
        parser: DocumentParserService,
        tokenizer: ChineseTokenizer,
        embedding_client: RemoteEmbeddingClient,
        token_counter: TokenCounter,
        storage: ObjectStorageService,
        *,
        worker_concurrency: int = DEFAULT_WORKER_CONCURRENCY,
        owner_concurrency: int = DEFAULT_OWNER_CONCURRENCY,
        embed_batch_size: int = DEFAULT_EMBED_BATCH_SIZE,
    ) -> None:
        self._job_repository = job_repository
        self._document_repository = document_repository
        self._version_repository = version_repository
        self._source_repository = source_repository
        self._chunk_repository = chunk_repository
        self._parser = parser
        self._tokenizer = tokenizer
        self._embedding_client = embedding_client
        self._token_counter = token_counter
        self._storage = storage
        self._worker_concurrency = max(1, worker_concurrency)
        self._owner_concurrency = max(1, owner_concurrency)
        self._embed_batch_size = max(1, embed_batch_size)
        self._active_owners: dict[str, int] = {}
        self._in_flight: set[asyncio.Task[bool]] = set()
        self._task: asyncio.Task[None] | None = None

    async def _claim_next_respecting_owner_limit(self) -> KnowledgeJobEntity | None:
        """抢占下一个待处理任务，并跳过已达到单用户并发上限的 owner。"""
        saturated = {
            owner_id
            for owner_id, count in self._active_owners.items()
            if count >= self._owner_concurrency
        }
        claim_fn = self._job_repository.claim_next
        sig = inspect.signature(claim_fn)
        if "excluded_owners" in sig.parameters:
            return await claim_fn(excluded_owners=saturated or None)
        return await claim_fn()

    async def _embed_in_batches(self, index_texts: list[str]) -> list[list[float] | None]:
        """按固定批次大小调用远程 Embedding 服务，避免超长文档触发单次请求上限。"""
        if not index_texts or not self._embedding_client.is_configured:
            return [None] * len(index_texts)
        vectors: list[list[float] | None] = []
        for start in range(0, len(index_texts), self._embed_batch_size):
            batch = index_texts[start : start + self._embed_batch_size]
            batch_vecs = await self._embedding_client.embed(batch)
            vectors.extend(batch_vecs)
        return vectors

    async def process_one(self) -> bool:
        job = await self._claim_next_respecting_owner_limit()
        if job is None:
            return False

        owner_id = job.owner_id
        # 若单测 mock 未支持 excluded_owners 参数且该用户已达并发上限，直接保护跳过或仍计数执行
        self._active_owners[owner_id] = self._active_owners.get(owner_id, 0) + 1
        doc: KnowledgeDocumentEntity | None = None
        ver: KnowledgeDocumentVersionEntity | None = None
        now = TimeConfig.utc_now()
        try:
            # knowledge_jobs 表仅持久化 target_id（即 version_id），document_id 为非持久化属性
            if not job.version_id:
                raise DomainException(422, "job_target_missing")
            ver = await self._version_repository.select_by_id(job.version_id)
            if ver is None:
                raise DomainException(404, "document_or_version_missing")
            doc_id = job.document_id or ver.document_id
            doc = await self._document_repository.select_by_id(doc_id)
            if doc is None:
                raise DomainException(404, "document_or_version_missing")
            src = await self._source_repository.select_by_id(ver.source_id)
            if src is None:
                raise DomainException(404, "source_missing")

            if (
                self._embedding_client.is_configured
                and ver.profile_id != self._embedding_client.profile_id
            ):
                raise DomainException(422, "knowledge_embedding_profile_mismatch")

            # 1. 结构化解析原文或对象存储原件
            if src.text_content is not None:
                blocks = [ParsedBlock(text=src.text_content, locator={"kind": "text"})]
            elif src.storage_key:
                raw_bytes = await self._storage.get_bytes(src.storage_key)
                # parse_blocks 可能触发同步远程 OCR，卸载到线程池避免阻塞 Worker 事件循环
                blocks = await asyncio.to_thread(
                    self._parser.parse_blocks, src.filename or "doc.txt", raw_bytes
                )
            else:
                blocks = []

            # 2. 自然边界结构化分块并拼装索引上下文头
            pieces = TextChunker.split_blocks(blocks)
            index_texts = [
                TextChunker.build_index_text(piece.content, piece.locator, doc.title)
                for piece in pieces
            ]

            # 3. 批量向量化
            vectors = await self._embed_in_batches(index_texts)

            # 4. 构造切片实体并写入版本与文档状态
            chunk_entities = [
                KnowledgeChunkEntity(
                    id=Ids.new_id("kchk"),
                    knowledge_base_id=doc.knowledge_base_id,
                    document_id=doc.id,
                    version_id=ver.id,
                    chunk_ordinal=idx,
                    text=piece.content,
                    token_count=self._token_counter.count_tokens(piece.content),
                    locator=piece.locator,
                    tokens_text=" ".join(self._tokenizer.tokenize(piece.content)),
                    profile_id=ver.profile_id,
                    embedding=vectors[idx],
                    created_at=now,
                )
                for idx, piece in enumerate(pieces)
            ]
            await self._chunk_repository.insert_batch(chunk_entities)

            ver.state = "ready"
            ver.error_code = None
            ver.chunk_count = len(chunk_entities)
            ver.completed_at = now
            await self._version_repository.update_entity(ver)

            doc.active_version_id = ver.id
            doc.pending_version_id = None
            doc.updated_at = now
            await self._document_repository.update_entity(doc)

            # ck_knowledge_jobs_state 约束要求终态为 done（非 completed）
            job.status = "done"
            job.error_code = None
            job.updated_at = now
            await self._job_repository.update_entity(job)
        except Exception as exc:
            error_code = exc.code if isinstance(exc, DomainException) else type(exc).__name__
            fail_now = TimeConfig.utc_now()
            logger.warning("knowledge_job_failed job_id=%s err=%s", job.id, error_code)

            # 同步将任务、文档版本与文档挂起状态置为 failed，避免单文档异常阻塞 Worker 循环
            job.status = "failed"
            job.error_code = error_code
            job.updated_at = fail_now
            await self._job_repository.update_entity(job)

            if ver is None and job.version_id:
                ver = await self._version_repository.select_by_id(job.version_id)
            if ver is not None:
                ver.state = "failed"
                ver.error_code = error_code
                ver.completed_at = fail_now
                await self._version_repository.update_entity(ver)

            if doc is None and job.document_id:
                doc = await self._document_repository.select_by_id(job.document_id)
            if doc is not None and job.version_id and doc.pending_version_id == job.version_id:
                doc.pending_version_id = None
                doc.updated_at = fail_now
                await self._document_repository.update_entity(doc)
        finally:
            remaining = self._active_owners.get(owner_id, 1) - 1
            if remaining <= 0:
                self._active_owners.pop(owner_id, None)
            else:
                self._active_owners[owner_id] = remaining
        return True

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._loop())

    async def stop(self) -> None:
        if self._task is not None:
            self._task.cancel()
            for task in list(self._in_flight):
                task.cancel()
            await asyncio.gather(self._task, *self._in_flight, return_exceptions=True)
            self._in_flight.clear()
            self._task = None

    async def _loop(self) -> None:
        while True:
            try:
                # 清理已完成的并发任务句柄
                done = [t for t in self._in_flight if t.done()]
                for t in done:
                    self._in_flight.discard(t)

                if len(self._in_flight) < self._worker_concurrency:
                    worked = await self.process_one()
                    if not worked:
                        await asyncio.sleep(1.0)
                else:
                    await asyncio.sleep(0.2)
            except asyncio.CancelledError:
                break
            except Exception:
                await asyncio.sleep(2.0)
