"""Unit tests for Knowledge module: KnowledgeService, KnowledgeDocumentService, KnowledgeSearchService, RemoteEmbeddingClient."""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, MagicMock, patch

import httpx
import pytest
from config.athena_properties import AthenaProperties, EmbeddingProperties
from knowledge.client.remote_embedding_client import RemoteEmbeddingClient
from knowledge.entity.knowledge_base_entity import KnowledgeBaseEntity
from knowledge.entity.knowledge_chunk_entity import KnowledgeChunkEntity
from knowledge.entity.knowledge_document_entity import KnowledgeDocumentEntity
from knowledge.entity.knowledge_document_version_entity import KnowledgeDocumentVersionEntity
from knowledge.entity.knowledge_job_entity import KnowledgeJobEntity
from knowledge.entity.knowledge_source_entity import KnowledgeSourceEntity
from knowledge.model.knowledge_models import (
    CreateKnowledgeBaseRequest,
    CreateTextDocumentRequest,
    UpdateKnowledgeBaseRequest,
)
from knowledge.pipeline.chinese_tokenizer import ChineseTokenizer
from knowledge.repository.knowledge_chunk_repository import KnowledgeChunkRepository
from knowledge.service.knowledge_document_service import (
    MAX_KNOWLEDGE_UPLOAD_BYTES,
    KnowledgeDocumentService,
)
from knowledge.service.knowledge_search_service import KnowledgeSearchService
from knowledge.service.knowledge_service import KnowledgeService
from knowledge.worker.knowledge_worker_scheduler import KnowledgeWorkerScheduler
from llm.client.token_counter import TokenCounter
from web.domain_exception import DomainException


def _now() -> datetime:
    return datetime.now(timezone.utc)


# ---------------------------------------------------------------------------
# KnowledgeService tests
# ---------------------------------------------------------------------------


def test_knowledge_service_crud_and_project_bindings() -> None:
    bases: dict[str, KnowledgeBaseEntity] = {}
    proj_bindings: dict[str, list[str]] = {}

    base_repo = MagicMock()

    async def _insert(e: KnowledgeBaseEntity) -> None:
        bases[e.id] = e

    async def _update(e: KnowledgeBaseEntity) -> None:
        bases[e.id] = e

    async def _select(bid: str) -> KnowledgeBaseEntity | None:
        return bases.get(bid)

    async def _list_active() -> list[KnowledgeBaseEntity]:
        return [b for b in bases.values() if b.deleted_time is None]

    async def _soft_del(bid: str, ts: datetime) -> None:
        if bid in bases:
            bases[bid].deleted_time = ts

    base_repo.insert = AsyncMock(side_effect=_insert)
    base_repo.update_entity = AsyncMock(side_effect=_update)
    base_repo.select_by_id = AsyncMock(side_effect=_select)
    base_repo.list_active = AsyncMock(side_effect=_list_active)
    base_repo.soft_delete = AsyncMock(side_effect=_soft_del)

    pkb_repo = MagicMock()

    async def _attach(ent: Any) -> None:
        proj_bindings.setdefault(ent.project_id, []).append(ent.knowledge_base_id)

    async def _detach(pid: str, bid: str) -> None:
        if pid in proj_bindings and bid in proj_bindings[pid]:
            proj_bindings[pid].remove(bid)

    pkb_repo.attach = AsyncMock(side_effect=_attach)
    pkb_repo.detach = AsyncMock(side_effect=_detach)
    pkb_repo.list_base_ids = AsyncMock(side_effect=lambda pid: list(proj_bindings.get(pid, [])))

    access = MagicMock()
    access.require_manage_scope = AsyncMock()
    access.can_read = AsyncMock(return_value=True)
    access.can_manage = AsyncMock(return_value=True)

    svc = KnowledgeService(base_repo, pkb_repo, access)

    # create_base, get_base, list_bases with filters
    kb = asyncio.run(
        svc.create_base(
            "u1",
            CreateKnowledgeBaseRequest(
                name="  Docs  ",
                description="  desc  ",
                visibility_scope="department",
                owner_department_id="dept_1",
            ),
        )
    )
    assert kb.name == "Docs" and kb.description == "desc"
    assert asyncio.run(svc.get_base("u1", kb.id)).id == kb.id
    assert asyncio.run(svc.list_bases("u1", visibility_scope="department", owner_department_id="dept_1")).total == 1
    assert asyncio.run(svc.list_bases("u1", visibility_scope="company")).total == 0
    assert asyncio.run(svc.list_bases("u1", owner_department_id="dept_other")).total == 0

    # update_base
    upd = asyncio.run(
        svc.update_base("u1", kb.id, UpdateKnowledgeBaseRequest(name="Docs v2", description=None))
    )
    assert upd.name == "Docs v2" and upd.description is None

    # attach / list_project_base_ids / list_project_bases / detach
    asyncio.run(svc.attach_to_project("u1", "proj_1", kb.id))
    assert asyncio.run(svc.list_project_base_ids("proj_1")) == [kb.id]
    assert len(asyncio.run(svc.list_project_bases("u1", "proj_1"))) == 1
    asyncio.run(svc.detach_from_project("proj_1", kb.id))
    assert asyncio.run(svc.list_project_base_ids("proj_1")) == []

    # Permission checks
    access.can_manage = AsyncMock(return_value=False)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.delete_base("u1", kb.id))
    assert exc.value.status_code == 403
    access.can_manage = AsyncMock(return_value=True)

    access.can_read = AsyncMock(return_value=False)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_base("u1", kb.id))
    assert exc.value.status_code == 404
    access.can_read = AsyncMock(return_value=True)

    # delete_base
    asyncio.run(svc.delete_base("u1", kb.id))
    assert bases[kb.id].deleted_time is not None


