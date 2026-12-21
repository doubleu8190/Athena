"""候选人建档、投递、黑名单拦截、冷却期校验、猎头归属判重与人才库捞回服务。"""

from __future__ import annotations

import json
import sqlite3
from typing import Any

from mcp_servers.enterprise_recruitment.auth import (
    OperatorContext,
    assert_department_scope,
    get_subtree_department_ids,
    project_bgc,
    project_candidate,
)
from mcp_servers.enterprise_recruitment.clock import add_days_iso, parse_iso_datetime
from mcp_servers.enterprise_recruitment.db import RecruitmentDB, next_entity_id
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services import (
    execute_read_tool,
    execute_write_tool,
    optional_enum,
    require_enum,
)
from mcp_servers.enterprise_recruitment.services.interview_service import (
    check_interview_rounds_complete,
)
from mcp_servers.enterprise_recruitment.state_machine import (
    assert_entity_state,
    assert_entity_transition,
)
from mcp_servers.enterprise_recruitment.vocab import (
    ADVANCE_TARGET_STAGES,
    APPLICATION_ADVANCE_ACTIONS,
    APPLICATION_STAGES,
    POOL_CATEGORIES,
    RESUME_SCREENING_DECISIONS,
    SOURCE_CHANNELS,
    TALENT_POOL_ACTIONS,
)

TERMINAL_STAGES = frozenset(
    {"REJECTED", "WITHDRAWN", "NO_SHOW", "TALENT_POOLED", "ONBOARDED"}
)

CANDIDATE_PAYLOAD_FIELDS = frozenset(
    {
        "name",
        "phone",
        "email",
        "id_card_last4",
        "city",
        "years_experience",
        "education_degree",
        "school",
        "current_company",
        "current_title",
        "current_salary_monthly_cny",
        "expected_salary_monthly_cny",
        "skills",
        "resume_summary",
        "is_campus_grad",
        "graduation_year",
        "bgc_consent_signed",
    }
)


def _validate_candidate_payload(payload: Any) -> None:
    if not isinstance(payload, dict):
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER, "candidate_payload 必须是对象。"
        )
    unknown = sorted(set(payload) - CANDIDATE_PAYLOAD_FIELDS)
    if unknown:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"candidate_payload 包含不支持的字段：{', '.join(unknown)}。",
        )
    missing = [
        field
        for field in ("name", "phone", "email")
        if not isinstance(payload.get(field), str) or not payload[field].strip()
    ]
    if missing:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"candidate_payload 缺少必填字段：{', '.join(missing)}。",
        )
    for field in (
        "id_card_last4",
        "city",
        "education_degree",
        "school",
        "current_company",
        "current_title",
        "resume_summary",
    ):
        if payload.get(field) is not None and not isinstance(payload[field], str):
            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER, f"candidate_payload.{field} 必须是字符串。"
            )
    for field in (
        "years_experience",
        "current_salary_monthly_cny",
        "expected_salary_monthly_cny",
    ):
        value = payload.get(field)
        if value is not None and (
            isinstance(value, bool) or not isinstance(value, (int, float))
        ):
            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER, f"candidate_payload.{field} 必须是数字。"
            )
    graduation_year = payload.get("graduation_year")
    if graduation_year is not None and (
        isinstance(graduation_year, bool) or not isinstance(graduation_year, int)
    ):
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            "candidate_payload.graduation_year 必须是整数。",
        )
    for field in ("is_campus_grad", "bgc_consent_signed"):
        if payload.get(field) is not None and not isinstance(payload[field], bool):
            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER, f"candidate_payload.{field} 必须是布尔值。"
            )
    skills = payload.get("skills")
    if skills is not None and (
        not isinstance(skills, list)
        or any(not isinstance(skill, str) for skill in skills)
    ):
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER, "candidate_payload.skills 必须是字符串数组。"
        )


REFERRAL_BONUS_BY_LEVEL: dict[str, float] = {
    "P5": 5000.0,
    "P6": 8000.0,
    "P7": 12000.0,
    "P8": 20000.0,
    "P9": 30000.0,
    "M1": 12000.0,
    "M2": 20000.0,
    "M3": 30000.0,
}


def _check_blacklist(conn: sqlite3.Connection, *, phone: str, email: str) -> None:
    row = conn.execute(
        "SELECT blacklist_id, reason_code, reason_detail FROM blacklist_entries "
        "WHERE active = 1 AND (phone = ? OR email = ?) LIMIT 1",
        (phone, email),
    ).fetchone()
    if row is not None:
        raise RecruitmentError(
            ErrorCode.CANDIDATE_BLACKLISTED,
            f"候选人命中黑名单（{row['reason_code']}：{row['reason_detail']}），拒绝建档或投递。",
            {"blacklist_id": row["blacklist_id"], "reason_code": row["reason_code"]},
        )


