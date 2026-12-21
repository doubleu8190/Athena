"""笔试测评、面试排期冲突校验、回避原则、面评互盲与主管汇总服务。"""

from __future__ import annotations

import json
import sqlite3
from typing import Any

from mcp_servers.enterprise_recruitment.auth import (
    OperatorContext,
    assert_department_scope,
    project_bgc,
    project_candidate,
)
from mcp_servers.enterprise_recruitment.clock import (
    add_hours_iso,
    format_iso,
    parse_iso_datetime,
)
from mcp_servers.enterprise_recruitment.db import (
    RecruitmentDB,
    next_entity_id,
    replace_interview_interviewers,
)
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services import (
    execute_read_tool,
    execute_write_tool,
    optional_enum,
    require_enum,
)
from mcp_servers.enterprise_recruitment.state_machine import (
    assert_entity_state,
    assert_entity_transition,
)
from mcp_servers.enterprise_recruitment.vocab import (
    AVAILABILITY_SLOT_ACTIONS,
    FEEDBACK_RECOMMENDATIONS,
    INTERVIEW_MODES,
    INTERVIEW_ROUND_TYPES,
    INTERVIEW_SCHEDULE_ACTIONS,
    INTERVIEW_STATUSES,
    LEVELS,
)


def _intervals_overlap(s1: str, e1: str, s2: str, e2: str) -> bool:
    ds1, de1 = parse_iso_datetime(s1), parse_iso_datetime(e1)
    ds2, de2 = parse_iso_datetime(s2), parse_iso_datetime(e2)
    return ds1 < de2 and ds2 < de1


def _normalize_timestamp(value: str | None, field_name: str) -> str | None:
    if value is None or not value.strip():
        return None
    return format_iso(parse_iso_datetime(value, field_name))


def check_interview_rounds_complete(
    conn: sqlite3.Connection, application_id: str
) -> tuple[bool, dict[str, Any]]:
    """校验投递是否满足岗位要求的全部面试轮次与正向面评门禁（R10）。"""
    app_req = conn.execute(
        "SELECT a.application_id, r.required_interview_rounds_json "
        "FROM applications a JOIN requisitions r ON a.req_id = r.req_id "
        "WHERE a.application_id = ?",
        (application_id,),
    ).fetchone()
    if app_req is None:
        raise RecruitmentError(
            ErrorCode.NOT_FOUND, f"投递记录 {application_id} 不存在。"
        )
    required_rounds: list[str] = json.loads(app_req["required_interview_rounds_json"])
    round_rows = conn.execute(
        "SELECT i.round_type, i.interview_id, fb.recommendation "
        "FROM interviews i "
        "LEFT JOIN interview_feedbacks fb ON fb.interview_id = i.interview_id "
        "WHERE i.application_id = ? AND i.status = 'COMPLETED'",
        (application_id,),
    ).fetchall()
    round_types: set[str] = set()
    recs_by_round: dict[str, list[str]] = {}
    for row in round_rows:
        rtype = str(row["round_type"])
        round_types.add(rtype)
        if row["recommendation"] is not None:
            recs_by_round.setdefault(rtype, []).append(str(row["recommendation"]))

    missing_rounds: list[str] = []
    negative_rounds: list[str] = []
    for rtype in required_rounds:
        if rtype not in round_types:
            missing_rounds.append(rtype)
            continue
        recs = recs_by_round.get(rtype, [])
        if "NO_HIRE" in recs or not any(r in ("HIRE", "STRONG_HIRE") for r in recs):
            negative_rounds.append(rtype)

    ok = len(missing_rounds) == 0 and len(negative_rounds) == 0
    return ok, {
        "required_rounds": required_rounds,
        "missing_rounds": missing_rounds,
        "negative_or_unrated_rounds": negative_rounds,
    }


