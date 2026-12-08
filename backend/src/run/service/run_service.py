"""Run 生命周期与审批/澄清管理服务（对应 RunService.java）。"""

from __future__ import annotations

from typing import TYPE_CHECKING, Any

from config.time_config import TimeConfig
from llm.repository.llm_default_model_profile_repository import LlmDefaultModelProfileRepository
from llm.repository.llm_model_profile_version_repository import LlmModelProfileVersionRepository
from message.entity.conversation_message_entity import ConversationMessageEntity
from message.repository.conversation_message_repository import ConversationMessageRepository
from session.repository.session_repository import SessionRepository
from web.domain_exception import DomainException

if TYPE_CHECKING:
    from systemprompt.service.system_prompt_service import SystemPromptService

from common.hashes import Hashes
from common.ids import Ids
from run.entity.run_entity import RunEntity
from run.entity.run_reasoning_round_entity import RunRequestEntity
from run.entity.run_tool_call_entity import RunToolCallEntity
from run.model.run_models import (
    RunAnswerRequest,
    RunEventListResponse,
    RunEventResponse,
    RunListResponse,
    RunModelSnapshotResponse,
    RunResponse,
    RunRetryRequest,
    RunSubmitRequest,
    RunToolApprovalRequest,
    RunToolCallDetailResponse,
    RunToolCallListResponse,
    RunUsageResponse,
)
from run.repository.run_repository import (
    RunEventRepository,
    RunInputRequestRepository,
    RunReasoningRepository,
    RunRepository,
    RunRequestRepository,
    RunToolCallRepository,
)
from run.service.tool_call_projection_helper import ToolCallProjectionHelper

_PENDING_APPROVAL_STATUSES = frozenset({"pending_approval", "waiting_for_approval"})


