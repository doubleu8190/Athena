"""Athena_v2 与 Athena_Java 功能对齐回归测试（覆盖 P0 Schema、P1 运行时/SSE/工具、P2 文件幂等与 CLI）。"""

from __future__ import annotations

import ast
import json
import os
import re
from datetime import UTC, datetime
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from cli.ops_cli_runner import OpsCliRunner, build_parser
from config.athena_properties import AthenaProperties
from file.model.file_models import (
    SessionFileContentResponse,
    SessionFileListResponse,
    SessionFileResponse,
)
from file.service.session_file_service import SessionFileService
from run.entity.run_entity import RunEntity
from run.service.run_stream_service import RunStreamService
from run.worker.subagent_run_coordinator import SubagentRunCoordinator
from tool.runtime.builtin_tool_executor import BuiltinToolExecutor
from web.domain_exception import DomainException


def test_p0_all_40_orm_entities_match_alembic_migrations() -> None:
    """验证全部 40 张 SQLAlchemy ORM 实体列与 Alembic 迁移脚本 100% 对齐，无幻影列或漏列。"""
    repo_root = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
    mig_dir = os.path.join(repo_root, "migrations", "versions")
    src_dir = os.path.join(repo_root, "src")

    mig_tables: dict[str, set[str]] = {}
    for fn in sorted(os.listdir(mig_dir)):
        if not fn.endswith(".py"):
            continue
        tree = ast.parse(open(os.path.join(mig_dir, fn), encoding="utf-8").read())
        for node in ast.walk(tree):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute):
                if node.func.attr == "create_table" and node.args and isinstance(node.args[0], ast.Constant):
                    cols = mig_tables.setdefault(str(node.args[0].value), set())
                    for arg in node.args[1:]:
                        if (
                            isinstance(arg, ast.Call)
                            and isinstance(arg.func, ast.Attribute)
                            and arg.func.attr == "Column"
                            and arg.args
                            and isinstance(arg.args[0], ast.Constant)
                        ):
                            cols.add(str(arg.args[0].value))
                elif (
                    node.func.attr == "add_column"
                    and len(node.args) >= 2
                    and isinstance(node.args[0], ast.Constant)
                    and isinstance(node.args[1], ast.Call)
                    and node.args[1].args
                    and isinstance(node.args[1].args[0], ast.Constant)
                ):
                    mig_tables.setdefault(str(node.args[0].value), set()).add(
                        str(node.args[1].args[0].value)
                    )

    ent_tables: dict[str, set[str]] = {}
    for r, _, fs in os.walk(src_dir):
        if "__pycache__" in r:
            continue
        for f in fs:
            if not f.endswith("_entity.py"):
                continue
            txt = open(os.path.join(r, f), encoding="utf-8").read()
            for cls_block in re.split(r"\nclass\s+", txt)[1:]:
                tm = re.search(r'__tablename__\s*=\s*["\']([^"\']+)["\']', cls_block)
                if not tm:
                    continue
                tname = tm.group(1)
                cols: set[str] = set()
                for line in cls_block.splitlines():
                    m = re.match(r"\s+([a-zA-Z0-9_]+)\s*:\s*Mapped\[", line)
                    if m:
                        col_name = m.group(1)
                        em = re.search(r'mapped_column\(\s*["\']([^"\']+)["\']', line)
                        if em:
                            col_name = em.group(1)
                        cols.add(col_name)
                ent_tables[tname] = cols

    assert len(ent_tables) == 40
    assert set(ent_tables) == set(mig_tables)
    for tname in sorted(ent_tables):
        assert ent_tables[tname] == mig_tables[tname], f"Table {tname} mismatch"


@pytest.mark.anyio
async def test_p1_builtin_tool_executor_list_and_read_session_file() -> None:
    now = datetime.now(UTC)
    sample_file = SessionFileResponse(
        id="file_1",
        session_id="sess_1",
        filename="report.txt",
        label=None,
        mime_type="text/plain",
        size_bytes=11,
        source="upload",
        extraction_status="none",
        extracted_text_bytes=None,
        extraction_error_code=None,
        created_at=now,
    )
    file_svc = SimpleNamespace(
        list_files=AsyncMock(
            return_value=SessionFileListResponse(items=[sample_file], next_after_file_id=None)
        ),
        read_text=AsyncMock(
            return_value=SessionFileContentResponse(
                file=sample_file,
                content="hello world",
                offset=0,
                next_offset=11,
                eof=True,
                truncated=False,
                source_kind="raw_text",
            )
        ),
    )
    executor = BuiltinToolExecutor(session_file_service=file_svc)  # type: ignore[arg-type]

    listed = await executor.execute(
        tool_name="list_session_files",
        arguments={"limit": 20, "after_file_id": "file_0"},
        run_id="run_1",
        session_id="sess_1",
        owner_id="u1",
        tool_call_id="tc_1",
    )
    assert listed["status"] == "ok"
    assert listed["code"] == "session_files_listed"
    assert len(listed["data"]["items"]) == 1

    read_res = await executor.execute(
        tool_name="read_session_file",
        arguments={"file_id": "file_1", "offset": 0, "limit_bytes": 1024},
        run_id="run_1",
        session_id="sess_1",
        owner_id="u1",
        tool_call_id="tc_2",
    )
    assert read_res["status"] == "ok"
    assert read_res["code"] == "session_file_read"
    assert read_res["data"]["content"] == "hello world"
    assert read_res["data"]["eof"] is True


