"""Unit tests for async repository classes using mocked AsyncSession."""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, MagicMock

from file.repository.session_file_repository import SessionFileRepository
from knowledge.repository.knowledge_chunk_repository import KnowledgeChunkRepository
from knowledge.repository.knowledge_job_repository import KnowledgeJobRepository
from llm.repository.llm_model_profile_version_repository import LlmModelProfileVersionRepository
from org.repository.user_repository import UserRepository
from project.repository.project_repository import ProjectRepository
from session.repository.session_repository import SessionRepository, _escape_like_pattern
from skill.repository.skill_repository import SkillRepository


def _now() -> datetime:
    return datetime.now(timezone.utc)


def _mock_factory() -> tuple[Any, MagicMock, MagicMock]:
    session = MagicMock()
    session.__aenter__ = AsyncMock(return_value=session)
    session.__aexit__ = AsyncMock(return_value=None)
    tx = MagicMock()
    tx.__aenter__ = AsyncMock(return_value=tx)
    tx.__aexit__ = AsyncMock(return_value=None)
    session.begin.return_value = tx
    session.add = MagicMock()
    session.add_all = MagicMock()
    session.flush = AsyncMock()
    session.merge = AsyncMock()
    session.get = AsyncMock(return_value=None)
    exec_res = MagicMock()
    exec_res.rowcount = 1
    exec_res.scalar_one.return_value = 2
    exec_res.scalar_one_or_none.return_value = None
    exec_res.scalars.return_value.all.return_value = []
    exec_res.all.return_value = []
    exec_res.first.return_value = None
    session.execute = AsyncMock(return_value=exec_res)
    return (lambda: session), session, exec_res


def test_session_file_and_session_repositories() -> None:
    factory, session, exec_res = _mock_factory()

    # SessionFileRepository
    f_repo = SessionFileRepository(factory)
    ent = SimpleNamespace(id="f1", session_id="s1", created_at=_now())
    session.get = AsyncMock(return_value=ent)
    exec_res.scalar_one_or_none.return_value = ent
    exec_res.scalars.return_value.all.return_value = [ent]
    exec_res.all.return_value = [("k1", "ek1"), ("k2", None)]

    asyncio.run(f_repo.insert(ent))  # type: ignore[arg-type]
    assert asyncio.run(f_repo.get_visible("s1", "u1", "f1")) is ent
    assert asyncio.run(f_repo.list_visible("s1", "u1", after_file_id="f1", limit=10)) == [ent]
    assert asyncio.run(f_repo.soft_delete("s1", "u1", "f1", _now())) is True
    assert asyncio.run(f_repo.select_by_idempotency_key("s1", "u1", "idem")) is ent
    assert asyncio.run(f_repo.list_all_object_keys()) == {"k1", "ek1", "k2"}

    # SessionRepository
    assert _escape_like_pattern("a%b_c\\d") == "a\\%b\\_c\\\\d"
    s_repo = SessionRepository(factory)
    asyncio.run(s_repo.insert(ent))  # type: ignore[arg-type]
    assert asyncio.run(s_repo.select_by_id("s1")) is ent
    assert asyncio.run(s_repo.select_visible("u1", "s1")) is ent
    assert asyncio.run(s_repo.list_by_owner("u1", unbound=True, q="abc")) == [ent]
    assert asyncio.run(s_repo.list_by_owner("u1", project_id="p1")) == [ent]
    assert asyncio.run(s_repo.count_by_owner("u1", q="abc")) == 2
    asyncio.run(s_repo.update_entity(ent))  # type: ignore[arg-type]
    assert asyncio.run(s_repo.soft_delete("u1", "s1", _now())) is True


