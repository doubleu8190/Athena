"""猎头供应商与过保结算、内推奖励核发、校招宣讲群面与批量 Offer 服务。"""

from __future__ import annotations

import json
import sqlite3
from typing import Any

from mcp_servers.enterprise_recruitment.auth import OperatorContext
from mcp_servers.enterprise_recruitment.clock import add_days_iso
from mcp_servers.enterprise_recruitment.db import RecruitmentDB, next_entity_id
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services import (
    execute_read_tool,
    execute_write_tool,
    is_department_frozen,
    optional_enum,
    require_enum,
)
from mcp_servers.enterprise_recruitment.services.requisition_service import (
    create_approval_workflow,
)
from mcp_servers.enterprise_recruitment.state_machine import (
    assert_entity_state,
    assert_entity_transition,
)
from mcp_servers.enterprise_recruitment.vocab import (
    AGENCY_SETTLEMENT_ACTIONS,
    AGENCY_SETTLEMENT_STATUSES,
    AGENCY_STATUSES,
    ATTENDANCE_STATUSES,
    CAMPUS_EVENT_ACTIONS,
    CAMPUS_EVENT_TYPES,
    EVALUATION_RESULTS,
    REFERRAL_BONUS_ACTIONS,
    REFERRAL_BONUS_STATUSES,
)