# ---------------------------------------------------------------------------
# KnowledgeDocumentService tests
# ---------------------------------------------------------------------------


def test_knowledge_document_service_text_upload_versions_retry_and_download() -> None:
    docs: dict[str, KnowledgeDocumentEntity] = {}
    versions: dict[str, KnowledgeDocumentVersionEntity] = {}
    sources: dict[str, KnowledgeSourceEntity] = {}
    jobs: list[Any] = []

    kb_svc = MagicMock()
    kb_svc.require_manageable_base = AsyncMock()
    kb_svc.require_readable_base = AsyncMock()

    doc_repo = MagicMock()

    async def _ins_doc(d: KnowledgeDocumentEntity) -> None:
        docs[d.id] = d

    async def _upd_doc(d: KnowledgeDocumentEntity) -> None:
        docs[d.id] = d

    async def _sel_doc(did: str) -> KnowledgeDocumentEntity | None:
        return docs.get(did)

    async def _list_docs(bid: str, offset: int = 0, limit: int = 100) -> list[KnowledgeDocumentEntity]:
        return [d for d in docs.values() if d.knowledge_base_id == bid and d.deleted_time is None]

    async def _soft_del_doc(did: str, ts: datetime) -> bool:
        if did in docs and docs[did].deleted_time is None:
            docs[did].deleted_time = ts
            return True
        return False

    doc_repo.insert = AsyncMock(side_effect=_ins_doc)
    doc_repo.update_entity = AsyncMock(side_effect=_upd_doc)
    doc_repo.select_by_id = AsyncMock(side_effect=_sel_doc)
    doc_repo.list_by_base = AsyncMock(side_effect=_list_docs)
    doc_repo.soft_delete = AsyncMock(side_effect=_soft_del_doc)

    ver_repo = MagicMock()

    async def _ins_ver(v: KnowledgeDocumentVersionEntity) -> None:
        if v.chunk_count is None:
            v.chunk_count = 0
        versions[v.id] = v

    ver_repo.insert = AsyncMock(side_effect=_ins_ver)
    ver_repo.update_entity = AsyncMock(side_effect=_ins_ver)
    ver_repo.select_by_id = AsyncMock(side_effect=lambda vid: versions.get(vid))
    ver_repo.list_by_document = AsyncMock(
        side_effect=lambda did: [v for v in versions.values() if v.document_id == did]
    )

    src_repo = MagicMock()

    async def _ins_src(s: KnowledgeSourceEntity) -> None:
        sources[s.id] = s

    src_repo.insert = AsyncMock(side_effect=_ins_src)
    src_repo.select_by_id = AsyncMock(side_effect=lambda sid: sources.get(sid))

    job_repo = MagicMock()
    job_repo.insert = AsyncMock(side_effect=lambda j: jobs.append(j))

    emb = MagicMock()
    emb.profile_id = "remote:text-embedding-3:1536"

    storage = MagicMock()
    storage.put_bytes = AsyncMock()
    storage.get_bytes = AsyncMock(return_value=b"PDFBYTES")

    svc = KnowledgeDocumentService(kb_svc, doc_repo, ver_repo, src_repo, job_repo, emb, storage)

    # create_text_document
    imp1 = asyncio.run(
        svc.create_text_document(
            "u1", "kb_1", CreateTextDocumentRequest(title="  Handbook  ", text="  Hello world  ")
        )
    )
    assert imp1.state == "queued"
    assert len(jobs) == 1

    # upload_document (empty / too large rejected, then valid)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.upload_document("u1", "kb_1", title=None, filename="a.pdf", content=b""))
    assert exc.value.code == "knowledge_file_size_invalid"

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.upload_document(
                "u1", "kb_1", title=None, filename="big.pdf", content=b"x" * (MAX_KNOWLEDGE_UPLOAD_BYTES + 1)
            )
        )
    assert exc.value.code == "knowledge_file_size_invalid"

    imp2 = asyncio.run(
        svc.upload_document("u1", "kb_1", title=None, filename="dir/report.pdf", content=b"PDFBYTES")
    )
    assert docs[imp2.document_id].title == "report.pdf"

    # list_documents, get_document, rename_document
    listed = asyncio.run(svc.list_documents("u1", "kb_1", page=1, page_size=10))
    assert listed.total == 2
    assert all(item.latest_version is not None for item in listed.items)
    got = asyncio.run(svc.get_document("u1", "kb_1", imp1.document_id))
    assert got.title == "Handbook"
    assert got.latest_version is not None and got.latest_version.id == imp1.version_id
    renamed = asyncio.run(svc.rename_document("u1", "kb_1", imp1.document_id, "  New Title  "))
    assert renamed.title == "New Title"
    assert renamed.latest_version is not None and renamed.latest_version.id == imp1.version_id

    # list_versions, add_text_version, add_upload_version
    v_text2 = asyncio.run(
        svc.add_text_version(
            "u1", "kb_1", imp1.document_id, CreateTextDocumentRequest(title="V2", text="Updated")
        )
    )
    v_up2 = asyncio.run(
        svc.add_upload_version(
            "u1", "kb_1", imp2.document_id, filename="v2.pdf", content=b"PDF2"
        )
    )
    assert len(asyncio.run(svc.list_versions("u1", "kb_1", imp1.document_id)).items) == 2

    # retry_version (not found, non-retryable active, failed -> queued)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.retry_version("u1", "kb_1", imp1.document_id, "kver_missing"))
    assert exc.value.status_code == 404

    versions[v_text2.version_id].state = "active"
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.retry_version("u1", "kb_1", imp1.document_id, v_text2.version_id))
    assert exc.value.status_code == 409

    versions[v_text2.version_id].state = "failed"
    versions[v_text2.version_id].error_code = "parse_error"
    retried = asyncio.run(svc.retry_version("u1", "kb_1", imp1.document_id, v_text2.version_id))
    assert retried.state == "queued" and retried.error_code is None

    # download_source (text and upload)
    fname_t, mtype_t, bytes_t = asyncio.run(
        svc.download_source("u1", "kb_1", imp1.document_id, v_text2.version_id)
    )
    assert fname_t.endswith(".txt") and bytes_t == b"Updated"

    fname_u, mtype_u, bytes_u = asyncio.run(
        svc.download_source("u1", "kb_1", imp2.document_id, v_up2.version_id)
    )
    assert fname_u == "v2.pdf" and bytes_u == b"PDFBYTES"

    # delete_document (ok + missing)
    asyncio.run(svc.delete_document("u1", "kb_1", imp1.document_id))
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_document("u1", "kb_1", imp1.document_id))
    assert exc.value.status_code == 404