@pytest.mark.anyio
async def test_p1_run_stream_service_authoritative_snapshot_and_envelope() -> None:
    now = datetime.now(UTC)
    run = RunEntity(
        id="run_1",
        session_id="sess_1",
        owner_id="u1",
        status="completed",
        execution_epoch=2,
        event_sequence=3,
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    run_repository = SimpleNamespace(select_by_id_session_owner=AsyncMock(return_value=run))
    event_repository = SimpleNamespace(list_after_sequence=AsyncMock(return_value=[]))
    conv_repository = SimpleNamespace(list_by_session=AsyncMock(return_value=[]))
    proj_svc = SimpleNamespace(list_projections_for_parent=AsyncMock(return_value=[]))

    svc = RunStreamService(
        run_repository,  # type: ignore[arg-type]
        None,
        run_event_repository=event_repository,  # type: ignore[arg-type]
        conversation_message_repository=conv_repository,  # type: ignore[arg-type]
        subagent_projection_service=proj_svc,  # type: ignore[arg-type]
    )
    chunks = [chunk.decode("utf-8") async for chunk in svc.stream_events("sess_1", "u1", "run_1")]
    assert len(chunks) == 1
    assert "event: snapshot\n" in chunks[0]
    data_line = [ln for ln in chunks[0].splitlines() if ln.startswith("data: ")][0]
    frame = json.loads(data_line[6:])
    assert frame["run_id"] == "run_1"
    assert frame["execution_epoch"] == 2
    assert frame["stream_sequence"] == 0
    payload = frame["payload"]
    for key in (
        "status",
        "event_sequence",
        "assistant_message_id",
        "messages",
        "events",
        "messages_complete",
        "events_complete",
        "subagent_tasks",
        "pending_subagent_inputs",
        "pending_subagent_approvals",
    ):
        assert key in payload


@pytest.mark.anyio
async def test_p1_subagent_async_suspend_reconcile_and_cascade_cancel() -> None:
    now = datetime.now(UTC)
    parent = RunEntity(
        id="run_parent",
        session_id="sess_1",
        owner_id="u1",
        status="running",
        depth=0,
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    child = RunEntity(
        id="run_child",
        session_id="sess_1",
        owner_id="u1",
        status="running",
        depth=1,
        parent_run_id="run_parent",
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    store = {parent.id: parent, child.id: child}
    run_repository = SimpleNamespace(
        select_by_id=AsyncMock(side_effect=lambda rid: store.get(rid)),
        update_entity=AsyncMock(side_effect=lambda r: store.__setitem__(r.id, r)),
        list_by_parent_run_id=AsyncMock(
            side_effect=lambda pid: [r for r in store.values() if r.parent_run_id == pid]
        ),
    )
    coord = SubagentRunCoordinator(run_repository, SimpleNamespace())  # type: ignore[arg-type]

    # 1. 挂起父 Run -> waiting_for_subagents
    await coord.suspend_parent_for_subagents(parent)
    assert parent.status == "waiting_for_subagents"

    # 子 Run 未结束时不唤醒
    assert await coord.reconcile_waiting_parent(parent.id) is False
    assert parent.status == "waiting_for_subagents"

    # 子 Run 完成后自动唤醒父 Run -> queued
    child.status = "completed"
    await coord.notify_parent_subagent_status_changed(child)
    assert parent.status == "queued"

    # 2. 级联取消未终态子 Run
    child.status = "running"
    cancelled = await coord.cascade_cancel_children(parent.id)
    assert cancelled == 1
    assert child.status == "cancelled"


@pytest.mark.anyio
async def test_p2_session_file_idempotency_and_ops_cli_guardrails() -> None:
    # 1. SessionFileService Idempotency-Key 去重与冲突检测
    stored_files: dict[str, Any] = {}
    file_repository = SimpleNamespace(
        select_by_idempotency_key=AsyncMock(
            side_effect=lambda sid, oid, key: stored_files.get(key)
        ),
        insert=AsyncMock(
            side_effect=lambda entity: stored_files.__setitem__(entity.idempotency_key, entity)
        ),
    )
    sess_repository = SimpleNamespace(select_visible=AsyncMock(return_value=SimpleNamespace(id="sess_1")))
    storage = SimpleNamespace(put_bytes=AsyncMock())
    svc = SessionFileService(file_repository, sess_repository, storage)  # type: ignore[arg-type]

    first = await svc.upload_file(
        "sess_1", "u1", "a.txt", b"hello", mime_type="text/plain", idempotency_key="idem-1"
    )
    second = await svc.upload_file(
        "sess_1", "u1", "a.txt", b"hello", mime_type="text/plain", idempotency_key="idem-1"
    )
    assert first.id == second.id
    assert first.extraction_status == "ready"
    assert first.extracted_text_bytes == 5
    # 幂等重放不会再次写入对象存储（首次上传写入原件 + 提取文本共 2 次）
    assert storage.put_bytes.await_count == 2

    with pytest.raises(DomainException) as conflict:
        await svc.upload_file(
            "sess_1", "u1", "a.txt", b"different", mime_type="text/plain", idempotency_key="idem-1"
        )
    assert conflict.value.status_code == 409
    assert conflict.value.code == "session_file_idempotency_conflict"

    # 2. OpsCliRunner 新子命令与安全护栏
    parser = build_parser()
    assert parser.parse_args(["sync-feishu-org"]).cmd == "sync-feishu-org"
    runner = OpsCliRunner(AthenaProperties())
    # --execute 缺少 --confirm-all-writers-stopped 返回退出码 2
    assert await runner.file_maintenance(execute=True, confirm_all_writers_stopped=False) == 2
    # 保留期小于 86400 返回退出码 2
    assert await runner.file_maintenance(retention_seconds=60) == 2


def test_p0_zero_non_mapped_property_sql_refs_in_repositorys() -> None:
    """验证全部 *_repository.py 中不存在对非持久化 @property 属性的 SQLAlchemy 列引用。"""
    src_dir = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "src"))
    entity_props: dict[str, set[str]] = {}
    for r, _, fs in os.walk(src_dir):
        if "__pycache__" in r:
            continue
        for f in fs:
            if not f.endswith("_entity.py"):
                continue
            txt = open(os.path.join(r, f), encoding="utf-8").read()
            for cls_block in re.split(r"\nclass\s+", txt)[1:]:
                cname = cls_block.split("(")[0].strip()
                props = set(re.findall(r"@property\s+def\s+([a-zA-Z0-9_]+)\(", cls_block))
                if props:
                    entity_props[cname] = props

    broken: list[str] = []
    for r, _, fs in os.walk(src_dir):
        if "__pycache__" in r:
            continue
        for f in fs:
            if not f.endswith("_repository.py"):
                continue
            p = os.path.join(r, f)
            txt = open(p, encoding="utf-8").read()
            for cname, props in entity_props.items():
                if cname not in txt:
                    continue
                for prop in props:
                    if re.search(rf"\b{cname}\.{prop}\b", txt):
                        broken.append(f"{os.path.relpath(p, src_dir)}:{cname}.{prop}")
    assert broken == []


@pytest.mark.anyio
async def test_p1_subagent_projection_bundle_populates_sse_snapshot() -> None:
    from run.service.subagent_projection_service import SubagentProjectionService

    now = datetime.now(UTC)
    parent = RunEntity(
        id="run_p",
        session_id="sess_1",
        owner_id="u1",
        status="waiting_for_subagents",
        execution_epoch=1,
        event_sequence=1,
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    child_wait_approval = RunEntity(
        id="run_c1",
        session_id="sess_1",
        owner_id="u1",
        status="waiting_for_approval",
        depth=1,
        parent_run_id="run_p",
        subagent_slug="analyst",
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    child_wait_input = RunEntity(
        id="run_c2",
        session_id="sess_1",
        owner_id="u1",
        status="waiting_for_input",
        depth=1,
        parent_run_id="run_p",
        subagent_slug="researcher",
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    run_repository = SimpleNamespace(
        list_by_parent_run_id=AsyncMock(return_value=[child_wait_approval, child_wait_input])
    )
    input_repository = SimpleNamespace(
        list_by_run=AsyncMock(
            return_value=[
                SimpleNamespace(
                    id="inp_1",
                    status="pending",
                    question_message_id="cmsg_q1",
                    created_at=now,
                )
            ]
        )
    )
    tc_repository = SimpleNamespace(
        list_by_run=AsyncMock(
            return_value=[
                SimpleNamespace(
                    id="tc_1",
                    tool_call_id="call_1",
                    tool_id="builtin_sandbox_execute",
                    tool_kind="builtin",
                    model_name="sandbox_execute",
                    status="waiting_approval",
                    approved_payload_sha256="abc123",
                )
            ]
        )
    )
    proj = SubagentProjectionService(
        run_repository,  # type: ignore[arg-type]
        input_request_repository=input_repository,  # type: ignore[arg-type]
        tool_call_repository=tc_repository,  # type: ignore[arg-type]
    )
    stream_svc = RunStreamService(
        run_repository,  # type: ignore[arg-type]
        None,
        subagent_projection_service=proj,
    )
    snap = await stream_svc.build_snapshot_payload(parent, "sess_1")
    assert len(snap["subagent_tasks"]) == 2
    assert len(snap["pending_subagent_inputs"]) == 1
    assert snap["pending_subagent_inputs"][0]["id"] == "inp_1"
    assert len(snap["pending_subagent_approvals"]) == 1
    assert snap["pending_subagent_approvals"][0]["id"] == "tc_1"
