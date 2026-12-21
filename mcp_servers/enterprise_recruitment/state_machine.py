"""企业招聘系统集中式声明式状态机与跨实体审批级联工具。"""

from __future__ import annotations

import sqlite3
from collections.abc import Iterable
from dataclasses import dataclass

from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.vocab import (
    AGENCY_SETTLEMENT_STATUSES,
    APPLICATION_STAGES,
    APPROVAL_WORKFLOW_STATUSES,
    ASSESSMENT_STATUSES,
    BGC_STATUSES,
    CAMPUS_EVENT_STATUSES,
    INTERVIEW_STATUSES,
    OFFER_STATUSES,
    ONBOARDING_STATUSES,
    REFERRAL_BONUS_STATUSES,
    REQUISITION_STATUSES,
)


@dataclass(frozen=True)
class EntityStateMachine:
    """单实体声明式状态机定义。"""

    entity_type: str
    states: frozenset[str]
    transitions: dict[str, frozenset[str]]

    def __post_init__(self) -> None:
        missing = self.states - set(self.transitions.keys())
        if missing:
            raise ValueError(
                f"{self.entity_type} 状态机缺少状态转移定义: {sorted(missing)}"
            )
        extra = set(self.transitions.keys()) - self.states
        if extra:
            raise ValueError(
                f"{self.entity_type} 状态机包含未声明的源状态: {sorted(extra)}"
            )
        for src, targets in self.transitions.items():
            invalid_targets = targets - self.states
            if invalid_targets:
                raise ValueError(
                    f"{self.entity_type} 状态 {src} 包含未声明的目标状态: {sorted(invalid_targets)}"
                )

    def assert_state(
        self,
        current_state: str,
        allowed_states: Iterable[str],
        *,
        entity_id: str,
        action: str,
        message: str | None = None,
    ) -> None:
        """校验实体当前状态属于指定动作的前置允许状态集合。"""
        allowed = frozenset(allowed_states)
        if current_state in allowed:
            return
        allowed_sorted = sorted(allowed)
        msg = message or (
            f"{self.entity_type} {entity_id} 当前状态为 {current_state}，"
            f"动作 {action} 仅允许在 {allowed_sorted} 状态下执行。"
        )
        raise RecruitmentError(
            ErrorCode.INVALID_STATE_TRANSITION,
            msg,
            {
                "entity_type": self.entity_type,
                "entity_id": entity_id,
                "current_state": current_state,
                "target_state": None,
                "allowed_states": allowed_sorted,
                "action": action,
            },
        )

    def assert_transition(
        self,
        current_state: str,
        target_state: str,
        *,
        entity_id: str,
        action: str,
        allow_same: bool = False,
        message: str | None = None,
    ) -> None:
        """校验实体状态转移 current_state -> target_state 是否在合法转移表中。"""
        if allow_same and current_state == target_state and current_state in self.states:
            return
        allowed = self.transitions.get(current_state, frozenset())
        if target_state in allowed:
            return
        allowed_sorted = sorted(allowed)
        msg = message or (
            f"{self.entity_type} {entity_id} 不允许通过动作 {action} "
            f"从 {current_state} 转移到 {target_state}。"
        )
        raise RecruitmentError(
            ErrorCode.INVALID_STATE_TRANSITION,
            msg,
            {
                "entity_type": self.entity_type,
                "entity_id": entity_id,
                "current_state": current_state,
                "target_state": target_state,
                "allowed_states": allowed_sorted,
                "action": action,
            },
        )


REQUISITION_SM = EntityStateMachine(
    entity_type="requisition",
    states=frozenset(REQUISITION_STATUSES),
    transitions={
        "DRAFT": frozenset({"OPEN", "PENDING_APPROVAL", "CLOSED", "CANCELLED"}),
        "PENDING_APPROVAL": frozenset({"OPEN", "DRAFT", "CANCELLED", "CLOSED"}),
        "OPEN": frozenset({"FROZEN", "FILLED", "CLOSED"}),
        "FROZEN": frozenset({"OPEN", "CLOSED"}),
        "FILLED": frozenset(),
        "CLOSED": frozenset(),
        "CANCELLED": frozenset(),
    },
)