def _check_duplicate_and_cooldown(
    conn: sqlite3.Connection,
    *,
    candidate_id: str,
    req_id: str,
    department_id: str,
    clock_iso: str,
    exempt_cooldown: bool = False,
) -> None:
    clock_dt = parse_iso_datetime(clock_iso)
    # 1. 同岗位未完结投递拦截
    active_app = conn.execute(
        "SELECT application_id, stage FROM applications "
        "WHERE candidate_id = ? AND req_id = ? AND stage NOT IN ('REJECTED', 'WITHDRAWN', 'NO_SHOW', 'TALENT_POOLED', 'ONBOARDED') "
        "LIMIT 1",
        (candidate_id, req_id),
    ).fetchone()
    if active_app is not None:
        raise RecruitmentError(
            ErrorCode.DUPLICATE_APPLICATION,
            f"候选人 {candidate_id} 已在岗位 {req_id} 存在进行中的投递 {active_app['application_id']}（阶段 {active_app['stage']}）。",
            {
                "application_id": active_app["application_id"],
                "stage": active_app["stage"],
            },
        )

    if exempt_cooldown:
        return

    # 2. 同岗位 90 天冷却期（依据 cooldown_until）
    same_req_rejected = conn.execute(
        "SELECT application_id, cooldown_until FROM applications "
        "WHERE candidate_id = ? AND req_id = ? AND stage = 'REJECTED' AND cooldown_until IS NOT NULL "
        "ORDER BY updated_at DESC LIMIT 1",
        (candidate_id, req_id),
    ).fetchone()
    if (
        same_req_rejected is not None
        and parse_iso_datetime(same_req_rejected["cooldown_until"]) > clock_dt
    ):
        raise RecruitmentError(
            ErrorCode.COOLDOWN_ACTIVE,
            f"候选人 {candidate_id} 在岗位 {req_id} 处于 90 天复投冷却期内（截止 {same_req_rejected['cooldown_until']}）。",
            {
                "previous_application_id": same_req_rejected["application_id"],
                "cooldown_until": same_req_rejected["cooldown_until"],
            },
        )

    # 3. 同二级部门 30 天冷却期
    dept_rejected = conn.execute(
        "SELECT a.application_id, a.updated_at FROM applications a "
        "JOIN requisitions r ON a.req_id = r.req_id "
        "WHERE a.candidate_id = ? AND r.department_id = ? AND a.stage = 'REJECTED' "
        "ORDER BY a.updated_at DESC LIMIT 1",
        (candidate_id, department_id),
    ).fetchone()
    if dept_rejected is not None:
        dept_cd_until = add_days_iso(dept_rejected["updated_at"], 30)
        if parse_iso_datetime(dept_cd_until) > clock_dt:
            raise RecruitmentError(
                ErrorCode.COOLDOWN_ACTIVE,
                f"候选人 {candidate_id} 在部门 {department_id} 处于 30 天复投冷却期内（截止 {dept_cd_until}）。",
                {
                    "previous_application_id": dept_rejected["application_id"],
                    "cooldown_until": dept_cd_until,
                },
            )


def _upsert_candidate(
    conn: sqlite3.Connection,
    payload: dict[str, Any],
    clock_iso: str,
) -> sqlite3.Row:
    _validate_candidate_payload(payload)
    phone = str(payload.get("phone") or "").strip()
    email = str(payload.get("email") or "").strip()
    name = str(payload.get("name") or "").strip()
    _check_blacklist(conn, phone=phone, email=email)

    existing = conn.execute(
        "SELECT * FROM candidates WHERE phone = ? OR email = ? LIMIT 1",
        (phone, email),
    ).fetchone()
    if existing is not None:
        return existing

    cid = next_entity_id(conn, "candidates", "candidate_id", "CAND-2026-", width=3)
    skills = payload.get("skills") or []
    consent = 1 if payload.get("bgc_consent_signed") else 0
    conn.execute(
        "INSERT INTO candidates "
        "(candidate_id, name, phone, email, id_card_last4, city, years_experience, education_degree, "
        "school, current_company, current_title, current_salary_monthly_cny, expected_salary_monthly_cny, "
        "skills_json, resume_summary, is_campus_grad, graduation_year, bgc_consent_signed, "
        "bgc_consent_signed_at, created_at, updated_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        (
            cid,
            name,
            phone,
            email,
            str(payload.get("id_card_last4") or "0000"),
            str(payload.get("city") or "上海"),
            float(payload.get("years_experience") or 0.0),
            str(payload.get("education_degree") or "本科"),
            str(payload.get("school") or "未知院校"),
            payload.get("current_company"),
            payload.get("current_title"),
            payload.get("current_salary_monthly_cny"),
            payload.get("expected_salary_monthly_cny"),
            json.dumps(skills, ensure_ascii=False),
            str(payload.get("resume_summary") or f"{name}投递简历"),
            1 if payload.get("is_campus_grad") else 0,
            payload.get("graduation_year"),
            consent,
            clock_iso if consent else None,
            clock_iso,
            clock_iso,
        ),
    )
    return conn.execute(
        "SELECT * FROM candidates WHERE candidate_id = ?", (cid,)
    ).fetchone()


