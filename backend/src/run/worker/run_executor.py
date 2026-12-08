"""Run 核心异步执行器与 Worker 调度器（对应 RunExecutor.java 与 RunWorkerScheduler.java）。"""

from __future__ import annotations

import asyncio
import json
import logging
from collections.abc import Mapping
from typing import TYPE_CHECKING, Any

from config.athena_properties import AthenaProperties
from config.time_config import TimeConfig
from llm.client.open_ai_streaming_client import (
    ChatCompletionRequest,
    OpenAiStreamingClient,
    RunCancelledError,
)
from llm.entity.llm_model_profile_version_entity import LlmModelProfileVersionEntity
from llm.repository.llm_default_model_profile_repository import LlmDefaultModelProfileRepository
from llm.repository.llm_model_profile_version_repository import LlmModelProfileVersionRepository
from llm.service.model_profile_service import ModelProfileService
from message.entity.conversation_message_entity import ConversationMessageEntity
from message.repository.conversation_message_repository import ConversationMessageRepository
from sandbox.sandbox_models import SandboxModels
from session.repository.session_repository import SessionRepository
from tool.runtime.athena_tool_execution_bridge import (
    AthenaToolExecutionBridge,
    ResolvedRunTool,
    ResolvedRunTools,
)
from web.domain_exception import DomainException

from common.ids import Ids
from run.entity.run_entity import RunEntity
from run.entity.run_reasoning_round_entity import RunInputRequestEntity
from run.entity.run_tool_call_entity import RunToolCallEntity
from run.repository.run_repository import (
    RunInputRequestRepository,
    RunRepository,
    RunToolCallRepository,
)
from run.service.run_event_publisher import RunEventPublisher
from run.service.run_reasoning_service import RunReasoningService
from run.service.tool_call_projection_helper import ToolCallProjectionHelper
from run.worker.run_context_assembler import RunContextAssembler

if TYPE_CHECKING:
    from message.service.execution_message_writer import ExecutionMessageWriter

    from run.service.auto_title_service import AutoTitleService
    from run.worker.subagent_run_coordinator import SubagentRunCoordinator

logger = logging.getLogger(__name__)


