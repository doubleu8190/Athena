"""Phase 3 Run 状态机、Subagent 协同、上下文压缩、自动标题与工具安全综合单元测试。"""

from __future__ import annotations

import asyncio
import io
import zipfile
from dataclasses import dataclass, field
from typing import Any

import pytest
from config.athena_properties import AthenaProperties, SandboxProperties
from config.time_config import TimeConfig
from llm.client.open_ai_streaming_client import (
    ChatCompletionRequest,
    RunCancelledError,
    StreamResult,
    ToolCallChunkResult,
)
from message.entity.conversation_message_entity import ConversationMessageEntity
from run.entity.run_entity import RunEntity
from run.entity.run_reasoning_round_entity import (
    RunInputRequestEntity,
    SessionContextSummaryEntity,
)
from run.entity.run_tool_call_entity import RunToolCallEntity
from run.service.auto_title_service import AutoTitleService
from run.service.tool_call_projection_helper import ToolCallProjectionHelper
from run.worker.run_context_assembler import RunContextAssembler
from run.worker.run_executor import RunExecutor
from run.worker.subagent_run_coordinator import SubagentRunCoordinator
from sandbox.local_process_sandbox_client import LocalProcessSandboxClient
from sandbox.sandbox_models import SandboxExecutionRequest
from session.entity.session_entity import SessionEntity
from tool.runtime.athena_tool_execution_bridge import (
    ResolvedRunTool,
    ResolvedRunTools,
)
from tool.runtime.tool_arguments_validator import ToolArgumentsValidator
from web.domain_exception import DomainException

# ---------------------------------------------------------------------------
# 内存 Mock / Fake 基础设施（纯离线测试）
# ---------------------------------------------------------------------------


@dataclass
class _FakeProfile:
    id: str = "prof_v1"
    base_url: str = "https://llm.local/v1"
    model: str = "gpt-test"
    max_output_tokens: int = 1024
    temperature: float | None = 0.2
    request_timeout_seconds: float = 30.0
    context_window: int = 1000


class _FakeModelProfileService:
    async def resolve_runtime_api_key(self, profile: Any) -> str:
        return "sk-fake"


class _FakeProfileRepository:
    def __init__(self, profile: _FakeProfile | None = None) -> None:
        self._profile = profile or _FakeProfile()

    async def select_by_id(self, profile_id: str) -> _FakeProfile | None:
        return self._profile

    async def select_latest_by_profile_id(self, profile_id: str) -> _FakeProfile | None:
        return self._profile


class _FakeDefaultProfileRepository:
    async def get_default(self) -> Any:
        @dataclass
        class _Def:
            profile_id: str = "prof_1"

        return _Def()


class _FakeRunRepository:
    def __init__(self, runs: list[RunEntity] | None = None) -> None:
        self.runs: dict[str, RunEntity] = {r.id: r for r in (runs or [])}

    async def insert(self, entity: RunEntity) -> None:
        self.runs[entity.id] = entity

    async def select_by_id(self, run_id: str) -> RunEntity | None:
        return self.runs.get(run_id)

    async def update_entity(self, entity: RunEntity) -> None:
        self.runs[entity.id] = entity

    async def list_by_parent_run_id(self, parent_run_id: str) -> list[RunEntity]:
        return [r for r in self.runs.values() if r.parent_run_id == parent_run_id]

    async def claim_next_queued(self, worker_id: str, lease_seconds: int) -> RunEntity | None:
        queued = sorted(
            (r for r in self.runs.values() if r.status == "queued"),
            key=lambda r: r.queued_at,
        )
        if not queued:
            return None
        row = queued[0]
        row.status = "running"
        row.worker_id = worker_id
        row.execution_epoch = (row.execution_epoch or 1) + 1
        return row


class _FakeSessionRepository:
    def __init__(self, session: SessionEntity) -> None:
        self.sessions: dict[str, SessionEntity] = {session.id: session}

    async def select_by_id(self, session_id: str) -> SessionEntity | None:
        return self.sessions.get(session_id)

    async def update_entity(self, entity: SessionEntity) -> None:
        self.sessions[entity.id] = entity