def _create_referral_bonus_if_needed(
    conn: sqlite3.Connection,
    *,
    application_id: str,
    req_row: sqlite3.Row,
    referrer_employee_id: str | None,
) -> dict[str, Any] | None:
    if not referrer_employee_id:
        return None
    ref_emp = conn.execute(
        "SELECT * FROM employees WHERE employee_id = ? AND employment_status = 'ACTIVE'",
        (referrer_employee_id,),
    ).fetchone()
    if ref_emp is None:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"内推人 {referrer_employee_id} 不存在或非在职。",
        )
    ref_roles = set(json.loads(ref_emp["roles_json"]))
    ineligible_reason = None
    if str(ref_emp["department_id"]).startswith("DEPT_HR") or not ref_roles.isdisjoint(
        {"HR_RECRUITER", "HR_LEAD", "HRD", "COMP_LEAD", "VENDOR_OPS", "CAMPUS_OPS"}
    ):
        ineligible_reason = "人力资源部员工推荐不享受内推现金奖励"
    elif referrer_employee_id == req_row["hiring_manager_id"]:
        ineligible_reason = "用人部门主管本人推荐不享受内推现金奖励"
    elif "EXECUTIVE" in ref_roles or "CFO" in ref_roles:
        ineligible_reason = "集团高管推荐不享受内推现金奖励"

    bonus_id = next_entity_id(
        conn, "referral_bonuses", "bonus_id", "REF-2026-", width=3
    )
    if ineligible_reason:
        status = "INELIGIBLE_POLICY"
        amount = 0.0
    else:
        status = "PENDING_ONBOARD"
        amount = REFERRAL_BONUS_BY_LEVEL.get(req_row["level"], 8000.0)
    conn.execute(
        "INSERT INTO referral_bonuses "
        "(bonus_id, application_id, referrer_employee_id, candidate_level, bonus_amount_cny, eligible_date, status, ineligible_reason) "
        "VALUES (?, ?, ?, ?, ?, NULL, ?, ?)",
        (
            bonus_id,
            application_id,
            referrer_employee_id,
            req_row["level"],
            amount,
            status,
            ineligible_reason,
        ),
    )
    return {
        "bonus_id": bonus_id,
        "status": status,
        "bonus_amount_cny": amount,
        "ineligible_reason": ineligible_reason,
    }


def _ensure_ownership_record(
    conn: sqlite3.Connection,
    *,
    candidate_id: str,
    owner_type: str,
    agency_id: str | None,
    window_days: int,
    clock_iso: str,
) -> dict[str, Any]:
    active = conn.execute(
        "SELECT * FROM agency_ownerships WHERE candidate_id = ? AND status = 'ACTIVE' LIMIT 1",
        (candidate_id,),
    ).fetchone()
    if active is not None:
        return dict(active)
    own_id = next_entity_id(
        conn, "agency_ownerships", "ownership_id", "OWN-2026-", width=3
    )
    expires_at = add_days_iso(clock_iso, window_days)
    conn.execute(
        "INSERT INTO agency_ownerships (ownership_id, candidate_id, owner_type, agency_id, effective_at, expires_at, status) "
        "VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE')",
        (own_id, candidate_id, owner_type, agency_id, clock_iso, expires_at),
    )
    return {
        "ownership_id": own_id,
        "candidate_id": candidate_id,
        "owner_type": owner_type,
        "agency_id": agency_id,
        "effective_at": clock_iso,
        "expires_at": expires_at,
        "status": "ACTIVE",
    }