class RunExecutor:
    """执行单次 Run：支持多轮工具调用、审批/追问挂起与恢复、子智能体协同与自动标题。"""

    def __init__(
        self,
        run_repository: RunRepository,
        session_repository: SessionRepository,
        conversation_message_repository: ConversationMessageRepository,
        context_assembler: RunContextAssembler,
        streaming_client: OpenAiStreamingClient,
        model_profile_service: ModelProfileService,
        profile_repository: LlmModelProfileVersionRepository,
        default_profile_repository: LlmDefaultModelProfileRepository,
        event_publisher: RunEventPublisher,
        reasoning_service: RunReasoningService,
        *,
        tool_bridge: AthenaToolExecutionBridge | None = None,
        tool_call_repository: RunToolCallRepository | None = None,
        input_request_repository: RunInputRequestRepository | None = None,
        subagent_coordinator: SubagentRunCoordinator | None = None,
        auto_title_service: AutoTitleService | None = None,
        projection_helper: ToolCallProjectionHelper | None = None,
        execution_message_writer: ExecutionMessageWriter | None = None,
        async_subagent_dispatch: bool = False,
        max_llm_requests: int = 12,
        max_tool_calls: int = 24,
    ) -> None:
        self._run_repository = run_repository
        self._session_repository = session_repository
        self._conversation_message_repository = conversation_message_repository
        self._context_assembler = context_assembler
        self._streaming_client = streaming_client
        self._model_profile_service = model_profile_service
        self._profile_repository = profile_repository
        self._default_profile_repository = default_profile_repository
        self._event_publisher = event_publisher
        self._reasoning_service = reasoning_service
        self._tool_bridge = tool_bridge
        self._tool_call_repository = tool_call_repository
        self._input_request_repository = input_request_repository
        self._subagent_coordinator = subagent_coordinator
        self._auto_title_service = auto_title_service
        self._projection_helper = projection_helper or ToolCallProjectionHelper()
        self._execution_message_writer = execution_message_writer
        self._async_subagent_dispatch = async_subagent_dispatch
        self._max_llm_requests = max_llm_requests
        self._max_tool_calls = max_tool_calls

    async def execute(self, run: RunEntity) -> None:
        try:
            if await self._is_cancelled(run.id):
                raise RunCancelledError("Run cancelled before start")

            profile = await self._resolve_profile(run.model_config_version_id)
            if profile is None:
                raise RuntimeError("model_profile_not_configured")
            api_key = await self._model_profile_service.resolve_runtime_api_key(profile)
            sess = await self._session_repository.select_by_id(run.session_id)

            snapshot = run.skill_snapshot if isinstance(run.skill_snapshot, dict) else {}
            run_depth = run.depth or 0
            allowed_tool_ids = (
                list(snapshot["allowed_tool_ids"])
                if run_depth > 0 and isinstance(snapshot.get("allowed_tool_ids"), list)
                else None
            )
            resolved_tools = (
                await self._tool_bridge.resolve_run_tools(
                    owner_id=run.owner_id,
                    knowledge_base_ids=run.knowledge_base_ids,
                    depth=run_depth,
                    allowed_tool_ids=allowed_tool_ids,
                )
                if self._tool_bridge is not None
                else ResolvedRunTools()
            )

            # 若是从 waiting_for_approval 恢复的 Run，先处理已审批/已拒绝的挂起工具调用
            await self._process_resumed_tool_calls(run, resolved_tools)

            max_ctx = getattr(profile, "context_window", None)
            messages = await self._context_assembler.assemble_messages(
                run, sess, max_context_tokens=max_ctx
            )

            existing_calls = (
                await self._tool_call_repository.list_by_run(run.id)
                if self._tool_call_repository is not None
                else []
            )
            total_tool_calls = len(existing_calls)
            ordinal_counter = max((c.ordinal for c in existing_calls), default=0)
            final_content = ""
            completed_normally = False

            effective_max_requests = self._max_llm_requests
            raw_max_rounds = snapshot.get("max_rounds")
            if (
                isinstance(raw_max_rounds, int)
                and not isinstance(raw_max_rounds, bool)
                and raw_max_rounds > 0
            ):
                effective_max_requests = min(self._max_llm_requests, raw_max_rounds)

            while (run.llm_request_count or 0) < effective_max_requests:
                if await self._is_cancelled(run.id):
                    raise RunCancelledError("Run cancelled before LLM round")

                run.llm_request_count = (run.llm_request_count or 0) + 1
                round_no = run.llm_request_count
                await self._run_repository.update_entity(run)

                async def _on_text(delta: str, rno: int = round_no) -> None:
                    await self._event_publisher.publish_ephemeral(
                        run.id,
                        {
                            "type": "text_delta",
                            "ephemeral": True,
                            "round_no": rno,
                            "delta": delta,
                            "payload": {"text": delta, "round_no": rno},
                        },
                    )

                async def _on_reasoning(delta: str, rno: int = round_no) -> None:
                    await self._event_publisher.publish_ephemeral(
                        run.id,
                        {
                            "type": "reasoning_delta",
                            "ephemeral": True,
                            "round_no": rno,
                            "delta": delta,
                            "payload": {
                                "text": delta,
                                "round_no": rno,
                                "execution_epoch": int(run.execution_epoch or 0),
                            },
                        },
                    )

                async def _should_cancel() -> bool:
                    return await self._is_cancelled(run.id)

                result = await self._streaming_client.stream_chat(
                    ChatCompletionRequest(
                        base_url=profile.base_url,
                        api_key=api_key,
                        model=profile.model,
                        messages=messages,
                        tools=resolved_tools.tools,
                        max_tokens=profile.max_output_tokens,
                        temperature=profile.temperature,
                        timeout_seconds=profile.request_timeout_seconds,
                    ),
                    on_text_delta=_on_text,
                    on_reasoning_delta=_on_reasoning,
                    should_cancel=_should_cancel,
                )

                # 每轮模型流正常返回后优先持久化非空思考过程
                if result.reasoning_content and result.reasoning_content.strip():
                    await self._reasoning_service.save_round(
                        run_id=run.id,
                        session_id=run.session_id,
                        round_no=round_no,
                        text=result.reasoning_content,
                    )

                if not result.tool_calls:
                    final_content = result.content
                    completed_normally = True
                    break

                # 将本轮模型发起的 tool_calls 写入上下文消息历史与执行轨
                assistant_tool_calls = [
                    {
                        "id": tc.call_id,
                        "type": "function",
                        "function": {
                            "name": tc.name,
                            "arguments": tc.arguments_json,
                        },
                    }
                    for tc in result.tool_calls
                ]
                call_message_id: str | None = None
                if self._execution_message_writer is not None:
                    assistant_parts: list[dict[str, Any]] = []
                    if result.content:
                        assistant_parts.append({"type": "text", "text": result.content})
                    assistant_parts.append(
                        {"type": "tool_calls", "tool_calls": assistant_tool_calls}
                    )
                    call_message = await self._execution_message_writer.append(
                        run_id=run.id,
                        session_id=run.session_id,
                        role="assistant",
                        parts=assistant_parts,
                    )
                    call_message_id = call_message.id
                messages.append(
                    {
                        "role": "assistant",
                        "content": result.content or "",
                        "tool_calls": assistant_tool_calls,
                    }
                )

                for tc in result.tool_calls:
                    if await self._is_cancelled(run.id):
                        raise RunCancelledError("Run cancelled during tool loop")

                    args_dict = self._parse_args_json(tc.arguments_json)
                    if total_tool_calls >= self._max_tool_calls:
                        err_outcome = {
                            "status": "error",
                            "code": "tool_call_limit_exceeded",
                            "message": "单次 Run 工具调用次数已达上限。",
                        }
                        messages.append(
                            {
                                "role": "tool",
                                "tool_call_id": tc.call_id,
                                "content": json.dumps(err_outcome, ensure_ascii=False),
                            }
                        )
                        continue

                    # 1. request_user_input -> 挂起等待人工补充输入
                    if tc.name == "request_user_input":
                        await self._suspend_for_input(run, args_dict)
                        return

                    total_tool_calls += 1
                    ordinal_counter += 1
                    meta = resolved_tools.by_name.get(tc.name)
                    tool_id = meta.tool_id if meta is not None else tc.name
                    tool_kind = meta.tool_kind if meta is not None else "builtin"
                    requires_approval = (
                        meta.requires_approval
                        if meta is not None
                        else SandboxModels.is_sandbox_execute_call(tool_id, tc.name)
                    )

                    # 2. 需要审批的工具（含 sandbox_execute 强制审批）-> 落库并挂起
                    if requires_approval:
                        await self._suspend_for_approval(
                            run=run,
                            round_no=round_no,
                            ordinal=ordinal_counter,
                            tool_call_id=tc.call_id,
                            tool_id=tool_id,
                            tool_kind=tool_kind,
                            model_name=tc.name,
                            args_dict=args_dict,
                            meta=meta,
                            call_message_id=call_message_id,
                        )
                        return

                    # 2.5 异步子 Agent 派发 -> 入队子 Run 并挂起父 Run 释放 Worker
                    if (
                        self._async_subagent_dispatch
                        and tc.name == "dispatch_subagent"
                        and self._subagent_coordinator is not None
                    ):
                        dispatch_outcome = await self._subagent_coordinator.dispatch_subagent(
                            parent_run=run,
                            tool_call_id=tc.call_id,
                            slug=str(args_dict.get("slug", "")),
                            task=str(args_dict.get("task", "")),
                            await_completion=False,
                        )
                        if dispatch_outcome.get("status") == "ok":
                            await self._subagent_coordinator.suspend_parent_for_subagents(run)
                            return
                        outcome = dispatch_outcome
                    else:
                        # 3. 无需审批 -> 直接执行并落库结果，拼入下一轮消息
                        outcome = await self._run_and_record_tool(
                            run=run,
                            round_no=round_no,
                            ordinal=ordinal_counter,
                            tool_call_id=tc.call_id,
                            meta=meta,
                            model_name=tc.name,
                            args_dict=args_dict,
                            call_message_id=call_message_id,
                        )
                    outcome_json = json.dumps(outcome, ensure_ascii=False)
                    if self._execution_message_writer is not None:
                        await self._execution_message_writer.append(
                            run_id=run.id,
                            session_id=run.session_id,
                            role="tool",
                            parts=[{"type": "text", "text": outcome_json}],
                            tool_call_id=tc.call_id,
                        )
                    messages.append(
                        {
                            "role": "tool",
                            "tool_call_id": tc.call_id,
                            "content": outcome_json,
                        }
                    )

            if not completed_normally:
                now = TimeConfig.utc_now()
                run.status = "failed"
                run.safe_error_code = "max_llm_requests_exceeded"
                run.finished_at = now
                run.updated_at = now
                await self._run_repository.update_entity(run)
                await self._event_publisher.publish_persisted(
                    run.id,
                    run.session_id,
                    "run_failed",
                    {"error_code": "max_llm_requests_exceeded"},
                )
                return

            # 完成态落库
            now = TimeConfig.utc_now()
            assistant_msg_id = Ids.new_id("cmsg")
            if sess is not None:
                seq = sess.next_message_sequence
                sess.next_message_sequence = seq + 1
                sess.updated_at = now
                await self._session_repository.update_entity(sess)
                await self._conversation_message_repository.insert(
                    ConversationMessageEntity(
                        id=assistant_msg_id,
                        session_id=run.session_id,
                        sequence=seq,
                        role="assistant",
                        parts=[{"type": "text", "text": final_content}],
                        context_turn_id=run.id,
                        run_id=run.id,
                        created_at=now,
                    )
                )
            run.status = "completed"
            run.assistant_message_id = assistant_msg_id
            run.finished_at = now
            run.updated_at = now
            await self._run_repository.update_entity(run)
            await self._event_publisher.publish_persisted(
                run.id,
                run.session_id,
                "run_completed",
                {"assistant_message_id": assistant_msg_id},
            )

            if run.parent_run_id and self._subagent_coordinator is not None:
                await self._subagent_coordinator.notify_parent_subagent_status_changed(run)

            # 主 Run 首轮完成后异步触发自动标题生成
            if run_depth == 0 and self._auto_title_service is not None:
                first_user_text = await self._resolve_trigger_text(run)
                if first_user_text:
                    self._auto_title_service.schedule_auto_title_if_empty(
                        owner_id=run.owner_id,
                        session_id=run.session_id,
                        model_profile_id=run.model_config_version_id,
                        user_text=first_user_text,
                        run_id=run.id,
                    )
        except RunCancelledError:
            now = TimeConfig.utc_now()
            run.status = "cancelled"
            run.safe_error_code = "run_cancelled"
            run.finished_at = now
            run.updated_at = now
            await self._run_repository.update_entity(run)
            if self._subagent_coordinator is not None:
                await self._subagent_coordinator.cascade_cancel_children(run.id)
                if run.parent_run_id:
                    await self._subagent_coordinator.notify_parent_subagent_status_changed(run)
            await self._event_publisher.publish_persisted(
                run.id, run.session_id, "run_cancelled", {"error_code": "run_cancelled"}
            )
        except Exception as exc:
            # 优先保留显式领域/业务错误码，避免直接暴露裸 Python 异常类名（如 RuntimeError）
            error_code = self._resolve_safe_error_code(exc)
            logger.warning(
                "run_execution_failed run_id=%s err=%s code=%s",
                run.id,
                type(exc).__name__,
                error_code,
            )
            now = TimeConfig.utc_now()
            run.status = "failed"
            run.safe_error_code = error_code
            run.finished_at = now
            run.updated_at = now
            await self._run_repository.update_entity(run)
            if run.parent_run_id and self._subagent_coordinator is not None:
                await self._subagent_coordinator.notify_parent_subagent_status_changed(run)
            await self._event_publisher.publish_persisted(
                run.id, run.session_id, "run_failed", {"error_code": run.safe_error_code}
            )

    async def _process_resumed_tool_calls(
        self, run: RunEntity, resolved_tools: ResolvedRunTools
    ) -> None:
        if self._tool_call_repository is None:
            return
        calls = await self._tool_call_repository.list_by_run(run.id)
        for tc in calls:
            saved_args: dict[str, Any] = {}
            if isinstance(tc.outcome, dict) and isinstance(tc.outcome.get("arguments"), dict):
                saved_args = dict(tc.outcome["arguments"])

            if tc.status == "cancelled" and tc.finished_at is None:
                now = TimeConfig.utc_now()
                tc.outcome = {
                    "status": "error",
                    "code": "tool_approval_rejected",
                    "message": "用户拒绝了该工具调用请求。",
                    "arguments": saved_args,
                }
                tc.finished_at = now
                await self._tool_call_repository.update_entity(tc)
                await self._event_publisher.publish_persisted(
                    run.id,
                    run.session_id,
                    "tool_call_failed",
                    {
                        "call_id": tc.id,
                        "tool_call_id": tc.tool_call_id,
                        "code": "tool_approval_rejected",
                    },
                )
                continue

            if tc.status == "approved" and tc.finished_at is None:
                # 若为 sandbox_execute，强制校验 approved_payload_sha256 防篡改
                if SandboxModels.is_sandbox_execute_call(tc.tool_id, tc.model_name):
                    expected_sha = ToolCallProjectionHelper.compute_expected_sandbox_approval_hash(
                        saved_args, run.input_file_ids
                    )
                    if not expected_sha or expected_sha != tc.approved_payload_sha256:
                        now = TimeConfig.utc_now()
                        tc.status = "failed"
                        tc.outcome = {
                            "status": "error",
                            "code": "sandbox_payload_tampered",
                            "message": "沙盒脚本或参数与已审批摘要不一致，已拒绝执行。",
                            "arguments": saved_args,
                        }
                        tc.finished_at = now
                        await self._tool_call_repository.update_entity(tc)
                        await self._event_publisher.publish_persisted(
                            run.id,
                            run.session_id,
                            "tool_call_failed",
                            {
                                "call_id": tc.id,
                                "tool_call_id": tc.tool_call_id,
                                "code": "sandbox_payload_tampered",
                            },
                        )
                        continue

                # 状态须符合 ck_run_tool_calls_status 约束（executing 而非 running）
                tc.status = "executing"
                await self._tool_call_repository.update_entity(tc)
                await self._event_publisher.publish_persisted(
                    run.id,
                    run.session_id,
                    "tool_call_started",
                    {
                        "call_id": tc.id,
                        "tool_call_id": tc.tool_call_id,
                        "model_name": tc.model_name,
                    },
                )
                meta = resolved_tools.by_name.get(tc.model_name)
                outcome = await self._dispatch_tool_execution(
                    run=run,
                    tool_call_id=tc.tool_call_id,
                    call_entity_id=tc.id,
                    meta=meta,
                    model_name=tc.model_name,
                    args_dict=saved_args,
                    approved_payload_sha256=tc.approved_payload_sha256,
                )
                now = TimeConfig.utc_now()
                is_ok = outcome.get("status") == "ok"
                tc.status = "completed" if is_ok else "failed"
                tc.outcome = {**outcome, "arguments": saved_args}
                tc.finished_at = now
                await self._tool_call_repository.update_entity(tc)
                await self._event_publisher.publish_persisted(
                    run.id,
                    run.session_id,
                    "tool_call_completed" if is_ok else "tool_call_failed",
                    {
                        "call_id": tc.id,
                        "tool_call_id": tc.tool_call_id,
                        "status": tc.status,
                        "duration_ms": outcome.get("duration_ms"),
                        "safe_error_code": outcome.get("safe_error_code"),
                    },
                )

    async def _suspend_for_input(self, run: RunEntity, args_dict: Mapping[str, Any]) -> None:
        now = TimeConfig.utc_now()
        question = str(args_dict.get("question") or "请补充相关信息")
        inp_id = Ids.new_id("inp")
        if self._input_request_repository is not None:
            await self._input_request_repository.insert(
                RunInputRequestEntity(
                    id=inp_id,
                    run_id=run.id,
                    session_id=run.session_id,
                    question_text=question,
                    status="pending",
                    created_at=now,
                )
            )
        run.status = "waiting_for_input"
        run.updated_at = now
        await self._run_repository.update_entity(run)
        await self._event_publisher.publish_persisted(
            run.id,
            run.session_id,
            "input_required",
            {
                "input_request_id": inp_id,
                "question": question,
                "options": list(args_dict.get("options") or []),
            },
        )

    async def _suspend_for_approval(
        self,
        *,
        run: RunEntity,
        round_no: int,
        ordinal: int,
        tool_call_id: str,
        tool_id: str,
        tool_kind: str,
        model_name: str,
        args_dict: dict[str, Any],
        meta: ResolvedRunTool | None = None,
        call_message_id: str | None = None,
    ) -> None:
        now = TimeConfig.utc_now()
        approved_sha = (
            ToolCallProjectionHelper.compute_expected_sandbox_approval_hash(
                args_dict, run.input_file_ids
            )
            if SandboxModels.is_sandbox_execute_call(tool_id, model_name)
            else None
        )
        card = self._projection_helper.build_tool_card_projection(
            tool_id=tool_id,
            tool_kind=tool_kind,
            model_name=model_name,
            arguments=args_dict,
            run=run,
            meta_display_name=meta.display_name if meta is not None else None,
            approval_summary_template=(
                meta.approval_summary_template if meta is not None else None
            ),
            parameter_labels=(
                meta.parameter_labels_json if meta is not None else None
            ),
        )
        call_entity_id = Ids.new_id("tc")
        if self._tool_call_repository is not None:
            await self._tool_call_repository.insert(
                RunToolCallEntity(
                    id=call_entity_id,
                    run_id=run.id,
                    session_id=run.session_id,
                    tool_call_id=tool_call_id,
                    call_message_id=call_message_id,
                    ordinal=ordinal,
                    tool_id=tool_id,
                    tool_kind=tool_kind,
                    model_name=model_name,
                    execution_epoch=run.execution_epoch or 1,
                    status="pending_approval",
                    requires_approval=True,
                    approved_payload_sha256=approved_sha,
                    outcome={"arguments": args_dict},
                    round=round_no,
                    started_at=now,
                )
            )
        run.status = "waiting_for_approval"
        run.updated_at = now
        await self._run_repository.update_entity(run)
        await self._event_publisher.publish_persisted(
            run.id,
            run.session_id,
            "approval_required",
            {
                "call_id": call_entity_id,
                "tool_call_id": tool_call_id,
                "tool_id": tool_id,
                "tool_kind": tool_kind,
                "model_name": model_name,
                "display_name": card.display_name,
                "business_summary": card.business_summary,
                "formatted_arguments": [a.model_dump() for a in card.formatted_arguments],
                "hidden_argument_count": card.hidden_argument_count,
                "safe_sandbox_projection": card.safe_sandbox_projection,
            },
        )

    async def _run_and_record_tool(
        self,
        *,
        run: RunEntity,
        round_no: int,
        ordinal: int,
        tool_call_id: str,
        meta: ResolvedRunTool | None,
        model_name: str,
        args_dict: dict[str, Any],
        call_message_id: str | None = None,
    ) -> dict[str, Any]:
        started_at = TimeConfig.utc_now()
        call_entity_id = Ids.new_id("tc")
        tool_id = meta.tool_id if meta is not None else model_name
        tool_kind = meta.tool_kind if meta is not None else "builtin"
        if self._tool_call_repository is not None:
            await self._tool_call_repository.insert(
                RunToolCallEntity(
                    id=call_entity_id,
                    run_id=run.id,
                    session_id=run.session_id,
                    tool_call_id=tool_call_id,
                    call_message_id=call_message_id,
                    ordinal=ordinal,
                    tool_id=tool_id,
                    tool_kind=tool_kind,
                    model_name=model_name,
                    execution_epoch=run.execution_epoch or 1,
                    status="executing",
                    requires_approval=False,
                    round=round_no,
                    started_at=started_at,
                )
            )
        await self._event_publisher.publish_persisted(
            run.id,
            run.session_id,
            "tool_call_started",
            {"call_id": call_entity_id, "tool_call_id": tool_call_id, "model_name": model_name},
        )

        outcome = await self._dispatch_tool_execution(
            run=run,
            tool_call_id=tool_call_id,
            call_entity_id=call_entity_id,
            meta=meta,
            model_name=model_name,
            args_dict=args_dict,
        )
        finished_at = TimeConfig.utc_now()
        is_ok = outcome.get("status") == "ok"
        final_status = "completed" if is_ok else "failed"
        if self._tool_call_repository is not None:
            row = await self._tool_call_repository.select_by_id(call_entity_id)
            if row is not None:
                row.status = final_status
                row.outcome = {**outcome, "arguments": args_dict}
                row.finished_at = finished_at
                await self._tool_call_repository.update_entity(row)

        await self._event_publisher.publish_persisted(
            run.id,
            run.session_id,
            "tool_call_completed" if is_ok else "tool_call_failed",
            {
                "call_id": call_entity_id,
                "tool_call_id": tool_call_id,
                "status": final_status,
                "duration_ms": outcome.get("duration_ms"),
                "safe_error_code": outcome.get("safe_error_code"),
            },
        )
        return outcome

    async def _dispatch_tool_execution(
        self,
        *,
        run: RunEntity,
        tool_call_id: str,
        meta: ResolvedRunTool | None,
        model_name: str,
        args_dict: dict[str, Any],
        call_entity_id: str | None = None,
        approved_payload_sha256: str | None = None,
    ) -> dict[str, Any]:
        if model_name == "dispatch_subagent" and self._subagent_coordinator is not None:
            return await self._subagent_coordinator.dispatch_subagent(
                parent_run=run,
                tool_call_id=tool_call_id,
                slug=str(args_dict.get("slug", "")),
                task=str(args_dict.get("task", "")),
                should_cancel=lambda: self._is_cancelled(run.id),
            )
        if self._tool_bridge is None:
            return {
                "status": "error",
                "code": "tool_bridge_unavailable",
                "message": "工具执行桥接器未配置。",
            }
        # 透传会话关联项目 ID，供知识库默认范围解析（项目库 > 部门库 > 公司库）
        sess = (
            await self._session_repository.select_by_id(run.session_id)
            if self._session_repository is not None and run.session_id
            else None
        )
        return await self._tool_bridge.execute_tool(
            tool_kind=meta.tool_kind if meta is not None else "builtin",
            tool_id=meta.tool_id if meta is not None else model_name,
            tool_name=model_name,
            arguments=args_dict,
            input_schema=meta.input_schema if meta is not None else None,
            run_id=run.id,
            session_id=run.session_id,
            owner_id=run.owner_id,
            # session_files.source_call_id 外键引用 run_tool_calls.id，须传主键 call_entity_id
            tool_call_id=call_entity_id or tool_call_id,
            project_id=sess.project_id if sess is not None else None,
            knowledge_base_ids=run.knowledge_base_ids,
            run_input_file_ids=run.input_file_ids,
            approved_payload_sha256=approved_payload_sha256,
            result_labels=meta.result_labels_json if meta is not None else None,
        )

    async def _is_cancelled(self, run_id: str) -> bool:
        latest = await self._run_repository.select_by_id(run_id)
        if latest is None:
            return False
        return latest.cancel_requested_at is not None or latest.status == "cancelled"

    async def _resolve_trigger_text(self, run: RunEntity) -> str:
        if run.trigger_message_id:
            msg = await self._conversation_message_repository.select_by_id(run.trigger_message_id)
            if msg is not None:
                return RunContextAssembler._extract_text_from_parts(msg.parts)
        rows = await self._conversation_message_repository.list_by_session(run.session_id, limit=5)
        for row in rows:
            if row.role == "user":
                return RunContextAssembler._extract_text_from_parts(row.parts)
        return ""

    @staticmethod
    def _resolve_safe_error_code(exc: Exception) -> str:
        """将已知领域异常和显式业务错误码规范化为安全错误码，避免透传裸异常类名。"""
        if isinstance(exc, DomainException) and exc.code:
            return str(exc.code)
        if isinstance(exc, RuntimeError):
            msg = str(exc).strip()
            if msg and msg.replace("_", "").isalnum() and len(msg) <= 64:
                return msg
        return type(exc).__name__

    @staticmethod
    def _parse_args_json(raw: str) -> dict[str, Any]:
        if not raw or not raw.strip():
            return {}
        try:
            parsed = json.loads(raw)
            return parsed if isinstance(parsed, dict) else {}
        except json.JSONDecodeError:
            return {}

    async def _resolve_profile(
        self, requested_id: str | None
    ) -> LlmModelProfileVersionEntity | None:
        if requested_id:
            found = await self._profile_repository.select_by_id(requested_id)
            if found is not None:
                return found
            found = await self._profile_repository.select_latest_by_profile_id(requested_id)
            if found is not None:
                return found
        default_row = await self._default_profile_repository.get_default()
        if default_row is not None:
            return await self._profile_repository.select_latest_by_profile_id(default_row.profile_id)
        return None