class _FakeConvMsgRepository:
    def __init__(self, initial: list[ConversationMessageEntity] | None = None) -> None:
        self.messages: list[ConversationMessageEntity] = list(initial or [])

    async def insert(self, entity: ConversationMessageEntity) -> None:
        self.messages.append(entity)

    async def select_by_id(self, msg_id: str) -> ConversationMessageEntity | None:
        for m in self.messages:
            if m.id == msg_id:
                return m
        return None

    async def list_by_session(
        self, session_id: str, *, after_sequence: int = 0, limit: int = 100
    ) -> list[ConversationMessageEntity]:
        return [
            m
            for m in self.messages
            if m.session_id == session_id and m.sequence > after_sequence
        ][:limit]


class _FakeToolCallRepository:
    def __init__(self) -> None:
        self.calls: dict[str, RunToolCallEntity] = {}

    async def insert(self, entity: RunToolCallEntity) -> None:
        self.calls[entity.id] = entity

    async def select_by_id(self, call_id: str) -> RunToolCallEntity | None:
        return self.calls.get(call_id)

    async def list_by_run(self, run_id: str) -> list[RunToolCallEntity]:
        return sorted(
            (c for c in self.calls.values() if c.run_id == run_id),
            key=lambda c: c.ordinal,
        )

    async def update_entity(self, entity: RunToolCallEntity) -> None:
        self.calls[entity.id] = entity


class _FakeInputRequestRepository:
    def __init__(self) -> None:
        self.requests: dict[str, RunInputRequestEntity] = {}

    async def insert(self, entity: RunInputRequestEntity) -> None:
        self.requests[entity.id] = entity

    async def select_by_id(self, req_id: str) -> RunInputRequestEntity | None:
        return self.requests.get(req_id)

    async def list_by_run(self, run_id: str) -> list[RunInputRequestEntity]:
        return [r for r in self.requests.values() if r.run_id == run_id]

    async def update_entity(self, entity: RunInputRequestEntity) -> None:
        self.requests[entity.id] = entity


class _FakeSummaryRepository:
    def __init__(self) -> None:
        self.summaries: list[SessionContextSummaryEntity] = []

    async def insert(self, entity: SessionContextSummaryEntity) -> None:
        self.summaries.append(entity)

    async def select_latest(self, session_id: str) -> SessionContextSummaryEntity | None:
        matches = [s for s in self.summaries if s.session_id == session_id]
        if not matches:
            return None
        return max(matches, key=lambda s: s.covered_through_sequence)


class _FakeEventPublisher:
    def __init__(self) -> None:
        self.persisted: list[tuple[str, dict[str, Any]]] = []
        self.ephemeral: list[dict[str, Any]] = []

    async def publish_ephemeral(self, run_id: str, payload: dict[str, Any]) -> None:
        self.ephemeral.append(payload)

    async def publish_persisted(
        self, run_id: str, session_id: str, event_type: str, payload: dict[str, Any]
    ) -> int:
        self.persisted.append((event_type, payload))
        return len(self.persisted)


class _FakeReasoningService:
    def __init__(self) -> None:
        self.rounds: list[tuple[int, str]] = []

    async def save_round(
        self, *, run_id: str, session_id: str, round_no: int, text: str
    ) -> None:
        self.rounds.append((round_no, text))


class _FakeSystemPromptService:
    async def resolve_active_content(self, kind: str) -> str:
        return "你是企业助手。"


class _FakeProjectRepository:
    async def select_visible(self, owner_id: str, project_id: str) -> Any:
        return None


class _FakeUserRepository:
    async def select_by_id(self, user_id: str) -> Any:
        return None


class _FakePreferenceService:
    async def build_preference_prompt_context(self, owner_id: str) -> str | None:
        return None


class _FakeLlmClient:
    def __init__(
        self,
        stream_responses: list[StreamResult | Exception],
        complete_response: StreamResult | None = None,
    ) -> None:
        self._stream_responses = list(stream_responses)
        self._complete_response = complete_response or StreamResult(
            content="报销流程咨询", reasoning_content=""
        )
        self.stream_requests: list[ChatCompletionRequest] = []
        self.complete_requests: list[ChatCompletionRequest] = []

    async def stream_chat(
        self,
        request: ChatCompletionRequest,
        *,
        on_text_delta: Any = None,
        on_reasoning_delta: Any = None,
        should_cancel: Any = None,
    ) -> StreamResult:
        self.stream_requests.append(request)
        if should_cancel is not None and await should_cancel():
            raise RunCancelledError("cancelled")
        nxt = self._stream_responses.pop(0)
        if isinstance(nxt, Exception):
            raise nxt
        if nxt.reasoning_content and on_reasoning_delta is not None:
            await on_reasoning_delta(nxt.reasoning_content)
        if nxt.content and on_text_delta is not None:
            await on_text_delta(nxt.content)
        return nxt

    async def complete_chat(self, request: ChatCompletionRequest) -> StreamResult:
        self.complete_requests.append(request)
        return self._complete_response