class CandidateService:
    """候选人建档、投递、初筛、猎头归属判重与人才库领域服务。"""

    def __init__(self, db: RecruitmentDB, *, bound_operator: str | None = None) -> None:
        self._db = db
        self._bound_operator = bound_operator

    def rec_submit_application(
        self,
        *,
        operator_id: str,
        req_id: str,
        candidate_payload: dict[str, Any],
        source_channel: str = "DIRECT",
        referrer_employee_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        channel = require_enum(
            source_channel or "DIRECT", SOURCE_CHANNELS, "source_channel"
        )

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
            ).fetchone()
            if req is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"招聘需求 {req_id} 不存在。"
                )
            if req["status"] != "OPEN":
                raise RecruitmentError(
                    ErrorCode.REQ_NOT_OPEN,
                    f"岗位 {req_id} 当前状态为 {req['status']}，不接收新投递。",
                    {"req_id": req_id, "status": req["status"]},
                )
            cand = _upsert_candidate(conn, candidate_payload, clock)
            _check_duplicate_and_cooldown(
                conn,
                candidate_id=cand["candidate_id"],
                req_id=req_id,
                department_id=req["department_id"],
                clock_iso=clock,
            )
            app_id = next_entity_id(
                conn, "applications", "application_id", "APP-2026-", width=3
            )
            conn.execute(
                "INSERT INTO applications "
                "(application_id, candidate_id, req_id, source_channel, referrer_employee_id, agency_id, "
                "stage, applied_at, updated_at) "
                "VALUES (?, ?, ?, ?, ?, NULL, 'APPLIED', ?, ?)",
                (
                    app_id,
                    cand["candidate_id"],
                    req_id,
                    channel,
                    referrer_employee_id,
                    clock,
                    clock,
                ),
            )
            owner_type = "REFERRAL" if channel == "REFERRAL" else "DIRECT"
            ownership = _ensure_ownership_record(
                conn,
                candidate_id=cand["candidate_id"],
                owner_type=owner_type,
                agency_id=None,
                window_days=180,
                clock_iso=clock,
            )
            referral_bonus = None
            if channel == "REFERRAL" and referrer_employee_id:
                referral_bonus = _create_referral_bonus_if_needed(
                    conn,
                    application_id=app_id,
                    req_row=req,
                    referrer_employee_id=referrer_employee_id,
                )
            app_row = dict(
                conn.execute(
                    "SELECT * FROM applications WHERE application_id = ?", (app_id,)
                ).fetchone()
            )
            return (
                {
                    "application": app_row,
                    "candidate": project_candidate(cand, viewer_role="recruiter"),
                    "ownership": ownership,
                    "referral_bonus": referral_bonus,
                },
                app_id,
                None,
                "APPLIED",
            )

        return execute_write_tool(
            self._db,
            profile="recruiter",
            tool_name="rec_submit_application",
            operator_id=operator_id,
            allowed_roles=("HR_RECRUITER", "HR_LEAD", "CAMPUS_OPS", "VENDOR_OPS"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "req_id": req_id,
                "candidate_payload": candidate_payload,
                "source_channel": channel,
                "referrer_employee_id": referrer_employee_id,
            },
            entity_type="application",
            default_entity_id=req_id,
            action_name="SUBMIT_APPLICATION",
            handler=_run,
        )

    def vop_submit_agency_candidate(
        self,
        *,
        operator_id: str,
        agency_id: str,
        req_id: str,
        candidate_payload: dict[str, Any],
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            agency = conn.execute(
                "SELECT * FROM agencies WHERE agency_id = ?", (agency_id,)
            ).fetchone()
            if agency is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"猎头供应商 {agency_id} 不存在。"
                )
            if agency["status"] != "ACTIVE":
                raise RecruitmentError(
                    ErrorCode.AGENCY_SUSPENDED,
                    f"猎头供应商 {agency_id}（{agency['agency_name']}）当前已停用，禁止推荐候选人。",
                    {"agency_id": agency_id, "status": agency["status"]},
                )
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (req_id,)
            ).fetchone()
            if req is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"招聘需求 {req_id} 不存在。"
                )
            if req["status"] != "OPEN":
                raise RecruitmentError(
                    ErrorCode.REQ_NOT_OPEN, f"岗位 {req_id} 非在招状态。"
                )

            cand = _upsert_candidate(conn, candidate_payload, clock)
            clock_dt = parse_iso_datetime(clock)
            # R05 归属权保护期判重
            active_own = conn.execute(
                "SELECT * FROM agency_ownerships WHERE candidate_id = ? AND status = 'ACTIVE' LIMIT 1",
                (cand["candidate_id"],),
            ).fetchone()
            if (
                active_own is not None
                and parse_iso_datetime(active_own["expires_at"]) > clock_dt
            ):
                if (
                    active_own["owner_type"] != "AGENCY"
                    or active_own["agency_id"] != agency_id
                ):
                    raise RecruitmentError(
                        ErrorCode.AGENCY_OWNERSHIP_CONFLICT,
                        f"候选人 {cand['candidate_id']} 处于归属权保护期内（归属方：{active_own['owner_type']}"
                        f"{'/' + active_own['agency_id'] if active_own['agency_id'] else ''}，到期 {active_own['expires_at']}），猎头 {agency_id} 撞单拦截。",
                        {
                            "candidate_id": cand["candidate_id"],
                            "existing_owner_type": active_own["owner_type"],
                            "existing_agency_id": active_own["agency_id"],
                            "expires_at": active_own["expires_at"],
                            "submitting_agency_id": agency_id,
                        },
                    )

            _check_duplicate_and_cooldown(
                conn,
                candidate_id=cand["candidate_id"],
                req_id=req_id,
                department_id=req["department_id"],
                clock_iso=clock,
            )

            app_id = next_entity_id(
                conn, "applications", "application_id", "APP-2026-", width=3
            )
            conn.execute(
                "INSERT INTO applications "
                "(application_id, candidate_id, req_id, source_channel, referrer_employee_id, agency_id, "
                "stage, applied_at, updated_at) "
                "VALUES (?, ?, ?, 'AGENCY', NULL, ?, 'APPLIED', ?, ?)",
                (app_id, cand["candidate_id"], req_id, agency_id, clock, clock),
            )
            ownership = _ensure_ownership_record(
                conn,
                candidate_id=cand["candidate_id"],
                owner_type="AGENCY",
                agency_id=agency_id,
                window_days=int(agency["ownership_window_days"]),
                clock_iso=clock,
            )
            app_row = dict(
                conn.execute(
                    "SELECT * FROM applications WHERE application_id = ?", (app_id,)
                ).fetchone()
            )
            return (
                {
                    "application": app_row,
                    "candidate": project_candidate(cand, viewer_role="vendor_ops"),
                    "ownership": ownership,
                },
                app_id,
                None,
                "APPLIED",
            )

        return execute_write_tool(
            self._db,
            profile="vendor_ops",
            tool_name="vop_submit_agency_candidate",
            operator_id=operator_id,
            allowed_roles=("VENDOR_OPS", "HR_LEAD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "agency_id": agency_id,
                "req_id": req_id,
                "candidate_payload": candidate_payload,
            },
            entity_type="application",
            default_entity_id=req_id,
            action_name="SUBMIT_AGENCY_CANDIDATE",
            handler=_run,
        )

    def rec_list_applications(
        self,
        *,
        operator_id: str,
        req_id: str | None = None,
        stage: str | None = None,
        source_channel: str | None = None,
        keyword: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        stage = optional_enum(stage, APPLICATION_STAGES, "stage")
        source_channel = optional_enum(
            source_channel, SOURCE_CHANNELS, "source_channel"
        )

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            where: list[str] = []
            params: list[Any] = []
            if req_id:
                where.append("a.req_id = ?")
                params.append(req_id)
            if stage:
                where.append("a.stage = ?")
                params.append(stage)
            if source_channel:
                where.append("a.source_channel = ?")
                params.append(source_channel)
            if keyword:
                kw = f"%{keyword.strip()}%"
                where.append(
                    "(c.name LIKE ? OR c.skills_json LIKE ? OR r.job_title LIKE ?)"
                )
                params.extend([kw, kw, kw])
            clause = f"WHERE {' AND '.join(where)}" if where else ""
            total = int(
                conn.execute(
                    f"SELECT COUNT(*) FROM applications a "
                    f"JOIN candidates c ON a.candidate_id = c.candidate_id "
                    f"JOIN requisitions r ON a.req_id = r.req_id {clause}",
                    params,
                ).fetchone()[0]
            )
            rows = conn.execute(
                f"SELECT a.*, c.name AS candidate_name, c.city AS candidate_city, r.job_title, r.department_id "
                f"FROM applications a "
                f"JOIN candidates c ON a.candidate_id = c.candidate_id "
                f"JOIN requisitions r ON a.req_id = r.req_id {clause} "
                f"ORDER BY a.application_id ASC LIMIT ? OFFSET ?",
                [*params, limit, offset],
            ).fetchall()
            return {
                "items": [dict(r) for r in rows],
                "total": total,
                "limit": limit,
                "offset": offset,
            }

        return execute_read_tool(
            self._db,
            profile="recruiter",
            tool_name="rec_list_applications",
            operator_id=operator_id,
            allowed_roles=(
                "HR_RECRUITER",
                "HR_LEAD",
                "HRD",
                "CAMPUS_OPS",
                "VENDOR_OPS",
            ),
            bound_operator=self._bound_operator,
            entity_type="application",
            entity_id=req_id or "ALL",
            handler=_run,
        )

    def rec_get_application_detail(
        self, *, operator_id: str, application_id: str
    ) -> dict[str, Any]:
        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            app = conn.execute(
                "SELECT * FROM applications WHERE application_id = ?", (application_id,)
            ).fetchone()
            if app is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"投递记录 {application_id} 不存在。"
                )
            cand = conn.execute(
                "SELECT * FROM candidates WHERE candidate_id = ?",
                (app["candidate_id"],),
            ).fetchone()
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (app["req_id"],)
            ).fetchone()
            assessments = [
                dict(r)
                for r in conn.execute(
                    "SELECT * FROM assessments WHERE application_id = ? ORDER BY assigned_at ASC",
                    (application_id,),
                ).fetchall()
            ]
            interviews = []
            for iv in conn.execute(
                "SELECT * FROM interviews WHERE application_id = ? ORDER BY round_no ASC, interview_id ASC",
                (application_id,),
            ).fetchall():
                ivd = dict(iv)
                ivd["interviewer_ids"] = json.loads(ivd.pop("interviewer_ids_json"))
                ivd["sla_overdue"] = bool(ivd["sla_overdue"])
                interviews.append(ivd)
            feedbacks = []
            for fb in conn.execute(
                "SELECT * FROM interview_feedbacks WHERE application_id = ? ORDER BY submitted_at ASC",
                (application_id,),
            ).fetchall():
                fbd = dict(fb)
                fbd["dimension_scores"] = json.loads(fbd.pop("dimension_scores_json"))
                feedbacks.append(fbd)
            offers = [
                dict(r)
                for r in conn.execute(
                    "SELECT * FROM offers WHERE application_id = ? ORDER BY version_no ASC",
                    (application_id,),
                ).fetchall()
            ]
            bgc = conn.execute(
                "SELECT * FROM background_checks WHERE application_id = ? ORDER BY initiated_at DESC LIMIT 1",
                (application_id,),
            ).fetchone()
            handoff = conn.execute(
                "SELECT * FROM onboarding_handoffs WHERE application_id = ?",
                (application_id,),
            ).fetchone()

            return {
                "application": dict(app),
                "candidate": project_candidate(cand, viewer_role="recruiter"),
                "requisition": {
                    "req_id": req["req_id"],
                    "job_title": req["job_title"],
                    "department_id": req["department_id"],
                    "level": req["level"],
                    "status": req["status"],
                    "assessment_required": bool(req["assessment_required"]),
                    "required_interview_rounds": json.loads(
                        req["required_interview_rounds_json"]
                    ),
                },
                "assessments": assessments,
                "interviews": interviews,
                "feedbacks": feedbacks,
                "offers": offers,
                "background_check": project_bgc(bgc, viewer_role="recruiter"),
                "onboarding_handoff": dict(handoff) if handoff else None,
            }

        return execute_read_tool(
            self._db,
            profile="recruiter",
            tool_name="rec_get_application_detail",
            operator_id=operator_id,
            allowed_roles=("HR_RECRUITER", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            entity_type="application",
            entity_id=application_id,
            handler=_run,
        )

    def rec_advance_or_reject_application(
        self,
        *,
        operator_id: str,
        application_id: str,
        action: str,
        target_stage: str | None = None,
        reason: str = "",
        pool_category: str = "SILVER_MEDALIST",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, APPLICATION_ADVANCE_ACTIONS, "action")
        target_stage = optional_enum(
            target_stage, ADVANCE_TARGET_STAGES, "target_stage"
        )
        pool_category = require_enum(pool_category, POOL_CATEGORIES, "pool_category")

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
            req = conn.execute(
                "SELECT * FROM requisitions WHERE req_id = ?", (app["req_id"],)
            ).fetchone()
            old_stage = str(app["stage"])

            if act == "ADVANCE":
                next_stage = (target_stage or "").strip().upper()
                if not next_stage:
                    if old_stage == "APPLIED":
                        next_stage = "SCREENING"
                    elif old_stage == "SCREENING":
                        next_stage = (
                            "ASSESSMENT"
                            if int(req["assessment_required"]) == 1
                            else "INTERVIEWING"
                        )
                    elif old_stage == "ASSESSMENT":
                        next_stage = "INTERVIEWING"
                    elif old_stage == "INTERVIEWING":
                        next_stage = "OFFER_DRAFT"
                    else:
                        assert_entity_state(
                            "application",
                            old_stage,
                            ("APPLIED", "SCREENING", "ASSESSMENT", "INTERVIEWING"),
                            entity_id=application_id,
                            action="ADVANCE",
                            message=f"阶段 {old_stage} 无法自动推进，请指定合法操作。",
                        )
                assert_entity_transition(
                    "application",
                    old_stage,
                    next_stage,
                    entity_id=application_id,
                    action="ADVANCE",
                )
                if (
                    next_stage == "INTERVIEWING"
                    and int(req["assessment_required"]) == 1
                ):
                    passed = conn.execute(
                        "SELECT 1 FROM assessments WHERE application_id = ? AND status = 'PASSED' LIMIT 1",
                        (application_id,),
                    ).fetchone()
                    if passed is None:
                        raise RecruitmentError(
                            ErrorCode.ASSESSMENT_NOT_PASSED,
                            f"岗位 {req['req_id']} 要求笔试通过，投递 {application_id} 尚未通过测评。",
                            {"application_id": application_id, "req_id": req["req_id"]},
                        )
                if next_stage == "OFFER_DRAFT":
                    rounds_ok, rounds_detail = check_interview_rounds_complete(
                        conn, application_id
                    )
                    if not rounds_ok:
                        raise RecruitmentError(
                            ErrorCode.INTERVIEW_ROUNDS_INCOMPLETE,
                            f"投递 {application_id} 尚未通过全部必要面试轮次，禁止进入 OFFER_DRAFT。",
                            rounds_detail,
                        )
                conn.execute(
                    "UPDATE applications SET stage = ?, screening_note = COALESCE(NULLIF(?, ''), screening_note), updated_at = ? "
                    "WHERE application_id = ?",
                    (next_stage, reason, clock, application_id),
                )
                updated = dict(
                    conn.execute(
                        "SELECT * FROM applications WHERE application_id = ?",
                        (application_id,),
                    ).fetchone()
                )
                return ({"application": updated}, application_id, old_stage, next_stage)

            if act == "REJECT":
                assert_entity_transition(
                    "application",
                    old_stage,
                    "REJECTED",
                    entity_id=application_id,
                    action="REJECT",
                    message=(
                        "已入职投递不可淘汰。"
                        if old_stage == "ONBOARDED"
                        else f"投递 {application_id} 当前阶段为 {old_stage}，不可直接淘汰（Offer 或待入职阶段须走撤回或爽约流程）。"
                    ),
                )
                cooldown_until = add_days_iso(clock, 90)
                conn.execute(
                    "UPDATE applications SET stage = 'REJECTED', rejection_reason = ?, cooldown_until = ?, updated_at = ? "
                    "WHERE application_id = ?",
                    (reason or "未通过评估", cooldown_until, clock, application_id),
                )
                updated = dict(
                    conn.execute(
                        "SELECT * FROM applications WHERE application_id = ?",
                        (application_id,),
                    ).fetchone()
                )
                return ({"application": updated}, application_id, old_stage, "REJECTED")

            if act == "TALENT_POOL":
                assert_entity_transition(
                    "application",
                    old_stage,
                    "TALENT_POOLED",
                    entity_id=application_id,
                    action="TALENT_POOL",
                    message=f"阶段 {old_stage} 不可直接归档入人才库。",
                )
                conn.execute(
                    "UPDATE applications SET stage = 'TALENT_POOLED', updated_at = ? WHERE application_id = ?",
                    (clock, application_id),
                )
                cand = conn.execute(
                    "SELECT skills_json FROM candidates WHERE candidate_id = ?",
                    (app["candidate_id"],),
                ).fetchone()
                pool_id = next_entity_id(
                    conn, "talent_pool_entries", "pool_id", "POOL-2026-", width=3
                )
                conn.execute(
                    "INSERT INTO talent_pool_entries (pool_id, candidate_id, pool_category, tags_json, note, last_contacted_at, status, created_at) "
                    "VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', ?)",
                    (
                        pool_id,
                        app["candidate_id"],
                        pool_category,
                        cand["skills_json"],
                        reason,
                        clock,
                        clock,
                    ),
                )
                updated = dict(
                    conn.execute(
                        "SELECT * FROM applications WHERE application_id = ?",
                        (application_id,),
                    ).fetchone()
                )
                return (
                    {"application": updated, "pool_id": pool_id},
                    application_id,
                    old_stage,
                    "TALENT_POOLED",
                )

            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER,
                f"不支持的 action={action!r}，仅支持 ADVANCE/REJECT/TALENT_POOL。",
            )

        return execute_write_tool(
            self._db,
            profile="recruiter",
            tool_name="rec_advance_or_reject_application",
            operator_id=operator_id,
            allowed_roles=("HR_RECRUITER", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "application_id": application_id,
                "action": act,
                "target_stage": target_stage,
                "reason": reason,
                "pool_category": pool_category,
            },
            entity_type="application",
            default_entity_id=application_id,
            action_name=act,
            handler=_run,
        )

    def rec_manage_talent_pool(
        self,
        *,
        operator_id: str,
        action: str,
        skills: list[str] | None = None,
        pool_category: str | None = None,
        candidate_id: str | None = None,
        target_req_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, TALENT_POOL_ACTIONS, "action")
        pool_category = optional_enum(pool_category, POOL_CATEGORIES, "pool_category")
        if act == "SEARCH":

            def _search(
                conn: sqlite3.Connection, _op: OperatorContext, _clock: str
            ) -> dict[str, Any]:
                where = ["t.status = 'ACTIVE'"]
                params: list[Any] = []
                if pool_category:
                    where.append("t.pool_category = ?")
                    params.append(pool_category)
                rows = conn.execute(
                    f"SELECT t.*, c.name, c.city, c.years_experience, c.skills_json, c.current_title "
                    f"FROM talent_pool_entries t JOIN candidates c ON t.candidate_id = c.candidate_id "
                    f"WHERE {' AND '.join(where)} ORDER BY t.pool_id ASC",
                    params,
                ).fetchall()
                items = []
                wanted = {s.lower() for s in (skills or [])}
                for r in rows:
                    d = dict(r)
                    tags = json.loads(d.pop("tags_json"))
                    cand_skills = json.loads(d.pop("skills_json"))
                    d["tags"] = tags
                    d["skills"] = cand_skills
                    if wanted:
                        hay = {x.lower() for x in tags + cand_skills}
                        if not any(any(w in h for h in hay) for w in wanted):
                            continue
                    items.append(d)
                return {"items": items, "total": len(items)}

            return execute_read_tool(
                self._db,
                profile="recruiter",
                tool_name="rec_manage_talent_pool",
                operator_id=operator_id,
                allowed_roles=("HR_RECRUITER", "HR_LEAD", "HRD"),
                bound_operator=self._bound_operator,
                entity_type="talent_pool",
                entity_id=pool_category or "SEARCH",
                handler=_search,
            )

        if act == "REACTIVATE":

            def _reactivate(
                conn: sqlite3.Connection, _op: OperatorContext, clock: str
            ) -> tuple[dict[str, Any], str, str | None, str | None]:
                if not candidate_id or not target_req_id:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        "REACTIVATE 必须提供 candidate_id 与 target_req_id。",
                    )
                cand = conn.execute(
                    "SELECT * FROM candidates WHERE candidate_id = ?", (candidate_id,)
                ).fetchone()
                if cand is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"候选人 {candidate_id} 不存在。"
                    )
                _check_blacklist(conn, phone=cand["phone"], email=cand["email"])

                req = conn.execute(
                    "SELECT * FROM requisitions WHERE req_id = ?", (target_req_id,)
                ).fetchone()
                if req is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"目标岗位 {target_req_id} 不存在。"
                    )
                if req["status"] != "OPEN":
                    raise RecruitmentError(
                        ErrorCode.REQ_NOT_OPEN, f"目标岗位 {target_req_id} 非在招状态。"
                    )

                # 人才库主动捞回豁免普通冷却期，但仍校验同岗位未完结投递
                _check_duplicate_and_cooldown(
                    conn,
                    candidate_id=candidate_id,
                    req_id=target_req_id,
                    department_id=req["department_id"],
                    clock_iso=clock,
                    exempt_cooldown=True,
                )
                app_id = next_entity_id(
                    conn, "applications", "application_id", "APP-2026-", width=3
                )
                next_stage = (
                    "INTERVIEWING"
                    if int(req["assessment_required"]) == 0
                    else "SCREENING"
                )
                conn.execute(
                    "INSERT INTO applications "
                    "(application_id, candidate_id, req_id, source_channel, stage, screening_note, applied_at, updated_at) "
                    "VALUES (?, ?, ?, 'TALENT_POOL', ?, '人才库主动捞回（豁免冷却期）', ?, ?)",
                    (app_id, candidate_id, target_req_id, next_stage, clock, clock),
                )
                conn.execute(
                    "UPDATE talent_pool_entries SET status = 'REACTIVATED', last_contacted_at = ? "
                    "WHERE candidate_id = ? AND status = 'ACTIVE'",
                    (clock, candidate_id),
                )
                app_row = dict(
                    conn.execute(
                        "SELECT * FROM applications WHERE application_id = ?", (app_id,)
                    ).fetchone()
                )
                return (
                    {"application": app_row, "cooldown_exempted": True},
                    app_id,
                    "TALENT_POOLED",
                    next_stage,
                )

            return execute_write_tool(
                self._db,
                profile="recruiter",
                tool_name="rec_manage_talent_pool",
                operator_id=operator_id,
                allowed_roles=("HR_RECRUITER", "HR_LEAD", "HRD"),
                bound_operator=self._bound_operator,
                idempotency_key=idempotency_key,
                request_payload={
                    "operator_id": operator_id,
                    "action": act,
                    "candidate_id": candidate_id,
                    "target_req_id": target_req_id,
                },
                entity_type="talent_pool",
                default_entity_id=candidate_id or "REACTIVATE",
                action_name="REACTIVATE",
                handler=_reactivate,
            )

        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"不支持的 action={action!r}，仅支持 SEARCH/REACTIVATE。",
        )

    def hm_list_department_candidates(
        self,
        *,
        operator_id: str,
        req_id: str | None = None,
        stage: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        stage = optional_enum(stage, APPLICATION_STAGES, "stage")

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            allowed_depts = get_subtree_department_ids(conn, op.managed_department_ids)
            if req_id:
                req = conn.execute(
                    "SELECT department_id FROM requisitions WHERE req_id = ?", (req_id,)
                ).fetchone()
                if req is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"岗位 {req_id} 不存在。"
                    )
                assert_department_scope(conn, op, req["department_id"])

            if (
                not allowed_depts
                and "HR_LEAD" not in op.roles
                and "HRD" not in op.roles
            ):
                raise RecruitmentError(
                    ErrorCode.DEPARTMENT_SCOPE_DENIED, "未配置管辖部门。"
                )

            where: list[str] = []
            params: list[Any] = []
            if allowed_depts and "HR_LEAD" not in op.roles and "HRD" not in op.roles:
                placeholders = ",".join("?" for _ in allowed_depts)
                where.append(f"r.department_id IN ({placeholders})")
                params.extend(sorted(allowed_depts))
            if req_id:
                where.append("a.req_id = ?")
                params.append(req_id)
            if stage:
                where.append("a.stage = ?")
                params.append(stage)
            clause = f"WHERE {' AND '.join(where)}" if where else ""
            total = int(
                conn.execute(
                    f"SELECT COUNT(*) FROM applications a JOIN requisitions r ON a.req_id = r.req_id {clause}",
                    params,
                ).fetchone()[0]
            )
            rows = conn.execute(
                f"SELECT a.*, c.name, c.phone, c.email, c.id_card_last4, c.city, c.years_experience, "
                f"c.education_degree, c.school, c.current_company, c.current_title, "
                f"c.current_salary_monthly_cny, c.expected_salary_monthly_cny, c.skills_json, "
                f"c.resume_summary, c.is_campus_grad, c.graduation_year, "
                f"r.job_title, r.department_id "
                f"FROM applications a "
                f"JOIN candidates c ON a.candidate_id = c.candidate_id "
                f"JOIN requisitions r ON a.req_id = r.req_id {clause} "
                f"ORDER BY a.application_id ASC LIMIT ? OFFSET ?",
                [*params, limit, offset],
            ).fetchall()
            items = []
            for r in rows:
                d = dict(r)
                allow_sal = d["stage"] in (
                    "OFFER_DRAFT",
                    "OFFER_APPROVAL",
                    "OFFER_EXTENDED",
                    "NEGOTIATING",
                    "OFFER_ACCEPTED",
                )
                items.append(
                    {
                        "application_id": d["application_id"],
                        "req_id": d["req_id"],
                        "job_title": d["job_title"],
                        "department_id": d["department_id"],
                        "stage": d["stage"],
                        "source_channel": d["source_channel"],
                        "applied_at": d["applied_at"],
                        "candidate": project_candidate(
                            d, viewer_role="hiring_manager", allow_hm_salary=allow_sal
                        ),
                    }
                )
            return {"items": items, "total": total, "limit": limit, "offset": offset}

        return execute_read_tool(
            self._db,
            profile="hiring_manager",
            tool_name="hm_list_department_candidates",
            operator_id=operator_id,
            allowed_roles=("HIRING_MANAGER", "DEPT_VP", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            entity_type="application",
            entity_id=req_id or "DEPARTMENT",
            handler=_run,
        )

    def hm_submit_resume_screening(
        self,
        *,
        operator_id: str,
        application_id: str,
        decision: str,
        comment: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        dec = require_enum(decision, RESUME_SCREENING_DECISIONS, "decision")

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
                ("APPLIED", "SCREENING"),
                entity_id=application_id,
                action=f"HM_SCREEN_{dec}",
                message=f"投递 {application_id} 当前处于 {old_stage}，仅 APPLIED/SCREENING 阶段允许主管初筛。",
            )
            if dec == "PASS":
                next_stage = (
                    "ASSESSMENT"
                    if int(req["assessment_required"]) == 1
                    else "INTERVIEWING"
                )
                assert_entity_transition(
                    "application",
                    old_stage,
                    next_stage,
                    entity_id=application_id,
                    action="HM_SCREEN_PASS",
                )
                conn.execute(
                    "UPDATE applications SET stage = ?, screening_note = ?, updated_at = ? WHERE application_id = ?",
                    (
                        next_stage,
                        f"[HM初筛通过] {comment}".strip(),
                        clock,
                        application_id,
                    ),
                )
            elif dec == "REJECT":
                next_stage = "REJECTED"
                assert_entity_transition(
                    "application",
                    old_stage,
                    next_stage,
                    entity_id=application_id,
                    action="HM_SCREEN_REJECT",
                )
                cd_until = add_days_iso(clock, 90)
                conn.execute(
                    "UPDATE applications SET stage = 'REJECTED', rejection_reason = ?, cooldown_until = ?, updated_at = ? "
                    "WHERE application_id = ?",
                    (comment or "用人主管初筛未通过", cd_until, clock, application_id),
                )
            elif dec == "TRANSFER_SUGGEST":
                next_stage = "SCREENING"
                assert_entity_transition(
                    "application",
                    old_stage,
                    next_stage,
                    entity_id=application_id,
                    action="HM_SCREEN_TRANSFER_SUGGEST",
                    allow_same=True,
                )
                conn.execute(
                    "UPDATE applications SET stage = 'SCREENING', screening_note = ?, updated_at = ? WHERE application_id = ?",
                    (f"[HM建议转岗] {comment}".strip(), clock, application_id),
                )
            else:
                raise RecruitmentError(
                    ErrorCode.INVALID_PARAMETER,
                    f"不支持的 decision={decision!r}，仅支持 PASS/REJECT/TRANSFER_SUGGEST。",
                )
            updated = dict(
                conn.execute(
                    "SELECT * FROM applications WHERE application_id = ?",
                    (application_id,),
                ).fetchone()
            )
            return ({"application": updated}, application_id, old_stage, next_stage)

        return execute_write_tool(
            self._db,
            profile="hiring_manager",
            tool_name="hm_submit_resume_screening",
            operator_id=operator_id,
            allowed_roles=("HIRING_MANAGER", "DEPT_VP", "HR_LEAD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "application_id": application_id,
                "decision": dec,
                "comment": comment,
            },
            entity_type="application",
            default_entity_id=application_id,
            action_name=f"HM_SCREEN_{dec}",
            handler=_run,
        )