# ---------------------------------------------------------------------------
# KnowledgeSearchService tests
# ---------------------------------------------------------------------------


def test_knowledge_search_service_hybrid_rerank_degradation_and_get_chunk() -> None:
    kb_svc = MagicMock()
    kb_svc.require_readable_base = AsyncMock()

    c1 = SimpleNamespace(
        id="chk_1",
        knowledge_base_id="kb_1",
        document_id="doc_1",
        version_id="ver_1",
        text="Athena hybrid search guide",
        locator={"page": 1},
        chunk_ordinal=1,
    )
    c2 = SimpleNamespace(
        id="chk_2",
        knowledge_base_id="kb_1",
        document_id="doc_1",
        version_id="ver_1",
        text="Secondary context snippet",
        locator=None,
        chunk_ordinal=2,
    )

    chunk_repo = MagicMock()
    chunk_repo.search_keyword = AsyncMock(return_value=[(c1, "Guide")])
    chunk_repo.search_semantic = AsyncMock(return_value=[(c1, "Guide", 0.9), (c2, "Guide", 0.7)])
    chunk_repo.filter_active_chunk_ids = AsyncMock(return_value={"chk_1", "chk_2"})
    chunk_repo.select_chunk_detail = AsyncMock(
        side_effect=lambda bid, cid: (c1, "Guide") if cid == "chk_1" else None
    )

    emb = MagicMock()
    emb.is_configured = True
    emb.embed = AsyncMock(return_value=[[0.1, 0.2]])

    rerank = MagicMock()
    rerank.is_configured = True
    rerank.candidate_limit = 10
    rerank.min_score = 0.5
    rerank.rerank = AsyncMock(
        return_value=[
            SimpleNamespace(index=99, relevance_score=0.9),  # out of range ignored
            SimpleNamespace(index=1, relevance_score=0.3),   # below min_score filtered
            SimpleNamespace(index=0, relevance_score=0.95),
        ]
    )

    svc = KnowledgeSearchService(
        kb_svc,
        chunk_repo,
        ChineseTokenizer(),
        emb,
        rerank,
        TokenCounter(),
        AthenaProperties(),
    )

    # Full hybrid + rerank
    res = asyncio.run(svc.search("u1", ["kb_1"], "Athena search", limit=5, context_budget=1000))
    assert res.channels == ["keyword", "semantic", "rerank"]
    assert res.degraded_reasons == []
    assert len(res.hits) == 1 and res.hits[0].chunk_id == "chk_1"
    assert set(res.hits[0].channels) == {"keyword", "semantic"}

    # Semantic + rerank degradation
    emb.embed = AsyncMock(side_effect=RuntimeError("emb down"))
    rerank.rerank = AsyncMock(side_effect=RuntimeError("rerank down"))
    res_deg = asyncio.run(svc.search("u1", ["kb_1"], "Athena search", limit=5, context_budget=1000))
    assert "semantic_unavailable" in res_deg.degraded_reasons
    assert "rerank_unavailable" in res_deg.degraded_reasons
    assert len(res_deg.hits) == 1

    # get_chunk found & not found
    hit = asyncio.run(svc.get_chunk("u1", "kb_1", "chk_1"))
    assert hit.chunk_id == "chk_1" and hit.locators == [{"page": 1}]
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_chunk("u1", "kb_1", "chk_missing"))
    assert exc.value.status_code == 404