class _FakeToolBridge:
    def __init__(self, *, sandbox_requires_approval: bool = True) -> None:
        self._sandbox_requires_approval = sandbox_requires_approval
        self.executed: list[tuple[str, dict[str, Any]]] = []

    async def resolve_run_tools(self, **kwargs: Any) -> ResolvedRunTools:
        items = [
            ResolvedRunTool(
                tool_id="builtin_knowledge_search",
                model_name="knowledge_search",
                tool_kind="builtin",
                requires_approval=False,
                input_schema={"type": "object", "properties": {"query": {"type": "string"}}},
                openai_tool={"type": "function", "function": {"name": "knowledge_search"}},
            ),
            ResolvedRunTool(
                tool_id="builtin_sandbox_execute",
                model_name="sandbox_execute",
                tool_kind="builtin",
                requires_approval=self._sandbox_requires_approval,
                input_schema={"type": "object"},
                openai_tool={"type": "function", "function": {"name": "sandbox_execute"}},
            ),
            ResolvedRunTool(
                tool_id="builtin_request_user_input",
                model_name="request_user_input",
                tool_kind="builtin",
                requires_approval=False,
                input_schema={"type": "object"},
                openai_tool={"type": "function", "function": {"name": "request_user_input"}},
            ),
        ]
        return ResolvedRunTools(
            tools=[i.openai_tool for i in items],
            by_name={i.model_name: i for i in items},
            metadata=items,
        )

    async def execute_tool(
        self, *, tool_name: str, arguments: Any, **kwargs: Any
    ) -> dict[str, Any]:
        self.executed.append((tool_name, dict(arguments)))
        return {
            "status": "ok",
            "code": "ok",
            "text": f"{tool_name}_result",
            "duration_ms": 5,
            "artifacts": [],
            "safe_error_code": None,
        }


def _make_run_and_session() -> tuple[RunEntity, SessionEntity, ConversationMessageEntity]:
    now = TimeConfig.utc_now()
    sess = SessionEntity(
        id="sess_1",
        owner_id="u1",
        title="新对话",
        title_source="default",
        next_message_sequence=2,
        created_at=now,
        updated_at=now,
    )
    msg = ConversationMessageEntity(
        id="cmsg_1",
        session_id="sess_1",
        sequence=1,
        role="user",
        parts=[{"type": "text", "text": "帮我查一下差旅报销标准"}],
        created_at=now,
    )
    run = RunEntity(
        id="run_1",
        session_id="sess_1",
        owner_id="u1",
        status="running",
        trigger_message_id="cmsg_1",
        queued_at=now,
        created_at=now,
        updated_at=now,
    )
    return run, sess, msg


def _build_executor(
    *,
    run: RunEntity,
    sess: SessionEntity,
    msg: ConversationMessageEntity,
    llm_client: _FakeLlmClient,
    tool_bridge: _FakeToolBridge | None = None,
    auto_title: bool = False,
) -> tuple[
    RunExecutor,
    _FakeRunRepository,
    _FakeSessionRepository,
    _FakeToolCallRepository,
    _FakeInputRequestRepository,
    _FakeEventPublisher,
]:
    run_repository = _FakeRunRepository([run])
    sess_repository = _FakeSessionRepository(sess)
    conv_repository = _FakeConvMsgRepository([msg])
    tc_repository = _FakeToolCallRepository()
    inp_repository = _FakeInputRequestRepository()
    summary_repository = _FakeSummaryRepository()
    pub = _FakeEventPublisher()
    reasoning = _FakeReasoningService()
    profile_service = _FakeModelProfileService()
    profile_repository = _FakeProfileRepository()
    default_repository = _FakeDefaultProfileRepository()

    assembler = RunContextAssembler(
        _FakeSystemPromptService(),  # type: ignore[arg-type]
        _FakeProjectRepository(),  # type: ignore[arg-type]
        _FakeUserRepository(),  # type: ignore[arg-type]
        _FakePreferenceService(),  # type: ignore[arg-type]
        conv_repository,  # type: ignore[arg-type]
        summary_repository,  # type: ignore[arg-type]
        tool_call_repository=tc_repository,  # type: ignore[arg-type]
        input_request_repository=inp_repository,  # type: ignore[arg-type]
    )
    auto_title_svc = (
        AutoTitleService(
            sess_repository,  # type: ignore[arg-type]
            profile_service,  # type: ignore[arg-type]
            profile_repository,  # type: ignore[arg-type]
            default_repository,  # type: ignore[arg-type]
            llm_client,  # type: ignore[arg-type]
            event_publisher=pub,  # type: ignore[arg-type]
        )
        if auto_title
        else None
    )
    executor = RunExecutor(
        run_repository,  # type: ignore[arg-type]
        sess_repository,  # type: ignore[arg-type]
        conv_repository,  # type: ignore[arg-type]
        assembler,
        llm_client,  # type: ignore[arg-type]
        profile_service,  # type: ignore[arg-type]
        profile_repository,  # type: ignore[arg-type]
        default_repository,  # type: ignore[arg-type]
        pub,  # type: ignore[arg-type]
        reasoning,  # type: ignore[arg-type]
        tool_bridge=tool_bridge,  # type: ignore[arg-type]
        tool_call_repository=tc_repository,  # type: ignore[arg-type]
        input_request_repository=inp_repository,  # type: ignore[arg-type]
        auto_title_service=auto_title_svc,
        projection_helper=ToolCallProjectionHelper(),
    )
    return executor, run_repository, sess_repository, tc_repository, inp_repository, pub