def _check_schedule_conflicts(
    conn: sqlite3.Connection,
    *,
    application_id: str,
    candidate_id: str,
    interviewer_ids: list[str],
    start_at: str,
    end_at: str,
    mode: str,
    room_id: str | None,
    exclude_interview_id: str | None = None,
) -> None:
    start_norm = format_iso(parse_iso_datetime(start_at, "start_at"))
    end_norm = format_iso(parse_iso_datetime(end_at, "end_at"))
    if parse_iso_datetime(end_norm) <= parse_iso_datetime(start_norm):
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER, "面试结束时间必须晚于开始时间。"
        )

    # 1. 面试官槽位冲突与既有面试重叠
    unique_interviewers = list(dict.fromkeys(interviewer_ids))
    if unique_interviewers:
        placeholders = ",".join("?" for _ in unique_interviewers)
        slot_rows = conn.execute(
            f"SELECT interviewer_id, slot_id, start_at, end_at, status, booked_interview_id "
            f"FROM interviewer_slots WHERE interviewer_id IN ({placeholders}) "
            f"AND status IN ('BOOKED', 'BLOCKED') AND start_at < ? AND end_at > ? "
            f"ORDER BY rowid ASC",
            [*unique_interviewers, end_norm, start_norm],
        ).fetchall()
        slots_by_interviewer: dict[str, list[sqlite3.Row]] = {}
        for slot in slot_rows:
            slots_by_interviewer.setdefault(str(slot["interviewer_id"]), []).append(slot)
        for emp_id in interviewer_ids:
            for slot in slots_by_interviewer.get(emp_id, ()):
                if (
                    exclude_interview_id
                    and slot["booked_interview_id"] == exclude_interview_id
                ):
                    continue
                if _intervals_overlap(
                    start_norm, end_norm, slot["start_at"], slot["end_at"]
                ):
                    raise RecruitmentError(
                        ErrorCode.SCHEDULE_CONFLICT,
                        f"面试官 {emp_id} 在时段 {start_at}~{end_at} 存在已占用或屏蔽槽位（{slot['slot_id']}）。",
                        {
                            "conflict_type": "INTERVIEWER_SLOT",
                            "interviewer_id": emp_id,
                            "slot_id": slot["slot_id"],
                        },
                    )

    conflict_clauses = ["a.candidate_id = ?"]
    active_params: list[Any] = [end_norm, start_norm, candidate_id]
    if unique_interviewers:
        iv_placeholders = ",".join("?" for _ in unique_interviewers)
        conflict_clauses.append(
            "EXISTS (SELECT 1 FROM interview_interviewers ii "
            f"WHERE ii.interview_id = i.interview_id AND ii.interviewer_id IN ({iv_placeholders}))"
        )
        active_params.extend(unique_interviewers)
    if mode == "ONSITE" and room_id:
        conflict_clauses.append("i.room_id = ?")
        active_params.append(room_id)
    active_sql = (
        "SELECT i.interview_id, i.application_id, i.room_id, i.interviewer_ids_json, "
        "i.start_at, i.end_at, a.candidate_id "
        "FROM interviews i JOIN applications a ON a.application_id = i.application_id "
        "WHERE i.status NOT IN ('CANCELLED', 'CANDIDATE_NO_SHOW') "
        "AND i.start_at < ? AND i.end_at > ? "
        f"AND ({' OR '.join(conflict_clauses)})"
    )
    if exclude_interview_id:
        active_sql += " AND i.interview_id != ?"
        active_params.append(exclude_interview_id)
    active_sql += " ORDER BY i.rowid ASC"
    active_ivs = conn.execute(active_sql, active_params).fetchall()
    for iv in active_ivs:
        if not _intervals_overlap(start_at, end_at, iv["start_at"], iv["end_at"]):
            continue
        iv_emps = set(json.loads(iv["interviewer_ids_json"]))
        overlap_emps = sorted(iv_emps.intersection(interviewer_ids))
        if overlap_emps:
            raise RecruitmentError(
                ErrorCode.SCHEDULE_CONFLICT,
                f"面试官 {overlap_emps} 在时段 {start_at}~{end_at} 与面试 {iv['interview_id']} 时间冲突。",
                {
                    "conflict_type": "INTERVIEWER_INTERVIEW",
                    "interviewer_ids": overlap_emps,
                    "conflict_interview_id": iv["interview_id"],
                },
            )
        if mode == "ONSITE" and room_id and iv["room_id"] == room_id:
            raise RecruitmentError(
                ErrorCode.SCHEDULE_CONFLICT,
                f"会议室 {room_id} 在时段 {start_at}~{end_at} 已被面试 {iv['interview_id']} 占用。",
                {
                    "conflict_type": "MEETING_ROOM",
                    "room_id": room_id,
                    "conflict_interview_id": iv["interview_id"],
                },
            )
        if iv["candidate_id"] == candidate_id:
            raise RecruitmentError(
                ErrorCode.SCHEDULE_CONFLICT,
                f"候选人 {candidate_id} 在时段 {start_at}~{end_at} 已有其他面试 {iv['interview_id']}。",
                {
                    "conflict_type": "CANDIDATE",
                    "candidate_id": candidate_id,
                    "conflict_interview_id": iv["interview_id"],
                },
            )


def _check_conflict_of_interest(
    conn: sqlite3.Connection,
    *,
    app_row: sqlite3.Row,
    cand_row: sqlite3.Row,
    interviewer_ids: list[str],
) -> None:
    referrer = app_row["referrer_employee_id"]
    if referrer and referrer in interviewer_ids:
        raise RecruitmentError(
            ErrorCode.INTERVIEWER_CONFLICT_OF_INTEREST,
            f"面试回避拦截：内推人 {referrer} 禁止担任被推荐人的任何轮次面试官。",
            {"interviewer_id": referrer, "reason": "REFERRER_CONFLICT"},
        )

    cand_company = (cand_row["current_company"] or "").strip()
    if not cand_company or not interviewer_ids:
        return
    unique_interviewers = list(dict.fromkeys(interviewer_ids))
    placeholders = ",".join("?" for _ in unique_interviewers)
    emp_rows = conn.execute(
        f"SELECT employee_id, prior_companies_json FROM employees "
        f"WHERE employee_id IN ({placeholders})",
        unique_interviewers,
    ).fetchall()
    employees = {str(row["employee_id"]): row for row in emp_rows}
    for emp_id in interviewer_ids:
        emp = employees.get(emp_id)
        if emp is None:
            raise RecruitmentError(ErrorCode.NOT_FOUND, f"面试官 {emp_id} 不存在。")
        prior_companies = set(json.loads(emp["prior_companies_json"]))
        if cand_company in prior_companies:
            raise RecruitmentError(
                ErrorCode.INTERVIEWER_CONFLICT_OF_INTEREST,
                f"面试回避拦截：面试官 {emp_id} 与候选人存在同前东家冲突（{cand_company}）。",
                {
                    "interviewer_id": emp_id,
                    "company": cand_company,
                    "reason": "PRIOR_COMPANY_CONFLICT",
                },
            )