# ---------------------------------------------------------------------------
# RemoteEmbeddingClient tests
# ---------------------------------------------------------------------------


def test_remote_embedding_client_all_branches() -> None:
    unconfigured = RemoteEmbeddingClient(
        AthenaProperties(embedding=EmbeddingProperties(base_url=""))
    )
    assert unconfigured.is_configured is False
    assert asyncio.run(unconfigured.embed([])) == []
    with pytest.raises(DomainException) as exc:
        asyncio.run(unconfigured.embed(["hi"]))
    assert exc.value.code == "embedding_base_url_missing"

    client = RemoteEmbeddingClient(
        AthenaProperties(
            embedding=EmbeddingProperties(
                base_url="https://emb.test/v1/",
                api_key="sk-emb",
                model="text-emb",
                dimensions=3,
                send_dimensions=True,
            )
        )
    )
    assert client.is_configured is True
    assert client.profile_id == "remote:text-emb:3"

    class _FakeHttp:
        def __init__(self, resp: httpx.Response) -> None:
            self._resp = resp

        async def __aenter__(self) -> _FakeHttp:
            return self

        async def __aexit__(self, *args: Any) -> None:
            return None

        async def post(self, *args: Any, **kwargs: Any) -> httpx.Response:
            return self._resp

    # Out-of-order index sorting
    ok_resp = httpx.Response(
        200,
        json={
            "data": [
                {"index": 1, "embedding": [4.0, 5.0, 6.0]},
                {"index": 0, "embedding": [1.0, 2.0, 3.0]},
            ]
        },
    )
    with patch(
        "knowledge.client.remote_embedding_client.HttpClientConfig.create_async_client",
        return_value=_FakeHttp(ok_resp),
    ):
        vecs = asyncio.run(client.embed(["a", "b"]))
    assert vecs == [[1.0, 2.0, 3.0], [4.0, 5.0, 6.0]]

    # HTTP error -> 502
    with patch(
        "knowledge.client.remote_embedding_client.HttpClientConfig.create_async_client",
        return_value=_FakeHttp(httpx.Response(500, json={})),
    ):
        with pytest.raises(DomainException) as exc:
            asyncio.run(client.embed(["a"]))
        assert exc.value.code == "embedding_upstream_error"

    # Dimension mismatch -> 502
    with patch(
        "knowledge.client.remote_embedding_client.HttpClientConfig.create_async_client",
        return_value=_FakeHttp(httpx.Response(200, json={"data": [{"index": 0, "embedding": [1.0]}]})),
    ):
        with pytest.raises(DomainException) as exc:
            asyncio.run(client.embed(["a"]))
        assert exc.value.code == "embedding_response_invalid"

    # Count mismatch (empty or fewer vectors than inputs) -> 502
    with patch(
        "knowledge.client.remote_embedding_client.HttpClientConfig.create_async_client",
        return_value=_FakeHttp(httpx.Response(200, json={"data": []})),
    ):
        with pytest.raises(DomainException) as exc:
            asyncio.run(client.embed(["a", "b"]))
        assert exc.value.code == "embedding_response_invalid"