# ---------------------------------------------------------------------------
# 测试用例
# ---------------------------------------------------------------------------


def test_1_multi_round_tool_calling_and_auto_title() -> None:
    async def _run() -> None:
        run, sess, msg = _make_run_and_session()
        llm = _FakeLlmClient(
            [
                StreamResult(
                    content="",
                    reasoning_content="先查知识库",
                    tool_calls=(
                        ToolCallChunkResult(
                            call_id="call_1",
                            name="knowledge_search",
                            arguments_json='{"query": "差旅报销"}',
                        ),
                    ),
                ),
                StreamResult(content="差旅报销标准为每日 500 元。", reasoning_content=""),
            ],
            complete_response=StreamResult(content="差旅报销标准", reasoning_content=""),
        )
        bridge = _FakeToolBridge()
        executor, _, sess_repository, _, _, pub = _build_executor(
            run=run, sess=sess, msg=msg, llm_client=llm, tool_bridge=bridge, auto_title=True
        )
        await executor.execute(run)
        # 等待后台自动标题任务完成
        await asyncio.sleep(0.05)

        assert run.status == "completed"
        assert bridge.executed == [("knowledge_search", {"query": "差旅报销"})]
        event_types = [e[0] for e in pub.persisted]
        assert "tool_call_started" in event_types
        assert "tool_call_completed" in event_types
        assert "run_completed" in event_types
        assert sess_repository.sessions["sess_1"].title == "差旅报销标准"
        assert sess_repository.sessions["sess_1"].title_source == "auto"

    asyncio.run(_run())


def test_2_approval_suspend_sha256_verify_and_tamper_rejection() -> None:
    async def _run() -> None:
        run, sess, msg = _make_run_and_session()
        llm = _FakeLlmClient(
            [
                StreamResult(
                    content="",
                    reasoning_content="",
                    tool_calls=(
                        ToolCallChunkResult(
                            call_id="call_sbx",
                            name="sandbox_execute",
                            arguments_json='{"runtime":"python","script":"print(42)"}',
                        ),
                    ),
                ),
                StreamResult(content="沙盒输出为 42。", reasoning_content=""),
            ]
        )
        bridge = _FakeToolBridge(sandbox_requires_approval=True)
        executor, _, _, tc_repository, _, pub = _build_executor(
            run=run, sess=sess, msg=msg, llm_client=llm, tool_bridge=bridge
        )

        # 第一阶段：触发审批挂起
        await executor.execute(run)
        assert run.status == "waiting_for_approval"
        assert any(e[0] == "approval_required" for e in pub.persisted)
        tc = next(iter(tc_repository.calls.values()))
        assert tc.approved_payload_sha256 is not None and len(tc.approved_payload_sha256) == 64

        # 模拟用户审批通过并恢复排队
        tc.status = "approved"
        tc.approval_decision = "approve"
        run.status = "running"
        await executor.execute(run)
        assert run.status == "completed"
        assert bridge.executed[0][0] == "sandbox_execute"

        # 篡改参数校验：若 approved_payload_sha256 不匹配则拒绝执行
        run2, sess2, msg2 = _make_run_and_session()
        llm2 = _FakeLlmClient(
            [
                StreamResult(
                    content="",
                    reasoning_content="",
                    tool_calls=(
                        ToolCallChunkResult(
                            call_id="call_sbx2",
                            name="sandbox_execute",
                            arguments_json='{"runtime":"python","script":"print(1)"}',
                        ),
                    ),
                ),
                StreamResult(content="已中止篡改脚本。", reasoning_content=""),
            ]
        )
        bridge2 = _FakeToolBridge(sandbox_requires_approval=True)
        executor2, _, _, tc_repository2, _, _ = _build_executor(
            run=run2, sess=sess2, msg=msg2, llm_client=llm2, tool_bridge=bridge2
        )
        await executor2.execute(run2)
        tc2 = next(iter(tc_repository2.calls.values()))
        tc2.status = "approved"
        tc2.approved_payload_sha256 = "0" * 64  # 篡改摘要
        run2.status = "running"
        await executor2.execute(run2)
        assert bridge2.executed == []
        assert tc2.status == "failed"
        assert tc2.outcome is not None and tc2.outcome["code"] == "sandbox_payload_tampered"

    asyncio.run(_run())


