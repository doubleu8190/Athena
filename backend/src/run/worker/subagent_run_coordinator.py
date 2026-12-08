"""Subagent 子 Run 派发与汇聚协调器（对应 SubagentRunCoordinator.java）。"""

from __future__ import annotations

import asyncio
import time
from collections.abc import Awaitable, Callable
from typing import TYPE_CHECKING, Any

from access.model.access_models import ResourceAccessTarget
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from config.time_config import TimeConfig

from common.ids import Ids
from run.entity.run_entity import RunEntity
from run.service.subagent_projection_service import SubagentProjectionService

if TYPE_CHECKING:
    from access.service.access_policy_service import AccessPolicyService
    from message.repository.conversation_message_repository import ConversationMessageRepository
    from subagent.entity.subagent_entity import SubagentEntity
    from subagent.repository.subagent_repository import SubagentRepository

    from run.repository.run_repository import RunRepository
    from run.service.run_event_publisher import RunEventPublisher

_TERMINAL_STATUSES = frozenset({"completed", "failed", "cancelled"})


class SubagentRunCoordinator:
    """负责主 Run 通过 dispatch_subagent 派发子 Run、异步挂起/唤醒、级联取消、派发限流与结果汇聚。"""

    MAX_SUBAGENT_DEPTH = 1
    MAX_ROUND_DISPATCHES = 4
    MAX_TOTAL_DISPATCHES = 12
    DEFAULT_TIMEOUT_SECONDS = 120.0
    POLL_INTERVAL_SECONDS = 0.2

    def __init__(
        self,
        run_repository: RunRepository,
        subagent_repository: SubagentRepository,
        conversation_message_repository: ConversationMessageRepository | None = None,
        access_policy_service: AccessPolicyService | None = None,
        event_publisher: RunEventPublisher | None = None,
        projection_service: SubagentProjectionService | None = None,
    ) -> None:
        self._run_repository = run_repository
        self._subagent_repository = subagent_repository
        self._conv_msg_repository = conversation_message_repository
        self._access_policy = access_policy_service
        self._event_publisher = event_publisher
        self._projection = projection_service or SubagentProjectionService(run_repository)

    async def dispatch_subagent(
        self,
        *,
        parent_run: RunEntity,
        tool_call_id: str,
        slug: str,
        task: str,
        should_cancel: Callable[[], Awaitable[bool]] | None = None,
        await_completion: bool = True,
        timeout_seconds: float | None = None,
        round_dispatches: int = 0,
        total_dispatches: int | None = None,
    ) -> dict[str, Any]:
        """校验深度、派发上限与权限后派发子 Run，支持异步挂起或按需等待完成。"""
        parent_depth = parent_run.depth or 0
        if parent_depth >= self.MAX_SUBAGENT_DEPTH:
            return {
                "status": "error",
                "code": "subagent_max_depth_exceeded",
                "message": "子智能体禁止嵌套委派。",
            }

        if round_dispatches >= self.MAX_ROUND_DISPATCHES:
            return {
                "status": "error",
                "code": "subagent_round_dispatch_limit_exceeded",
                "message": "单轮子智能体派发次数已达上限。",
            }

        existing_total = total_dispatches
        if existing_total is None and hasattr(self._run_repository, "list_by_parent_run_id"):
            existing_children = await self._run_repository.list_by_parent_run_id(parent_run.id)
            existing_total = len(existing_children)
        if (existing_total or 0) >= self.MAX_TOTAL_DISPATCHES:
            return {
                "status": "error",
                "code": "subagent_total_dispatch_limit_exceeded",
                "message": "当前会话主任务的子智能体总派发次数已达上限。",
            }

        subagent = await self._find_visible_subagent(parent_run.owner_id, slug)
        if subagent is None:
            return {
                "status": "error",
                "code": "subagent_not_found",
                "message": f"未找到可用的子智能体：{slug}",
            }

        now = TimeConfig.utc_now()
        child_run = RunEntity(
            id=Ids.new_id("run"),
            session_id=parent_run.session_id,
            owner_id=parent_run.owner_id,
            status="queued",
            # 继承父 Run 的 trigger_message_id 与 context_cutoff_sequence，满足 runs 表非空约束
            trigger_message_id=parent_run.trigger_message_id,
            context_cutoff_sequence=parent_run.context_cutoff_sequence,
            execution_epoch=1,
            event_sequence=0,
            llm_request_count=0,
            model_config_version_id=subagent.model_profile_id or parent_run.model_config_version_id,
            # 继承父 Run 的模型快照与提示词/压缩策略版本，满足 runs 表非空与版本一致性约束
            model_snapshot_json=(
                dict(parent_run.model_snapshot_json)
                if isinstance(parent_run.model_snapshot_json, dict)
                else {}
            ),
            main_prompt_version_id=parent_run.main_prompt_version_id,
            compression_policy_version_id=parent_run.compression_policy_version_id,
            compression_prompt_version_id=parent_run.compression_prompt_version_id,
            depth=parent_depth + 1,
            parent_run_id=parent_run.id,
            root_run_id=parent_run.root_run_id or parent_run.id,
            parent_tool_call_id=tool_call_id,
            subagent_slug=subagent.slug,
            input_file_ids=list(parent_run.input_file_ids or []),
            knowledge_base_ids=(
                list(parent_run.knowledge_base_ids)
                if parent_run.knowledge_base_ids is not None
                else None
            ),
            skill_snapshot={
                "subagent_system_prompt": subagent.system_prompt,
                "allowed_tool_ids": list(subagent.allowed_tool_ids or []),
                "task": task,
                "max_rounds": getattr(subagent, "max_rounds", None)
                or getattr(subagent, "max_llm_requests", None),
            },
            queued_at=now,
            created_at=now,
            updated_at=now,
        )
        if hasattr(child_run, "subagent_profile_id"):
            child_run.subagent_profile_id = subagent.id
        if hasattr(child_run, "subagent_name"):
            child_run.subagent_name = subagent.name
        if hasattr(child_run, "subagent_system_prompt"):
            child_run.subagent_system_prompt = subagent.system_prompt

        await self._run_repository.insert(child_run)

        if self._event_publisher is not None:
            await self._event_publisher.publish_persisted(
                parent_run.id,
                parent_run.session_id,
                "subagent_dispatched",
                {
                    "child_run_id": child_run.id,
                    "subagent_slug": subagent.slug,
                    "tool_call_id": tool_call_id,
                },
            )

        if not await_completion:
            return {
                "status": "ok",
                "code": "subagent_queued",
                "child_run_id": child_run.id,
                "projection": self._projection.build_projection(child_run),
            }

        raw_timeout = getattr(subagent, "timeout_seconds", None)
        effective_timeout = (
            float(timeout_seconds)
            if timeout_seconds is not None
            else float(raw_timeout or self.DEFAULT_TIMEOUT_SECONDS)
        )
        deadline = time.monotonic() + effective_timeout

        while True:
            if should_cancel is not None and await should_cancel():
                await self._cancel_child_run(child_run.id)
                return {
                    "status": "error",
                    "code": "run_cancelled",
                    "message": "父任务已取消，子智能体执行中止。",
                    "child_run_id": child_run.id,
                }

            latest = await self._run_repository.select_by_id(child_run.id)
            if latest is None:
                return {
                    "status": "error",
                    "code": "subagent_not_found",
                    "message": "子任务状态丢失。",
                    "child_run_id": child_run.id,
                }

            if latest.status == "completed":
                answer = await self._extract_child_answer(latest)
                return {
                    "status": "ok",
                    "code": "subagent_completed",
                    "text": answer,
                    "child_run_id": latest.id,
                    "projection": self._projection.build_projection(latest, summary=answer[:200]),
                }

            if latest.status in {"failed", "cancelled"}:
                return {
                    "status": "error",
                    "code": latest.safe_error_code or f"subagent_{latest.status}",
                    "message": f"子智能体执行{latest.status}。",
                    "child_run_id": latest.id,
                    "projection": self._projection.build_projection(latest),
                }

            if time.monotonic() >= deadline:
                latest.status = "failed"
                latest.safe_error_code = "subagent_timeout"
                latest.finished_at = TimeConfig.utc_now()
                latest.updated_at = latest.finished_at
                await self._run_repository.update_entity(latest)
                return {
                    "status": "error",
                    "code": "subagent_timeout",
                    "message": "子智能体执行超时。",
                    "child_run_id": latest.id,
                    "projection": self._projection.build_projection(latest),
                }

            await asyncio.sleep(self.POLL_INTERVAL_SECONDS)

    async def suspend_parent_for_subagents(self, parent_run: RunEntity) -> None:
        """将父 Run 挂起为 waiting_for_subagents 并释放 Worker 租约（对应异步子 Agent 挂起模型）。"""
        now = TimeConfig.utc_now()
        parent_run.status = "waiting_for_subagents"
        parent_run.worker_id = None
        parent_run.lease_expires_at = None
        parent_run.updated_at = now
        await self._run_repository.update_entity(parent_run)
        if self._event_publisher is not None:
            await self._event_publisher.publish_persisted(
                parent_run.id,
                parent_run.session_id,
                "subagent_status_changed",
                {"status": "waiting_for_subagents"},
            )

    async def notify_parent_subagent_status_changed(self, child_run: RunEntity) -> None:
        """子 Run 状态变更或进入终态时通知父 Run，并在全部子 Run 结束后唤醒父 Run。"""
        if not child_run.parent_run_id:
            return
        if self._event_publisher is not None:
            await self._event_publisher.publish_persisted(
                child_run.parent_run_id,
                child_run.session_id,
                "subagent_status_changed",
                {
                    "child_run_id": child_run.id,
                    "subagent_slug": child_run.subagent_slug,
                    "status": child_run.status,
                },
            )
        if child_run.status in _TERMINAL_STATUSES:
            await self.reconcile_waiting_parent(child_run.parent_run_id)

    async def reconcile_waiting_parent(self, parent_run_id: str) -> bool:
        """检查 waiting_for_subagents 状态的父 Run，若全部子 Run 均达终态则重新入队唤醒。"""
        parent = await self._run_repository.select_by_id(parent_run_id)
        if parent is None or parent.status != "waiting_for_subagents":
            return False
        if not hasattr(self._run_repository, "list_by_parent_run_id"):
            return False
        children = await self._run_repository.list_by_parent_run_id(parent_run_id)
        if not children or any(c.status not in _TERMINAL_STATUSES for c in children):
            return False

        now = TimeConfig.utc_now()
        parent.status = "queued"
        parent.worker_id = None
        parent.lease_expires_at = None
        parent.queued_at = now
        parent.updated_at = now
        await self._run_repository.update_entity(parent)
        if self._event_publisher is not None:
            await self._event_publisher.publish_persisted(
                parent.id,
                parent.session_id,
                "subagents_resumed",
                {"completed_children": len(children)},
            )
        return True

    async def cascade_cancel_children(self, parent_run_id: str) -> int:
        """父 Run 取消时级联取消全部未终态子 Run。"""
        if not hasattr(self._run_repository, "list_by_parent_run_id"):
            return 0
        children = await self._run_repository.list_by_parent_run_id(parent_run_id)
        cancelled = 0
        for child in children:
            if child.status not in _TERMINAL_STATUSES:
                await self._cancel_child_run(child.id)
                cancelled += 1
        return cancelled

    async def _find_visible_subagent(self, owner_id: str, slug: str) -> SubagentEntity | None:
        candidates = await self._subagent_repository.list_active(enabled_only=True)
        for sa in candidates:
            if sa.slug != slug:
                continue
            sa_owner = getattr(sa, "owner_id", None) or getattr(sa, "created_by", None)
            if self._access_policy is not None:
                allowed = await self._access_policy.can_read(
                    owner_id,
                    ResourceAccessTarget(
                        resource_type=ResourceType.SUBAGENT,
                        resource_id=sa.id,
                        visibility_scope=VisibilityScope(sa.visibility_scope),
                        owner_id=sa_owner,
                        owner_department_id=sa.owner_department_id,
                    ),
                )
                if not allowed:
                    continue
            elif sa_owner != owner_id and sa.visibility_scope != VisibilityScope.COMPANY.value:
                continue
            return sa
        return None

    async def _cancel_child_run(self, child_run_id: str) -> None:
        latest = await self._run_repository.select_by_id(child_run_id)
        if latest is None or latest.status in _TERMINAL_STATUSES:
            return
        now = TimeConfig.utc_now()
        latest.cancel_requested_at = latest.cancel_requested_at or now
        latest.status = "cancelled"
        latest.safe_error_code = "run_cancelled"
        latest.finished_at = now
        latest.updated_at = now
        await self._run_repository.update_entity(latest)

    async def _extract_child_answer(self, child_run: RunEntity) -> str:
        msg_id = getattr(child_run, "assistant_message_id", None) or getattr(
            child_run, "report_message_id", None
        )
        if self._conv_msg_repository is None or not msg_id:
            return ""
        msg = await self._conv_msg_repository.select_by_id(msg_id)
        if msg is None:
            return ""
        return "".join(
            str(p.get("text", ""))
            for p in (msg.parts or [])
            if isinstance(p, dict) and p.get("type") == "text"
        )
