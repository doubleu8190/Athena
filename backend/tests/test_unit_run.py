"""Unit tests for Run module: RunStreamService, RunService, and RunRepository classes."""

from __future__ import annotations

import asyncio
import json
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from run.entity.run_entity import RunEntity
from run.entity.run_event_entity import RunEventEntity
from run.entity.run_reasoning_round_entity import (
    RunInputRequestEntity,
    RunRequestEntity,
    SessionContextSummaryEntity,
)
from run.entity.run_tool_call_entity import RunToolCallEntity
from run.model.run_models import (
    RunAnswerRequest,
    RunRetryRequest,
    RunSubmitRequest,
    RunToolApprovalRequest,
)
from run.repository.run_repository import (
    RunEventRepository,
    RunInputRequestRepository,
    RunReasoningRepository,
    RunRepository,
    RunRequestRepository,
    RunToolCallRepository,
    SessionContextSummaryRepository,
)
from run.service.run_service import RunService
from run.service.run_stream_service import RunStreamService
from web.domain_exception import DomainException


def _now() -> datetime:
    return datetime.now(timezone.utc)


def _make_run(
    run_id: str = "run_1",
    status: str = "queued",
    *,
    event_sequence: int = 0,
    execution_epoch: int = 1,
) -> RunEntity:
    now = _now()
    return RunEntity(
        id=run_id,
        session_id="sess_1",
        owner_id="usr_1",
        status=status,
        trigger_message_id="cmsg_1",
        context_cutoff_sequence=0,
        execution_epoch=execution_epoch,
        event_sequence=event_sequence,
        depth=0,
        queued_at=now,
        created_at=now,
        updated_at=now,
    )


# ---------------------------------------------------------------------------
# RunStreamService tests
# ---------------------------------------------------------------------------


def test_run_stream_service_not_found_and_terminal_snapshot() -> None:
    run_repo = MagicMock()
    run_repo.select_by_id_session_owner = AsyncMock(return_value=None)
    svc = RunStreamService(run_repo)

    async def _collect_not_found() -> None:
        async for _ in svc.stream_events("sess_1", "usr_1", "run_missing"):
            pass

    with pytest.raises(DomainException) as exc:
        asyncio.run(_collect_not_found())
    assert exc.value.status_code == 404

    # Run disappears between initial check and snapshot fetch -> stream_interrupted
    run_repo.select_by_id_session_owner = AsyncMock(side_effect=[_make_run(status="running"), None])

    async def _collect_all() -> list[str]:
        return [
            chunk.decode("utf-8")
            async for chunk in svc.stream_events("sess_1", "usr_1", "run_1")
        ]

    frames = asyncio.run(_collect_all())
    assert any("event: stream_interrupted" in f for f in frames)

    # Terminal run with messages, events, and subagent projections
    completed_run = _make_run(status="completed", event_sequence=2)
    run_repo.select_by_id_session_owner = AsyncMock(return_value=completed_run)

    msg_repo = MagicMock()
    msg_repo.list_by_session = AsyncMock(
        return_value=[
            SimpleNamespace(
                id="m2",
                session_id="sess_1",
                role="assistant",
                status="completed",
                sequence=2,
                parts=[{"type": "text", "text": "Hello"}],
                has_reasoning=True,
                reply_to_message_id="m1",
                run_id="run_1",
                created_at=_now(),
                completed_at=_now(),
            ),
            SimpleNamespace(
                id="m1",
                session_id="sess_1",
                role="user",
                status="completed",
                sequence=1,
                parts=[{"type": "text", "text": "Hi"}],
                has_reasoning=False,
                reply_to_message_id=None,
                run_id="run_1",
                created_at=_now(),
                completed_at=None,
            ),
        ]
    )
    ev_repo = MagicMock()
    ev_repo.list_after_sequence = AsyncMock(
        return_value=[
            SimpleNamespace(
                id="ev_1",
                run_id="run_1",
                sequence=1,
                type="run_started",
                payload={"x": 1},
                created_at=_now(),
            )
        ]
    )
    proj = MagicMock()
    proj.project_for_parent_run = AsyncMock(
        return_value=SimpleNamespace(
            subagent_tasks=[{"id": "sub_1"}],
            pending_subagent_inputs=[],
            pending_subagent_approvals=[],
        )
    )
    svc_full = RunStreamService(
        run_repo,
        run_event_repository=ev_repo,
        conversation_message_repository=msg_repo,
        subagent_projection_service=proj,
    )

    async def _collect_full() -> list[str]:
        return [
            chunk.decode("utf-8")
            async for chunk in svc_full.stream_events("sess_1", "usr_1", "run_1")
        ]

    frames2 = asyncio.run(_collect_full())
    assert len(frames2) == 1
    assert "event: snapshot" in frames2[0]
    assert "Hello" in frames2[0]
    assert "sub_1" in frames2[0]