def test_3_approval_rejected_model_gives_alternative_answer() -> None:
    async def _run() -> None:
        run, sess, msg = _make_run_and_session()
        llm = _FakeLlmClient(
            [
                StreamResult(
                    content="",
                    reasoning_content="",
                    tool_calls=(
                        ToolCallChunkResult(
                            call_id="call_sbx",
                            name="sandbox_execute",
                            arguments_json='{"runtime":"python","script":"print(1)"}',
                        ),
                    ),
                ),
                StreamResult(
                    content="由于您拒绝执行脚本，我改用文字为您解答。",
                    reasoning_content="",
                ),
            ]
        )
        bridge = _FakeToolBridge(sandbox_requires_approval=True)
        executor, _, _, tc_repository, _, _ = _build_executor(
            run=run, sess=sess, msg=msg, llm_client=llm, tool_bridge=bridge
        )
        await executor.execute(run)
        assert run.status == "waiting_for_approval"

        tc = next(iter(tc_repository.calls.values()))
        tc.status = "cancelled"
        tc.approval_decision = "reject"
        run.status = "running"
        await executor.execute(run)

        assert run.status == "completed"
        assert bridge.executed == []
        assert tc.outcome is not None and tc.outcome["code"] == "tool_approval_rejected"
        # 第二轮请求消息中包含拒绝反馈
        last_msgs = llm.stream_requests[-1].messages
        assert any(
            m["role"] == "tool" and "tool_approval_rejected" in m["content"] for m in last_msgs
        )

    asyncio.run(_run())


def test_4_request_user_input_suspend_and_resume() -> None:
    async def _run() -> None:
        run, sess, msg = _make_run_and_session()
        llm = _FakeLlmClient(
            [
                StreamResult(
                    content="",
                    reasoning_content="",
                    tool_calls=(
                        ToolCallChunkResult(
                            call_id="call_inp",
                            name="request_user_input",
                            arguments_json='{"question":"请问您的出差城市是？"}',
                        ),
                    ),
                ),
                StreamResult(content="上海出差住宿标准为 600 元/晚。", reasoning_content=""),
            ]
        )
        bridge = _FakeToolBridge()
        executor, _, _, _, inp_repository, pub = _build_executor(
            run=run, sess=sess, msg=msg, llm_client=llm, tool_bridge=bridge
        )
        await executor.execute(run)
        assert run.status == "waiting_for_input"
        assert any(e[0] == "input_required" for e in pub.persisted)

        inp = next(iter(inp_repository.requests.values()))
        inp.status = "answered"
        inp.answer_text = "上海"
        run.status = "running"
        await executor.execute(run)

        assert run.status == "completed"
        last_msgs = llm.stream_requests[-1].messages
        assert any(m["role"] == "user" and m["content"] == "上海" for m in last_msgs)

    asyncio.run(_run())


def test_5_run_cancellation_mid_flight() -> None:
    async def _run() -> None:
        run, sess, msg = _make_run_and_session()
        run.cancel_requested_at = TimeConfig.utc_now()
        llm = _FakeLlmClient([StreamResult(content="不应输出", reasoning_content="")])
        executor, _, _, _, _, pub = _build_executor(run=run, sess=sess, msg=msg, llm_client=llm)
        await executor.execute(run)

        assert run.status == "cancelled"
        assert run.safe_error_code == "run_cancelled"
        assert any(e[0] == "run_cancelled" for e in pub.persisted)

    asyncio.run(_run())