APPLICATION_SM = EntityStateMachine(
    entity_type="application",
    states=frozenset(APPLICATION_STAGES),
    transitions={
        "APPLIED": frozenset(
            {"SCREENING", "ASSESSMENT", "INTERVIEWING", "REJECTED", "WITHDRAWN"}
        ),
        "SCREENING": frozenset(
            {"ASSESSMENT", "INTERVIEWING", "REJECTED", "WITHDRAWN", "TALENT_POOLED"}
        ),
        "ASSESSMENT": frozenset({"INTERVIEWING", "REJECTED", "WITHDRAWN"}),
        "INTERVIEWING": frozenset(
            {
                "OFFER_DRAFT",
                "OFFER_EXTENDED",
                "REJECTED",
                "WITHDRAWN",
                "TALENT_POOLED",
            }
        ),
        "OFFER_DRAFT": frozenset({"OFFER_APPROVAL", "OFFER_EXTENDED", "WITHDRAWN"}),
        "OFFER_APPROVAL": frozenset({"OFFER_DRAFT", "OFFER_EXTENDED", "WITHDRAWN"}),
        "OFFER_EXTENDED": frozenset(
            {"NEGOTIATING", "OFFER_ACCEPTED", "OFFER_APPROVAL", "WITHDRAWN"}
        ),
        "NEGOTIATING": frozenset({"OFFER_APPROVAL", "WITHDRAWN"}),
        "OFFER_ACCEPTED": frozenset({"PRE_ONBOARDING", "WITHDRAWN"}),
        "PRE_ONBOARDING": frozenset({"ONBOARDED", "NO_SHOW", "WITHDRAWN"}),
        "REJECTED": frozenset({"TALENT_POOLED"}),
        "WITHDRAWN": frozenset({"TALENT_POOLED"}),
        "ONBOARDED": frozenset(),
        "NO_SHOW": frozenset(),
        "TALENT_POOLED": frozenset(),
    },
)

OFFER_SM = EntityStateMachine(
    entity_type="offer",
    states=frozenset(OFFER_STATUSES),
    transitions={
        "DRAFT": frozenset({"PENDING_APPROVAL", "SUPERSEDED", "REVOKED"}),
        "PENDING_APPROVAL": frozenset({"APPROVED", "DRAFT", "REVOKED"}),
        "APPROVED": frozenset({"EXTENDED", "REVOKED"}),
        "EXTENDED": frozenset(
            {
                "ACCEPTED",
                "NEGOTIATING",
                "DECLINED",
                "EXPIRED",
                "SUPERSEDED",
                "REVOKED",
            }
        ),
        "NEGOTIATING": frozenset({"SUPERSEDED", "REVOKED"}),
        "ACCEPTED": frozenset({"REVOKED"}),
        "DECLINED": frozenset(),
        "EXPIRED": frozenset(),
        "REVOKED": frozenset(),
        "SUPERSEDED": frozenset(),
    },
)

INTERVIEW_SM = EntityStateMachine(
    entity_type="interview",
    states=frozenset(INTERVIEW_STATUSES),
    transitions={
        "SCHEDULED": frozenset(
            {
                "CANDIDATE_CONFIRMED",
                "RESCHEDULE_REQUESTED",
                "COMPLETED",
                "CANCELLED",
                "CANDIDATE_NO_SHOW",
            }
        ),
        "CANDIDATE_CONFIRMED": frozenset(
            {
                "RESCHEDULE_REQUESTED",
                "SCHEDULED",
                "COMPLETED",
                "CANCELLED",
                "CANDIDATE_NO_SHOW",
            }
        ),
        "RESCHEDULE_REQUESTED": frozenset(
            {
                "SCHEDULED",
                "CANDIDATE_CONFIRMED",
                "COMPLETED",
                "CANCELLED",
                "CANDIDATE_NO_SHOW",
            }
        ),
        "COMPLETED": frozenset(),
        "CANCELLED": frozenset(),
        "CANDIDATE_NO_SHOW": frozenset(),
    },
)