class InterviewService:
    """笔试测评、面试排期、面评互盲与主管评估汇总服务。"""

    def __init__(self, db: RecruitmentDB, *, bound_operator: str | None = None) -> None:
        self._db = db
        self._bound_operator = bound_operator

    # ---------------- 笔试测评 (vendor_ops) ----------------

    def vop_assign_assessment(
        self,
        *,
        operator_id: str,
        application_id: str,
        test_template: str,
        valid_hours: float = 96.0,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            app = conn.execute(
                "SELECT * FROM applications WHERE application_id = ?", (application_id,)
            ).fetchone()
            if app is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"投递记录 {application_id} 不存在。"
                )
            old_stage = str(app["stage"])
            assert_entity_transition(
                "application",
                old_stage,
                "ASSESSMENT",
                entity_id=application_id,
                action="ASSIGN_ASSESSMENT",
                allow_same=True,
                message=f"投递 {application_id} 当前处于 {old_stage}，仅初筛或测评阶段可派发笔试。",
            )
            req = conn.execute(
                "SELECT assessment_pass_score FROM requisitions WHERE req_id = ?",
                (app["req_id"],),
            ).fetchone()
            pass_score = (
                float(req["assessment_pass_score"])
                if req and req["assessment_pass_score"] is not None
                else 75.0
            )
            asm_id = next_entity_id(
                conn, "assessments", "assessment_id", "ASM-2026-", width=3
            )
            deadline = add_hours_iso(clock, valid_hours)
            conn.execute(
                "INSERT INTO assessments (assessment_id, application_id, test_template, status, pass_score, score, assigned_at, deadline_at, completed_at, report_summary) "
                "VALUES (?, ?, ?, 'ASSIGNED', ?, NULL, ?, ?, NULL, NULL)",
                (asm_id, application_id, test_template, pass_score, clock, deadline),
            )
            if old_stage != "ASSESSMENT":
                conn.execute(
                    "UPDATE applications SET stage = 'ASSESSMENT', updated_at = ? WHERE application_id = ?",
                    (clock, application_id),
                )
            asm_row = dict(
                conn.execute(
                    "SELECT * FROM assessments WHERE assessment_id = ?", (asm_id,)
                ).fetchone()
            )
            return ({"assessment": asm_row}, asm_id, old_stage, "ASSIGNED")

        return execute_write_tool(
            self._db,
            profile="vendor_ops",
            tool_name="vop_assign_assessment",
            operator_id=operator_id,
            allowed_roles=("VENDOR_OPS", "HR_RECRUITER", "HR_LEAD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "application_id": application_id,
                "test_template": test_template,
                "valid_hours": valid_hours,
            },
            entity_type="assessment",
            default_entity_id=application_id,
            action_name="ASSIGN_ASSESSMENT",
            handler=_run,
        )

    def vop_get_assessment_result(
        self,
        *,
        operator_id: str,
        application_id: str | None = None,
        assessment_id: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            if assessment_id:
                row = conn.execute(
                    "SELECT * FROM assessments WHERE assessment_id = ?",
                    (assessment_id,),
                ).fetchone()
                if row is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"测评记录 {assessment_id} 不存在。"
                    )
                return {"items": [dict(row)], "total": 1}
            if application_id:
                rows = conn.execute(
                    "SELECT * FROM assessments WHERE application_id = ? ORDER BY assigned_at DESC",
                    (application_id,),
                ).fetchall()
                return {"items": [dict(r) for r in rows], "total": len(rows)}
            rows = conn.execute(
                "SELECT * FROM assessments ORDER BY assigned_at DESC LIMIT 50"
            ).fetchall()
            return {"items": [dict(r) for r in rows], "total": len(rows)}

        return execute_read_tool(
            self._db,
            profile="vendor_ops",
            tool_name="vop_get_assessment_result",
            operator_id=operator_id,
            allowed_roles=("VENDOR_OPS", "HR_RECRUITER", "HR_LEAD"),
            bound_operator=self._bound_operator,
            entity_type="assessment",
            entity_id=assessment_id or application_id or "ALL",
            handler=_run,
        )

    # ---------------- 面试排期 (recruiter) ----------------

    def rec_schedule_interview(
        self,
        *,
        operator_id: str,
        action: str,
        application_id: str | None = None,
        round_type: str | None = None,
        interviewer_ids: list[str] | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        mode: str = "VIDEO",
        room_id: str | None = None,
        interview_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, INTERVIEW_SCHEDULE_ACTIONS, "action")
        round_type = optional_enum(round_type, INTERVIEW_ROUND_TYPES, "round_type")
        mode = require_enum(mode or "VIDEO", INTERVIEW_MODES, "mode")
        if act == "FIND_SLOTS":

            def _find(
                conn: sqlite3.Connection, _op: OperatorContext, _clock: str
            ) -> dict[str, Any]:
                emps = interviewer_ids or []
                where = ["status = 'AVAILABLE'"]
                params: list[Any] = []
                if emps:
                    placeholders = ",".join("?" for _ in emps)
                    where.append(f"interviewer_id IN ({placeholders})")
                    params.extend(emps)
                start_filter = _normalize_timestamp(start_at, "start_at")
                end_filter = _normalize_timestamp(end_at, "end_at")
                if (
                    start_filter is not None
                    and end_filter is not None
                    and parse_iso_datetime(end_filter) <= parse_iso_datetime(start_filter)
                ):
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER, "end_at 必须晚于 start_at。"
                    )
                if start_filter is not None:
                    where.append("start_at >= ?")
                    params.append(start_filter)
                if end_filter is not None:
                    where.append("end_at <= ?")
                    params.append(end_filter)
                slots = [
                    dict(r)
                    for r in conn.execute(
                        f"SELECT * FROM interviewer_slots WHERE {' AND '.join(where)} ORDER BY start_at ASC LIMIT 50",
                        params,
                    ).fetchall()
                ]
                rooms = [
                    dict(r)
                    for r in conn.execute(
                        "SELECT * FROM meeting_rooms ORDER BY room_id ASC"
                    ).fetchall()
                ]
                return {"available_slots": slots, "meeting_rooms": rooms}

            return execute_read_tool(
                self._db,
                profile="recruiter",
                tool_name="rec_schedule_interview",
                operator_id=operator_id,
                allowed_roles=("HR_RECRUITER", "HR_LEAD", "CAMPUS_OPS"),
                bound_operator=self._bound_operator,
                entity_type="interview",
                entity_id=application_id or "FIND_SLOTS",
                handler=_find,
            )

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            if act == "SCHEDULE":
                if (
                    not application_id
                    or not round_type
                    or not interviewer_ids
                    or not start_at
                    or not end_at
                ):
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        "SCHEDULE 必须提供 application_id、round_type、interviewer_ids、start_at 与 end_at。",
                    )
                app = conn.execute(
                    "SELECT * FROM applications WHERE application_id = ?",
                    (application_id,),
                ).fetchone()
                if app is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"投递记录 {application_id} 不存在。"
                    )
                assert_entity_state(
                    "application",
                    str(app["stage"]),
                    ("APPLIED", "SCREENING", "ASSESSMENT", "INTERVIEWING"),
                    entity_id=application_id,
                    action="SCHEDULE",
                    message=f"投递 {application_id} 当前阶段为 {app['stage']}，不可安排面试。",
                )
                req = conn.execute(
                    "SELECT * FROM requisitions WHERE req_id = ?", (app["req_id"],)
                ).fetchone()
                cand = conn.execute(
                    "SELECT * FROM candidates WHERE candidate_id = ?",
                    (app["candidate_id"],),
                ).fetchone()

                # R06 笔试强门禁
                if int(req["assessment_required"]) == 1:
                    passed = conn.execute(
                        "SELECT 1 FROM assessments WHERE application_id = ? AND status = 'PASSED' LIMIT 1",
                        (application_id,),
                    ).fetchone()
                    if passed is None:
                        raise RecruitmentError(
                            ErrorCode.ASSESSMENT_NOT_PASSED,
                            f"岗位 {req['req_id']} 要求笔试通过后才可安排面试。",
                            {"application_id": application_id, "req_id": req["req_id"]},
                        )

                mode_u = (mode or "VIDEO").strip().upper()
                if mode_u == "ONSITE" and room_id:
                    rm = conn.execute(
                        "SELECT 1 FROM meeting_rooms WHERE room_id = ?", (room_id,)
                    ).fetchone()
                    if rm is None:
                        raise RecruitmentError(
                            ErrorCode.NOT_FOUND, f"会议室 {room_id} 不存在。"
                        )

                # R08 回避原则
                _check_conflict_of_interest(
                    conn, app_row=app, cand_row=cand, interviewer_ids=interviewer_ids
                )
                start_key = format_iso(parse_iso_datetime(start_at, "start_at"))
                end_key = format_iso(parse_iso_datetime(end_at, "end_at"))
                # R07 三维冲突校验
                _check_schedule_conflicts(
                    conn,
                    application_id=application_id,
                    candidate_id=cand["candidate_id"],
                    interviewer_ids=interviewer_ids,
                    start_at=start_key,
                    end_at=end_key,
                    mode=mode_u,
                    room_id=room_id,
                )

                cnt_row = conn.execute(
                    "SELECT COUNT(*) FROM interviews WHERE application_id = ? AND status != 'CANCELLED'",
                    (application_id,),
                ).fetchone()
                round_no = int(cnt_row[0]) + 1
                iv_id = next_entity_id(
                    conn, "interviews", "interview_id", "IV-2026-", width=3
                )
                feedback_due = add_hours_iso(end_key, 24.0)
                conn.execute(
                    "INSERT INTO interviews "
                    "(interview_id, application_id, round_no, round_type, mode, room_id, interviewer_ids_json, "
                    "start_at, end_at, status, feedback_due_at, sla_overdue) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'SCHEDULED', ?, 0)",
                    (
                        iv_id,
                        application_id,
                        round_no,
                        round_type,
                        mode_u,
                        room_id if mode_u == "ONSITE" else None,
                        json.dumps(interviewer_ids, ensure_ascii=False),
                        start_key,
                        end_key,
                        feedback_due,
                    ),
                )
                replace_interview_interviewers(conn, iv_id, interviewer_ids)
                # 占用匹配的 AVAILABLE 槽位
                for emp_id in interviewer_ids:
                    conn.execute(
                        "UPDATE interviewer_slots SET status = 'BOOKED', booked_interview_id = ? "
                        "WHERE interviewer_id = ? AND status = 'AVAILABLE' AND start_at < ? AND end_at > ?",
                        (iv_id, emp_id, end_key, start_key),
                    )
                if app["stage"] in ("APPLIED", "SCREENING", "ASSESSMENT"):
                    assert_entity_transition(
                        "application",
                        str(app["stage"]),
                        "INTERVIEWING",
                        entity_id=application_id,
                        action="SCHEDULE",
                    )
                    conn.execute(
                        "UPDATE applications SET stage = 'INTERVIEWING', updated_at = ? WHERE application_id = ?",
                        (clock, application_id),
                    )
                iv_row = dict(
                    conn.execute(
                        "SELECT * FROM interviews WHERE interview_id = ?", (iv_id,)
                    ).fetchone()
                )
                iv_row["interviewer_ids"] = json.loads(
                    iv_row.pop("interviewer_ids_json")
                )
                return ({"interview": iv_row}, iv_id, None, "SCHEDULED")

            if act == "RESCHEDULE":
                if not interview_id or not start_at or not end_at:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        "RESCHEDULE 必须提供 interview_id、start_at 与 end_at。",
                    )
                iv = conn.execute(
                    "SELECT * FROM interviews WHERE interview_id = ?", (interview_id,)
                ).fetchone()
                if iv is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"面试 {interview_id} 不存在。"
                    )
                assert_entity_state(
                    "interview",
                    str(iv["status"]),
                    ("SCHEDULED", "CANDIDATE_CONFIRMED", "RESCHEDULE_REQUESTED"),
                    entity_id=interview_id,
                    action="RESCHEDULE",
                    message=f"面试 {interview_id} 状态为 {iv['status']}，不可改期。",
                )
                assert_entity_transition(
                    "interview",
                    str(iv["status"]),
                    "SCHEDULED",
                    entity_id=interview_id,
                    action="RESCHEDULE",
                    allow_same=True,
                )
                app = conn.execute(
                    "SELECT * FROM applications WHERE application_id = ?",
                    (iv["application_id"],),
                ).fetchone()
                cand = conn.execute(
                    "SELECT * FROM candidates WHERE candidate_id = ?",
                    (app["candidate_id"],),
                ).fetchone()
                new_interviewers = interviewer_ids or json.loads(
                    iv["interviewer_ids_json"]
                )
                new_mode = (mode or iv["mode"]).strip().upper()
                new_room = room_id if room_id is not None else iv["room_id"]
                _check_conflict_of_interest(
                    conn, app_row=app, cand_row=cand, interviewer_ids=new_interviewers
                )
                start_key = format_iso(parse_iso_datetime(start_at, "start_at"))
                end_key = format_iso(parse_iso_datetime(end_at, "end_at"))
                _check_schedule_conflicts(
                    conn,
                    application_id=iv["application_id"],
                    candidate_id=cand["candidate_id"],
                    interviewer_ids=new_interviewers,
                    start_at=start_key,
                    end_at=end_key,
                    mode=new_mode,
                    room_id=new_room,
                    exclude_interview_id=interview_id,
                )
                # 释放旧槽位并占用新槽位
                conn.execute(
                    "UPDATE interviewer_slots SET status = 'AVAILABLE', booked_interview_id = NULL "
                    "WHERE booked_interview_id = ?",
                    (interview_id,),
                )
                feedback_due = add_hours_iso(end_key, 24.0)
                conn.execute(
                    "UPDATE interviews SET start_at = ?, end_at = ?, mode = ?, room_id = ?, "
                    "interviewer_ids_json = ?, status = 'SCHEDULED', feedback_due_at = ? WHERE interview_id = ?",
                    (
                        start_key,
                        end_key,
                        new_mode,
                        new_room if new_mode == "ONSITE" else None,
                        json.dumps(new_interviewers, ensure_ascii=False),
                        feedback_due,
                        interview_id,
                    ),
                )
                replace_interview_interviewers(
                    conn, interview_id, new_interviewers
                )
                for emp_id in new_interviewers:
                    conn.execute(
                        "UPDATE interviewer_slots SET status = 'BOOKED', booked_interview_id = ? "
                        "WHERE interviewer_id = ? AND status = 'AVAILABLE' AND start_at < ? AND end_at > ?",
                        (interview_id, emp_id, end_key, start_key),
                    )
                iv_row = dict(
                    conn.execute(
                        "SELECT * FROM interviews WHERE interview_id = ?",
                        (interview_id,),
                    ).fetchone()
                )
                iv_row["interviewer_ids"] = json.loads(
                    iv_row.pop("interviewer_ids_json")
                )
                return ({"interview": iv_row}, interview_id, iv["status"], "SCHEDULED")

            if act == "CANCEL":
                if not interview_id:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER, "CANCEL 必须提供 interview_id。"
                    )
                iv = conn.execute(
                    "SELECT * FROM interviews WHERE interview_id = ?", (interview_id,)
                ).fetchone()
                if iv is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"面试 {interview_id} 不存在。"
                    )
                assert_entity_transition(
                    "interview",
                    str(iv["status"]),
                    "CANCELLED",
                    entity_id=interview_id,
                    action="CANCEL",
                    message=(
                        "已完成面试不可取消。"
                        if iv["status"] == "COMPLETED"
                        else f"面试 {interview_id} 状态为 {iv['status']}，不可取消。"
                    ),
                )
                conn.execute(
                    "UPDATE interviews SET status = 'CANCELLED' WHERE interview_id = ?",
                    (interview_id,),
                )
                conn.execute(
                    "UPDATE interviewer_slots SET status = 'AVAILABLE', booked_interview_id = NULL "
                    "WHERE booked_interview_id = ?",
                    (interview_id,),
                )
                return (
                    {"interview_id": interview_id, "status": "CANCELLED"},
                    interview_id,
                    iv["status"],
                    "CANCELLED",
                )

            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER,
                f"不支持的 action={action!r}，仅支持 FIND_SLOTS/SCHEDULE/RESCHEDULE/CANCEL。",
            )

        return execute_write_tool(
            self._db,
            profile="recruiter",
            tool_name="rec_schedule_interview",
            operator_id=operator_id,
            allowed_roles=("HR_RECRUITER", "HR_LEAD", "CAMPUS_OPS"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "action": act,
                "application_id": application_id,
                "round_type": round_type,
                "interviewer_ids": interviewer_ids,
                "start_at": start_at,
                "end_at": end_at,
                "mode": mode,
                "room_id": room_id,
                "interview_id": interview_id,
            },
            entity_type="interview",
            default_entity_id=interview_id or application_id or "NEW_IV",
            action_name=act,
            handler=_run,
        )

    # ---------------- Interviewer Profile 工具 (5) ----------------

    def iv_list_my_interviews(
        self,
        *,
        operator_id: str,
        status: str | None = None,
        date_from: str | None = None,
        date_to: str | None = None,
    ) -> dict[str, Any]:
        status = optional_enum(status, INTERVIEW_STATUSES, "status")
        date_from_key = _normalize_timestamp(date_from, "date_from")
        date_to_key = _normalize_timestamp(date_to, "date_to")
        if (
            date_from_key is not None
            and date_to_key is not None
            and parse_iso_datetime(date_from_key) > parse_iso_datetime(date_to_key)
        ):
            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER, "date_from 不能晚于 date_to。"
            )

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            where = ["ii.interviewer_id = ?"]
            params: list[Any] = [op.employee_id]
            if status:
                where.append("i.status = ?")
                params.append(status)
            if date_from_key is not None:
                where.append("i.start_at >= ?")
                params.append(date_from_key)
            if date_to_key is not None:
                where.append("i.start_at <= ?")
                params.append(date_to_key)
            rows = conn.execute(
                f"SELECT i.*, a.req_id, r.job_title, c.name AS candidate_name, "
                f"CASE WHEN fb.feedback_id IS NULL THEN 0 ELSE 1 END AS _my_feedback_submitted "
                f"FROM interview_interviewers ii "
                f"JOIN interviews i ON i.interview_id = ii.interview_id "
                f"JOIN applications a ON i.application_id = a.application_id "
                f"JOIN requisitions r ON a.req_id = r.req_id "
                f"JOIN candidates c ON a.candidate_id = c.candidate_id "
                f"LEFT JOIN interview_feedbacks fb "
                f"ON fb.interview_id = i.interview_id AND fb.interviewer_id = ii.interviewer_id "
                f"WHERE {' AND '.join(where)} ORDER BY i.start_at ASC, i.interview_id ASC",
                params,
            ).fetchall()
            items = []
            for r in rows:
                d = dict(r)
                submitted = bool(d.pop("_my_feedback_submitted"))
                d["interviewer_ids"] = json.loads(d.pop("interviewer_ids_json"))
                d["sla_overdue"] = bool(d["sla_overdue"])
                d["my_feedback_submitted"] = submitted
                items.append(d)
            return {"items": items, "total": len(items)}

        return execute_read_tool(
            self._db,
            profile="interviewer",
            tool_name="iv_list_my_interviews",
            operator_id=operator_id,
            allowed_roles=(
                "INTERVIEWER",
                "HIRING_MANAGER",
                "DEPT_VP",
                "HR_RECRUITER",
                "HR_LEAD",
            ),
            bound_operator=self._bound_operator,
            entity_type="interview",
            entity_id=operator_id,
            handler=_run,
        )

    def iv_get_interview_brief(
        self, *, operator_id: str, interview_id: str
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            iv = conn.execute(
                "SELECT * FROM interviews WHERE interview_id = ?", (interview_id,)
            ).fetchone()
            if iv is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"面试 {interview_id} 不存在。"
                )
            assigned = json.loads(iv["interviewer_ids_json"])
            if op.employee_id not in assigned:
                raise RecruitmentError(
                    ErrorCode.PERMISSION_DENIED,
                    f"员工 {op.employee_id} 非面试 {interview_id} 的指派面试官，无权查看。",
                )
            app = conn.execute(
                "SELECT * FROM applications WHERE application_id = ?",
                (iv["application_id"],),
            ).fetchone()
            cand = conn.execute(
                "SELECT * FROM candidates WHERE candidate_id = ?",
                (app["candidate_id"],),
            ).fetchone()
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (app["req_id"],)
            ).fetchone()
            assessments = [
                {
                    "assessment_id": a["assessment_id"],
                    "test_template": a["test_template"],
                    "status": a["status"],
                    "score": a["score"],
                    "pass_score": a["pass_score"],
                }
                for a in conn.execute(
                    "SELECT * FROM assessments WHERE application_id = ? ORDER BY assigned_at DESC",
                    (app["application_id"],),
                ).fetchall()
            ]
            # R09 面评互盲约束：本人未提交当前场次面评前，隐藏同投递所有他人面评
            my_fb = conn.execute(
                "SELECT * FROM interview_feedbacks WHERE interview_id = ? AND interviewer_id = ?",
                (interview_id, op.employee_id),
            ).fetchone()
            if my_fb is None:
                blind_masked = True
                peer_feedbacks: list[dict[str, Any]] = []
            else:
                blind_masked = False
                peer_feedbacks = []
                for fb in conn.execute(
                    "SELECT * FROM interview_feedbacks WHERE application_id = ? ORDER BY submitted_at ASC",
                    (app["application_id"],),
                ).fetchall():
                    fbd = dict(fb)
                    fbd["dimension_scores"] = json.loads(
                        fbd.pop("dimension_scores_json")
                    )
                    peer_feedbacks.append(fbd)

            ivd = dict(iv)
            ivd["interviewer_ids"] = assigned
            ivd.pop("interviewer_ids_json", None)
            ivd["sla_overdue"] = bool(ivd["sla_overdue"])
            return {
                "interview": ivd,
                "requisition": {
                    "req_id": req["req_id"],
                    "job_title": req["job_title"],
                    "department_id": req["department_id"],
                    "level": req["level"],
                    "required_interview_rounds": json.loads(
                        req["required_interview_rounds_json"]
                    ),
                },
                "candidate": project_candidate(cand, viewer_role="interviewer"),
                "assessments": assessments,
                "blind_masked": blind_masked,
                "peer_feedbacks": peer_feedbacks,
            }

        return execute_read_tool(
            self._db,
            profile="interviewer",
            tool_name="iv_get_interview_brief",
            operator_id=operator_id,
            allowed_roles=(
                "INTERVIEWER",
                "HIRING_MANAGER",
                "DEPT_VP",
                "HR_RECRUITER",
                "HR_LEAD",
            ),
            bound_operator=self._bound_operator,
            entity_type="interview",
            entity_id=interview_id,
            handler=_run,
        )

    def iv_manage_availability_slots(
        self,
        *,
        operator_id: str,
        action: str,
        start_at: str | None = None,
        end_at: str | None = None,
        slot_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, AVAILABILITY_SLOT_ACTIONS, "action")
        if act == "LIST":

            def _list(
                conn: sqlite3.Connection, op: OperatorContext, _clock: str
            ) -> dict[str, Any]:
                rows = conn.execute(
                    "SELECT * FROM interviewer_slots WHERE interviewer_id = ? ORDER BY start_at ASC",
                    (op.employee_id,),
                ).fetchall()
                return {"items": [dict(r) for r in rows], "total": len(rows)}

            return execute_read_tool(
                self._db,
                profile="interviewer",
                tool_name="iv_manage_availability_slots",
                operator_id=operator_id,
                allowed_roles=(
                    "INTERVIEWER",
                    "HIRING_MANAGER",
                    "DEPT_VP",
                    "HR_RECRUITER",
                    "HR_LEAD",
                ),
                bound_operator=self._bound_operator,
                entity_type="interviewer_slot",
                entity_id=operator_id,
                handler=_list,
            )

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, _clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            if act == "ADD":
                if not start_at or not end_at:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        "ADD 槽位必须提供 start_at 与 end_at。",
                    )
                start_key = format_iso(parse_iso_datetime(start_at, "start_at"))
                end_key = format_iso(parse_iso_datetime(end_at, "end_at"))
                if parse_iso_datetime(end_key) <= parse_iso_datetime(start_key):
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER, "end_at 必须晚于 start_at。"
                    )
                new_id = next_entity_id(
                    conn, "interviewer_slots", "slot_id", "SLT-2026-", width=4
                )
                conn.execute(
                    "INSERT INTO interviewer_slots (slot_id, interviewer_id, start_at, end_at, status, booked_interview_id) "
                    "VALUES (?, ?, ?, ?, 'AVAILABLE', NULL)",
                    (new_id, op.employee_id, start_key, end_key),
                )
                row = dict(
                    conn.execute(
                        "SELECT * FROM interviewer_slots WHERE slot_id = ?", (new_id,)
                    ).fetchone()
                )
                return ({"slot": row}, new_id, None, "AVAILABLE")

            if act == "BLOCK":
                if not slot_id:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER, "BLOCK 必须提供 slot_id。"
                    )
                slot = conn.execute(
                    "SELECT * FROM interviewer_slots WHERE slot_id = ?", (slot_id,)
                ).fetchone()
                if slot is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"槽位 {slot_id} 不存在。"
                    )
                if slot["interviewer_id"] != op.employee_id:
                    raise RecruitmentError(
                        ErrorCode.PERMISSION_DENIED, "仅可屏蔽本人的时间槽。"
                    )
                if slot["status"] == "BOOKED":
                    raise RecruitmentError(
                        ErrorCode.SLOT_BOOKED_CANNOT_BLOCK,
                        f"槽位 {slot_id} 已预约面试 {slot['booked_interview_id']}，不可屏蔽。",
                    )
                conn.execute(
                    "UPDATE interviewer_slots SET status = 'BLOCKED' WHERE slot_id = ?",
                    (slot_id,),
                )
                row = dict(
                    conn.execute(
                        "SELECT * FROM interviewer_slots WHERE slot_id = ?", (slot_id,)
                    ).fetchone()
                )
                return ({"slot": row}, slot_id, slot["status"], "BLOCKED")

            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER,
                f"不支持的 action={action!r}，仅支持 LIST/ADD/BLOCK。",
            )

        return execute_write_tool(
            self._db,
            profile="interviewer",
            tool_name="iv_manage_availability_slots",
            operator_id=operator_id,
            allowed_roles=(
                "INTERVIEWER",
                "HIRING_MANAGER",
                "DEPT_VP",
                "HR_RECRUITER",
                "HR_LEAD",
            ),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "action": act,
                "start_at": start_at,
                "end_at": end_at,
                "slot_id": slot_id,
            },
            entity_type="interviewer_slot",
            default_entity_id=slot_id or operator_id,
            action_name=act,
            handler=_run,
        )

    def iv_submit_feedback(
        self,
        *,
        operator_id: str,
        interview_id: str,
        recommendation: str,
        overall_score: float,
        dimension_scores: dict[str, float],
        strengths: str,
        concerns: str,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        rec_u = require_enum(recommendation, FEEDBACK_RECOMMENDATIONS, "recommendation")
        if not (1.0 <= float(overall_score) <= 5.0):
            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER, "overall_score 须在 1.0–5.0 之间。"
            )

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            iv = conn.execute(
                "SELECT * FROM interviews WHERE interview_id = ?", (interview_id,)
            ).fetchone()
            if iv is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"面试 {interview_id} 不存在。"
                )
            assigned = json.loads(iv["interviewer_ids_json"])
            if op.employee_id not in assigned:
                raise RecruitmentError(
                    ErrorCode.PERMISSION_DENIED,
                    f"员工 {op.employee_id} 非面试 {interview_id} 的指派面试官。",
                )
            old_iv_status = str(iv["status"])
            if old_iv_status != "COMPLETED":
                assert_entity_transition(
                    "interview",
                    old_iv_status,
                    "COMPLETED",
                    entity_id=interview_id,
                    action="SUBMIT_FEEDBACK",
                    message=f"面试 {interview_id} 状态为 {old_iv_status}，不可提交面评。",
                )

            dup = conn.execute(
                "SELECT feedback_id FROM interview_feedbacks WHERE interview_id = ? AND interviewer_id = ?",
                (interview_id, op.employee_id),
            ).fetchone()
            if dup is not None:
                raise RecruitmentError(
                    ErrorCode.FEEDBACK_ALREADY_SUBMITTED,
                    f"面试官 {op.employee_id} 已为面试 {interview_id} 提交过面评（{dup['feedback_id']}）。",
                )

            fb_id = next_entity_id(
                conn, "interview_feedbacks", "feedback_id", "FB-2026-", width=3
            )
            conn.execute(
                "INSERT INTO interview_feedbacks "
                "(feedback_id, interview_id, application_id, interviewer_id, recommendation, overall_score, "
                "dimension_scores_json, strengths, concerns, submitted_at) "
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                (
                    fb_id,
                    interview_id,
                    iv["application_id"],
                    op.employee_id,
                    rec_u,
                    float(overall_score),
                    json.dumps(dimension_scores, ensure_ascii=False),
                    strengths,
                    concerns,
                    clock,
                ),
            )
            old_iv_status = str(iv["status"])
            if old_iv_status in (
                "SCHEDULED",
                "CANDIDATE_CONFIRMED",
                "RESCHEDULE_REQUESTED",
            ):
                conn.execute(
                    "UPDATE interviews SET status = 'COMPLETED' WHERE interview_id = ?",
                    (interview_id,),
                )

            # 若该场次全部面试官均已交面评，解除 sla_overdue
            submitted_set = {
                r["interviewer_id"]
                for r in conn.execute(
                    "SELECT interviewer_id FROM interview_feedbacks WHERE interview_id = ?",
                    (interview_id,),
                ).fetchall()
            }
            if set(assigned).issubset(submitted_set):
                conn.execute(
                    "UPDATE interviews SET sla_overdue = 0 WHERE interview_id = ?",
                    (interview_id,),
                )

            # 返回解锁后的全部同行面评
            all_fbs = []
            for fb in conn.execute(
                "SELECT * FROM interview_feedbacks WHERE application_id = ? ORDER BY submitted_at ASC",
                (iv["application_id"],),
            ).fetchall():
                fbd = dict(fb)
                fbd["dimension_scores"] = json.loads(fbd.pop("dimension_scores_json"))
                all_fbs.append(fbd)

            return (
                {
                    "feedback_id": fb_id,
                    "blind_unlocked": True,
                    "application_feedbacks": all_fbs,
                },
                fb_id,
                old_iv_status,
                "COMPLETED",
            )

        return execute_write_tool(
            self._db,
            profile="interviewer",
            tool_name="iv_submit_feedback",
            operator_id=operator_id,
            allowed_roles=(
                "INTERVIEWER",
                "HIRING_MANAGER",
                "DEPT_VP",
                "HR_RECRUITER",
                "HR_LEAD",
            ),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "interview_id": interview_id,
                "recommendation": rec_u,
                "overall_score": overall_score,
                "dimension_scores": dimension_scores,
                "strengths": strengths,
                "concerns": concerns,
            },
            entity_type="interview_feedback",
            default_entity_id=interview_id,
            action_name="SUBMIT_FEEDBACK",
            handler=_run,
        )

    def iv_report_candidate_no_show(
        self,
        *,
        operator_id: str,
        interview_id: str,
        note: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, op: OperatorContext, _clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            iv = conn.execute(
                "SELECT * FROM interviews WHERE interview_id = ?", (interview_id,)
            ).fetchone()
            if iv is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"面试 {interview_id} 不存在。"
                )
            if op.employee_id not in json.loads(iv["interviewer_ids_json"]):
                raise RecruitmentError(
                    ErrorCode.PERMISSION_DENIED, "仅指派面试官可上报候选人缺席。"
                )
            assert_entity_transition(
                "interview",
                str(iv["status"]),
                "CANDIDATE_NO_SHOW",
                entity_id=interview_id,
                action="REPORT_NO_SHOW",
                message=f"面试 {interview_id} 当前状态为 {iv['status']}，不可标记缺席。",
            )
            conn.execute(
                "UPDATE interviews SET status = 'CANDIDATE_NO_SHOW' WHERE interview_id = ?",
                (interview_id,),
            )
            conn.execute(
                "UPDATE interviewer_slots SET status = 'AVAILABLE', booked_interview_id = NULL WHERE booked_interview_id = ?",
                (interview_id,),
            )
            return (
                {
                    "interview_id": interview_id,
                    "status": "CANDIDATE_NO_SHOW",
                    "note": note,
                },
                interview_id,
                iv["status"],
                "CANDIDATE_NO_SHOW",
            )

        return execute_write_tool(
            self._db,
            profile="interviewer",
            tool_name="iv_report_candidate_no_show",
            operator_id=operator_id,
            allowed_roles=(
                "INTERVIEWER",
                "HIRING_MANAGER",
                "DEPT_VP",
                "HR_RECRUITER",
                "HR_LEAD",
            ),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "interview_id": interview_id,
                "note": note,
            },
            entity_type="interview",
            default_entity_id=interview_id,
            action_name="REPORT_NO_SHOW",
            handler=_run,
        )

    # ---------------- Hiring Manager 评估汇总与定级建议 ----------------

    def hm_get_candidate_evaluation_summary(
        self, *, operator_id: str, application_id: str
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            app = conn.execute(
                "SELECT * FROM applications WHERE application_id = ?", (application_id,)
            ).fetchone()
            if app is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"投递记录 {application_id} 不存在。"
                )
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (app["req_id"],)
            ).fetchone()
            assert_department_scope(conn, op, req["department_id"])
            cand = conn.execute(
                "SELECT * FROM candidates WHERE candidate_id = ?",
                (app["candidate_id"],),
            ).fetchone()
            assessments = [
                dict(r)
                for r in conn.execute(
                    "SELECT * FROM assessments WHERE application_id = ? ORDER BY assigned_at ASC",
                    (application_id,),
                ).fetchall()
            ]
            feedbacks = []
            for fb in conn.execute(
                "SELECT * FROM interview_feedbacks WHERE application_id = ? ORDER BY submitted_at ASC",
                (application_id,),
            ).fetchall():
                fbd = dict(fb)
                fbd["dimension_scores"] = json.loads(fbd.pop("dimension_scores_json"))
                feedbacks.append(fbd)
            bgc = conn.execute(
                "SELECT * FROM background_checks WHERE application_id = ? ORDER BY initiated_at DESC LIMIT 1",
                (application_id,),
            ).fetchone()
            rounds_ok, rounds_detail = check_interview_rounds_complete(
                conn, application_id
            )
            allow_sal = rounds_ok or app["stage"] in (
                "OFFER_DRAFT",
                "OFFER_APPROVAL",
                "OFFER_EXTENDED",
                "NEGOTIATING",
                "OFFER_ACCEPTED",
            )
            return {
                "application": dict(app),
                "candidate": project_candidate(
                    cand, viewer_role="hiring_manager", allow_hm_salary=allow_sal
                ),
                "assessments": assessments,
                "feedbacks": feedbacks,
                "rounds_complete": rounds_ok,
                "rounds_detail": rounds_detail,
                "background_check": project_bgc(bgc, viewer_role="hiring_manager"),
            }

        return execute_read_tool(
            self._db,
            profile="hiring_manager",
            tool_name="hm_get_candidate_evaluation_summary",
            operator_id=operator_id,
            allowed_roles=("HIRING_MANAGER", "DEPT_VP", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            entity_type="application",
            entity_id=application_id,
            handler=_run,
        )

    def hm_submit_level_and_comp_proposal(
        self,
        *,
        operator_id: str,
        application_id: str,
        proposed_level: str,
        proposed_monthly_salary_cny: float,
        justification: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        proposed_level = require_enum(proposed_level, LEVELS, "proposed_level")

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            app = conn.execute(
                "SELECT * FROM applications WHERE application_id = ?", (application_id,)
            ).fetchone()
            if app is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"投递记录 {application_id} 不存在。"
                )
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (app["req_id"],)
            ).fetchone()
            assert_department_scope(conn, op, req["department_id"])

            old_stage = str(app["stage"])
            assert_entity_state(
                "application",
                old_stage,
                ("INTERVIEWING", "OFFER_DRAFT"),
                entity_id=application_id,
                action="SUBMIT_LEVEL_COMP_PROPOSAL",
                message=f"投递 {application_id} 当前阶段为 {old_stage}，仅 INTERVIEWING/OFFER_DRAFT 允许提交定级定薪建议。",
            )
            rounds_ok, rounds_detail = check_interview_rounds_complete(
                conn, application_id
            )
            if not rounds_ok:
                raise RecruitmentError(
                    ErrorCode.INTERVIEW_ROUNDS_INCOMPLETE,
                    f"投递 {application_id} 尚未完成岗位要求的全部面试轮次或存在未通过面评，不可提交定级定薪建议。",
                    rounds_detail,
                )
            new_stage = "OFFER_DRAFT" if old_stage == "INTERVIEWING" else old_stage
            assert_entity_transition(
                "application",
                old_stage,
                new_stage,
                entity_id=application_id,
                action="SUBMIT_LEVEL_COMP_PROPOSAL",
                allow_same=True,
            )
            conn.execute(
                "UPDATE applications SET hm_proposed_level = ?, hm_proposed_salary_cny = ?, "
                "screening_note = COALESCE(screening_note, '') || ?, stage = ?, updated_at = ? "
                "WHERE application_id = ?",
                (
                    proposed_level,
                    float(proposed_monthly_salary_cny),
                    f" [HM定薪建议:{proposed_level}/{proposed_monthly_salary_cny}] {justification}",
                    new_stage,
                    clock,
                    application_id,
                ),
            )
            updated = dict(
                conn.execute(
                    "SELECT * FROM applications WHERE application_id = ?",
                    (application_id,),
                ).fetchone()
            )
            return ({"application": updated}, application_id, old_stage, new_stage)

        return execute_write_tool(
            self._db,
            profile="hiring_manager",
            tool_name="hm_submit_level_and_comp_proposal",
            operator_id=operator_id,
            allowed_roles=("HIRING_MANAGER", "DEPT_VP", "HR_LEAD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "application_id": application_id,
                "proposed_level": proposed_level,
                "proposed_monthly_salary_cny": proposed_monthly_salary_cny,
                "justification": justification,
            },
            entity_type="application",
            default_entity_id=application_id,
            action_name="SUBMIT_LEVEL_COMP_PROPOSAL",
            handler=_run,
        )