def test_6_subagent_coordinator_dispatch_and_no_nested_recursion() -> None:
    @dataclass
    class _Subagent:
        id: str = "sa_1"
        slug: str = "analyst"
        name: str = "数据分析师"
        system_prompt: str = "你是数据分析专家"
        model_profile_id: str | None = None
        allowed_tool_ids: list[str] = field(default_factory=list)
        max_rounds: int = 4
        timeout_seconds: int = 30
        visibility_scope: str = "company"
        owner_id: str = "admin"
        owner_department_id: str | None = None

    class _FakeSubagentRepository:
        async def list_active(self, *, enabled_only: bool = False):
            return [_Subagent()]

    async def _run() -> None:
        run, _, _ = _make_run_and_session()
        run_repository = _FakeRunRepository([run])
        conv_repository = _FakeConvMsgRepository()
        coord = SubagentRunCoordinator(
            run_repository,  # type: ignore[arg-type]
            _FakeSubagentRepository(),  # type: ignore[arg-type]
            conv_repository,  # type: ignore[arg-type]
        )

        # 1. 禁止子 Run 嵌套派发
        nested_run = RunEntity(
            id="run_child",
            session_id="sess_1",
            owner_id="u1",
            status="running",
            depth=1,
            queued_at=TimeConfig.utc_now(),
            created_at=TimeConfig.utc_now(),
            updated_at=TimeConfig.utc_now(),
        )
        err = await coord.dispatch_subagent(
            parent_run=nested_run,
            tool_call_id="tc_nested",
            slug="analyst",
            task="nested",
        )
        assert err["status"] == "error"
        assert err["code"] == "subagent_max_depth_exceeded"

        # 2. 主 Run 正常派发并汇聚完成
        async def _complete_child() -> None:
            await asyncio.sleep(0.05)
            children = await run_repository.list_by_parent_run_id(run.id)
            assert len(children) == 1
            child = children[0]
            assert child.depth == 1
            ans = ConversationMessageEntity(
                id="cmsg_child",
                session_id="sess_1",
                sequence=10,
                role="assistant",
                parts=[{"type": "text", "text": "分析完成：增长 20%"}],
                created_at=TimeConfig.utc_now(),
            )
            await conv_repository.insert(ans)
            child.status = "completed"
            child.assistant_message_id = "cmsg_child"
            await run_repository.update_entity(child)

        t = asyncio.create_task(_complete_child())
        res = await coord.dispatch_subagent(
            parent_run=run,
            tool_call_id="tc_1",
            slug="analyst",
            task="分析Q3营收",
            timeout_seconds=2.0,
        )
        await t
        assert res["status"] == "ok"
        assert res["text"] == "分析完成：增长 20%"
        assert res["projection"]["subagent_slug"] == "analyst"

    asyncio.run(_run())


def test_7_local_sandbox_zip_slip_and_artifacts() -> None:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("../evil.py", b"print(1)")
    client = LocalProcessSandboxClient(AthenaProperties(sandbox=SandboxProperties()))
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            client.execute(
                SandboxExecutionRequest(
                    entrypoint="scripts/run.py",
                    package_zip_bytes=buf.getvalue(),
                )
            )
        )
    assert exc.value.code == "skill_zip_path_invalid"


def test_8_tool_arguments_validator_external_ref_and_context_compression() -> None:
    err = ToolArgumentsValidator.validate(
        {"type": "object", "properties": {"a": {"$ref": "https://evil.test/s.json"}}},
        {"a": "1"},
    )
    assert err == ToolArgumentsValidator.EXTERNAL_REF_ERROR

    # 上下文压缩触发测试
    async def _run() -> None:
        now = TimeConfig.utc_now()
        run, sess, _ = _make_run_and_session()
        msgs = [
            ConversationMessageEntity(
                id=f"m_{i}",
                session_id="sess_1",
                sequence=i,
                role="user" if i % 2 == 1 else "assistant",
                parts=[{"type": "text", "text": "长文本内容" * 30}],
                created_at=now,
            )
            for i in range(1, 11)
        ]
        conv_repository = _FakeConvMsgRepository(msgs)
        summary_repository = _FakeSummaryRepository()
        llm = _FakeLlmClient(
            [], complete_response=StreamResult(content="压缩摘要", reasoning_content="")
        )
        assembler = RunContextAssembler(
            _FakeSystemPromptService(),  # type: ignore[arg-type]
            _FakeProjectRepository(),  # type: ignore[arg-type]
            _FakeUserRepository(),  # type: ignore[arg-type]
            _FakePreferenceService(),  # type: ignore[arg-type]
            conv_repository,  # type: ignore[arg-type]
            summary_repository,  # type: ignore[arg-type]
            streaming_client=llm,  # type: ignore[arg-type]
            model_profile_service=_FakeModelProfileService(),  # type: ignore[arg-type]
            profile_repository=_FakeProfileRepository(),  # type: ignore[arg-type]
            default_profile_repository=_FakeDefaultProfileRepository(),  # type: ignore[arg-type]
        )
        assembled = await assembler.assemble_messages(run, sess, max_context_tokens=100)
        assert len(summary_repository.summaries) == 1
        assert summary_repository.summaries[0].text == "压缩摘要"
        assert any("压缩摘要" in str(m.get("content", "")) for m in assembled)

    asyncio.run(_run())