ASSESSMENT_SM = EntityStateMachine(
    entity_type="assessment",
    states=frozenset(ASSESSMENT_STATUSES),
    transitions={
        "ASSIGNED": frozenset(
            {"IN_PROGRESS", "PASSED", "FAILED", "EXPIRED", "CHEATING_FLAGGED"}
        ),
        "IN_PROGRESS": frozenset({"PASSED", "FAILED", "EXPIRED", "CHEATING_FLAGGED"}),
        "PASSED": frozenset(),
        "FAILED": frozenset(),
        "EXPIRED": frozenset(),
        "CHEATING_FLAGGED": frozenset(),
    },
)

BACKGROUND_CHECK_SM = EntityStateMachine(
    entity_type="background_check",
    states=frozenset(BGC_STATUSES),
    transitions={
        "INITIATED": frozenset({"IN_PROGRESS", "GREEN", "YELLOW", "RED"}),
        "IN_PROGRESS": frozenset({"GREEN", "YELLOW", "RED"}),
        "YELLOW": frozenset({"YELLOW_WAIVED"}),
        "RED": frozenset({"APPEAL_PENDING"}),
        "APPEAL_PENDING": frozenset({"APPEAL_CLEARED", "RED"}),
        "GREEN": frozenset(),
        "YELLOW_WAIVED": frozenset(),
        "APPEAL_CLEARED": frozenset(),
    },
)

ONBOARDING_HANDOFF_SM = EntityStateMachine(
    entity_type="onboarding_handoff",
    states=frozenset(ONBOARDING_STATUSES),
    transitions={
        "PRE_ONBOARDING": frozenset({"READY", "ONBOARDED", "NO_SHOW", "WITHDRAWN"}),
        "READY": frozenset({"PRE_ONBOARDING", "ONBOARDED", "NO_SHOW", "WITHDRAWN"}),
        "ONBOARDED": frozenset({"PROBATION_EXITED"}),
        "NO_SHOW": frozenset(),
        "WITHDRAWN": frozenset(),
        "PROBATION_EXITED": frozenset(),
    },
)

APPROVAL_WORKFLOW_SM = EntityStateMachine(
    entity_type="approval_workflow",
    states=frozenset(APPROVAL_WORKFLOW_STATUSES),
    transitions={
        "PENDING": frozenset({"APPROVED", "REJECTED", "CANCELLED"}),
        "APPROVED": frozenset(),
        "REJECTED": frozenset(),
        "CANCELLED": frozenset(),
    },
)

AGENCY_SETTLEMENT_SM = EntityStateMachine(
    entity_type="agency_settlement",
    states=frozenset(AGENCY_SETTLEMENT_STATUSES),
    transitions={
        "LOCKED_IN_GUARANTEE": frozenset(
            {"ELIGIBLE", "PENDING_APPROVAL", "VOIDED_PROBATION_EXIT"}
        ),
        "ELIGIBLE": frozenset({"PAID", "PENDING_APPROVAL", "VOIDED_PROBATION_EXIT"}),
        "PENDING_APPROVAL": frozenset(
            {"APPROVED_FOR_PAYMENT", "LOCKED_IN_GUARANTEE", "VOIDED_PROBATION_EXIT"}
        ),
        "APPROVED_FOR_PAYMENT": frozenset({"PAID", "VOIDED_PROBATION_EXIT"}),
        "PAID": frozenset(),
        "VOIDED_PROBATION_EXIT": frozenset(),
    },
)

