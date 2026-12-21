"""部门 HC 预算、招聘需求全生命周期与多级审批引擎服务。"""

from __future__ import annotations

import json
import sqlite3
from typing import Any

from mcp_servers.enterprise_recruitment.auth import (
    OperatorContext,
    assert_department_scope,
    assert_sod_for_approval,
    get_subtree_department_ids,
)
from mcp_servers.enterprise_recruitment.db import RecruitmentDB, next_entity_id
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services import (
    execute_read_tool,
    execute_write_tool,
    find_employee_by_role,
    is_department_frozen,
    optional_enum,
    optional_enum_list,
    optional_fiscal_quarter,
    require_enum,
    resolve_city_tier,
    resolve_dept_vp,
)
from mcp_servers.enterprise_recruitment.state_machine import (
    assert_entity_state,
    assert_entity_transition,
    cancel_pending_approvals_for_entity,
)
from mcp_servers.enterprise_recruitment.vocab import (
    APPROVAL_BIZ_TYPES,
    APPROVAL_DECISION_FILTERS,
    HC_TYPES,
    INTERVIEW_ROUND_TYPES,
    JOB_FAMILIES,
    LEVELS,
    PRIORITIES,
    RECRUITMENT_TYPES,
    REQUISITION_ACTIONS,
    REQUISITION_STATUSES,
)

HIGH_LEVELS = frozenset({"P8", "P9", "M2", "M3"})


def create_approval_workflow(
    conn: sqlite3.Connection,
    *,
    biz_type: str,
    biz_id: str,
    requester_id: str,
    department_id: str,
    role_chain: list[str],
    payload: dict[str, Any],
    clock_iso: str,
) -> dict[str, Any]:
    """按给定审批角色链创建多级串行审批单及全部节点。"""
    approval_id = next_entity_id(
        conn, "approval_workflows", "approval_id", "APR-2026-", width=4
    )
    conn.execute(
        "INSERT INTO approval_workflows "
        "(approval_id, biz_type, biz_id, requester_id, status, current_step_no, total_steps, payload_json, created_at, completed_at) "
        "VALUES (?, ?, ?, ?, 'PENDING', 1, ?, ?, ?, NULL)",
        (
            approval_id,
            biz_type,
            biz_id,
            requester_id,
            len(role_chain),
            json.dumps(payload, ensure_ascii=False),
            clock_iso,
        ),
    )
    nodes: list[dict[str, Any]] = []
    for idx, role in enumerate(role_chain, start=1):
        assignee_id = (
            resolve_dept_vp(conn, department_id)
            if role == "DEPT_VP"
            else find_employee_by_role(conn, role)
        )
        node_id = next_entity_id(
            conn, "approval_nodes", "node_id", "NOD-2026-", width=4
        )
        conn.execute(
            "INSERT INTO approval_nodes "
            "(node_id, approval_id, step_no, approver_role, assignee_id, decision, comment, decided_at, decided_by) "
            "VALUES (?, ?, ?, ?, ?, 'PENDING', NULL, NULL, NULL)",
            (node_id, approval_id, idx, role, assignee_id),
        )
        nodes.append(
            {
                "node_id": node_id,
                "step_no": idx,
                "approver_role": role,
                "assignee_id": assignee_id,
                "decision": "PENDING",
            }
        )
    return {
        "approval_id": approval_id,
        "biz_type": biz_type,
        "biz_id": biz_id,
        "status": "PENDING",
        "current_step_no": 1,
        "total_steps": len(role_chain),
        "nodes": nodes,
    }