def test_9_worker_scheduler_concurrent_subagent_and_max_rounds_and_mcp_card() -> None:
    from config.athena_properties import RunWorkerProperties, WorkersProperties
    from run.worker.run_executor import RunWorkerScheduler

    @dataclass
    class _Subagent:
        id: str = "sa_1"
        slug: str = "analyst"
        name: str = "数据分析师"
        system_prompt: str = "你是数据分析专家"
        model_profile_id: str | None = None
        allowed_tool_ids: list[str] = field(default_factory=list)
        max_rounds: int = 2
        visibility_scope: str = "company"
        owner_id: str = "admin"
        owner_department_id: str | None = None

    class _FakeSubagentRepository:
        async def list_active(self, *, enabled_only: bool = False):
            return [_Subagent()]

    class _ConcurrentBridge:
        async def resolve_run_tools(self, **kwargs: Any) -> ResolvedRunTools:
            depth = kwargs.get("depth", 0)
            items = [
                ResolvedRunTool(
                    tool_id="mcp_t1",
                    model_name="erp_query",
                    tool_kind="mcp",
                    requires_approval=True,
                    display_name="ERP 订单查询",
                    approval_summary_template="查询订单 {order_id}",
                    parameter_labels_json={"order_id": "订单号"},
                    input_schema={"type": "object"},
                    openai_tool={"type": "function", "function": {"name": "erp_query"}},
                )
            ]
            if depth == 0:
                items.append(
                    ResolvedRunTool(
                        tool_id="builtin_dispatch_subagent",
                        model_name="dispatch_subagent",
                        tool_kind="builtin",
                        requires_approval=False,
                        input_schema={"type": "object"},
                        openai_tool={
                            "type": "function",
                            "function": {"name": "dispatch_subagent"},
                        },
                    )
                )
            return ResolvedRunTools(
                tools=[i.openai_tool for i in items],
                by_name={i.model_name: i for i in items},
                metadata=items,
            )

        async def execute_tool(self, **kwargs: Any) -> dict[str, Any]:
            return {"status": "ok", "code": "ok", "text": "ok", "duration_ms": 1, "artifacts": []}

    async def _run() -> None:
        # 1. RunWorkerScheduler 并发调度主 Run + dispatch_subagent 子 Run 无死锁
        run, sess, msg = _make_run_and_session()
        run.status = "queued"
        llm = _FakeLlmClient(
            [
                # 主 Run 第 1 轮派发子 Run
                StreamResult(
                    content="",
                    reasoning_content="",
                    tool_calls=(
                        ToolCallChunkResult(
                            call_id="call_sub",
                            name="dispatch_subagent",
                            arguments_json='{"slug":"analyst","task":"统计营收"}',
                        ),
                    ),
                ),
                # 子 Run 第 1 轮直接给出结果
                StreamResult(content="营收同比增长 15%", reasoning_content=""),
                # 主 Run 第 2 轮汇总最终答案
                StreamResult(content="最终结论：营收同比增长 15%", reasoning_content=""),
            ]
        )
        run_repository = _FakeRunRepository([run])
        sess_repository = _FakeSessionRepository(sess)
        conv_repository = _FakeConvMsgRepository([msg])
        tc_repository = _FakeToolCallRepository()
        inp_repository = _FakeInputRequestRepository()
        pub = _FakeEventPublisher()
        coord = SubagentRunCoordinator(
            run_repository,  # type: ignore[arg-type]
            _FakeSubagentRepository(),  # type: ignore[arg-type]
            conv_repository,  # type: ignore[arg-type]
        )
        executor = RunExecutor(
            run_repository,  # type: ignore[arg-type]
            sess_repository,  # type: ignore[arg-type]
            conv_repository,  # type: ignore[arg-type]
            RunContextAssembler(
                _FakeSystemPromptService(),  # type: ignore[arg-type]
                _FakeProjectRepository(),  # type: ignore[arg-type]
                _FakeUserRepository(),  # type: ignore[arg-type]
                _FakePreferenceService(),  # type: ignore[arg-type]
                conv_repository,  # type: ignore[arg-type]
                _FakeSummaryRepository(),  # type: ignore[arg-type]
            ),
            llm,  # type: ignore[arg-type]
            _FakeModelProfileService(),  # type: ignore[arg-type]
            _FakeProfileRepository(),  # type: ignore[arg-type]
            _FakeDefaultProfileRepository(),  # type: ignore[arg-type]
            pub,  # type: ignore[arg-type]
            _FakeReasoningService(),  # type: ignore[arg-type]
            tool_bridge=_ConcurrentBridge(),  # type: ignore[arg-type]
            tool_call_repository=tc_repository,  # type: ignore[arg-type]
            input_request_repository=inp_repository,  # type: ignore[arg-type]
            subagent_coordinator=coord,
        )
        props = AthenaProperties(
            workers=WorkersProperties(
                run=RunWorkerProperties(enabled=True, concurrency=2, queue_poll_seconds=1)
            )
        )
        scheduler = RunWorkerScheduler(props, run_repository, executor)  # type: ignore[arg-type]
        scheduler.start()
        try:
            for _ in range(60):
                if run.status in {"completed", "failed", "cancelled"}:
                    break
                await asyncio.sleep(0.05)
        finally:
            await scheduler.stop()

        assert run.status == "completed"
        children = await run_repository.list_by_parent_run_id(run.id)
        assert len(children) == 1
        assert children[0].status == "completed"

        # 2. 达到 max_rounds 上限未产出最终回答 -> failed (max_llm_requests_exceeded)
        run_limit, sess_limit, msg_limit = _make_run_and_session()
        run_limit.id = "run_limit"
        run_limit.skill_snapshot = {"max_rounds": 1}
        llm_limit = _FakeLlmClient(
            [
                StreamResult(
                    content="",
                    reasoning_content="",
                    tool_calls=(
                        ToolCallChunkResult(
                            call_id="c1",
                            name="knowledge_search",
                            arguments_json='{"query":"x"}',
                        ),
                    ),
                )
            ]
        )
        exec_limit, _, _, _, _, pub_limit = _build_executor(
            run=run_limit,
            sess=sess_limit,
            msg=msg_limit,
            llm_client=llm_limit,
            tool_bridge=_FakeToolBridge(),
        )
        await exec_limit.execute(run_limit)
        assert run_limit.status == "failed"
        assert run_limit.safe_error_code == "max_llm_requests_exceeded"
        assert any(e[0] == "run_failed" for e in pub_limit.persisted)

        # 3. MCP 工具审批卡片渲染完整中文 display_name / business_summary / parameter_labels
        run_mcp, sess_mcp, msg_mcp = _make_run_and_session()
        run_mcp.id = "run_mcp"
        llm_mcp = _FakeLlmClient(
            [
                StreamResult(
                    content="",
                    reasoning_content="",
                    tool_calls=(
                        ToolCallChunkResult(
                            call_id="c_mcp",
                            name="erp_query",
                            arguments_json='{"order_id":"ORD-99","secret":"hide"}',
                        ),
                    ),
                )
            ]
        )
        exec_mcp, _, _, _, _, pub_mcp = _build_executor(
            run=run_mcp,
            sess=sess_mcp,
            msg=msg_mcp,
            llm_client=llm_mcp,
            tool_bridge=_ConcurrentBridge(),  # type: ignore[arg-type]
        )
        await exec_mcp.execute(run_mcp)
        assert run_mcp.status == "waiting_for_approval"
        approval_ev = next(p for t, p in pub_mcp.persisted if t == "approval_required")
        assert approval_ev["display_name"] == "ERP 订单查询"
        assert approval_ev["business_summary"] == "查询订单 ORD-99"
        assert approval_ev["formatted_arguments"] == [
            {"key": "order_id", "label": "订单号", "value": "ORD-99"}
        ]
        assert approval_ev["hidden_argument_count"] == 1

    asyncio.run(_run())