def test_knowledge_worker_process_one_resolves_document_from_version_when_job_document_id_is_none() -> (
    None
):
    """从 PostgreSQL 重载的 KnowledgeJobEntity 仅含 target_id(version_id)，document_id 为 None 时应正常完成分块入库。"""
    now = _now()
    job = KnowledgeJobEntity(
        id="kbj_1",
        version_id="kdv_1",
        document_id=None,
        owner_id="u1",
        state="running",
        created_at=now,
        updated_at=now,
    )
    doc = KnowledgeDocumentEntity(
        id="doc_1",
        owner_id="u1",
        knowledge_base_id="kb_1",
        title="Guide",
        created_at=now,
        updated_at=now,
    )
    ver = KnowledgeDocumentVersionEntity(
        id="kdv_1",
        owner_id="u1",
        document_id="doc_1",
        source_id="src_1",
        profile_id="remote:text-emb:3",
        state="queued",
        chunk_count=0,
        created_at=now,
    )
    src = KnowledgeSourceEntity(
        id="src_1",
        owner_id="u1",
        storage_key=None,
        size_bytes=41,
        sha256="a" * 64,
        created_at=now,
    )
    src._text_content = "Athena knowledge worker regression content."  # type: ignore[attr-defined]

    job_repo = MagicMock()
    job_repo.claim_next = AsyncMock(return_value=job)
    job_repo.update_entity = AsyncMock()

    doc_repo = MagicMock()
    doc_repo.select_by_id = AsyncMock(side_effect=lambda did: doc if did == "doc_1" else None)
    doc_repo.update_entity = AsyncMock()

    ver_repo = MagicMock()
    ver_repo.select_by_id = AsyncMock(side_effect=lambda vid: ver if vid == "kdv_1" else None)
    ver_repo.update_entity = AsyncMock()

    src_repo = MagicMock()
    src_repo.select_by_id = AsyncMock(side_effect=lambda sid: src if sid == "src_1" else None)

    chunk_repo = MagicMock()
    chunk_repo.insert_batch = AsyncMock()

    emb = MagicMock()
    emb.is_configured = True
    emb.profile_id = "remote:text-emb:3"
    emb.embed = AsyncMock(return_value=[[0.1, 0.2, 0.3]])

    scheduler = KnowledgeWorkerScheduler(
        job_repo,
        doc_repo,
        ver_repo,
        src_repo,
        chunk_repo,
        MagicMock(),
        ChineseTokenizer(),
        emb,
        TokenCounter(),
        MagicMock(),
    )

    processed = asyncio.run(scheduler.process_one())
    assert processed is True
    job_repo.update_entity.assert_awaited_once()
    chunk_repo.insert_batch.assert_awaited_once()
    assert job.status == "done"
    assert ver.state == "ready"
    assert doc.active_version_id == "kdv_1"