REFERRAL_BONUS_SM = EntityStateMachine(
    entity_type="referral_bonus",
    states=frozenset(REFERRAL_BONUS_STATUSES),
    transitions={
        "PENDING_ONBOARD": frozenset({"WAITING_PROBATION", "VOIDED"}),
        "WAITING_PROBATION": frozenset({"ELIGIBLE", "VOIDED"}),
        "ELIGIBLE": frozenset({"APPROVED", "VOIDED"}),
        "APPROVED": frozenset(),
        "INELIGIBLE_POLICY": frozenset(),
        "VOIDED": frozenset(),
    },
)

CAMPUS_EVENT_SM = EntityStateMachine(
    entity_type="campus_event",
    states=frozenset(CAMPUS_EVENT_STATUSES),
    transitions={
        "OPEN": frozenset({"IN_PROGRESS", "COMPLETED", "CANCELLED"}),
        "IN_PROGRESS": frozenset({"COMPLETED", "CANCELLED"}),
        "COMPLETED": frozenset(),
        "CANCELLED": frozenset(),
    },
)

STATE_MACHINES: dict[str, EntityStateMachine] = {
    sm.entity_type: sm
    for sm in (
        REQUISITION_SM,
        APPLICATION_SM,
        OFFER_SM,
        INTERVIEW_SM,
        ASSESSMENT_SM,
        BACKGROUND_CHECK_SM,
        ONBOARDING_HANDOFF_SM,
        APPROVAL_WORKFLOW_SM,
        AGENCY_SETTLEMENT_SM,
        REFERRAL_BONUS_SM,
        CAMPUS_EVENT_SM,
    )
}


def get_state_machine(entity_type: str) -> EntityStateMachine:
    """按实体类型获取状态机实例。"""
    sm = STATE_MACHINES.get(entity_type)
    if sm is None:
        raise ValueError(f"未注册的状态机实体类型: {entity_type}")
    return sm


def assert_entity_state(
    entity_type: str,
    current_state: str,
    allowed_states: Iterable[str],
    *,
    entity_id: str,
    action: str,
    message: str | None = None,
) -> None:
    """校验实体当前状态属于允许的前置状态集合。"""
    get_state_machine(entity_type).assert_state(
        current_state,
        allowed_states,
        entity_id=entity_id,
        action=action,
        message=message,
    )


def assert_entity_transition(
    entity_type: str,
    current_state: str,
    target_state: str,
    *,
    entity_id: str,
    action: str,
    allow_same: bool = False,
    message: str | None = None,
) -> None:
    """校验实体状态转移是否在声明式转移表中合法。"""
    get_state_machine(entity_type).assert_transition(
        current_state,
        target_state,
        entity_id=entity_id,
        action=action,
        allow_same=allow_same,
        message=message,
    )


def cancel_pending_approvals_for_entity(
    conn: sqlite3.Connection,
    *,
    biz_types: tuple[str, ...],
    biz_id: str,
    clock_iso: str,
    reason: str,
) -> list[str]:
    """级联取消目标业务实体关联的全部 PENDING 审批单，并跳过其待审节点。"""
    if not biz_types:
        return []
    placeholders = ",".join("?" for _ in biz_types)
    rows = conn.execute(
        f"SELECT approval_id, status FROM approval_workflows "
        f"WHERE biz_type IN ({placeholders}) AND biz_id = ? AND status = 'PENDING' "
        f"ORDER BY approval_id ASC",
        [*biz_types, biz_id],
    ).fetchall()
    cancelled_ids: list[str] = []
    for row in rows:
        approval_id = str(row["approval_id"])
        assert_entity_transition(
            "approval_workflow",
            str(row["status"]),
            "CANCELLED",
            entity_id=approval_id,
            action="CASCADE_CANCEL",
        )
        conn.execute(
            "UPDATE approval_workflows SET status = 'CANCELLED', completed_at = ? "
            "WHERE approval_id = ?",
            (clock_iso, approval_id),
        )
        conn.execute(
            "UPDATE approval_nodes SET decision = 'SKIPPED', comment = ? "
            "WHERE approval_id = ? AND decision = 'PENDING'",
            (reason, approval_id),
        )
        cancelled_ids.append(approval_id)
    return cancelled_ids