class VendorCampusService:
    """外部供应商结算、内推奖金与校招批量运营服务。"""

    def __init__(self, db: RecruitmentDB, *, bound_operator: str | None = None) -> None:
        self._db = db
        self._bound_operator = bound_operator

    # ---------------- 猎头与内推结算 (vendor_ops) ----------------

    def vop_list_agencies(
        self, *, operator_id: str, status: str | None = None
    ) -> dict[str, Any]:
        status = optional_enum(status, AGENCY_STATUSES, "status")

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            if status:
                rows = conn.execute(
                    "SELECT * FROM agencies WHERE status = ? ORDER BY agency_id ASC",
                    (status,),
                ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT * FROM agencies ORDER BY agency_id ASC"
                ).fetchall()
            return {"items": [dict(r) for r in rows], "total": len(rows)}

        return execute_read_tool(
            self._db,
            profile="vendor_ops",
            tool_name="vop_list_agencies",
            operator_id=operator_id,
            allowed_roles=("VENDOR_OPS", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            entity_type="agency",
            entity_id=status or "ALL",
            handler=_run,
        )

    def vop_manage_agency_settlement(
        self,
        *,
        operator_id: str,
        action: str,
        settlement_id: str | None = None,
        agency_id: str | None = None,
        status: str | None = None,
        note: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, AGENCY_SETTLEMENT_ACTIONS, "action")
        status = optional_enum(status, AGENCY_SETTLEMENT_STATUSES, "status")
        if act == "LIST":

            def _list(
                conn: sqlite3.Connection, _op: OperatorContext, _clock: str
            ) -> dict[str, Any]:
                where: list[str] = []
                params: list[Any] = []
                if agency_id:
                    where.append("agency_id = ?")
                    params.append(agency_id)
                if status:
                    where.append("status = ?")
                    params.append(status)
                clause = f"WHERE {' AND '.join(where)}" if where else ""
                rows = conn.execute(
                    f"SELECT * FROM agency_settlements {clause} ORDER BY settlement_id ASC",
                    params,
                ).fetchall()
                return {"items": [dict(r) for r in rows], "total": len(rows)}

            return execute_read_tool(
                self._db,
                profile="vendor_ops",
                tool_name="vop_manage_agency_settlement",
                operator_id=operator_id,
                allowed_roles=("VENDOR_OPS", "HR_LEAD", "HRD", "CFO"),
                bound_operator=self._bound_operator,
                entity_type="agency_settlement",
                entity_id=agency_id or "LIST",
                handler=_list,
            )

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            if not settlement_id:
                raise RecruitmentError(
                    ErrorCode.INVALID_PARAMETER,
                    f"action={act} 必须提供 settlement_id。",
                )
            stl = conn.execute(
                "SELECT * FROM agency_settlements WHERE settlement_id = ?",
                (settlement_id,),
            ).fetchone()
            if stl is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"猎头结算单 {settlement_id} 不存在。"
                )
            old_status = str(stl["status"])

            if act == "CONFIRM_PAYMENT":
                if old_status == "LOCKED_IN_GUARANTEE":
                    raise RecruitmentError(
                        ErrorCode.GUARANTEE_PERIOD_NOT_MET,
                        f"结算单 {settlement_id} 尚未过保（过保日期 {stl['guarantee_end_date']}），禁止确认付款。",
                        {
                            "settlement_id": settlement_id,
                            "guarantee_end_date": stl["guarantee_end_date"],
                        },
                    )
                if old_status == "VOIDED_PROBATION_EXIT":
                    raise RecruitmentError(
                        ErrorCode.GUARANTEE_PERIOD_NOT_MET,
                        f"结算单 {settlement_id} 因候选人试用期离职已冲红作废，禁止付款。",
                        {"settlement_id": settlement_id, "status": old_status},
                    )
                assert_entity_transition(
                    "agency_settlement",
                    old_status,
                    "PAID",
                    entity_id=settlement_id,
                    action="CONFIRM_PAYMENT",
                    message=f"结算单 {settlement_id} 当前状态为 {old_status}，不可确认付款。",
                )
                conn.execute(
                    "UPDATE agency_settlements SET status = 'PAID', updated_at = ? WHERE settlement_id = ?",
                    (clock, settlement_id),
                )
                updated = dict(
                    conn.execute(
                        "SELECT * FROM agency_settlements WHERE settlement_id = ?",
                        (settlement_id,),
                    ).fetchone()
                )
                return ({"settlement": updated}, settlement_id, old_status, "PAID")

            if act == "REQUEST_EXCEPTION":
                assert_entity_transition(
                    "agency_settlement",
                    old_status,
                    "PENDING_APPROVAL",
                    entity_id=settlement_id,
                    action="REQUEST_EXCEPTION",
                    message=f"结算单状态 {old_status} 不可提交异常审批。",
                )
                approval = create_approval_workflow(
                    conn,
                    biz_type="AGENCY_EXCEPTION",
                    biz_id=settlement_id,
                    requester_id=op.employee_id,
                    department_id="DEPT_HR",
                    role_chain=["HRD", "CFO"],
                    payload={
                        "settlement_id": settlement_id,
                        "agency_id": stl["agency_id"],
                        "fee_amount_cny": stl["fee_amount_cny"],
                        "note": note,
                    },
                    clock_iso=clock,
                )
                conn.execute(
                    "UPDATE agency_settlements SET status = 'PENDING_APPROVAL', approval_id = ?, updated_at = ? "
                    "WHERE settlement_id = ?",
                    (approval["approval_id"], clock, settlement_id),
                )
                updated = dict(
                    conn.execute(
                        "SELECT * FROM agency_settlements WHERE settlement_id = ?",
                        (settlement_id,),
                    ).fetchone()
                )
                return (
                    {"settlement": updated, "approval": approval},
                    settlement_id,
                    old_status,
                    "PENDING_APPROVAL",
                )

            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER,
                f"不支持的 action={action!r}，仅支持 LIST/CONFIRM_PAYMENT/REQUEST_EXCEPTION。",
            )

        return execute_write_tool(
            self._db,
            profile="vendor_ops",
            tool_name="vop_manage_agency_settlement",
            operator_id=operator_id,
            allowed_roles=("VENDOR_OPS", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "action": act,
                "settlement_id": settlement_id,
                "note": note,
            },
            entity_type="agency_settlement",
            default_entity_id=settlement_id or "SETTLEMENT",
            action_name=act,
            handler=_run,
        )

    def vop_manage_referral_bonus(
        self,
        *,
        operator_id: str,
        action: str,
        bonus_id: str | None = None,
        status: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, REFERRAL_BONUS_ACTIONS, "action")
        status = optional_enum(status, REFERRAL_BONUS_STATUSES, "status")
        if act == "LIST":

            def _list(
                conn: sqlite3.Connection, _op: OperatorContext, _clock: str
            ) -> dict[str, Any]:
                if status:
                    rows = conn.execute(
                        "SELECT * FROM referral_bonuses WHERE status = ? ORDER BY bonus_id ASC",
                        (status,),
                    ).fetchall()
                else:
                    rows = conn.execute(
                        "SELECT * FROM referral_bonuses ORDER BY bonus_id ASC"
                    ).fetchall()
                return {"items": [dict(r) for r in rows], "total": len(rows)}

            return execute_read_tool(
                self._db,
                profile="vendor_ops",
                tool_name="vop_manage_referral_bonus",
                operator_id=operator_id,
                allowed_roles=("VENDOR_OPS", "HR_LEAD", "HRD"),
                bound_operator=self._bound_operator,
                entity_type="referral_bonus",
                entity_id=status or "LIST",
                handler=_list,
            )

        if act == "APPROVE_PAYOUT":

            def _run(
                conn: sqlite3.Connection, _op: OperatorContext, _clock: str
            ) -> tuple[dict[str, Any], str, str | None, str | None]:
                if not bonus_id:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        "APPROVE_PAYOUT 必须提供 bonus_id。",
                    )
                row = conn.execute(
                    "SELECT * FROM referral_bonuses WHERE bonus_id = ?", (bonus_id,)
                ).fetchone()
                if row is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"内推奖金记录 {bonus_id} 不存在。"
                    )
                old_status = str(row["status"])
                if old_status == "INELIGIBLE_POLICY":
                    raise RecruitmentError(
                        ErrorCode.REFERRAL_INELIGIBLE_POLICY,
                        f"内推记录 {bonus_id} 不符合激励政策（{row['ineligible_reason']}），禁止发放。",
                        {
                            "bonus_id": bonus_id,
                            "ineligible_reason": row["ineligible_reason"],
                        },
                    )
                if old_status in ("PENDING_ONBOARD", "WAITING_PROBATION"):
                    raise RecruitmentError(
                        ErrorCode.GUARANTEE_PERIOD_NOT_MET,
                        f"内推记录 {bonus_id} 当前状态为 {old_status}（生效日期 {row['eligible_date']}），未满 90 天不可发放。",
                        {
                            "bonus_id": bonus_id,
                            "status": old_status,
                            "eligible_date": row["eligible_date"],
                        },
                    )
                assert_entity_transition(
                    "referral_bonus",
                    old_status,
                    "APPROVED",
                    entity_id=bonus_id,
                    action="APPROVE_PAYOUT",
                    message=f"内推记录 {bonus_id} 当前状态为 {old_status}，不可重复发放或已作废。",
                )
                conn.execute(
                    "UPDATE referral_bonuses SET status = 'APPROVED' WHERE bonus_id = ?",
                    (bonus_id,),
                )
                updated = dict(
                    conn.execute(
                        "SELECT * FROM referral_bonuses WHERE bonus_id = ?", (bonus_id,)
                    ).fetchone()
                )
                return ({"referral_bonus": updated}, bonus_id, old_status, "APPROVED")

            return execute_write_tool(
                self._db,
                profile="vendor_ops",
                tool_name="vop_manage_referral_bonus",
                operator_id=operator_id,
                allowed_roles=("VENDOR_OPS", "HR_LEAD", "HRD"),
                bound_operator=self._bound_operator,
                idempotency_key=idempotency_key,
                request_payload={
                    "operator_id": operator_id,
                    "action": act,
                    "bonus_id": bonus_id,
                },
                entity_type="referral_bonus",
                default_entity_id=bonus_id or "BONUS",
                action_name="APPROVE_PAYOUT",
                handler=_run,
            )

        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"不支持的 action={action!r}，仅支持 LIST/APPROVE_PAYOUT。",
        )

    # ---------------- 校招批量运营 (campus_ops, 6 工具) ----------------

    def cmp_manage_event(
        self,
        *,
        operator_id: str,
        action: str,
        event_id: str | None = None,
        event_name: str | None = None,
        school: str | None = None,
        city: str | None = None,
        event_type: str = "GROUP_INTERVIEW",
        req_id: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        capacity: int = 12,
        interviewer_ids: list[str] | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, CAMPUS_EVENT_ACTIONS, "action")
        event_type = require_enum(
            event_type or "GROUP_INTERVIEW", CAMPUS_EVENT_TYPES, "event_type"
        )
        if act == "LIST":

            def _list(
                conn: sqlite3.Connection, _op: OperatorContext, _clock: str
            ) -> dict[str, Any]:
                rows = conn.execute(
                    "SELECT * FROM campus_events ORDER BY start_at ASC"
                ).fetchall()
                items = []
                for r in rows:
                    d = dict(r)
                    d["interviewer_ids"] = json.loads(d.pop("interviewer_ids_json"))
                    items.append(d)
                return {"items": items, "total": len(items)}

            return execute_read_tool(
                self._db,
                profile="campus_ops",
                tool_name="cmp_manage_event",
                operator_id=operator_id,
                allowed_roles=("CAMPUS_OPS", "HR_LEAD", "HRD"),
                bound_operator=self._bound_operator,
                entity_type="campus_event",
                entity_id="LIST",
                handler=_list,
            )

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            if act == "CREATE":
                if (
                    not event_name
                    or not school
                    or not city
                    or not req_id
                    or not start_at
                    or not end_at
                ):
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        "CREATE 校招场次须提供 event_name、school、city、req_id、start_at 与 end_at。",
                    )
                req = conn.execute(
                    "SELECT recruitment_type FROM requisitions WHERE req_id = ?",
                    (req_id,),
                ).fetchone()
                if req is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"岗位 {req_id} 不存在。"
                    )
                if req["recruitment_type"] != "CAMPUS":
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        f"岗位 {req_id} 类型为 {req['recruitment_type']}，校招场次仅可关联 CAMPUS 岗位。",
                    )
                new_id = next_entity_id(
                    conn, "campus_events", "event_id", "CMP-2026-", width=3
                )
                conn.execute(
                    "INSERT INTO campus_events "
                    "(event_id, event_name, school, city, event_type, req_id, start_at, end_at, capacity, interviewer_ids_json, status) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN')",
                    (
                        new_id,
                        event_name,
                        school,
                        city,
                        event_type,
                        req_id,
                        start_at,
                        end_at,
                        int(capacity),
                        json.dumps(interviewer_ids or ["QL0607"], ensure_ascii=False),
                    ),
                )
                row = dict(
                    conn.execute(
                        "SELECT * FROM campus_events WHERE event_id = ?", (new_id,)
                    ).fetchone()
                )
                row["interviewer_ids"] = json.loads(row.pop("interviewer_ids_json"))
                return ({"event": row}, new_id, None, "OPEN")

            if not event_id:
                raise RecruitmentError(
                    ErrorCode.INVALID_PARAMETER, f"action={act} 必须提供 event_id。"
                )
            ev = conn.execute(
                "SELECT * FROM campus_events WHERE event_id = ?", (event_id,)
            ).fetchone()
            if ev is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"校招场次 {event_id} 不存在。"
                )

            if act == "UPDATE":
                assert_entity_state(
                    "campus_event",
                    str(ev["status"]),
                    ("OPEN", "IN_PROGRESS"),
                    entity_id=event_id,
                    action="UPDATE",
                    message=f"校招场次 {event_id} 当前状态为 {ev['status']}，不可修改。",
                )
                conn.execute(
                    "UPDATE campus_events SET event_name = ?, capacity = ?, interviewer_ids_json = ? WHERE event_id = ?",
                    (
                        event_name or ev["event_name"],
                        int(capacity) if capacity else int(ev["capacity"]),
                        json.dumps(interviewer_ids, ensure_ascii=False)
                        if interviewer_ids is not None
                        else ev["interviewer_ids_json"],
                        event_id,
                    ),
                )
                row = dict(
                    conn.execute(
                        "SELECT * FROM campus_events WHERE event_id = ?", (event_id,)
                    ).fetchone()
                )
                row["interviewer_ids"] = json.loads(row.pop("interviewer_ids_json"))
                return ({"event": row}, event_id, ev["status"], row["status"])

            if act == "CLOSE":
                assert_entity_transition(
                    "campus_event",
                    str(ev["status"]),
                    "COMPLETED",
                    entity_id=event_id,
                    action="CLOSE",
                    message=f"校招场次 {event_id} 当前状态为 {ev['status']}，不可关闭。",
                )
                conn.execute(
                    "UPDATE campus_events SET status = 'COMPLETED' WHERE event_id = ?",
                    (event_id,),
                )
                return (
                    {"event_id": event_id, "status": "COMPLETED"},
                    event_id,
                    ev["status"],
                    "COMPLETED",
                )

            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER,
                f"不支持的 action={action!r}，仅支持 CREATE/UPDATE/CLOSE/LIST。",
            )

        return execute_write_tool(
            self._db,
            profile="campus_ops",
            tool_name="cmp_manage_event",
            operator_id=operator_id,
            allowed_roles=("CAMPUS_OPS", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "action": act,
                "event_id": event_id,
                "event_name": event_name,
                "school": school,
                "city": city,
                "req_id": req_id,
                "start_at": start_at,
                "end_at": end_at,
                "capacity": capacity,
            },
            entity_type="campus_event",
            default_entity_id=event_id or "NEW_EVENT",
            action_name=act,
            handler=_run,
        )

    def cmp_batch_assign_participants(
        self,
        *,
        operator_id: str,
        event_id: str,
        application_ids: list[str],
        batch_group: str = "GROUP-A",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            ev = conn.execute(
                "SELECT * FROM campus_events WHERE event_id = ?", (event_id,)
            ).fetchone()
            if ev is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"校招场次 {event_id} 不存在。"
                )
            assert_entity_state(
                "campus_event",
                str(ev["status"]),
                ("OPEN", "IN_PROGRESS"),
                entity_id=event_id,
                action="BATCH_ASSIGN",
                message=f"场次 {event_id} 状态为 {ev['status']}，不可分配人员。",
            )
            existing_cnt = int(
                conn.execute(
                    "SELECT COUNT(*) FROM campus_event_participants WHERE event_id = ?",
                    (event_id,),
                ).fetchone()[0]
            )
            if existing_cnt + len(application_ids) > int(ev["capacity"]):
                raise RecruitmentError(
                    ErrorCode.CAPACITY_EXCEEDED,
                    f"场次 {event_id} 剩余席位不足（容量 {ev['capacity']}，已分配 {existing_cnt}，本次 {len(application_ids)}）。",
                    {
                        "capacity": ev["capacity"],
                        "existing": existing_cnt,
                        "requested": len(application_ids),
                    },
                )
            assigned = []
            for app_id in application_ids:
                app = conn.execute(
                    "SELECT req_id, stage FROM applications WHERE application_id = ?",
                    (app_id,),
                ).fetchone()
                if app is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"投递 {app_id} 不存在。"
                    )
                if ev["req_id"] and app["req_id"] != ev["req_id"]:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        f"投递 {app_id} 所属岗位 {app['req_id']} 与场次关联岗位 {ev['req_id']} 不匹配。",
                    )
                assert_entity_state(
                    "application",
                    str(app["stage"]),
                    ("APPLIED", "SCREENING", "ASSESSMENT", "INTERVIEWING"),
                    entity_id=app_id,
                    action="BATCH_ASSIGN",
                    message=f"投递 {app_id} 当前阶段为 {app['stage']}，不可分配至校招场次。",
                )
                pid = next_entity_id(
                    conn,
                    "campus_event_participants",
                    "participant_id",
                    "CP-2026-",
                    width=3,
                )
                conn.execute(
                    "INSERT INTO campus_event_participants (participant_id, event_id, application_id, batch_group, attendance_status) "
                    "VALUES (?, ?, ?, ?, 'REGISTERED')",
                    (pid, event_id, app_id, batch_group),
                )
                assigned.append(
                    {
                        "participant_id": pid,
                        "application_id": app_id,
                        "batch_group": batch_group,
                    }
                )
            return (
                {"event_id": event_id, "assigned": assigned, "count": len(assigned)},
                event_id,
                None,
                "ASSIGNED",
            )

        return execute_write_tool(
            self._db,
            profile="campus_ops",
            tool_name="cmp_batch_assign_participants",
            operator_id=operator_id,
            allowed_roles=("CAMPUS_OPS", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "event_id": event_id,
                "application_ids": application_ids,
                "batch_group": batch_group,
            },
            entity_type="campus_event",
            default_entity_id=event_id,
            action_name="BATCH_ASSIGN",
            handler=_run,
        )

    def cmp_record_group_results(
        self,
        *,
        operator_id: str,
        event_id: str,
        results: list[dict[str, Any]],
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            ev = conn.execute(
                "SELECT * FROM campus_events WHERE event_id = ?", (event_id,)
            ).fetchone()
            if ev is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"校招场次 {event_id} 不存在。"
                )
            assert_entity_state(
                "campus_event",
                str(ev["status"]),
                ("OPEN", "IN_PROGRESS"),
                entity_id=event_id,
                action="RECORD_GROUP_RESULTS",
                message=f"校招场次 {event_id} 当前状态为 {ev['status']}，不可录入群面结果。",
            )
            summary = {"PASS": 0, "WAITLIST": 0, "FAIL": 0}
            for item in results:
                app_id = str(item.get("application_id") or "")
                att = require_enum(
                    str(item.get("attendance_status") or "CHECKED_IN"),
                    ATTENDANCE_STATUSES,
                    "results[].attendance_status",
                )
                eval_res = require_enum(
                    str(item.get("evaluation_result") or ""),
                    EVALUATION_RESULTS,
                    "results[].evaluation_result",
                )
                score = float(item.get("score") or 0.0)
                note = str(item.get("note") or "")
                part = conn.execute(
                    "SELECT participant_id FROM campus_event_participants WHERE event_id = ? AND application_id = ?",
                    (event_id, app_id),
                ).fetchone()
                if part is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"场次 {event_id} 未找到参与者 {app_id}。"
                    )
                app_row = conn.execute(
                    "SELECT stage FROM applications WHERE application_id = ?",
                    (app_id,),
                ).fetchone()
                if app_row is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"投递 {app_id} 不存在。"
                    )
                target_stage = "REJECTED" if eval_res == "FAIL" else "INTERVIEWING"
                assert_entity_transition(
                    "application",
                    str(app_row["stage"]),
                    target_stage,
                    entity_id=app_id,
                    action="RECORD_GROUP_RESULTS",
                    allow_same=(target_stage == "INTERVIEWING"),
                )
                conn.execute(
                    "UPDATE campus_event_participants SET attendance_status = ?, evaluation_result = ?, score = ?, note = ? "
                    "WHERE participant_id = ?",
                    (att, eval_res, score, note, part["participant_id"]),
                )
                if eval_res == "PASS":
                    summary["PASS"] += 1
                    conn.execute(
                        "UPDATE applications SET stage = 'INTERVIEWING', updated_at = ? WHERE application_id = ?",
                        (clock, app_id),
                    )
                elif eval_res == "WAITLIST":
                    summary["WAITLIST"] += 1
                    conn.execute(
                        "UPDATE applications SET stage = 'INTERVIEWING', screening_note = '[校招候补WAITLIST]', updated_at = ? "
                        "WHERE application_id = ?",
                        (clock, app_id),
                    )
                elif eval_res == "FAIL":
                    summary["FAIL"] += 1
                    cd_until = add_days_iso(clock, 90)
                    conn.execute(
                        "UPDATE applications SET stage = 'REJECTED', rejection_reason = ?, cooldown_until = ?, updated_at = ? "
                        "WHERE application_id = ?",
                        (note or "校招群面未通过", cd_until, clock, app_id),
                    )
            return (
                {
                    "event_id": event_id,
                    "recorded_count": len(results),
                    "summary": summary,
                },
                event_id,
                None,
                "RECORDED",
            )

        return execute_write_tool(
            self._db,
            profile="campus_ops",
            tool_name="cmp_record_group_results",
            operator_id=operator_id,
            allowed_roles=("CAMPUS_OPS", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "event_id": event_id,
                "results": results,
            },
            entity_type="campus_event",
            default_entity_id=event_id,
            action_name="RECORD_GROUP_RESULTS",
            handler=_run,
        )

    def cmp_batch_issue_standard_offers(
        self,
        *,
        operator_id: str,
        req_id: str,
        application_ids: list[str],
        planned_start_date: str,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            if not application_ids:
                raise RecruitmentError(
                    ErrorCode.INVALID_PARAMETER, "application_ids 不能为空。"
                )
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
            ).fetchone()
            if req is None:
                raise RecruitmentError(ErrorCode.NOT_FOUND, f"岗位 {req_id} 不存在。")
            if req["recruitment_type"] != "CAMPUS":
                raise RecruitmentError(
                    ErrorCode.INVALID_PARAMETER, f"岗位 {req_id} 非校招岗位。"
                )
            if req["status"] != "OPEN":
                raise RecruitmentError(
                    ErrorCode.REQ_NOT_OPEN,
                    f"岗位 {req_id} 状态为 {req['status']}，不可批签 Offer。",
                )
            if is_department_frozen(conn, req["department_id"]):
                raise RecruitmentError(
                    ErrorCode.DEPARTMENT_HC_FROZEN,
                    f"部门 {req['department_id']} 预算已冻结。",
                )

            hc_avail = (
                int(req["hc_total"]) - int(req["hc_reserved"]) - int(req["hc_filled"])
            )
            if hc_avail < len(application_ids):
                raise RecruitmentError(
                    ErrorCode.HC_EXHAUSTED,
                    f"校招岗位 {req_id} 剩余可用编制（{hc_avail}）不足以批量签发 {len(application_ids)} 份 Offer，整批已回滚。",
                    {
                        "req_id": req_id,
                        "hc_available": hc_avail,
                        "requested_count": len(application_ids),
                    },
                )

            band = conn.execute(
                "SELECT monthly_mid_cny, default_months FROM salary_bands "
                "WHERE job_family = ? AND level = ? AND city_tier = ? LIMIT 1",
                (req["job_family"], req["level"], req["city_tier"]),
            ).fetchone()
            std_salary = float(band["monthly_mid_cny"]) if band else 19000.0
            std_months = int(band["default_months"]) if band else 15
            expires_at = add_days_iso(clock, 5)

            issued_offers = []
            for app_id in application_ids:
                app = conn.execute(
                    "SELECT * FROM applications WHERE application_id = ?", (app_id,)
                ).fetchone()
                if app is None or app["req_id"] != req_id:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        f"投递 {app_id} 不存在或不属于岗位 {req_id}。",
                    )
                assert_entity_state(
                    "application",
                    str(app["stage"]),
                    ("INTERVIEWING", "OFFER_DRAFT"),
                    entity_id=app_id,
                    action="BATCH_ISSUE_CAMPUS_OFFERS",
                    message=f"投递 {app_id} 当前阶段为 {app['stage']}，不可批量签发校招标准包 Offer。",
                )
                assert_entity_transition(
                    "application",
                    str(app["stage"]),
                    "OFFER_EXTENDED",
                    entity_id=app_id,
                    action="BATCH_ISSUE_CAMPUS_OFFERS",
                )
                ofr_id = next_entity_id(
                    conn, "offers", "offer_id", "OFR-2026-", width=3
                )
                conn.execute(
                    "INSERT INTO offers "
                    "(offer_id, application_id, req_id, version_no, is_latest, level, monthly_salary_cny, "
                    "salary_months, sign_on_bonus_cny, equity_shares, probation_months, planned_start_date, "
                    "band_status, approval_id, status, expires_at, extended_at, created_by, created_at) "
                    "VALUES (?, ?, ?, 1, 1, ?, ?, ?, 0, 0, 6, ?, 'WITHIN_BAND', NULL, 'EXTENDED', ?, ?, ?, ?)",
                    (
                        ofr_id,
                        app_id,
                        req_id,
                        req["level"],
                        std_salary,
                        std_months,
                        planned_start_date,
                        expires_at,
                        clock,
                        op.employee_id,
                        clock,
                    ),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'OFFER_EXTENDED', updated_at = ? WHERE application_id = ?",
                    (clock, app_id),
                )
                issued_offers.append(
                    {
                        "offer_id": ofr_id,
                        "application_id": app_id,
                        "monthly_salary_cny": std_salary,
                    }
                )

            conn.execute(
                "UPDATE requisitions SET hc_reserved = hc_reserved + ?, updated_at = ? WHERE req_id = ?",
                (len(application_ids), clock, req_id),
            )
            updated_hc = dict(
                conn.execute(
                    "SELECT hc_total, hc_reserved, hc_filled FROM requisitions WHERE req_id = ?",
                    (req_id,),
                ).fetchone()
            )
            return (
                {
                    "req_id": req_id,
                    "issued_count": len(issued_offers),
                    "offers": issued_offers,
                    "requisition_hc": updated_hc,
                },
                req_id,
                str(req["hc_reserved"]),
                str(updated_hc["hc_reserved"]),
            )

        return execute_write_tool(
            self._db,
            profile="campus_ops",
            tool_name="cmp_batch_issue_standard_offers",
            operator_id=operator_id,
            allowed_roles=("CAMPUS_OPS", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "req_id": req_id,
                "application_ids": application_ids,
                "planned_start_date": planned_start_date,
            },
            entity_type="requisition",
            default_entity_id=req_id,
            action_name="BATCH_ISSUE_CAMPUS_OFFERS",
            handler=_run,
        )

    def cmp_get_event_dashboard(
        self, *, operator_id: str, event_id: str
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            ev = conn.execute(
                "SELECT * FROM campus_events WHERE event_id = ?", (event_id,)
            ).fetchone()
            if ev is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"校招场次 {event_id} 不存在。"
                )
            parts = conn.execute(
                "SELECT * FROM campus_event_participants WHERE event_id = ?",
                (event_id,),
            ).fetchall()
            total = len(parts)
            checked_in = sum(1 for p in parts if p["attendance_status"] == "CHECKED_IN")
            absent = sum(1 for p in parts if p["attendance_status"] == "ABSENT")
            passed = sum(1 for p in parts if p["evaluation_result"] == "PASS")
            waitlist = sum(1 for p in parts if p["evaluation_result"] == "WAITLIST")
            failed = sum(1 for p in parts if p["evaluation_result"] == "FAIL")
            evd = dict(ev)
            evd["interviewer_ids"] = json.loads(evd.pop("interviewer_ids_json"))
            return {
                "event": evd,
                "metrics": {
                    "registered": total,
                    "checked_in": checked_in,
                    "absent": absent,
                    "passed": passed,
                    "waitlist": waitlist,
                    "failed": failed,
                    "seat_utilization_pct": round(
                        total / int(ev["capacity"]) * 100.0, 2
                    )
                    if int(ev["capacity"]) > 0
                    else 0.0,
                },
            }

        return execute_read_tool(
            self._db,
            profile="campus_ops",
            tool_name="cmp_get_event_dashboard",
            operator_id=operator_id,
            allowed_roles=("CAMPUS_OPS", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            entity_type="campus_event",
            entity_id=event_id,
            handler=_run,
        )

    def cmp_convert_waitlist(
        self,
        *,
        operator_id: str,
        req_id: str,
        count: int = 1,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
            ).fetchone()
            if req is None:
                raise RecruitmentError(ErrorCode.NOT_FOUND, f"岗位 {req_id} 不存在。")
            hc_avail = (
                int(req["hc_total"]) - int(req["hc_reserved"]) - int(req["hc_filled"])
            )
            if hc_avail < count:
                raise RecruitmentError(
                    ErrorCode.HC_EXHAUSTED,
                    f"岗位 {req_id} 当前剩余可用编制 {hc_avail} 不足递补 {count} 人。",
                )
            rows = conn.execute(
                "SELECT p.participant_id, p.application_id, p.score "
                "FROM campus_event_participants p "
                "JOIN campus_events e ON p.event_id = e.event_id "
                "WHERE e.req_id = ? AND p.evaluation_result = 'WAITLIST' "
                "ORDER BY COALESCE(p.score, 0) DESC, p.participant_id ASC LIMIT ?",
                (req_id, int(count)),
            ).fetchall()
            converted = []
            for r in rows:
                app_row = conn.execute(
                    "SELECT stage FROM applications WHERE application_id = ?",
                    (r["application_id"],),
                ).fetchone()
                if app_row is not None:
                    assert_entity_transition(
                        "application",
                        str(app_row["stage"]),
                        "OFFER_DRAFT",
                        entity_id=str(r["application_id"]),
                        action="CONVERT_WAITLIST",
                    )
                conn.execute(
                    "UPDATE campus_event_participants SET evaluation_result = 'PASS', note = COALESCE(note, '') || ' [候补转正]' "
                    "WHERE participant_id = ?",
                    (r["participant_id"],),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'OFFER_DRAFT', updated_at = ? WHERE application_id = ?",
                    (clock, r["application_id"]),
                )
                converted.append(
                    {"application_id": r["application_id"], "score": r["score"]}
                )
            return (
                {"req_id": req_id, "converted": converted, "count": len(converted)},
                req_id,
                "WAITLIST",
                "OFFER_DRAFT",
            )

        return execute_write_tool(
            self._db,
            profile="campus_ops",
            tool_name="cmp_convert_waitlist",
            operator_id=operator_id,
            allowed_roles=("CAMPUS_OPS", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "req_id": req_id,
                "count": count,
            },
            entity_type="requisition",
            default_entity_id=req_id,
            action_name="CONVERT_WAITLIST",
            handler=_run,
        )