def test_run_stream_service_pubsub_deltas_polling_and_subagent_transition() -> None:
    # 1. PubSub mode: text_delta, reasoning_delta (stale epoch ignored + valid), run_event (dedup + new), then completed
    r_running = _make_run(status="running", event_sequence=1, execution_epoch=2)
    r_waiting_sub = _make_run(status="waiting_for_subagents", event_sequence=2, execution_epoch=2)
    r_completed = _make_run(status="completed", event_sequence=3, execution_epoch=2)

    run_repo = MagicMock()
    run_repo.select_by_id_session_owner = AsyncMock(
        side_effect=[r_running, r_running, r_waiting_sub, r_completed]
    )

    ev_repo = MagicMock()
    ev_repo.list_after_sequence = AsyncMock(return_value=[])

    msgs = [
        {"data": b"not-json"},
        {"data": json.dumps([1, 2])},
        {"data": json.dumps({"type": "text_delta", "ephemeral": True, "payload": {"text": "Hi "}})},
        {
            "data": json.dumps(
                {
                    "type": "reasoning_delta",
                    "ephemeral": True,
                    "payload": {"text": "stale", "round_no": 1, "execution_epoch": 1},
                }
            )
        },
        {
            "data": json.dumps(
                {
                    "type": "reasoning_delta",
                    "ephemeral": True,
                    "payload": {"text": "thinking", "round_no": 1, "execution_epoch": 2},
                }
            )
        },
        {"data": json.dumps({"type": "reasoning_delta", "ephemeral": True, "text": "plain"})},
        {"data": json.dumps({"type": "unknown_ephemeral", "ephemeral": True, "text": "x"})},
        {"data": json.dumps({"id": "e1", "run_id": "run_1", "sequence": 1, "type": "old"})},
        {"data": json.dumps({"id": "e2", "run_id": "run_1", "sequence": 2, "type": "tool_call", "payload": {"a": 1}})},
        None,
        None,
    ]
    pubsub = MagicMock()
    pubsub.subscribe = AsyncMock()
    pubsub.get_message = AsyncMock(side_effect=msgs)
    pubsub.unsubscribe = AsyncMock()
    pubsub.aclose = AsyncMock()

    redis_client = MagicMock()
    redis_client.pubsub.return_value = pubsub

    svc = RunStreamService(run_repo, redis_client=redis_client, run_event_repository=ev_repo)
    svc.SSE_POLL_INTERVAL_SECONDS = 0.001
    svc.SSE_HEARTBEAT_INTERVAL_SECONDS = 0.0

    async def _collect() -> list[str]:
        return [chunk.decode("utf-8") async for chunk in svc.stream_events("sess_1", "usr_1", "run_1")]

    frames = asyncio.run(_collect())
    joined = "".join(frames)
    assert "event: text_delta" in joined
    assert "event: reasoning_delta" in joined
    assert "thinking" in joined
    assert "stale" not in joined
    assert "event: run_event" in joined
    assert "event: heartbeat" in joined
    pubsub.unsubscribe.assert_awaited_once()

    # 2. DB polling fallback mode (redis=None) with event replay
    run_repo2 = MagicMock()
    run_repo2.select_by_id_session_owner = AsyncMock(
        side_effect=[r_running, r_running, r_completed]
    )
    ev2 = SimpleNamespace(
        id="e2", run_id="run_1", sequence=2, type="progress", payload={"p": 1}, created_at=_now()
    )
    ev_repo2 = MagicMock()
    ev_repo2.list_after_sequence = AsyncMock(side_effect=[[], [ev2], [], []])

    svc2 = RunStreamService(run_repo2, redis_client=None, run_event_repository=ev_repo2)
    svc2.SSE_POLL_INTERVAL_SECONDS = 0.001

    async def _collect2() -> list[str]:
        return [chunk.decode("utf-8") async for chunk in svc2.stream_events("sess_1", "usr_1", "run_1")]

    frames2 = asyncio.run(_collect2())
    assert any("event: run_event" in f for f in frames2)