def _apply_approval_outcome(
    conn: sqlite3.Connection,
    *,
    wf: sqlite3.Row,
    approved: bool,
    clock_iso: str,
) -> dict[str, Any]:
    """终审通过或驳回时同步更新关联业务实体状态。"""
    biz_type = wf["biz_type"]
    biz_id = wf["biz_id"]
    if biz_type == "REQ_INCREMENTAL":
        req = conn.execute(
            "SELECT status FROM requisitions WHERE req_id = ?", (biz_id,)
        ).fetchone()
        if req is None:
            raise RecruitmentError(
                ErrorCode.NOT_FOUND, f"审批关联的招聘需求 {biz_id} 不存在。"
            )
        target_status = "OPEN" if approved else "DRAFT"
        assert_entity_transition(
            "requisition",
            str(req["status"]),
            target_status,
            entity_id=biz_id,
            action="APPROVAL_OUTCOME",
        )
        if approved:
            conn.execute(
                "UPDATE requisitions SET status = 'OPEN', opened_at = COALESCE(opened_at, ?), updated_at = ? "
                "WHERE req_id = ?",
                (clock_iso, clock_iso, biz_id),
            )
            return {
                "entity_type": "requisition",
                "entity_id": biz_id,
                "new_status": "OPEN",
            }
        conn.execute(
            "UPDATE requisitions SET status = 'DRAFT', updated_at = ? WHERE req_id = ?",
            (clock_iso, biz_id),
        )
        return {
            "entity_type": "requisition",
            "entity_id": biz_id,
            "new_status": "DRAFT",
        }

    if biz_type == "OFFER_APPROVAL":
        offer = conn.execute(
            "SELECT application_id, status FROM offers WHERE offer_id = ?", (biz_id,)
        ).fetchone()
        if offer is None:
            raise RecruitmentError(
                ErrorCode.NOT_FOUND, f"审批关联的 Offer {biz_id} 不存在。"
            )
        target_status = "APPROVED" if approved else "DRAFT"
        assert_entity_transition(
            "offer",
            str(offer["status"]),
            target_status,
            entity_id=biz_id,
            action="APPROVAL_OUTCOME",
        )
        if approved:
            conn.execute(
                "UPDATE offers SET status = 'APPROVED' WHERE offer_id = ?", (biz_id,)
            )
            return {
                "entity_type": "offer",
                "entity_id": biz_id,
                "new_status": "APPROVED",
            }
        app = conn.execute(
            "SELECT stage FROM applications WHERE application_id = ?",
            (offer["application_id"],),
        ).fetchone()
        if app is not None:
            assert_entity_transition(
                "application",
                str(app["stage"]),
                "OFFER_DRAFT",
                entity_id=str(offer["application_id"]),
                action="APPROVAL_REJECT_OUTCOME",
            )
        conn.execute("UPDATE offers SET status = 'DRAFT' WHERE offer_id = ?", (biz_id,))
        if app is not None:
            conn.execute(
                "UPDATE applications SET stage = 'OFFER_DRAFT', updated_at = ? WHERE application_id = ?",
                (clock_iso, offer["application_id"]),
            )
        return {"entity_type": "offer", "entity_id": biz_id, "new_status": "DRAFT"}

    if biz_type == "BGC_YELLOW_WAIVER":
        bgc = conn.execute(
            "SELECT status FROM background_checks WHERE bgc_id = ?", (biz_id,)
        ).fetchone()
        if bgc is None:
            raise RecruitmentError(
                ErrorCode.NOT_FOUND, f"审批关联的背调记录 {biz_id} 不存在。"
            )
        if approved:
            assert_entity_transition(
                "background_check",
                str(bgc["status"]),
                "YELLOW_WAIVED",
                entity_id=biz_id,
                action="APPROVAL_OUTCOME",
            )
            conn.execute(
                "UPDATE background_checks SET status = 'YELLOW_WAIVED' WHERE bgc_id = ?",
                (biz_id,),
            )
            return {
                "entity_type": "background_check",
                "entity_id": biz_id,
                "new_status": "YELLOW_WAIVED",
            }
        assert_entity_state(
            "background_check",
            str(bgc["status"]),
            ("YELLOW",),
            entity_id=biz_id,
            action="APPROVAL_REJECT_OUTCOME",
        )
        return {
            "entity_type": "background_check",
            "entity_id": biz_id,
            "new_status": "YELLOW",
        }

    if biz_type == "AGENCY_EXCEPTION":
        stl = conn.execute(
            "SELECT status FROM agency_settlements WHERE settlement_id = ?", (biz_id,)
        ).fetchone()
        if stl is None:
            raise RecruitmentError(
                ErrorCode.NOT_FOUND, f"审批关联的猎头结算单 {biz_id} 不存在。"
            )
        new_status = "APPROVED_FOR_PAYMENT" if approved else "LOCKED_IN_GUARANTEE"
        assert_entity_transition(
            "agency_settlement",
            str(stl["status"]),
            new_status,
            entity_id=biz_id,
            action="APPROVAL_OUTCOME",
        )
        conn.execute(
            "UPDATE agency_settlements SET status = ?, updated_at = ? WHERE settlement_id = ?",
            (new_status, clock_iso, biz_id),
        )
        return {
            "entity_type": "agency_settlement",
            "entity_id": biz_id,
            "new_status": new_status,
        }

    return {
        "entity_type": biz_type,
        "entity_id": biz_id,
        "new_status": "APPROVED" if approved else "REJECTED",
    }


def _format_requisition(row: sqlite3.Row) -> dict[str, Any]:
    d = dict(row)
    d["hc_available"] = max(
        0, int(d["hc_total"]) - int(d["hc_reserved"]) - int(d["hc_filled"])
    )
    d["assessment_required"] = bool(d["assessment_required"])
    d["required_interview_rounds"] = json.loads(d.pop("required_interview_rounds_json"))
    d["interviewer_pool"] = json.loads(d.pop("interviewer_pool_json"))
    d["channels"] = json.loads(d.pop("channels_json"))
    return d