def test_knowledge_chunk_repository_insert_batch_populates_search_document() -> None:
    """insert_batch 应通过 to_tsvector('simple', ...) 填充 search_document 列。"""
    executed: list[Any] = []

    class _FakeBegin:
        async def __aenter__(self) -> None:
            return None

        async def __aexit__(self, *args: Any) -> None:
            return None

    class _FakeSession:
        def begin(self) -> _FakeBegin:
            return _FakeBegin()

        async def execute(self, stmt: Any) -> None:
            executed.append(stmt)

    class _FakeSessionCtx:
        async def __aenter__(self) -> _FakeSession:
            return _FakeSession()

        async def __aexit__(self, *args: Any) -> None:
            return None

    repo = KnowledgeChunkRepository(lambda: _FakeSessionCtx())  # type: ignore[arg-type,return-value]
    chunk = KnowledgeChunkEntity(
        id="kchk_1",
        document_id="doc_1",
        version_id="kdv_1",
        ordinal=0,
        content="原始文本",
        token_count=4,
        locator={"kind": "text"},
        embedding=None,
    )
    chunk.tokens_text = "原始 文本"

    asyncio.run(repo.insert_batch([chunk]))

    assert len(executed) == 2
    from sqlalchemy.dialects import postgresql

    delete_sql = str(executed[0].compile(dialect=postgresql.dialect()))
    assert "DELETE FROM knowledge_chunks" in delete_sql

    compiled = executed[1].compile(dialect=postgresql.dialect())
    sql = str(compiled)
    assert "INSERT INTO knowledge_chunks" in sql
    assert "search_document" in sql
    assert "to_tsvector(" in sql
    assert "simple" in compiled.params.values()
    assert "原始 文本" in compiled.params.values()


def test_resolve_searchable_base_ids_default_scope_and_explicit_empty() -> None:
    """resolve_searchable_base_ids 应对 [] 返回 []，对 None 按项目库 > 部门库 > 公司库推导并排除未绑项目个人库。"""
    kb_svc = MagicMock()
    kb_svc.list_project_bases = AsyncMock(
        return_value=[SimpleNamespace(id="kb_proj_personal", visibility_scope="personal")]
    )
    kb_svc.list_bases = AsyncMock(
        return_value=SimpleNamespace(
            items=[
                SimpleNamespace(id="kb_personal_unbound", visibility_scope="personal"),
                SimpleNamespace(id="kb_company", visibility_scope="company"),
                SimpleNamespace(id="kb_dept", visibility_scope="department"),
                SimpleNamespace(id="kb_proj_personal", visibility_scope="personal"),
            ]
        )
    )

    svc = KnowledgeSearchService(
        kb_svc,
        MagicMock(),
        ChineseTokenizer(),
        MagicMock(),
        None,
        TokenCounter(),
        AthenaProperties(),
    )

    assert asyncio.run(svc.resolve_searchable_base_ids("u1", "prj_1", [])) == []
    assert asyncio.run(svc.resolve_searchable_base_ids("u1", "prj_1", None)) == [
        "kb_proj_personal",
        "kb_dept",
        "kb_company",
    ]