# ---------------------------------------------------------------------------
# RunService tests
# ---------------------------------------------------------------------------


def test_run_service_submit_list_cancel_retry_approval_and_input() -> None:
    runs: dict[str, RunEntity] = {}
    requests: dict[tuple[str, str, str], RunRequestEntity] = {}
    tool_calls: dict[str, RunToolCallEntity] = {}
    inputs: dict[str, RunInputRequestEntity] = {}
    sess = SimpleNamespace(id="sess_1", next_message_sequence=1, updated_at=_now())

    class _FakeRunRepo:
        async def insert(self, e: RunEntity) -> None:
            runs[e.id] = e

        async def select_by_id(self, rid: str) -> RunEntity | None:
            return runs.get(rid)

        async def select_by_id_session_owner(self, rid: str, sid: str, oid: str) -> RunEntity | None:
            r = runs.get(rid)
            if r and r.session_id == sid and r.owner_id == oid:
                return r
            return None

        async def list_by_session(self, sid: str, oid: str, *, limit: int = 20) -> list[RunEntity]:
            return [r for r in runs.values() if r.session_id == sid and r.owner_id == oid][:limit]

        async def update_entity(self, e: RunEntity) -> None:
            runs[e.id] = e

    req_repo = MagicMock()
    req_repo.select_by_key = AsyncMock(
        side_effect=lambda sid, oid, rid: requests.get((sid, oid, rid))
    )

    async def _ins_req(e: RunRequestEntity) -> None:
        requests[(e.session_id, e.owner_id, e.request_id)] = e

    req_repo.insert = AsyncMock(side_effect=_ins_req)

    ev_repo = MagicMock()
    ev_repo.list_after = AsyncMock(
        return_value=[
            SimpleNamespace(id="e1", run_id="r", sequence=1, type="t", payload={}, created_at=_now()),
            SimpleNamespace(id="e2", run_id="r", sequence=2, type="t", payload={}, created_at=_now()),
        ]
    )

    tc_repo = MagicMock()
    tc_repo.list_by_run = AsyncMock(
        side_effect=lambda rid: [t for t in tool_calls.values() if t.run_id == rid]
    )
    tc_repo.select_by_id = AsyncMock(side_effect=lambda cid: tool_calls.get(cid))
    tc_repo.update_entity = AsyncMock()

    inp_repo = MagicMock()
    inp_repo.select_by_id = AsyncMock(side_effect=lambda iid: inputs.get(iid))
    inp_repo.update_entity = AsyncMock()

    reason_repo = MagicMock()
    reason_repo.find_run_ids_with_reasoning = AsyncMock(return_value=set())

    sess_repo = MagicMock()
    sess_repo.select_visible = AsyncMock(side_effect=lambda oid, sid: sess if sid == "sess_1" else None)
    sess_repo.update_entity = AsyncMock()

    msg_repo = MagicMock()
    msg_repo.insert = AsyncMock()

    profile = SimpleNamespace(
        id="llmv_1",
        profile_id="llm_1",
        model="gpt-4o",
        name="GPT-4o",
        scenario_label="general",
        supports_vision=True,
        version=2,
        enabled=True,
    )
    prof_repo = MagicMock()
    prof_repo.select_by_id = AsyncMock(return_value=None)
    prof_repo.select_latest_by_profile_id = AsyncMock(
        side_effect=lambda pid: profile if pid == "llm_1" else None
    )
    def_repo = MagicMock()
    def_repo.get_default = AsyncMock(return_value=SimpleNamespace(profile_id="llm_1"))

    prompt_svc = MagicMock()
    prompt_svc.resolve_active_version_id = AsyncMock(return_value="spv_1")

    svc = RunService(
        _FakeRunRepo(),  # type: ignore[arg-type]
        req_repo,
        ev_repo,
        tc_repo,
        inp_repo,
        reason_repo,
        sess_repo,
        msg_repo,
        profile_repository=prof_repo,
        default_profile_repository=def_repo,
        system_prompt_service=prompt_svc,
    )

    # Session not found
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.submit_run("sess_missing", "usr_1", RunSubmitRequest(text="hi", request_id="req1")))
    assert exc.value.status_code == 404

    # Requested model not found
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.submit_run(
                "sess_1",
                "usr_1",
                RunSubmitRequest(text="hi", request_id="req_bad", model_profile_id="llm_missing"),
            )
        )
    assert exc.value.code == "model_profile_not_found"

    # Submit happy path + idempotent replay
    r1 = asyncio.run(svc.submit_run("sess_1", "usr_1", RunSubmitRequest(text="hello", request_id="req_1")))
    assert r1.status == "queued"
    assert r1.model_snapshot.model == "gpt-4o"

    r1_replay = asyncio.run(
        svc.submit_run("sess_1", "usr_1", RunSubmitRequest(text="hello", request_id="req_1"))
    )
    assert r1_replay.id == r1.id and r1_replay.replayed is True

    # Reusing same request_id with different payload -> 409 conflict
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.submit_run("sess_1", "usr_1", RunSubmitRequest(text="different", request_id="req_1"))
        )
    assert exc.value.code == "idempotency_key_conflict"

    # list_runs, get_run
    assert len(asyncio.run(svc.list_runs("sess_1", "usr_1")).items) == 1
    assert asyncio.run(svc.get_run("sess_1", "usr_1", r1.id)).id == r1.id
    with pytest.raises(DomainException):
        asyncio.run(svc.get_run("sess_1", "usr_1", "run_none"))

    # retry_run on queued -> 409
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.retry_run("sess_1", "usr_1", r1.id, RunRetryRequest(request_id="ret_1")))
    assert exc.value.code == "run_not_retryable"

    # cancel_run -> transitions queued to cancelled
    c1 = asyncio.run(svc.cancel_run("sess_1", "usr_1", r1.id))
    assert c1.status == "cancelled"

    # retry_run on cancelled -> creates new run + replay
    r2 = asyncio.run(svc.retry_run("sess_1", "usr_1", r1.id, RunRetryRequest(request_id="ret_1")))
    assert r2.retry_of_run_id == r1.id
    r2_replay = asyncio.run(
        svc.retry_run("sess_1", "usr_1", r1.id, RunRetryRequest(request_id="ret_1"))
    )
    assert r2_replay.id == r2.id and r2_replay.replayed is True

    # list_tool_calls, get_tool_call, list_events
    now = _now()
    tc1 = RunToolCallEntity(
        id="tc_1",
        run_id=r2.id,
        session_id="sess_1",
        tool_call_id="call_1",
        ordinal=1,
        round=1,
        tool_id="mcpt_1",
        tool_kind="mcp",
        model_name="jira_get",
        execution_epoch=1,
        status="waiting_for_approval",
        requires_approval=True,
        outcome={"summary": "ok", "truncated": True},
        started_at=now,
        finished_at=now + timedelta(seconds=1),
    )
    tc2 = RunToolCallEntity(
        id="tc_2",
        run_id=r2.id,
        session_id="sess_1",
        tool_call_id="call_2",
        ordinal=2,
        round=1,
        tool_id="mcpt_1",
        tool_kind="mcp",
        model_name="jira_get",
        execution_epoch=1,
        status="succeeded",
        requires_approval=False,
    )
    tool_calls["tc_1"] = tc1
    tool_calls["tc_2"] = tc2

    tc_page = asyncio.run(svc.list_tool_calls("sess_1", "usr_1", r2.id, limit=1))
    assert len(tc_page.items) == 1 and tc_page.next_after_ordinal == 1
    tc_detail = asyncio.run(svc.get_tool_call("sess_1", "usr_1", r2.id, "tc_1"))
    assert tc_detail.duration_ms == 1000 and tc_detail.truncated is True
    with pytest.raises(DomainException):
        asyncio.run(svc.get_tool_call("sess_1", "usr_1", r2.id, "tc_missing"))

    ev_page = asyncio.run(svc.list_events("sess_1", "usr_1", r2.id, limit=1))
    assert len(ev_page.items) == 1 and ev_page.next_after_sequence == 1

    # decide_tool_approval
    runs[r2.id].status = "waiting_for_approval"
    approved = asyncio.run(
        svc.decide_tool_approval(
            "sess_1",
            "usr_1",
            r2.id,
            "tc_1",
            RunToolApprovalRequest(decision="approve", request_id="app_1"),
        )
    )
    assert approved.status == "queued" and tc1.status == "approved"

    # Re-approving an already decided tool call -> 409
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.decide_tool_approval(
                "sess_1",
                "usr_1",
                r2.id,
                "tc_1",
                RunToolApprovalRequest(decision="reject", request_id="app_2"),
            )
        )
    assert exc.value.code == "tool_call_not_waiting_for_approval"

    # answer_input
    inp1 = SimpleNamespace(
        id="inp_1",
        run_id=r2.id,
        session_id="sess_1",
        status="pending",
        answer_text=None,
        answered_at=None,
    )
    inputs["inp_1"] = inp1
    runs[r2.id].status = "waiting_for_input"
    answered = asyncio.run(
        svc.answer_input(
            "sess_1", "usr_1", r2.id, "inp_1", RunAnswerRequest(text="  prod  ", request_id="ans_1")
        )
    )
    assert answered.status == "queued" and inp1.answer_text == "prod"

    # Re-answering an already answered input request -> 409
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.answer_input(
                "sess_1", "usr_1", r2.id, "inp_1", RunAnswerRequest(text="staging", request_id="ans_2")
            )
        )
    assert exc.value.code == "input_request_already_answered"

    with pytest.raises(DomainException):
        asyncio.run(
            svc.answer_input(
                "sess_1", "usr_1", r2.id, "inp_missing", RunAnswerRequest(text="x", request_id="ans_2")
            )
        )


