"""子智能体任务状态投影服务（对应 SubagentProjectionService.java）。"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from run.entity.run_entity import RunEntity
    from run.repository.run_repository import (
        RunInputRequestRepository,
        RunRepository,
        RunToolCallRepository,
    )


@dataclass(frozen=True, slots=True)
class SubagentProjectionBundle:
    """父 Run 下的子任务投影及聚合的待输入、待审批清单。"""

    subagent_tasks: list[dict[str, Any]] = field(default_factory=list)
    pending_subagent_inputs: list[dict[str, Any]] = field(default_factory=list)
    pending_subagent_approvals: list[dict[str, Any]] = field(default_factory=list)


class SubagentProjectionService:
    """将子 Run 实体聚合转换为前端展示所需的子任务状态投影与待办聚合。"""

    def __init__(
        self,
        run_repository: RunRepository | None = None,
        *,
        input_request_repository: RunInputRequestRepository | None = None,
        tool_call_repository: RunToolCallRepository | None = None,
    ) -> None:
        self._run_repository = run_repository
        self._input_request_repository = input_request_repository
        self._tool_call_repository = tool_call_repository

    @staticmethod
    def build_projection(
        child_run: RunEntity,
        *,
        summary: str | None = None,
    ) -> dict[str, Any]:
        """构建单个子 Run 的状态投影字典。"""
        return {
            "run_id": child_run.id,
            "parent_run_id": child_run.parent_run_id,
            "parent_tool_call_id": child_run.parent_tool_call_id,
            "subagent_slug": child_run.subagent_slug,
            "status": child_run.status,
            "depth": child_run.depth,
            "summary": summary,
            "safe_error_code": child_run.safe_error_code,
            "started_at": (
                child_run.first_started_at.isoformat()
                if child_run.first_started_at is not None
                else None
            ),
            "finished_at": (
                child_run.finished_at.isoformat() if child_run.finished_at is not None else None
            ),
        }

    async def list_projections_for_parent(self, parent_run_id: str) -> list[dict[str, Any]]:
        """查询指定父 Run 下全部子任务的最新状态投影。"""
        if self._run_repository is None:
            return []
        children = await self._run_repository.list_by_parent_run_id(parent_run_id)
        return [self.build_projection(child) for child in children]

    async def project_for_parent_run(self, parent_run_id: str) -> SubagentProjectionBundle:
        """聚合父 Run 下全部子任务及其待输入、待审批请求（对应 SubagentProjectionService.projectForParentRun）。"""
        if self._run_repository is None:
            return SubagentProjectionBundle()
        children = await self._run_repository.list_by_parent_run_id(parent_run_id)
        tasks = [self.build_projection(child) for child in children]
        pending_inputs: list[dict[str, Any]] = []
        pending_approvals: list[dict[str, Any]] = []

        for child in children:
            if self._input_request_repository is not None and child.status == "waiting_for_input":
                for req in await self._input_request_repository.list_by_run(child.id):
                    if req.status == "pending":
                        pending_inputs.append(
                            {
                                "id": req.id,
                                "run_id": child.id,
                                "parent_run_id": parent_run_id,
                                "subagent_slug": child.subagent_slug,
                                "status": req.status,
                                "question_message_id": getattr(req, "question_message_id", None),
                                "created_at": req.created_at.isoformat() if req.created_at else None,
                            }
                        )
            if self._tool_call_repository is not None and child.status == "waiting_for_approval":
                for call in await self._tool_call_repository.list_by_run(child.id):
                    if call.status in ("pending_approval", "waiting_approval"):
                        pending_approvals.append(
                            {
                                "id": call.id,
                                "run_id": child.id,
                                "parent_run_id": parent_run_id,
                                "subagent_slug": child.subagent_slug,
                                "tool_call_id": call.tool_call_id,
                                "tool_id": call.tool_id,
                                "tool_kind": call.tool_kind,
                                "model_name": call.model_name,
                                "status": call.status,
                                "approved_payload_sha256": call.approved_payload_sha256,
                            }
                        )

        return SubagentProjectionBundle(
            subagent_tasks=tasks,
            pending_subagent_inputs=pending_inputs,
            pending_subagent_approvals=pending_approvals,
        )