class RunService:
    """管理 Run 提交、列表查询、详情读取、取消、澄清回答与工具审批。"""

    def __init__(
        self,
        run_repository: RunRepository,
        run_request_repository: RunRequestRepository,
        run_event_repository: RunEventRepository,
        tool_call_repository: RunToolCallRepository,
        input_request_repository: RunInputRequestRepository,
        reasoning_repository: RunReasoningRepository,
        session_repository: SessionRepository,
        conversation_message_repository: ConversationMessageRepository,
        *,
        profile_repository: LlmModelProfileVersionRepository | None = None,
        default_profile_repository: LlmDefaultModelProfileRepository | None = None,
        system_prompt_service: SystemPromptService | None = None,
        projection_helper: ToolCallProjectionHelper | None = None,
    ) -> None:
        self._run_repository = run_repository
        self._run_request_repository = run_request_repository
        self._run_event_repository = run_event_repository
        self._tool_call_repository = tool_call_repository
        self._input_request_repository = input_request_repository
        self._reasoning_repository = reasoning_repository
        self._session_repository = session_repository
        self._conversation_message_repository = conversation_message_repository
        self._profile_repository = profile_repository
        self._default_profile_repository = default_profile_repository
        self._system_prompt_service = system_prompt_service
        self._projection_helper = projection_helper or ToolCallProjectionHelper()

    async def _resolve_model_snapshot(
        self, requested_profile_id: str | None
    ) -> tuple[str | None, dict[str, object] | None]:
        """在提交 Run 时固化模型元数据快照，供前端会话页稳定展示模型标签。"""
        if self._profile_repository is None:
            return requested_profile_id, None
        profile = None
        if requested_profile_id:
            profile = await self._profile_repository.select_by_id(requested_profile_id)
            if profile is None:
                profile = await self._profile_repository.select_latest_by_profile_id(
                    requested_profile_id
                )
        elif self._default_profile_repository is not None:
            default_row = await self._default_profile_repository.get_default()
            if default_row is not None:
                profile = await self._profile_repository.select_latest_by_profile_id(
                    default_row.profile_id
                )
        if profile is None or not getattr(profile, "enabled", True):
            if requested_profile_id:
                raise DomainException(404, "model_profile_not_found")
            raise DomainException(409, "default_model_not_configured")
        snapshot = {
            "id": profile.profile_id,
            "model": profile.model,
            "name": profile.name,
            "scenario_label": profile.scenario_label,
            "supports_vision": bool(profile.supports_vision),
            "version": int(profile.version or 1),
        }
        return profile.id, snapshot

    async def submit_run(
        self, session_id: str, owner_id: str, req: RunSubmitRequest
    ) -> RunResponse:
        sess = await self._session_repository.select_visible(owner_id, session_id)
        if sess is None:
            raise DomainException(404, "session_not_found")
        submit_fingerprint = Hashes.sha256_hex(
            f"submit:{session_id}:{req.text}:{req.model_profile_id or ''}"
        )
        existing = await self._run_request_repository.select_by_key(
            session_id, owner_id, req.request_id
        )
        if existing is not None:
            if existing.operation != "submit" or (
                existing.fingerprint and existing.fingerprint != submit_fingerprint
            ):
                raise DomainException(409, "idempotency_key_conflict")
            run = await self._run_repository.select_by_id(existing.run_id)
            if run is not None:
                return self._to_response(run, has_reasoning=False, replayed=True)

        now = TimeConfig.utc_now()
        msg_id = Ids.new_id("cmsg")
        run_id = Ids.new_id("run")
        seq = sess.next_message_sequence
        sess.next_message_sequence = seq + 1
        sess.updated_at = now
        user_msg = ConversationMessageEntity(
            id=msg_id,
            session_id=session_id,
            sequence=seq,
            role="user",
            parts=[{"type": "text", "text": req.text}],
            # conversation_messages.context_turn_id 为非空约束，使用 run_id 标识本轮对话
            context_turn_id=run_id,
            run_id=run_id,
            created_at=now,
        )
        resolved_model_id, model_snapshot_json = await self._resolve_model_snapshot(
            req.model_profile_id
        )
        main_prompt_version_id: str | None = None
        compression_prompt_version_id: str | None = None
        if self._system_prompt_service is not None:
            main_prompt_version_id = await self._system_prompt_service.resolve_active_version_id(
                "main"
            )
            compression_prompt_version_id = (
                await self._system_prompt_service.resolve_active_version_id("compression")
            )
        run = RunEntity(
            id=run_id,
            session_id=session_id,
            owner_id=owner_id,
            status="queued",
            trigger_message_id=msg_id,
            context_cutoff_sequence=0,
            model_config_version_id=resolved_model_id,
            model_snapshot_json=model_snapshot_json,
            main_prompt_version_id=main_prompt_version_id,
            compression_prompt_version_id=compression_prompt_version_id,
            input_file_ids=list(req.input_file_ids),
            knowledge_base_ids=list(req.knowledge_base_ids)
            if req.knowledge_base_ids is not None
            else None,
            queued_at=now,
            created_at=now,
            updated_at=now,
        )
        run_req = RunRequestEntity(
            id=Ids.new_id("rreq"),
            session_id=session_id,
            owner_id=owner_id,
            operation="submit",
            request_id=req.request_id,
            fingerprint=Hashes.sha256_hex(
                f"submit:{session_id}:{req.text}:{req.model_profile_id or ''}"
            ),
            result={"run_id": run_id},
            created_at=now,
        )
        # 真实 Repository 在单事务内落库，避免 conversation_messages 提前提交触发延迟外键失败
        if hasattr(self._run_repository, "insert_submission"):
            await self._run_repository.insert_submission(sess, user_msg, run, run_req)
        else:
            await self._session_repository.update_entity(sess)
            await self._conversation_message_repository.insert(user_msg)
            await self._run_repository.insert(run)
            await self._run_request_repository.insert(run_req)
        return self._to_response(run, has_reasoning=False)

    async def _build_pending_approvals(self, run: RunEntity) -> list[dict[str, Any]]:
        """当 Run 处于 waiting_for_approval 时，为前端构建待审批工具卡片投影列表。"""
        if run.status != "waiting_for_approval":
            return []
        calls = await self._tool_call_repository.list_by_run(run.id)
        pending: list[dict[str, Any]] = []
        for tc in calls:
            if tc.status not in _PENDING_APPROVAL_STATUSES:
                continue
            arguments = (
                dict(tc.outcome["arguments"])
                if isinstance(tc.outcome, dict) and isinstance(tc.outcome.get("arguments"), dict)
                else {}
            )
            card = self._projection_helper.build_projection_for_call(
                tc, arguments=arguments, run=run
            )
            requested_dt = tc.started_at or getattr(tc, "created_at", None)
            pending.append(
                {
                    "call_id": tc.tool_call_id,
                    "batch_message_id": tc.call_message_id or "",
                    "ordinal": tc.ordinal,
                    "model_name": tc.model_name,
                    "tool_kind": tc.tool_kind or "builtin",
                    "requested_at": requested_dt.isoformat() if requested_dt is not None else None,
                    "safe_skill_projection": (
                        dict(tc.safe_skill_projection)
                        if isinstance(tc.safe_skill_projection, dict)
                        else None
                    ),
                    "safe_sandbox_projection": card.safe_sandbox_projection,
                    "display_name": card.display_name or tc.model_name,
                    "approval_summary": card.business_summary,
                    "formatted_arguments": [a.model_dump() for a in card.formatted_arguments],
                    "hidden_argument_count": card.hidden_argument_count,
                }
            )
        return pending

    async def list_runs(
        self, session_id: str, owner_id: str, *, limit: int = 20
    ) -> RunListResponse:
        if await self._session_repository.select_visible(owner_id, session_id) is None:
            raise DomainException(404, "session_not_found")
        rows = await self._run_repository.list_by_session(session_id, owner_id, limit=limit)
        with_reasoning = await self._reasoning_repository.find_run_ids_with_reasoning(
            [r.id for r in rows]
        )
        items: list[RunResponse] = []
        for r in rows:
            pending_approvals = await self._build_pending_approvals(r)
            items.append(
                self._to_response(
                    r,
                    has_reasoning=(r.id in with_reasoning),
                    pending_approvals=pending_approvals,
                )
            )
        return RunListResponse(items=items)

    async def get_run(self, session_id: str, owner_id: str, run_id: str) -> RunResponse:
        run = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        if run is None:
            raise DomainException(404, "run_not_found")
        with_reasoning = await self._reasoning_repository.find_run_ids_with_reasoning([run.id])
        pending_approvals = await self._build_pending_approvals(run)
        return self._to_response(
            run,
            has_reasoning=(run.id in with_reasoning),
            pending_approvals=pending_approvals,
        )

    async def cancel_run(self, session_id: str, owner_id: str, run_id: str) -> RunResponse:
        run = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        if run is None:
            raise DomainException(404, "run_not_found")
        now = TimeConfig.utc_now()
        if run.status in {"queued", "waiting_for_approval", "waiting_for_input"}:
            run.status = "cancelled"
            run.finished_at = now
        run.cancel_requested_at = run.cancel_requested_at or now
        run.updated_at = now
        await self._run_repository.update_entity(run)
        return self._to_response(run, has_reasoning=False)

    async def retry_run(
        self, session_id: str, owner_id: str, run_id: str, req: RunRetryRequest
    ) -> RunResponse:
        """基于失败或已取消的 Run 创建重试 Run（幂等键去重）。"""
        retry_fingerprint = Hashes.sha256_hex(f"retry:{session_id}:{run_id}")
        existing = await self._run_request_repository.select_by_key(
            session_id, owner_id, req.request_id
        )
        if existing is not None:
            if existing.operation != "retry" or (
                existing.fingerprint and existing.fingerprint != retry_fingerprint
            ):
                raise DomainException(409, "idempotency_key_conflict")
            existing_run = await self._run_repository.select_by_id(existing.run_id)
            if existing_run is not None:
                return self._to_response(existing_run, has_reasoning=False, replayed=True)

        source = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        if source is None:
            raise DomainException(404, "run_not_found")
        if source.status not in {"failed", "cancelled", "timed_out"}:
            raise DomainException(409, "run_not_retryable")

        now = TimeConfig.utc_now()
        new_run_id = Ids.new_id("run")
        retried = RunEntity(
            id=new_run_id,
            session_id=session_id,
            owner_id=owner_id,
            status="queued",
            trigger_message_id=source.trigger_message_id,
            context_cutoff_sequence=source.context_cutoff_sequence or 0,
            retry_of_run_id=source.id,
            model_config_version_id=source.model_config_version_id,
            model_snapshot_json=(
                dict(source.model_snapshot_json)
                if isinstance(source.model_snapshot_json, dict)
                else None
            ),
            main_prompt_version_id=source.main_prompt_version_id,
            compression_prompt_version_id=source.compression_prompt_version_id,
            input_file_ids=list(source.input_file_ids or []),
            knowledge_base_ids=(
                list(source.knowledge_base_ids) if source.knowledge_base_ids is not None else None
            ),
            queued_at=now,
            created_at=now,
            updated_at=now,
        )
        await self._run_repository.insert(retried)
        await self._run_request_repository.insert(
            RunRequestEntity(
                id=Ids.new_id("rreq"),
                session_id=session_id,
                owner_id=owner_id,
                operation="retry",
                request_id=req.request_id,
                fingerprint=Hashes.sha256_hex(f"retry:{session_id}:{run_id}"),
                result={"run_id": new_run_id},
                created_at=now,
            )
        )
        return self._to_response(retried, has_reasoning=False)

    async def list_tool_calls(
        self,
        session_id: str,
        owner_id: str,
        run_id: str,
        *,
        after_ordinal: int = 0,
        limit: int = 50,
    ) -> RunToolCallListResponse:
        """按顺序游标分页查询指定 Run 的工具调用记录。"""
        run = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        if run is None:
            raise DomainException(404, "run_not_found")
        rows = [
            tc
            for tc in await self._tool_call_repository.list_by_run(run_id)
            if tc.ordinal > after_ordinal
        ]
        has_more = len(rows) > limit
        page = rows[:limit]
        return RunToolCallListResponse(
            items=[
                self._to_tool_call_response(
                    tc, projection_helper=self._projection_helper, run=run
                )
                for tc in page
            ],
            next_after_ordinal=page[-1].ordinal if has_more and page else None,
        )

    async def get_tool_call(
        self, session_id: str, owner_id: str, run_id: str, call_id: str
    ) -> RunToolCallDetailResponse:
        """查询单个工具调用详情。"""
        run = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        if run is None:
            raise DomainException(404, "run_not_found")
        tc = await self._tool_call_repository.select_by_id(call_id)
        if tc is None or tc.run_id != run_id:
            raise DomainException(404, "run_tool_call_not_found")
        return self._to_tool_call_response(tc, projection_helper=self._projection_helper, run=run)

    async def list_events(
        self,
        session_id: str,
        owner_id: str,
        run_id: str,
        *,
        after_sequence: int = 0,
        limit: int = 50,
    ) -> RunEventListResponse:
        run = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        if run is None:
            raise DomainException(404, "run_not_found")
        rows = await self._run_event_repository.list_after(
            run_id, after_sequence=after_sequence, limit=limit + 1
        )
        has_more = len(rows) > limit
        page = rows[:limit]
        return RunEventListResponse(
            items=[
                RunEventResponse(
                    id=r.id,
                    run_id=r.run_id,
                    sequence=r.sequence,
                    type=r.type,
                    payload=dict(r.payload or {}),
                    created_at=r.created_at,
                )
                for r in page
            ],
            next_after_sequence=page[-1].sequence if has_more and page else None,
        )

    async def decide_tool_approval(
        self,
        session_id: str,
        owner_id: str,
        run_id: str,
        call_id: str,
        req: RunToolApprovalRequest,
    ) -> RunResponse:
        run = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        if run is None:
            raise DomainException(404, "run_not_found")
        # 优先按主键 id 查找；前端审批卡片传入的是 tool_call_id，未命中时回退按 tool_call_id 匹配
        tc = await self._tool_call_repository.select_by_id(call_id)
        if tc is not None and tc.run_id != run_id:
            tc = None
        if tc is None:
            for candidate in await self._tool_call_repository.list_by_run(run_id):
                if candidate.tool_call_id == call_id:
                    tc = candidate
                    break
        if tc is None or tc.run_id != run_id:
            raise DomainException(404, "run_tool_call_not_found")
        if tc.status not in _PENDING_APPROVAL_STATUSES:
            raise DomainException(409, "tool_call_not_waiting_for_approval")

        now = TimeConfig.utc_now()
        if req.decision == "approve" and ToolCallProjectionHelper.is_sandbox_execute_call(
            tc.tool_id, tc.model_name
        ):
            # 沙盒执行审批时计算并固化脚本/文件/超时哈希，防止执行前被篡改
            arguments = (
                dict(tc.outcome["arguments"])
                if isinstance(tc.outcome, dict) and isinstance(tc.outcome.get("arguments"), dict)
                else {}
            )
            expected_hash = ToolCallProjectionHelper.compute_expected_sandbox_approval_hash(
                arguments, run.input_file_ids
            )
            if not expected_hash:
                raise DomainException(409, "sandbox_approval_hash_mismatch")
            req_sha = getattr(req, "expected_script_sha256", None)
            if req_sha is not None:
                normalized_req_sha = req_sha.strip().lower()
                if not normalized_req_sha or normalized_req_sha != expected_hash.lower():
                    raise DomainException(409, "sandbox_approval_hash_mismatch")
            tc.approved_payload_sha256 = expected_hash

        tc.approval_decision = req.decision
        tc.approval_decided_at = now
        # 状态与 RunExecutor._process_resumed_tool_calls 对齐（approved / cancelled）
        tc.status = "approved" if req.decision == "approve" else "cancelled"
        await self._tool_call_repository.update_entity(tc)

        # 仅当该 Run 下已无待审批工具调用时，才恢复 Run 为 queued 重新入队
        remaining_calls = await self._tool_call_repository.list_by_run(run_id)
        has_pending = any(c.status in _PENDING_APPROVAL_STATUSES for c in remaining_calls)
        if run.status == "waiting_for_approval" and not has_pending:
            run.status = "queued"
            run.updated_at = now
            await self._run_repository.update_entity(run)
        pending_approvals = await self._build_pending_approvals(run)
        return self._to_response(run, has_reasoning=False, pending_approvals=pending_approvals)

    async def answer_input(
        self,
        session_id: str,
        owner_id: str,
        run_id: str,
        input_request_id: str,
        req: RunAnswerRequest,
    ) -> RunResponse:
        run = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        if run is None:
            raise DomainException(404, "run_not_found")
        inp = await self._input_request_repository.select_by_id(input_request_id)
        if inp is None or inp.run_id != run_id:
            raise DomainException(404, "input_request_not_found")
        if inp.status != "pending":
            raise DomainException(409, "input_request_already_answered")
        now = TimeConfig.utc_now()
        inp.answer_text = req.text.strip()
        inp.status = "answered"
        inp.answered_at = now
        await self._input_request_repository.update_entity(inp)
        if run.status == "waiting_for_input":
            run.status = "queued"
            run.updated_at = now
            await self._run_repository.update_entity(run)
        return self._to_response(run, has_reasoning=False)

    @staticmethod
    def _build_model_snapshot(run: RunEntity) -> RunModelSnapshotResponse:
        raw = run.model_snapshot_json if isinstance(run.model_snapshot_json, dict) else None
        if raw:
            return RunModelSnapshotResponse(
                id=str(raw.get("id") or run.model_config_version_id or ""),
                model=str(raw.get("model") or "unconfigured"),
                name=str(raw.get("name") or "未配置模型"),
                scenario_label=(
                    str(raw["scenario_label"])
                    if raw.get("scenario_label") is not None
                    else None
                ),
                supports_vision=bool(raw.get("supports_vision", False)),
                version=int(raw.get("version") or 1),
            )
        return RunModelSnapshotResponse(
            id=run.model_config_version_id or "",
            model="unconfigured",
            name="未配置模型",
            scenario_label=None,
            supports_vision=False,
            version=1,
        )

    @staticmethod
    def _build_usage(run: RunEntity) -> RunUsageResponse:
        raw = run.usage if isinstance(run.usage, dict) else None
        if raw:
            return RunUsageResponse(
                answer_tokens=raw.get("answer_tokens"),
                attempts=list(raw.get("attempts") or []),
                complete=bool(raw.get("complete", False)),
                compression_tokens=raw.get("compression_tokens"),
                input_tokens=raw.get("input_tokens"),
                output_tokens=raw.get("output_tokens"),
                total_tokens=raw.get("total_tokens"),
            )
        return RunUsageResponse()

    @classmethod
    def _to_response(
        cls,
        run: RunEntity,
        *,
        has_reasoning: bool,
        replayed: bool = False,
        pending_approvals: list[dict[str, Any]] | None = None,
    ) -> RunResponse:
        return RunResponse(
            id=run.id,
            session_id=run.session_id,
            status=run.status,
            trigger_message_id=run.trigger_message_id,
            assistant_message_id=run.assistant_message_id,
            report_message_id=run.report_message_id,
            retry_of_run_id=run.retry_of_run_id,
            retry_warning=None,
            root_run_id=run.root_run_id,
            parent_run_id=run.parent_run_id,
            parent_tool_call_id=run.parent_tool_call_id,
            model_config_version_id=run.model_config_version_id or "",
            model_snapshot=cls._build_model_snapshot(run),
            context_cutoff_sequence=int(run.context_cutoff_sequence or 0),
            execution_epoch=int(run.execution_epoch or 1),
            event_sequence=int(run.event_sequence or 0),
            depth=int(run.depth or 0),
            replayed=replayed,
            safe_error_code=run.safe_error_code,
            has_reasoning=has_reasoning,
            input_file_ids=list(run.input_file_ids or []),
            knowledge_base_ids=list(run.knowledge_base_ids)
            if run.knowledge_base_ids is not None
            else None,
            skill_snapshot=(
                dict(run.skill_snapshot) if isinstance(run.skill_snapshot, dict) else None
            ),
            subagent_name=run.subagent_name,
            subagent_profile_id=run.subagent_profile_id,
            subagent_slug=run.subagent_slug,
            pending_approvals=list(pending_approvals or []),
            usage=cls._build_usage(run),
            cancel_requested_at=run.cancel_requested_at,
            queued_at=run.queued_at,
            first_started_at=run.first_started_at,
            finished_at=run.finished_at,
            created_at=run.created_at,
            updated_at=run.updated_at,
        )

    @staticmethod
    def _to_tool_call_response(
        tc: RunToolCallEntity,
        *,
        projection_helper: ToolCallProjectionHelper | None = None,
        run: RunEntity | None = None,
    ) -> RunToolCallDetailResponse:
        duration_ms: int | None = None
        if tc.started_at is not None and tc.finished_at is not None:
            duration_ms = max(0, int((tc.finished_at - tc.started_at).total_seconds() * 1000))
        outcome_dict = dict(tc.outcome) if tc.outcome is not None else None
        if outcome_dict is not None:
            # 规范化历史/新落库 outcome，确保 summary 恒为 str，避免前端 .trim() 报 TypeError
            if not isinstance(outcome_dict.get("summary"), str):
                raw_msg = outcome_dict.get("message")
                if isinstance(raw_msg, str):
                    outcome_dict["summary"] = raw_msg
                elif outcome_dict.get("code") == "knowledge_search_ok":
                    data = outcome_dict.get("data")
                    hits = data.get("hits") if isinstance(data, dict) else None
                    if isinstance(hits, list):
                        outcome_dict["summary"] = f"已完成知识库检索（命中 {len(hits)} 条片段）。"
                    else:
                        outcome_dict["summary"] = "已完成知识库检索。"
                else:
                    outcome_dict["summary"] = ""
            outcome_dict.setdefault("formatted_results", [])

        raw_safe_error = getattr(tc, "safe_error_code", None)
        if not raw_safe_error and outcome_dict is not None:
            raw_safe_error = outcome_dict.get("safe_error_code")
        safe_error_code = str(raw_safe_error) if raw_safe_error else None

        helper = projection_helper or ToolCallProjectionHelper()
        arguments = (
            dict(outcome_dict["arguments"])
            if outcome_dict is not None and isinstance(outcome_dict.get("arguments"), dict)
            else {}
        )
        card = helper.build_projection_for_call(tc, arguments=arguments, run=run)
        fallback_summary = (
            outcome_dict["summary"] if outcome_dict and outcome_dict["summary"] else None
        )

        return RunToolCallDetailResponse(
            id=tc.id,
            run_id=tc.run_id,
            session_id=tc.session_id,
            tool_call_id=tc.tool_call_id,
            ordinal=tc.ordinal,
            round_no=tc.round,
            tool_id=tc.tool_id,
            tool_kind=tc.tool_kind,
            model_name=tc.model_name,
            display_name=card.display_name or tc.model_name,
            business_summary=card.business_summary or fallback_summary,
            formatted_arguments=[a.model_dump() for a in card.formatted_arguments],
            hidden_argument_count=card.hidden_argument_count,
            artifacts=[],
            execution_epoch=tc.execution_epoch,
            status=tc.status,
            requires_approval=tc.requires_approval,
            approval_decision=tc.approval_decision,
            approval_decided_at=tc.approval_decided_at,
            outcome=outcome_dict,
            safe_sandbox_projection=card.safe_sandbox_projection,
            safe_skill_projection=(
                dict(tc.safe_skill_projection) if tc.safe_skill_projection is not None else None
            ),
            safe_error_code=safe_error_code,
            duration_ms=duration_ms,
            truncated=bool(outcome_dict.get("truncated", False)) if outcome_dict else False,
            round=tc.round,
            started_at=tc.started_at,
            finished_at=tc.finished_at,
        )