# ---------------------------------------------------------------------------
# RunRepository & companion repositories tests (mocked AsyncSession)
# ---------------------------------------------------------------------------


def _mock_session_factory() -> tuple[Any, MagicMock]:
    session = MagicMock()
    session.__aenter__ = AsyncMock(return_value=session)
    session.__aexit__ = AsyncMock(return_value=None)
    tx = MagicMock()
    tx.__aenter__ = AsyncMock(return_value=tx)
    tx.__aexit__ = AsyncMock(return_value=None)
    session.begin.return_value = tx
    session.add = MagicMock()
    session.flush = AsyncMock()
    session.merge = AsyncMock()
    session.get = AsyncMock(return_value=None)
    return (lambda: session), session


def test_run_repositories_all_methods() -> None:
    factory, session = _mock_session_factory()
    run = _make_run()

    exec_res = MagicMock()
    exec_res.scalar_one_or_none.return_value = run
    exec_res.scalar_one.return_value = 3
    exec_res.scalars.return_value.all.return_value = [run]
    exec_res.rowcount = 1
    session.execute = AsyncMock(return_value=exec_res)
    session.get = AsyncMock(return_value=run)

    repo = RunRepository(factory)
    asyncio.run(repo.insert(run))
    asyncio.run(repo.insert_submission(MagicMock(), MagicMock(), run, MagicMock()))
    assert asyncio.run(repo.select_by_id("run_1")) is run
    assert asyncio.run(repo.select_by_id_session_owner("run_1", "sess_1", "usr_1")) is run
    assert asyncio.run(repo.list_by_session("sess_1", "usr_1")) == [run]
    assert asyncio.run(repo.list_by_parent_run_id("parent_1")) == [run]
    claimed = asyncio.run(repo.claim_next_queued("w1", 60))
    assert claimed is run and run.status == "running" and run.worker_id == "w1"
    assert asyncio.run(repo.renew_lease("run_1", "w1", 60)) is True
    assert asyncio.run(repo.reclaim_expired_leases()) == 1
    asyncio.run(repo.update_entity(run))

    # claim_next_queued returns None when empty
    exec_res.scalar_one_or_none.return_value = None
    assert asyncio.run(repo.claim_next_queued("w1", 60)) is None

    # RunEventRepository
    ev_repo = RunEventRepository(factory)
    ev = RunEventEntity(id="e1", run_id="run_1", sequence=0, type="t", payload={}, created_at=_now())
    assert asyncio.run(ev_repo.append(ev)) == 4
    assert asyncio.run(ev_repo.list_after_sequence("run_1")) == [run]

    # RunToolCallRepository
    tc_repo = RunToolCallRepository(factory)
    tc = MagicMock()
    asyncio.run(tc_repo.insert(tc))
    assert asyncio.run(tc_repo.list_by_run("run_1")) == [run]
    assert asyncio.run(tc_repo.select_by_id("tc_1")) is run
    asyncio.run(tc_repo.update_entity(tc))

    # RunReasoningRepository
    r_repo = RunReasoningRepository(factory)
    assert asyncio.run(r_repo.insert_idempotent("run_1", 1, "thought")) is True
    round1 = SimpleNamespace(round_no=1)
    round2 = SimpleNamespace(round_no=2)
    exec_res.scalars.return_value.all.return_value = [round1, round2]
    page, next_after = asyncio.run(r_repo.list_page("run_1", limit=1))
    assert len(page) == 1 and next_after == 1
    assert asyncio.run(r_repo.find_run_ids_with_reasoning([])) == set()
    exec_res.scalars.return_value.all.return_value = ["run_1"]
    assert asyncio.run(r_repo.find_run_ids_with_reasoning(["run_1"])) == {"run_1"}

    # RunInputRequestRepository
    inp_repo = RunInputRequestRepository(factory)
    asyncio.run(inp_repo.insert(MagicMock()))
    assert asyncio.run(inp_repo.select_by_id("i1")) is run
    assert asyncio.run(inp_repo.list_by_run("run_1")) == ["run_1"]
    asyncio.run(inp_repo.update_entity(MagicMock()))

    # RunRequestRepository
    rr_repo = RunRequestRepository(factory)
    assert asyncio.run(rr_repo.select_by_key("s1", "u1", "k1")) is None
    asyncio.run(rr_repo.insert(MagicMock()))

    # SessionContextSummaryRepository
    sum_repo = SessionContextSummaryRepository(factory)
    asyncio.run(sum_repo.insert(MagicMock()))
    assert asyncio.run(sum_repo.select_latest("s1")) is None