class RequisitionService:
    """招聘需求、部门预算与多级审批领域服务。"""

    def __init__(self, db: RecruitmentDB, *, bound_operator: str | None = None) -> None:
        self._db = db
        self._bound_operator = bound_operator

    def rec_list_requisitions(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        status: str | None = None,
        recruitment_type: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        status = optional_enum(status, REQUISITION_STATUSES, "status")
        recruitment_type = optional_enum(
            recruitment_type, RECRUITMENT_TYPES, "recruitment_type"
        )

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            where: list[str] = []
            params: list[Any] = []
            if department_id:
                sub = get_subtree_department_ids(conn, frozenset({department_id}))
                placeholders = ",".join("?" for _ in sub)
                where.append(f"department_id IN ({placeholders})")
                params.extend(sorted(sub))
            if status:
                where.append("status = ?")
                params.append(status)
            if recruitment_type:
                where.append("recruitment_type = ?")
                params.append(recruitment_type)
            clause = f"WHERE {' AND '.join(where)}" if where else ""
            total = int(
                conn.execute(
                    f"SELECT COUNT(*) FROM requisitions {clause}", params
                ).fetchone()[0]
            )
            rows = conn.execute(
                f"SELECT * FROM requisitions {clause} ORDER BY req_id ASC LIMIT ? OFFSET ?",
                [*params, limit, offset],
            ).fetchall()
            return {
                "items": [_format_requisition(r) for r in rows],
                "total": total,
                "limit": limit,
                "offset": offset,
            }

        return execute_read_tool(
            self._db,
            profile="recruiter",
            tool_name="rec_list_requisitions",
            operator_id=operator_id,
            allowed_roles=("HR_RECRUITER", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            entity_type="requisition",
            entity_id=department_id or "ALL",
            handler=_run,
        )

    def hm_get_department_hc_overview(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        fiscal_quarter: str | None = None,
    ) -> dict[str, Any]:
        fiscal_quarter = optional_fiscal_quarter(fiscal_quarter)

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            if department_id:
                assert_department_scope(conn, op, department_id)
                target_depts = get_subtree_department_ids(
                    conn, frozenset({department_id})
                )
            else:
                target_depts = get_subtree_department_ids(
                    conn, op.managed_department_ids
                )
                if not target_depts:
                    raise RecruitmentError(
                        ErrorCode.DEPARTMENT_SCOPE_DENIED,
                        f"员工 {op.employee_id} 未配置管辖部门。",
                    )

            placeholders = ",".join("?" for _ in target_depts)
            params: list[Any] = sorted(target_depts)
            q_clause = ""
            if fiscal_quarter:
                q_clause = " AND fiscal_quarter = ?"
                params.append(fiscal_quarter)

            budget_rows = conn.execute(
                f"SELECT * FROM headcount_budgets WHERE department_id IN ({placeholders}){q_clause} "
                "ORDER BY department_id ASC",
                params,
            ).fetchall()

            req_rows = conn.execute(
                f"SELECT department_id, SUM(hc_total) AS total_req_hc, SUM(hc_reserved) AS reserved_hc, "
                f"SUM(hc_filled) AS filled_hc FROM requisitions "
                f"WHERE department_id IN ({placeholders}) AND status NOT IN ('CLOSED', 'CANCELLED') "
                f"GROUP BY department_id",
                sorted(target_depts),
            ).fetchall()
            req_map = {r["department_id"]: dict(r) for r in req_rows}

            items = []
            for b in budget_rows:
                bd = dict(b)
                bd["is_frozen"] = bool(bd["is_frozen"])
                bd["remaining_budget_hc"] = max(
                    0, int(bd["approved_hc"]) - int(bd["allocated_hc"])
                )
                rm = req_map.get(bd["department_id"], {})
                bd["active_req_reserved_hc"] = int(rm.get("reserved_hc") or 0)
                bd["active_req_filled_hc"] = int(rm.get("filled_hc") or 0)
                items.append(bd)
            return {"items": items, "total": len(items)}

        return execute_read_tool(
            self._db,
            profile="hiring_manager",
            tool_name="hm_get_department_hc_overview",
            operator_id=operator_id,
            allowed_roles=("HIRING_MANAGER", "DEPT_VP", "HR_LEAD", "HRD", "CFO"),
            bound_operator=self._bound_operator,
            entity_type="headcount_budget",
            entity_id=department_id or "MANAGED",
            handler=_run,
        )

    def hm_create_or_update_requisition(
        self,
        *,
        operator_id: str,
        action: str,
        req_id: str | None = None,
        department_id: str | None = None,
        job_title: str | None = None,
        job_family: str | None = None,
        level: str | None = None,
        hc_type: str = "PLANNED",
        hc_total: int = 1,
        city: str = "上海",
        recruitment_type: str = "SOCIAL",
        priority: str = "P1_HIGH",
        assessment_required: bool = False,
        assessment_pass_score: float | None = None,
        required_interview_rounds: list[str] | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, REQUISITION_ACTIONS, "action")
        required_interview_rounds = optional_enum_list(
            required_interview_rounds,
            INTERVIEW_ROUND_TYPES,
            "required_interview_rounds",
        )

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            nonlocal job_family, level, hc_type, recruitment_type, priority
            if act == "CREATE":
                if not department_id or not job_title or not job_family or not level:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        "CREATE 需求须提供 department_id、job_title、job_family 与 level。",
                    )
                assert_department_scope(conn, op, department_id)
                if is_department_frozen(conn, department_id):
                    raise RecruitmentError(
                        ErrorCode.DEPARTMENT_HC_FROZEN,
                        f"部门 {department_id} 当前季度预算已冻结，禁止新建招聘需求。",
                        {"department_id": department_id},
                    )
                if hc_total < 1:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER, "hc_total 必须大于等于 1。"
                    )
                job_family = require_enum(job_family, JOB_FAMILIES, "job_family")
                level = require_enum(level, LEVELS, "level")
                hc_type = require_enum(hc_type, HC_TYPES, "hc_type")
                recruitment_type = require_enum(
                    recruitment_type, RECRUITMENT_TYPES, "recruitment_type"
                )
                priority = require_enum(priority, PRIORITIES, "priority")

                budget = conn.execute(
                    "SELECT * FROM headcount_budgets WHERE department_id = ? ORDER BY fiscal_quarter DESC LIMIT 1",
                    (department_id,),
                ).fetchone()
                remaining_budget = (
                    int(budget["approved_hc"]) - int(budget["allocated_hc"])
                    if budget is not None
                    else 0
                )
                needs_approval = (
                    hc_type == "INCREMENTAL"
                    or level in HIGH_LEVELS
                    or (hc_type == "PLANNED" and hc_total > remaining_budget)
                )
                effective_hc_type = (
                    "INCREMENTAL"
                    if (hc_type == "PLANNED" and hc_total > remaining_budget)
                    else hc_type
                )
                new_req_id = next_entity_id(
                    conn, "requisitions", "req_id", "REQ-2026-", width=3
                )
                status = "PENDING_APPROVAL" if needs_approval else "OPEN"
                opened_at = None if needs_approval else clock
                rounds = required_interview_rounds or (
                    ["TECH_1", "HM_FINAL", "HR_FINAL"]
                    if job_family in ("TECH", "HARDWARE")
                    else ["HM_FINAL", "HR_FINAL"]
                )
                city_tier = resolve_city_tier(city)
                pass_score = (
                    assessment_pass_score
                    if assessment_pass_score is not None
                    else (75.0 if assessment_required else None)
                )
                conn.execute(
                    "INSERT INTO requisitions "
                    "(req_id, department_id, job_title, job_family, level, recruitment_type, hc_type, "
                    "backfill_employee_id, city, city_tier, hc_total, hc_reserved, hc_filled, status, priority, "
                    "hiring_manager_id, recruiter_id, assessment_required, assessment_pass_score, "
                    "required_interview_rounds_json, interviewer_pool_json, channels_json, opened_at, closed_at, "
                    "created_at, updated_at) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, 0, 0, ?, ?, ?, 'QL0604', ?, ?, ?, ?, ?, ?, NULL, ?, ?)",
                    (
                        new_req_id,
                        department_id,
                        job_title,
                        job_family,
                        level,
                        recruitment_type,
                        effective_hc_type,
                        city,
                        city_tier,
                        hc_total,
                        status,
                        priority,
                        op.employee_id,
                        1 if assessment_required else 0,
                        pass_score,
                        json.dumps(rounds, ensure_ascii=False),
                        json.dumps([op.employee_id, "QL0604"], ensure_ascii=False),
                        json.dumps(
                            ["DIRECT", "JOB_BOARD", "REFERRAL", "AGENCY"],
                            ensure_ascii=False,
                        ),
                        opened_at,
                        clock,
                        clock,
                    ),
                )
                if (
                    budget is not None
                    and not needs_approval
                    and effective_hc_type == "PLANNED"
                ):
                    conn.execute(
                        "UPDATE headcount_budgets SET allocated_hc = allocated_hc + ? WHERE budget_id = ?",
                        (hc_total, budget["budget_id"]),
                    )

                approval_info = None
                if needs_approval:
                    approval_info = create_approval_workflow(
                        conn,
                        biz_type="REQ_INCREMENTAL",
                        biz_id=new_req_id,
                        requester_id=op.employee_id,
                        department_id=department_id,
                        role_chain=["DEPT_VP", "HRD", "CFO"],
                        payload={
                            "req_id": new_req_id,
                            "department_id": department_id,
                            "job_title": job_title,
                            "level": level,
                            "hc_type": effective_hc_type,
                            "hc_total": hc_total,
                            "remaining_budget_hc": remaining_budget,
                        },
                        clock_iso=clock,
                    )

                req_row = conn.execute(
                    "SELECT * FROM requisitions WHERE req_id = ?", (new_req_id,)
                ).fetchone()
                return (
                    {
                        "requisition": _format_requisition(req_row),
                        "approval": approval_info,
                    },
                    new_req_id,
                    None,
                    status,
                )

            if not req_id:
                raise RecruitmentError(
                    ErrorCode.INVALID_PARAMETER, f"action={act} 必须提供 req_id。"
                )
            row = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
            ).fetchone()
            if row is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND,
                    f"招聘需求 {req_id} 不存在。",
                    {"req_id": req_id},
                )
            assert_department_scope(conn, op, row["department_id"])
            old_status = str(row["status"])

            if act == "UPDATE":
                assert_entity_state(
                    "requisition",
                    old_status,
                    ("DRAFT", "OPEN"),
                    entity_id=req_id,
                    action="UPDATE",
                    message=f"需求 {req_id} 当前状态为 {old_status}，仅 DRAFT/OPEN 允许修订。",
                )
                new_title = job_title or row["job_title"]
                new_hc = hc_total if hc_total is not None else int(row["hc_total"])
                min_hc = int(row["hc_reserved"]) + int(row["hc_filled"])
                if new_hc < min_hc:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        f"需求 {req_id} 的 hc_total ({new_hc}) 不能小于已锁定与已入职人数之和 ({min_hc})。",
                        {
                            "req_id": req_id,
                            "hc_total": new_hc,
                            "hc_reserved": int(row["hc_reserved"]),
                            "hc_filled": int(row["hc_filled"]),
                        },
                    )
                new_rounds = (
                    json.dumps(required_interview_rounds, ensure_ascii=False)
                    if required_interview_rounds is not None
                    else row["required_interview_rounds_json"]
                )
                # 若原为 DRAFT 且属于增编/P8+，更新后重新提交审批
                approval_info = None
                new_status = old_status
                if old_status == "DRAFT":
                    if row["hc_type"] == "INCREMENTAL" or row["level"] in HIGH_LEVELS:
                        new_status = "PENDING_APPROVAL"
                        assert_entity_transition(
                            "requisition",
                            old_status,
                            new_status,
                            entity_id=req_id,
                            action="UPDATE",
                        )
                        approval_info = create_approval_workflow(
                            conn,
                            biz_type="REQ_INCREMENTAL",
                            biz_id=req_id,
                            requester_id=op.employee_id,
                            department_id=row["department_id"],
                            role_chain=["DEPT_VP", "HRD", "CFO"],
                            payload={
                                "req_id": req_id,
                                "job_title": new_title,
                                "hc_total": new_hc,
                                "resubmitted": True,
                            },
                            clock_iso=clock,
                        )
                    else:
                        new_status = "OPEN"
                        assert_entity_transition(
                            "requisition",
                            old_status,
                            new_status,
                            entity_id=req_id,
                            action="UPDATE",
                        )
                conn.execute(
                    "UPDATE requisitions SET job_title = ?, hc_total = ?, required_interview_rounds_json = ?, "
                    "status = ?, opened_at = CASE WHEN ? = 'OPEN' AND opened_at IS NULL THEN ? ELSE opened_at END, "
                    "updated_at = ? WHERE req_id = ?",
                    (
                        new_title,
                        new_hc,
                        new_rounds,
                        new_status,
                        new_status,
                        clock,
                        clock,
                        req_id,
                    ),
                )
                updated = conn.execute(
                    "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
                ).fetchone()
                return (
                    {
                        "requisition": _format_requisition(updated),
                        "approval": approval_info,
                    },
                    req_id,
                    old_status,
                    new_status,
                )

            if act == "FREEZE":
                assert_entity_transition(
                    "requisition",
                    old_status,
                    "FROZEN",
                    entity_id=req_id,
                    action="FREEZE",
                    message=f"仅 OPEN 状态需求允许冻结，当前状态为 {old_status}。",
                )
                conn.execute(
                    "UPDATE requisitions SET status = 'FROZEN', updated_at = ? WHERE req_id = ?",
                    (clock, req_id),
                )
                updated = conn.execute(
                    "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
                ).fetchone()
                return (
                    {"requisition": _format_requisition(updated)},
                    req_id,
                    old_status,
                    "FROZEN",
                )

            if act == "UNFREEZE":
                assert_entity_state(
                    "requisition",
                    old_status,
                    ("FROZEN",),
                    entity_id=req_id,
                    action="UNFREEZE",
                    message=f"仅 FROZEN 状态需求允许解冻，当前状态为 {old_status}。",
                )
                assert_entity_transition(
                    "requisition",
                    old_status,
                    "OPEN",
                    entity_id=req_id,
                    action="UNFREEZE",
                    message=f"仅 FROZEN 状态需求允许解冻，当前状态为 {old_status}。",
                )
                if is_department_frozen(conn, row["department_id"]):
                    raise RecruitmentError(
                        ErrorCode.DEPARTMENT_HC_FROZEN,
                        f"部门 {row['department_id']} 季度预算处于冻结状态，禁止解冻需求 {req_id}。",
                        {"department_id": row["department_id"], "req_id": req_id},
                    )
                conn.execute(
                    "UPDATE requisitions SET status = 'OPEN', updated_at = ? WHERE req_id = ?",
                    (clock, req_id),
                )
                updated = conn.execute(
                    "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
                ).fetchone()
                return (
                    {"requisition": _format_requisition(updated)},
                    req_id,
                    old_status,
                    "OPEN",
                )

            if act == "CLOSE":
                assert_entity_transition(
                    "requisition",
                    old_status,
                    "CLOSED",
                    entity_id=req_id,
                    action="CLOSE",
                    message=f"需求 {req_id} 当前状态 {old_status} 不可关闭。",
                )
                cancelled_approvals = cancel_pending_approvals_for_entity(
                    conn,
                    biz_types=("REQ_INCREMENTAL",),
                    biz_id=req_id,
                    clock_iso=clock,
                    reason=f"需求 {req_id} 已关闭，自动取消待审审批单。",
                )
                conn.execute(
                    "UPDATE requisitions SET status = 'CLOSED', closed_at = ?, updated_at = ? WHERE req_id = ?",
                    (clock, clock, req_id),
                )
                updated = conn.execute(
                    "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
                ).fetchone()
                payload_out: dict[str, Any] = {
                    "requisition": _format_requisition(updated)
                }
                if cancelled_approvals:
                    payload_out["cancelled_approvals"] = cancelled_approvals
                return (
                    payload_out,
                    req_id,
                    old_status,
                    "CLOSED",
                )

            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER,
                f"不支持的 action={action!r}，仅支持 CREATE/UPDATE/FREEZE/UNFREEZE/CLOSE。",
            )

        return execute_write_tool(
            self._db,
            profile="hiring_manager",
            tool_name="hm_create_or_update_requisition",
            operator_id=operator_id,
            allowed_roles=("HIRING_MANAGER", "DEPT_VP", "HR_LEAD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "action": act,
                "req_id": req_id,
                "department_id": department_id,
                "job_title": job_title,
                "job_family": job_family,
                "level": level,
                "hc_type": hc_type,
                "hc_total": hc_total,
                "city": city,
            },
            entity_type="requisition",
            default_entity_id=req_id or "NEW_REQ",
            action_name=act,
            handler=_run,
        )

    def hm_configure_interviewer_pool(
        self,
        *,
        operator_id: str,
        req_id: str,
        interviewer_ids: list[str],
        required_interview_rounds: list[str] | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            nonlocal required_interview_rounds
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
            ).fetchone()
            if req is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"招聘需求 {req_id} 不存在。"
                )
            assert_department_scope(conn, op, req["department_id"])
            assert_entity_state(
                "requisition",
                str(req["status"]),
                ("DRAFT", "PENDING_APPROVAL", "OPEN", "FROZEN"),
                entity_id=req_id,
                action="CONFIGURE_INTERVIEWER_POOL",
                message=f"需求 {req_id} 当前状态为 {req['status']}，不可修改面试官池。",
            )
            if not interviewer_ids:
                raise RecruitmentError(
                    ErrorCode.INVALID_PARAMETER, "interviewer_ids 不能为空。"
                )
            required_interview_rounds = optional_enum_list(
                required_interview_rounds,
                INTERVIEW_ROUND_TYPES,
                "required_interview_rounds",
            )

            for emp_id in interviewer_ids:
                emp = conn.execute(
                    "SELECT employee_id, employment_status, roles_json FROM employees WHERE employee_id = ?",
                    (emp_id,),
                ).fetchone()
                if emp is None or emp["employment_status"] != "ACTIVE":
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        f"面试官 {emp_id} 不存在或非在职状态。",
                        {"employee_id": emp_id},
                    )
                if "INTERVIEWER" not in json.loads(emp["roles_json"]):
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        f"员工 {emp_id} 未加入合法面试官池（缺少 INTERVIEWER 角色）。",
                        {"employee_id": emp_id},
                    )

            new_rounds = (
                json.dumps(required_interview_rounds, ensure_ascii=False)
                if required_interview_rounds is not None
                else req["required_interview_rounds_json"]
            )
            conn.execute(
                "UPDATE requisitions SET interviewer_pool_json = ?, required_interview_rounds_json = ?, updated_at = ? "
                "WHERE req_id = ?",
                (
                    json.dumps(interviewer_ids, ensure_ascii=False),
                    new_rounds,
                    clock,
                    req_id,
                ),
            )
            updated = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
            ).fetchone()
            return (
                {"requisition": _format_requisition(updated)},
                req_id,
                req["status"],
                updated["status"],
            )

        return execute_write_tool(
            self._db,
            profile="hiring_manager",
            tool_name="hm_configure_interviewer_pool",
            operator_id=operator_id,
            allowed_roles=("HIRING_MANAGER", "DEPT_VP", "HR_LEAD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "req_id": req_id,
                "interviewer_ids": interviewer_ids,
                "required_interview_rounds": required_interview_rounds,
            },
            entity_type="requisition",
            default_entity_id=req_id,
            action_name="CONFIGURE_INTERVIEWER_POOL",
            handler=_run,
        )

    # ---------------- Approver Profile 工具 (6) ----------------

    def apr_list_my_approvals(
        self,
        *,
        operator_id: str,
        decision_filter: str = "PENDING",
        biz_type: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        filt = require_enum(
            decision_filter or "PENDING", APPROVAL_DECISION_FILTERS, "decision_filter"
        )
        biz_type = optional_enum(biz_type, APPROVAL_BIZ_TYPES, "biz_type")

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            where = ["n.assignee_id = ?"]
            params: list[Any] = [op.employee_id]
            if filt == "PENDING":
                where.append("n.decision = 'PENDING'")
                where.append("w.status = 'PENDING'")
                where.append("n.step_no = w.current_step_no")
            elif filt == "HISTORY":
                where.append("n.decision != 'PENDING'")
            if biz_type:
                where.append("w.biz_type = ?")
                params.append(biz_type)
            clause = " AND ".join(where)
            total = int(
                conn.execute(
                    f"SELECT COUNT(*) FROM approval_nodes n "
                    f"JOIN approval_workflows w ON n.approval_id = w.approval_id WHERE {clause}",
                    params,
                ).fetchone()[0]
            )
            rows = conn.execute(
                f"SELECT w.*, n.node_id, n.step_no, n.approver_role, n.decision AS my_decision, n.decided_at "
                f"FROM approval_nodes n JOIN approval_workflows w ON n.approval_id = w.approval_id "
                f"WHERE {clause} ORDER BY w.created_at DESC, w.approval_id ASC LIMIT ? OFFSET ?",
                [*params, limit, offset],
            ).fetchall()
            items = []
            for r in rows:
                d = dict(r)
                d["payload"] = json.loads(d.pop("payload_json"))
                items.append(d)
            return {"items": items, "total": total, "limit": limit, "offset": offset}

        return execute_read_tool(
            self._db,
            profile="approver",
            tool_name="apr_list_my_approvals",
            operator_id=operator_id,
            allowed_roles=("APPROVER", "DEPT_VP", "COMP_LEAD", "HRD", "CFO"),
            bound_operator=self._bound_operator,
            entity_type="approval_workflow",
            entity_id=operator_id,
            handler=_run,
        )

    def apr_get_approval_detail(
        self, *, operator_id: str, approval_id: str
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            wf = conn.execute(
                "SELECT * FROM approval_workflows WHERE approval_id = ?",
                (approval_id,),
            ).fetchone()
            if wf is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"审批单 {approval_id} 不存在。"
                )
            nodes = conn.execute(
                "SELECT * FROM approval_nodes WHERE approval_id = ? ORDER BY step_no ASC",
                (approval_id,),
            ).fetchall()
            assignees = {n["assignee_id"] for n in nodes}
            if (
                op.employee_id not in assignees
                and op.employee_id != wf["requester_id"]
                and "HRD" not in op.roles
                and "CFO" not in op.roles
            ):
                raise RecruitmentError(
                    ErrorCode.APPROVAL_NOT_ASSIGNEE,
                    f"员工 {op.employee_id} 不在审批单 {approval_id} 的审批链中，无权查看。",
                )
            context: dict[str, Any] = {}
            if wf["biz_type"] == "OFFER_APPROVAL":
                ofr = conn.execute(
                    "SELECT * FROM offers WHERE offer_id = ?", (wf["biz_id"],)
                ).fetchone()
                if ofr:
                    context["offer"] = dict(ofr)
            elif wf["biz_type"] == "REQ_INCREMENTAL":
                req = conn.execute(
                    "SELECT * FROM requisitions WHERE req_id = ?", (wf["biz_id"],)
                ).fetchone()
                if req:
                    context["requisition"] = _format_requisition(req)
            elif wf["biz_type"] == "BGC_YELLOW_WAIVER":
                bgc = conn.execute(
                    "SELECT * FROM background_checks WHERE bgc_id = ?", (wf["biz_id"],)
                ).fetchone()
                if bgc:
                    bd = dict(bgc)
                    bd["items"] = json.loads(bd.pop("items_json"))
                    context["background_check"] = bd
            elif wf["biz_type"] == "AGENCY_EXCEPTION":
                stl = conn.execute(
                    "SELECT * FROM agency_settlements WHERE settlement_id = ?",
                    (wf["biz_id"],),
                ).fetchone()
                if stl:
                    context["settlement"] = dict(stl)

            wfd = dict(wf)
            wfd["payload"] = json.loads(wfd.pop("payload_json"))
            return {
                "approval": wfd,
                "nodes": [dict(n) for n in nodes],
                "business_context": context,
            }

        return execute_read_tool(
            self._db,
            profile="approver",
            tool_name="apr_get_approval_detail",
            operator_id=operator_id,
            allowed_roles=("APPROVER", "DEPT_VP", "COMP_LEAD", "HRD", "CFO"),
            bound_operator=self._bound_operator,
            entity_type="approval_workflow",
            entity_id=approval_id,
            handler=_run,
        )

    def apr_approve(
        self,
        *,
        operator_id: str,
        approval_id: str,
        comment: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            wf = conn.execute(
                "SELECT * FROM approval_workflows WHERE approval_id = ?", (approval_id,)
            ).fetchone()
            if wf is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"审批单 {approval_id} 不存在。"
                )
            if wf["status"] != "PENDING":
                assert_entity_transition(
                    "approval_workflow",
                    str(wf["status"]),
                    "APPROVED",
                    entity_id=approval_id,
                    action="APPROVE",
                    message=f"审批单 {approval_id} 当前状态为 {wf['status']}，不可继续审批。",
                )
            assert_sod_for_approval(
                conn,
                approval_id=approval_id,
                requester_id=wf["requester_id"],
                operator_id=op.employee_id,
            )
            node = conn.execute(
                "SELECT * FROM approval_nodes WHERE approval_id = ? AND step_no = ?",
                (approval_id, wf["current_step_no"]),
            ).fetchone()
            if node is None or node["decision"] != "PENDING":
                raise RecruitmentError(
                    ErrorCode.APPROVAL_STEP_MISMATCH,
                    f"审批单 {approval_id} 当前步骤 {wf['current_step_no']} 不处于待审批状态。",
                )
            if node["assignee_id"] != op.employee_id:
                raise RecruitmentError(
                    ErrorCode.APPROVAL_NOT_ASSIGNEE,
                    f"审批单 {approval_id} 第 {wf['current_step_no']} 步当前指派给 {node['assignee_id']}，而非 {op.employee_id}。",
                    {
                        "expected_assignee": node["assignee_id"],
                        "operator_id": op.employee_id,
                    },
                )

            conn.execute(
                "UPDATE approval_nodes SET decision = 'APPROVED', comment = ?, decided_at = ?, decided_by = ? "
                "WHERE node_id = ?",
                (comment, clock, op.employee_id, node["node_id"]),
            )
            outcome = None
            if int(wf["current_step_no"]) >= int(wf["total_steps"]):
                conn.execute(
                    "UPDATE approval_workflows SET status = 'APPROVED', completed_at = ? WHERE approval_id = ?",
                    (clock, approval_id),
                )
                outcome = _apply_approval_outcome(
                    conn, wf=wf, approved=True, clock_iso=clock
                )
                new_status = "APPROVED"
            else:
                next_step = int(wf["current_step_no"]) + 1
                conn.execute(
                    "UPDATE approval_workflows SET current_step_no = ? WHERE approval_id = ?",
                    (next_step, approval_id),
                )
                new_status = "PENDING"

            updated_wf = dict(
                conn.execute(
                    "SELECT * FROM approval_workflows WHERE approval_id = ?",
                    (approval_id,),
                ).fetchone()
            )
            updated_wf["payload"] = json.loads(updated_wf.pop("payload_json"))
            nodes = [
                dict(n)
                for n in conn.execute(
                    "SELECT * FROM approval_nodes WHERE approval_id = ? ORDER BY step_no ASC",
                    (approval_id,),
                ).fetchall()
            ]
            return (
                {"approval": updated_wf, "nodes": nodes, "outcome": outcome},
                approval_id,
                "PENDING",
                new_status,
            )

        return execute_write_tool(
            self._db,
            profile="approver",
            tool_name="apr_approve",
            operator_id=operator_id,
            allowed_roles=("APPROVER", "DEPT_VP", "COMP_LEAD", "HRD", "CFO"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "approval_id": approval_id,
                "comment": comment,
            },
            entity_type="approval_workflow",
            default_entity_id=approval_id,
            action_name="APPROVE",
            handler=_run,
        )

    def apr_reject(
        self,
        *,
        operator_id: str,
        approval_id: str,
        reason: str,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            wf = conn.execute(
                "SELECT * FROM approval_workflows WHERE approval_id = ?", (approval_id,)
            ).fetchone()
            if wf is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"审批单 {approval_id} 不存在。"
                )
            if wf["status"] != "PENDING":
                assert_entity_transition(
                    "approval_workflow",
                    str(wf["status"]),
                    "REJECTED",
                    entity_id=approval_id,
                    action="REJECT",
                    message=f"审批单 {approval_id} 当前状态为 {wf['status']}，不可驳回。",
                )
            assert_sod_for_approval(
                conn,
                approval_id=approval_id,
                requester_id=wf["requester_id"],
                operator_id=op.employee_id,
            )
            node = conn.execute(
                "SELECT * FROM approval_nodes WHERE approval_id = ? AND step_no = ?",
                (approval_id, wf["current_step_no"]),
            ).fetchone()
            if node is None or node["assignee_id"] != op.employee_id:
                raise RecruitmentError(
                    ErrorCode.APPROVAL_NOT_ASSIGNEE,
                    f"当前步骤指派人为 {node['assignee_id'] if node else 'N/A'}，无权驳回。",
                )
            conn.execute(
                "UPDATE approval_nodes SET decision = 'REJECTED', comment = ?, decided_at = ?, decided_by = ? "
                "WHERE node_id = ?",
                (reason, clock, op.employee_id, node["node_id"]),
            )
            conn.execute(
                "UPDATE approval_nodes SET decision = 'SKIPPED' WHERE approval_id = ? AND step_no > ?",
                (approval_id, wf["current_step_no"]),
            )
            conn.execute(
                "UPDATE approval_workflows SET status = 'REJECTED', completed_at = ? WHERE approval_id = ?",
                (clock, approval_id),
            )
            outcome = _apply_approval_outcome(
                conn, wf=wf, approved=False, clock_iso=clock
            )
            updated_wf = dict(
                conn.execute(
                    "SELECT * FROM approval_workflows WHERE approval_id = ?",
                    (approval_id,),
                ).fetchone()
            )
            updated_wf["payload"] = json.loads(updated_wf.pop("payload_json"))
            return (
                {"approval": updated_wf, "outcome": outcome},
                approval_id,
                "PENDING",
                "REJECTED",
            )

        return execute_write_tool(
            self._db,
            profile="approver",
            tool_name="apr_reject",
            operator_id=operator_id,
            allowed_roles=("APPROVER", "DEPT_VP", "COMP_LEAD", "HRD", "CFO"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "approval_id": approval_id,
                "reason": reason,
            },
            entity_type="approval_workflow",
            default_entity_id=approval_id,
            action_name="REJECT",
            handler=_run,
        )

    def apr_delegate_approval(
        self,
        *,
        operator_id: str,
        approval_id: str,
        delegate_to_employee_id: str,
        reason: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            wf = conn.execute(
                "SELECT * FROM approval_workflows WHERE approval_id = ?", (approval_id,)
            ).fetchone()
            if wf is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"审批单 {approval_id} 不存在。"
                )
            assert_entity_state(
                "approval_workflow",
                str(wf["status"]),
                ("PENDING",),
                entity_id=approval_id,
                action="DELEGATE",
                message="仅 PENDING 审批单允许转审。",
            )
            node = conn.execute(
                "SELECT * FROM approval_nodes WHERE approval_id = ? AND step_no = ?",
                (approval_id, wf["current_step_no"]),
            ).fetchone()
            if node is None or node["assignee_id"] != op.employee_id:
                raise RecruitmentError(
                    ErrorCode.APPROVAL_NOT_ASSIGNEE, "仅当前节点审批人可执行转审。"
                )

            target = conn.execute(
                "SELECT * FROM employees WHERE employee_id = ? AND employment_status = 'ACTIVE'",
                (delegate_to_employee_id,),
            ).fetchone()
            if target is None:
                raise RecruitmentError(
                    ErrorCode.INVALID_DELEGATE,
                    f"代理人 {delegate_to_employee_id} 不存在或非在职。",
                )
            target_roles = set(json.loads(target["roles_json"]))
            if (
                "APPROVER" not in target_roles
                and node["approver_role"] not in target_roles
            ):
                raise RecruitmentError(
                    ErrorCode.INVALID_DELEGATE,
                    f"员工 {delegate_to_employee_id} 不具备合法审批代理角色。",
                )
            assert_sod_for_approval(
                conn,
                approval_id=approval_id,
                requester_id=wf["requester_id"],
                operator_id=delegate_to_employee_id,
            )
            if delegate_to_employee_id == op.employee_id:
                raise RecruitmentError(ErrorCode.INVALID_DELEGATE, "禁止转签给自己。")
            conn.execute(
                "UPDATE approval_nodes SET assignee_id = ?, comment = ? WHERE node_id = ?",
                (
                    delegate_to_employee_id,
                    f"[转审自 {op.employee_id}] {reason}".strip(),
                    node["node_id"],
                ),
            )
            updated_node = dict(
                conn.execute(
                    "SELECT * FROM approval_nodes WHERE node_id = ?", (node["node_id"],)
                ).fetchone()
            )
            return (
                {"approval_id": approval_id, "delegated_node": updated_node},
                approval_id,
                op.employee_id,
                delegate_to_employee_id,
            )

        return execute_write_tool(
            self._db,
            profile="approver",
            tool_name="apr_delegate_approval",
            operator_id=operator_id,
            allowed_roles=("APPROVER", "DEPT_VP", "COMP_LEAD", "HRD", "CFO"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "approval_id": approval_id,
                "delegate_to_employee_id": delegate_to_employee_id,
                "reason": reason,
            },
            entity_type="approval_workflow",
            default_entity_id=approval_id,
            action_name="DELEGATE",
            handler=_run,
        )

    def apr_get_budget_and_band_reference(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        job_family: str | None = None,
        level: str | None = None,
    ) -> dict[str, Any]:
        job_family = optional_enum(job_family, JOB_FAMILIES, "job_family")
        level = optional_enum(level, LEVELS, "level")

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            b_where: list[str] = []
            b_params: list[Any] = []
            if department_id:
                sub = get_subtree_department_ids(conn, frozenset({department_id}))
                placeholders = ",".join("?" for _ in sub)
                b_where.append(f"department_id IN ({placeholders})")
                b_params.extend(sorted(sub))
            b_clause = f"WHERE {' AND '.join(b_where)}" if b_where else ""
            budgets = [
                {**dict(r), "is_frozen": bool(r["is_frozen"])}
                for r in conn.execute(
                    f"SELECT * FROM headcount_budgets {b_clause} ORDER BY department_id ASC",
                    b_params,
                ).fetchall()
            ]

            s_where: list[str] = []
            s_params: list[Any] = []
            if job_family:
                s_where.append("job_family = ?")
                s_params.append(job_family)
            if level:
                s_where.append("level = ?")
                s_params.append(level)
            s_clause = f"WHERE {' AND '.join(s_where)}" if s_where else ""
            bands = [
                dict(r)
                for r in conn.execute(
                    f"SELECT * FROM salary_bands {s_clause} ORDER BY job_family ASC, level ASC, city_tier ASC",
                    s_params,
                ).fetchall()
            ]
            return {"budgets": budgets, "salary_bands": bands}

        return execute_read_tool(
            self._db,
            profile="approver",
            tool_name="apr_get_budget_and_band_reference",
            operator_id=operator_id,
            allowed_roles=("DEPT_VP", "COMP_LEAD", "HRD", "CFO"),
            bound_operator=self._bound_operator,
            entity_type="budget_and_band",
            entity_id=department_id or "ALL",
            handler=_run,
        )