class RunWorkerScheduler:
    """后台轮询 queued Run 并按并发上限调度执行。"""

    def __init__(
        self,
        properties: AthenaProperties,
        run_repository: RunRepository,
        executor: RunExecutor,
    ) -> None:
        self._properties = properties
        self._run_repository = run_repository
        self._executor = executor
        self._worker_id = Ids.new_id("worker")
        self._task: asyncio.Task[None] | None = None
        self._active_tasks: set[asyncio.Task[None]] = set()

    def start(self) -> None:
        if self._properties.workers.run.enabled and self._task is None:
            self._task = asyncio.create_task(self._loop())

    async def stop(self) -> None:
        if self._task is not None:
            self._task.cancel()
            await asyncio.gather(self._task, return_exceptions=True)
            self._task = None
        if self._active_tasks:
            tasks = list(self._active_tasks)
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            self._active_tasks.clear()

    async def _lease_heartbeat(self, run_id: str, lease_seconds: int) -> None:
        interval = max(1.0, lease_seconds / 3.0)
        while True:
            await asyncio.sleep(interval)
            if hasattr(self._run_repository, "renew_lease"):
                still_owned = await self._run_repository.renew_lease(
                    run_id, self._worker_id, lease_seconds
                )
                if not still_owned:
                    return

    async def _run_with_cleanup(self, run: RunEntity) -> None:
        lease = max(10, self._properties.workers.run.lease_seconds)
        heartbeat = asyncio.create_task(self._lease_heartbeat(run.id, lease))
        try:
            await self._executor.execute(run)
        finally:
            heartbeat.cancel()
            await asyncio.gather(heartbeat, return_exceptions=True)

    async def _loop(self) -> None:
        poll = max(0.05, float(self._properties.workers.run.queue_poll_seconds))
        lease = max(10, self._properties.workers.run.lease_seconds)
        concurrency = max(1, int(self._properties.workers.run.concurrency))
        reclaim_counter = 0
        while True:
            try:
                reclaim_counter += 1
                if reclaim_counter >= 10 and hasattr(self._run_repository, "reclaim_expired_leases"):
                    reclaim_counter = 0
                    await self._run_repository.reclaim_expired_leases()
                # 并发槽位已满时先等待任一活跃任务结束，再认领下一个 queued Run，避免占着租约不执行
                if len(self._active_tasks) >= concurrency:
                    await asyncio.wait(
                        self._active_tasks, return_when=asyncio.FIRST_COMPLETED
                    )
                    continue
                run = await self._run_repository.claim_next_queued(self._worker_id, lease)
                if run is None:
                    await asyncio.sleep(poll)
                    continue
                task = asyncio.create_task(self._run_with_cleanup(run))
                self._active_tasks.add(task)
                task.add_done_callback(self._active_tasks.discard)
            except asyncio.CancelledError:
                break
            except Exception:
                await asyncio.sleep(poll)