def test_knowledge_chunk_and_job_repositories() -> None:
    factory, session, exec_res = _mock_factory()

    # KnowledgeChunkRepository
    c_repo = KnowledgeChunkRepository(factory)
    asyncio.run(c_repo.insert_batch([]))
    asyncio.run(c_repo.insert_batch([MagicMock()]))
    session.add_all.assert_called_once()

    assert asyncio.run(c_repo.search_keyword([], ["a"])) == []
    assert asyncio.run(c_repo.search_semantic([], [0.1])) == []
    assert asyncio.run(c_repo.filter_active_chunk_ids([])) == set()

    chk = SimpleNamespace(id="chk_1")
    exec_res.all.return_value = [(chk, "DocTitle")]
    assert asyncio.run(c_repo.search_keyword(["kb1"], ["hello"])) == [(chk, "DocTitle")]

    exec_res.all.return_value = [(chk, "DocTitle", 0.8), (chk, "DocTitle", 0.1)]
    assert asyncio.run(c_repo.search_semantic(["kb1"], [0.1, 0.2], min_score=0.5)) == [
        (chk, "DocTitle", 0.8)
    ]

    exec_res.scalars.return_value.all.return_value = ["chk_1"]
    assert asyncio.run(c_repo.filter_active_chunk_ids(["chk_1"])) == {"chk_1"}

    exec_res.first.return_value = (chk, "DocTitle")
    assert asyncio.run(c_repo.select_chunk_detail("kb1", "chk_1")) == (chk, "DocTitle")

    # KnowledgeJobRepository
    j_repo = KnowledgeJobRepository(factory)
    job = SimpleNamespace(status="queued", attempts=0, fencing_token=0)
    asyncio.run(j_repo.insert(job))  # type: ignore[arg-type]
    exec_res.scalar_one_or_none.return_value = job
    claimed = asyncio.run(j_repo.claim_next(excluded_owners={"u2"}))
    assert claimed is job and job.status == "processing" and job.attempts == 1
    exec_res.scalar_one_or_none.return_value = None
    assert asyncio.run(j_repo.claim_next()) is None
    asyncio.run(j_repo.update_entity(job))  # type: ignore[arg-type]


def test_user_project_llm_and_skill_repositories() -> None:
    factory, session, exec_res = _mock_factory()
    item = SimpleNamespace(id="id1", profile_id="p1", active_version_id="v1")
    session.get = AsyncMock(return_value=item)
    exec_res.scalar_one_or_none.return_value = item
    exec_res.scalars.return_value.all.return_value = [item]

    # UserRepository
    u_repo = UserRepository(factory)
    assert asyncio.run(u_repo.select_by_id("u1")) is item
    assert asyncio.run(u_repo.select_by_email("a@b.com")) is item
    assert asyncio.run(u_repo.select_by_external_id("ext1")) is item
    assert asyncio.run(u_repo.list_users(keyword="ali", status="active", role="member")) == [item]
    asyncio.run(u_repo.upsert(item))  # type: ignore[arg-type]

    # ProjectRepository
    p_repo = ProjectRepository(factory)
    asyncio.run(p_repo.insert(item))  # type: ignore[arg-type]
    assert asyncio.run(p_repo.select_by_id("p1")) is item
    assert asyncio.run(p_repo.select_visible("u1", "p1")) is item
    assert asyncio.run(p_repo.list_by_owner("u1")) == [item]
    assert asyncio.run(p_repo.count_by_owner("u1")) == 2
    asyncio.run(p_repo.update_entity(item))  # type: ignore[arg-type]
    assert asyncio.run(p_repo.soft_delete("u1", "p1", _now())) is True

    # LlmModelProfileVersionRepository
    l_repo = LlmModelProfileVersionRepository(factory)
    asyncio.run(l_repo.insert(item))  # type: ignore[arg-type]
    assert asyncio.run(l_repo.select_by_id("v1")) is item
    assert asyncio.run(l_repo.select_latest_by_profile_id("p1")) is item
    assert asyncio.run(l_repo.list_latest_all()) == [item]
    assert asyncio.run(l_repo.soft_delete_by_profile_id("p1", _now())) is True

    # SkillRepository
    sk_repo = SkillRepository(factory)
    asyncio.run(sk_repo.insert(item))  # type: ignore[arg-type]
    ver = SimpleNamespace(id="v1")
    asyncio.run(sk_repo.insert_with_initial_version(item, ver))  # type: ignore[arg-type]
    assert item.active_version_id == "v1"
    assert asyncio.run(sk_repo.select_by_id("sk1")) is item
    assert asyncio.run(sk_repo.list_active(enabled_only=True)) == [item]
    asyncio.run(sk_repo.update_entity(item))  # type: ignore[arg-type]
    assert asyncio.run(sk_repo.soft_delete("sk1", _now())) is True
