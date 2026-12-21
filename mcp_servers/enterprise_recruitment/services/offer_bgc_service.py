"""薪资带宽计算、Offer 多版本审批与 HC 原子锁、背调风控与待入职交接服务。"""

from __future__ import annotations

import json
import sqlite3
from typing import Any

from mcp_servers.enterprise_recruitment.auth import OperatorContext, project_bgc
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
from mcp_servers.enterprise_recruitment.services.interview_service import (
    check_interview_rounds_complete,
)
from mcp_servers.enterprise_recruitment.services.requisition_service import (
    HIGH_LEVELS,
    create_approval_workflow,
)
from mcp_servers.enterprise_recruitment.state_machine import (
    assert_entity_state,
    assert_entity_transition,
    cancel_pending_approvals_for_entity,
)
from mcp_servers.enterprise_recruitment.vocab import (
    BGC_EXCEPTION_ACTIONS,
    BGC_PACKAGE_LEVELS,
    LEVELS,
    OFFER_DRAFT_ACTIONS,
    OFFER_HANDOFF_ACTIONS,
)


def evaluate_salary_band(
    conn: sqlite3.Connection,
    *,
    job_family: str,
    level: str,
    city_tier: str,
    monthly_salary_cny: float,
    sign_on_bonus_cny: float,
) -> tuple[str, list[str], dict[str, Any]]:
    """对照 salary_bands 计算带宽偏离状态并按第 4.4 节规则路由审批链。"""
    band = conn.execute(
        "SELECT * FROM salary_bands WHERE job_family = ? AND level = ? AND city_tier = ?",
        (job_family, level, city_tier),
    ).fetchone()
    if band is None:
        # 兜底查 TIER1
        band = conn.execute(
            "SELECT * FROM salary_bands WHERE job_family = ? AND level = ? LIMIT 1",
            (job_family, level),
        ).fetchone()
    if band is None:
        raise RecruitmentError(
            ErrorCode.NOT_FOUND,
            f"未找到职族 {job_family} / 职级 {level} / 城市等级 {city_tier} 的薪资带宽配置。",
        )

    b_min = float(band["monthly_min_cny"])
    b_max = float(band["monthly_max_cny"])
    max_sign_on = float(band["max_sign_on_without_cfo_cny"])

    if monthly_salary_cny < b_min:
        band_status = "BELOW_BAND"
        over_pct = 0.0
    elif monthly_salary_cny <= b_max:
        band_status = "WITHIN_BAND"
        over_pct = 0.0
    else:
        over_pct = round((monthly_salary_cny - b_max) / b_max * 100.0, 2)
        band_status = (
            "ABOVE_BAND_15PCT" if over_pct <= 15.0 else "ABOVE_BAND_OVER_15PCT"
        )

    if (
        band_status == "ABOVE_BAND_OVER_15PCT"
        or sign_on_bonus_cny > max_sign_on
        or level in HIGH_LEVELS
    ):
        role_chain = ["DEPT_VP", "COMP_LEAD", "HRD", "CFO"]
    elif band_status == "ABOVE_BAND_15PCT":
        role_chain = ["DEPT_VP", "COMP_LEAD", "HRD"]
    else:
        role_chain = ["DEPT_VP", "COMP_LEAD"]

    return (
        band_status,
        role_chain,
        {
            "band_id": band["band_id"],
            "monthly_min_cny": b_min,
            "monthly_mid_cny": float(band["monthly_mid_cny"]),
            "monthly_max_cny": b_max,
            "over_band_pct": over_pct,
            "max_sign_on_without_cfo_cny": max_sign_on,
        },
    )


class OfferBgcService:
    """Offer 多版本审批、HC 原子锁、背调风控与待入职交接领域服务。"""

    def __init__(self, db: RecruitmentDB, *, bound_operator: str | None = None) -> None:
        self._db = db
        self._bound_operator = bound_operator

    def rec_manage_offer_draft(
        self,
        *,
        operator_id: str,
        action: str,
        application_id: str,
        offer_id: str | None = None,
        level: str | None = None,
        monthly_salary_cny: float | None = None,
        salary_months: int = 15,
        sign_on_bonus_cny: float = 0.0,
        equity_shares: int = 0,
        probation_months: int = 6,
        planned_start_date: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, OFFER_DRAFT_ACTIONS, "action")
        level = optional_enum(level, LEVELS, "level")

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

            if act == "CREATE":
                if not level or monthly_salary_cny is None or not planned_start_date:
                    raise RecruitmentError(
                        ErrorCode.INVALID_PARAMETER,
                        "CREATE Offer 草案须提供 level、monthly_salary_cny 与 planned_start_date。",
                    )
                # R12：若存在 NEGOTIATING 的旧版本，强制使用 REVISE 创建新版本
                neg = conn.execute(
                    "SELECT offer_id FROM offers WHERE application_id = ? AND is_latest = 1 AND status = 'NEGOTIATING'",
                    (application_id,),
                ).fetchone()
                if neg is not None:
                    raise RecruitmentError(
                        ErrorCode.OFFER_REVISION_REQUIRED,
                        f"投递 {application_id} 的 Offer {neg['offer_id']} 正处于谈薪状态，禁止原地覆盖，请使用 REVISE 创建新版本。",
                        {"existing_offer_id": neg["offer_id"]},
                    )
                if app["stage"] == "INTERVIEWING":
                    rounds_ok, rounds_detail = check_interview_rounds_complete(
                        conn, application_id
                    )
                    if not rounds_ok:
                        raise RecruitmentError(
                            ErrorCode.INTERVIEW_ROUNDS_INCOMPLETE,
                            f"投递 {application_id} 尚未通过全部必要面试轮次，禁止起草 Offer。",
                            rounds_detail,
                        )
                else:
                    assert_entity_state(
                        "application",
                        str(app["stage"]),
                        ("INTERVIEWING", "OFFER_DRAFT"),
                        entity_id=application_id,
                        action="CREATE",
                        message=f"投递 {application_id} 当前阶段为 {app['stage']}，不可新建 Offer 草案。",
                    )
                assert_entity_transition(
                    "application",
                    str(app["stage"]),
                    "OFFER_DRAFT",
                    entity_id=application_id,
                    action="CREATE",
                    allow_same=True,
                )

                band_status, role_chain, band_meta = evaluate_salary_band(
                    conn,
                    job_family=req["job_family"],
                    level=level,
                    city_tier=req["city_tier"],
                    monthly_salary_cny=float(monthly_salary_cny),
                    sign_on_bonus_cny=float(sign_on_bonus_cny),
                )
                new_offer_id = next_entity_id(
                    conn, "offers", "offer_id", "OFR-2026-", width=3
                )
                conn.execute(
                    "INSERT INTO offers "
                    "(offer_id, application_id, req_id, version_no, is_latest, level, monthly_salary_cny, "
                    "salary_months, sign_on_bonus_cny, equity_shares, probation_months, planned_start_date, "
                    "band_status, approval_id, status, created_by, created_at) "
                    "VALUES (?, ?, ?, 1, 1, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 'DRAFT', ?, ?)",
                    (
                        new_offer_id,
                        application_id,
                        req["req_id"],
                        level,
                        float(monthly_salary_cny),
                        int(salary_months),
                        float(sign_on_bonus_cny),
                        int(equity_shares),
                        int(probation_months),
                        planned_start_date,
                        band_status,
                        op.employee_id,
                        clock,
                    ),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'OFFER_DRAFT', updated_at = ? WHERE application_id = ?",
                    (clock, application_id),
                )
                ofr_row = dict(
                    conn.execute(
                        "SELECT * FROM offers WHERE offer_id = ?", (new_offer_id,)
                    ).fetchone()
                )
                return (
                    {
                        "offer": ofr_row,
                        "band_meta": band_meta,
                        "planned_approval_chain": role_chain,
                    },
                    new_offer_id,
                    app["stage"],
                    "DRAFT",
                )

            if act == "SUBMIT_APPROVAL":
                ofr = (
                    conn.execute(
                        "SELECT * FROM offers WHERE offer_id = ?", (offer_id,)
                    ).fetchone()
                    if offer_id
                    else conn.execute(
                        "SELECT * FROM offers WHERE application_id = ? AND is_latest = 1",
                        (application_id,),
                    ).fetchone()
                )
                if ofr is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, "未找到待提审的 Offer 草案。"
                    )
                assert_entity_transition(
                    "offer",
                    str(ofr["status"]),
                    "PENDING_APPROVAL",
                    entity_id=str(ofr["offer_id"]),
                    action="SUBMIT_APPROVAL",
                    message=f"Offer {ofr['offer_id']} 当前状态为 {ofr['status']}，仅 DRAFT 允许提交审批。",
                )
                assert_entity_transition(
                    "application",
                    str(app["stage"]),
                    "OFFER_APPROVAL",
                    entity_id=application_id,
                    action="SUBMIT_APPROVAL",
                )
                band_status, role_chain, band_meta = evaluate_salary_band(
                    conn,
                    job_family=req["job_family"],
                    level=ofr["level"],
                    city_tier=req["city_tier"],
                    monthly_salary_cny=float(ofr["monthly_salary_cny"]),
                    sign_on_bonus_cny=float(ofr["sign_on_bonus_cny"]),
                )
                approval = create_approval_workflow(
                    conn,
                    biz_type="OFFER_APPROVAL",
                    biz_id=ofr["offer_id"],
                    requester_id=op.employee_id,
                    department_id=req["department_id"],
                    role_chain=role_chain,
                    payload={
                        "offer_id": ofr["offer_id"],
                        "application_id": application_id,
                        "req_id": req["req_id"],
                        "version_no": ofr["version_no"],
                        "level": ofr["level"],
                        "monthly_salary_cny": ofr["monthly_salary_cny"],
                        "salary_months": ofr["salary_months"],
                        "sign_on_bonus_cny": ofr["sign_on_bonus_cny"],
                        "band_status": band_status,
                        "band_meta": band_meta,
                    },
                    clock_iso=clock,
                )
                conn.execute(
                    "UPDATE offers SET status = 'PENDING_APPROVAL', band_status = ?, approval_id = ? WHERE offer_id = ?",
                    (band_status, approval["approval_id"], ofr["offer_id"]),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'OFFER_APPROVAL', updated_at = ? WHERE application_id = ?",
                    (clock, application_id),
                )
                updated = dict(
                    conn.execute(
                        "SELECT * FROM offers WHERE offer_id = ?", (ofr["offer_id"],)
                    ).fetchone()
                )
                return (
                    {"offer": updated, "approval": approval},
                    ofr["offer_id"],
                    "DRAFT",
                    "PENDING_APPROVAL",
                )

            if act == "REVISE":
                old_ofr = (
                    conn.execute(
                        "SELECT * FROM offers WHERE offer_id = ?", (offer_id,)
                    ).fetchone()
                    if offer_id
                    else conn.execute(
                        "SELECT * FROM offers WHERE application_id = ? AND is_latest = 1",
                        (application_id,),
                    ).fetchone()
                )
                if old_ofr is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, "未找到可修订的既有 Offer。"
                    )
                if int(old_ofr["is_latest"]) != 1:
                    raise RecruitmentError(
                        ErrorCode.INVALID_STATE_TRANSITION,
                        f"Offer {old_ofr['offer_id']} 非最新版本，不可修订。",
                        {
                            "entity_type": "offer",
                            "entity_id": str(old_ofr["offer_id"]),
                            "current_state": str(old_ofr["status"]),
                            "target_state": "SUPERSEDED",
                            "allowed_states": [],
                            "action": "REVISE",
                        },
                    )
                assert_entity_transition(
                    "offer",
                    str(old_ofr["status"]),
                    "SUPERSEDED",
                    entity_id=str(old_ofr["offer_id"]),
                    action="REVISE",
                    message=f"Offer {old_ofr['offer_id']} 当前状态为 {old_ofr['status']}，不可修订。",
                )
                assert_entity_transition(
                    "application",
                    str(app["stage"]),
                    "OFFER_APPROVAL",
                    entity_id=application_id,
                    action="REVISE",
                )
                # 若旧版本已锁定 HC，则在作废旧版本时先释放，待新版本签发时再原子锁定
                if old_ofr["status"] in ("EXTENDED", "NEGOTIATING"):
                    conn.execute(
                        "UPDATE requisitions SET hc_reserved = MAX(0, hc_reserved - 1), updated_at = ? WHERE req_id = ?",
                        (clock, req["req_id"]),
                    )
                conn.execute(
                    "UPDATE offers SET status = 'SUPERSEDED', is_latest = 0 WHERE offer_id = ?",
                    (old_ofr["offer_id"],),
                )

                new_level = level or old_ofr["level"]
                new_salary = (
                    float(monthly_salary_cny)
                    if monthly_salary_cny is not None
                    else float(old_ofr["monthly_salary_cny"])
                )
                new_months = (
                    int(salary_months)
                    if salary_months
                    else int(old_ofr["salary_months"])
                )
                new_sign_on = (
                    float(sign_on_bonus_cny)
                    if sign_on_bonus_cny is not None
                    else float(old_ofr["sign_on_bonus_cny"])
                )
                new_equity = (
                    int(equity_shares)
                    if equity_shares is not None
                    else int(old_ofr["equity_shares"])
                )
                new_prob = (
                    int(probation_months)
                    if probation_months
                    else int(old_ofr["probation_months"])
                )
                new_start = planned_start_date or old_ofr["planned_start_date"]

                band_status, role_chain, band_meta = evaluate_salary_band(
                    conn,
                    job_family=req["job_family"],
                    level=new_level,
                    city_tier=req["city_tier"],
                    monthly_salary_cny=new_salary,
                    sign_on_bonus_cny=new_sign_on,
                )
                new_offer_id = next_entity_id(
                    conn, "offers", "offer_id", "OFR-2026-", width=3
                )
                new_ver = int(old_ofr["version_no"]) + 1
                approval = create_approval_workflow(
                    conn,
                    biz_type="OFFER_APPROVAL",
                    biz_id=new_offer_id,
                    requester_id=op.employee_id,
                    department_id=req["department_id"],
                    role_chain=role_chain,
                    payload={
                        "offer_id": new_offer_id,
                        "superseded_offer_id": old_ofr["offer_id"],
                        "version_no": new_ver,
                        "level": new_level,
                        "monthly_salary_cny": new_salary,
                        "sign_on_bonus_cny": new_sign_on,
                        "band_status": band_status,
                        "band_meta": band_meta,
                    },
                    clock_iso=clock,
                )
                conn.execute(
                    "INSERT INTO offers "
                    "(offer_id, application_id, req_id, version_no, is_latest, level, monthly_salary_cny, "
                    "salary_months, sign_on_bonus_cny, equity_shares, probation_months, planned_start_date, "
                    "band_status, approval_id, status, created_by, created_at) "
                    "VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_APPROVAL', ?, ?)",
                    (
                        new_offer_id,
                        application_id,
                        req["req_id"],
                        new_ver,
                        new_level,
                        new_salary,
                        new_months,
                        new_sign_on,
                        new_equity,
                        new_prob,
                        new_start,
                        band_status,
                        approval["approval_id"],
                        op.employee_id,
                        clock,
                    ),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'OFFER_APPROVAL', updated_at = ? WHERE application_id = ?",
                    (clock, application_id),
                )
                new_ofr_row = dict(
                    conn.execute(
                        "SELECT * FROM offers WHERE offer_id = ?", (new_offer_id,)
                    ).fetchone()
                )
                return (
                    {
                        "offer": new_ofr_row,
                        "superseded_offer_id": old_ofr["offer_id"],
                        "approval": approval,
                    },
                    new_offer_id,
                    old_ofr["status"],
                    "PENDING_APPROVAL",
                )

            if act == "REVOKE":
                ofr = (
                    conn.execute(
                        "SELECT * FROM offers WHERE offer_id = ?", (offer_id,)
                    ).fetchone()
                    if offer_id
                    else conn.execute(
                        "SELECT * FROM offers WHERE application_id = ? AND is_latest = 1",
                        (application_id,),
                    ).fetchone()
                )
                if ofr is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, "未找到可撤回的 Offer。"
                    )
                old_status = str(ofr["status"])
                assert_entity_transition(
                    "offer",
                    old_status,
                    "REVOKED",
                    entity_id=str(ofr["offer_id"]),
                    action="REVOKE",
                    message=f"Offer {ofr['offer_id']} 当前状态为 {old_status}，不可撤回。",
                )
                assert_entity_transition(
                    "application",
                    str(app["stage"]),
                    "WITHDRAWN",
                    entity_id=application_id,
                    action="REVOKE",
                    message=f"投递 {application_id} 当前阶段为 {app['stage']}，不可随 Offer 撤回。",
                )
                cancelled_approvals = []
                if old_status == "PENDING_APPROVAL":
                    cancelled_approvals = cancel_pending_approvals_for_entity(
                        conn,
                        biz_types=("OFFER_APPROVAL",),
                        biz_id=str(ofr["offer_id"]),
                        clock_iso=clock,
                        reason=f"Offer {ofr['offer_id']} 已撤回，自动取消待审审批单。",
                    )
                ho = conn.execute(
                    "SELECT handoff_id, status FROM onboarding_handoffs WHERE application_id = ?",
                    (application_id,),
                ).fetchone()
                if ho is not None and str(ho["status"]) in ("PRE_ONBOARDING", "READY"):
                    assert_entity_transition(
                        "onboarding_handoff",
                        str(ho["status"]),
                        "WITHDRAWN",
                        entity_id=str(ho["handoff_id"]),
                        action="REVOKE",
                    )
                    conn.execute(
                        "UPDATE onboarding_handoffs SET status = 'WITHDRAWN', updated_at = ? WHERE handoff_id = ?",
                        (clock, ho["handoff_id"]),
                    )
                if old_status in ("EXTENDED", "NEGOTIATING", "ACCEPTED"):
                    conn.execute(
                        "UPDATE requisitions SET hc_reserved = MAX(0, hc_reserved - 1), updated_at = ? WHERE req_id = ?",
                        (clock, ofr["req_id"]),
                    )
                conn.execute(
                    "UPDATE offers SET status = 'REVOKED' WHERE offer_id = ?",
                    (ofr["offer_id"],),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'WITHDRAWN', updated_at = ? WHERE application_id = ?",
                    (clock, application_id),
                )
                revoke_out: dict[str, Any] = {
                    "offer_id": ofr["offer_id"],
                    "status": "REVOKED",
                }
                if cancelled_approvals:
                    revoke_out["cancelled_approvals"] = cancelled_approvals
                return (
                    revoke_out,
                    ofr["offer_id"],
                    old_status,
                    "REVOKED",
                )

            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER,
                f"不支持的 action={action!r}，仅支持 CREATE/SUBMIT_APPROVAL/REVISE/REVOKE。",
            )

        return execute_write_tool(
            self._db,
            profile="recruiter",
            tool_name="rec_manage_offer_draft",
            operator_id=operator_id,
            allowed_roles=("HR_RECRUITER", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "action": act,
                "application_id": application_id,
                "offer_id": offer_id,
                "level": level,
                "monthly_salary_cny": monthly_salary_cny,
                "salary_months": salary_months,
                "sign_on_bonus_cny": sign_on_bonus_cny,
                "equity_shares": equity_shares,
                "probation_months": probation_months,
                "planned_start_date": planned_start_date,
            },
            entity_type="offer",
            default_entity_id=offer_id or application_id,
            action_name=act,
            handler=_run,
        )

    def rec_issue_offer_and_handoff(
        self,
        *,
        operator_id: str,
        action: str,
        application_id: str,
        offer_id: str | None = None,
        mentor_employee_id: str | None = None,
        laptop_spec: str = "MacBook Pro 14 M4 32G",
        planned_start_date: str | None = None,
        documents_verified: bool | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, OFFER_HANDOFF_ACTIONS, "action")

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

            if act == "EXTEND_OFFER":
                ofr = (
                    conn.execute(
                        "SELECT * FROM offers WHERE offer_id = ?", (offer_id,)
                    ).fetchone()
                    if offer_id
                    else conn.execute(
                        "SELECT * FROM offers WHERE application_id = ? AND is_latest = 1",
                        (application_id,),
                    ).fetchone()
                )
                if ofr is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, "未找到待签发的 Offer。"
                    )
                assert_entity_transition(
                    "offer",
                    str(ofr["status"]),
                    "EXTENDED",
                    entity_id=str(ofr["offer_id"]),
                    action="EXTEND_OFFER",
                    message=f"Offer {ofr['offer_id']} 当前状态为 {ofr['status']}，仅审批通过（APPROVED）后允许正式签发。",
                )
                assert_entity_transition(
                    "application",
                    str(app["stage"]),
                    "OFFER_EXTENDED",
                    entity_id=application_id,
                    action="EXTEND_OFFER",
                )
                # R02 冻结部门阻断
                if is_department_frozen(conn, req["department_id"]):
                    raise RecruitmentError(
                        ErrorCode.DEPARTMENT_HC_FROZEN,
                        f"部门 {req['department_id']} 预算已冻结，禁止签发新 Offer。",
                        {
                            "department_id": req["department_id"],
                            "req_id": req["req_id"],
                        },
                    )
                # R01 编制 HC 原子校验与锁定
                if req["status"] != "OPEN":
                    raise RecruitmentError(
                        ErrorCode.REQ_NOT_OPEN,
                        f"岗位 {req['req_id']} 当前状态为 {req['status']}，禁止签发 Offer。",
                        {"req_id": req["req_id"], "status": req["status"]},
                    )
                hc_avail = (
                    int(req["hc_total"])
                    - int(req["hc_reserved"])
                    - int(req["hc_filled"])
                )
                if hc_avail < 1:
                    raise RecruitmentError(
                        ErrorCode.HC_EXHAUSTED,
                        f"岗位 {req['req_id']} 剩余可用编制为 0，无法签发新 Offer。",
                        {
                            "req_id": req["req_id"],
                            "hc_total": req["hc_total"],
                            "hc_reserved": req["hc_reserved"],
                            "hc_filled": req["hc_filled"],
                        },
                    )
                expires_at = add_days_iso(clock, 5)
                conn.execute(
                    "UPDATE requisitions SET hc_reserved = hc_reserved + 1, updated_at = ? WHERE req_id = ?",
                    (clock, req["req_id"]),
                )
                conn.execute(
                    "UPDATE offers SET status = 'EXTENDED', extended_at = ?, expires_at = ? WHERE offer_id = ?",
                    (clock, expires_at, ofr["offer_id"]),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'OFFER_EXTENDED', updated_at = ? WHERE application_id = ?",
                    (clock, application_id),
                )
                updated_ofr = dict(
                    conn.execute(
                        "SELECT * FROM offers WHERE offer_id = ?", (ofr["offer_id"],)
                    ).fetchone()
                )
                updated_req = conn.execute(
                    "SELECT hc_total, hc_reserved, hc_filled FROM requisitions WHERE req_id = ?",
                    (req["req_id"],),
                ).fetchone()
                return (
                    {
                        "offer": updated_ofr,
                        "requisition_hc": dict(updated_req),
                    },
                    ofr["offer_id"],
                    "APPROVED",
                    "EXTENDED",
                )

            if act == "INITIATE_ONBOARDING":
                assert_entity_transition(
                    "application",
                    str(app["stage"]),
                    "PRE_ONBOARDING",
                    entity_id=application_id,
                    action="INITIATE_ONBOARDING",
                    message=f"投递 {application_id} 当前处于 {app['stage']}，须先接受 Offer（OFFER_ACCEPTED）。",
                )
                # R14 社招与高管背调红黄绿灯门禁
                if req["recruitment_type"] in ("SOCIAL", "EXECUTIVE"):
                    bgc = conn.execute(
                        "SELECT * FROM background_checks WHERE application_id = ? ORDER BY initiated_at DESC LIMIT 1",
                        (application_id,),
                    ).fetchone()
                    if bgc is None:
                        raise RecruitmentError(
                            ErrorCode.BGC_NOT_CLEARED,
                            f"投递 {application_id} 尚未发起或完成背景调查，禁止发起待入职交接。",
                        )
                    if bgc["status"] in ("RED", "APPEAL_PENDING"):
                        raise RecruitmentError(
                            ErrorCode.BGC_RED_BLOCKED,
                            f"背调 {bgc['bgc_id']} 处于红灯阻断状态（{bgc['status']}），禁止发起待入职。",
                            {"bgc_id": bgc["bgc_id"], "bgc_status": bgc["status"]},
                        )
                    if bgc["status"] not in (
                        "GREEN",
                        "YELLOW_WAIVED",
                        "APPEAL_CLEARED",
                    ):
                        raise RecruitmentError(
                            ErrorCode.BGC_NOT_CLEARED,
                            f"背调 {bgc['bgc_id']} 当前状态为 {bgc['status']}，尚未放行（黄灯须先通过特批）。",
                            {"bgc_id": bgc["bgc_id"], "bgc_status": bgc["status"]},
                        )

                accepted_offer = conn.execute(
                    "SELECT * FROM offers WHERE application_id = ? AND status = 'ACCEPTED' ORDER BY version_no DESC LIMIT 1",
                    (application_id,),
                ).fetchone()
                if accepted_offer is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, "未找到已接受的 Offer 记录。"
                    )

                handoff_id = next_entity_id(
                    conn, "onboarding_handoffs", "handoff_id", "ONB-2026-", width=3
                )
                start_date = planned_start_date or accepted_offer["planned_start_date"]
                mentor = mentor_employee_id or req["hiring_manager_id"]
                conn.execute(
                    "INSERT INTO onboarding_handoffs "
                    "(handoff_id, application_id, offer_id, candidate_id, req_id, planned_start_date, "
                    "actual_start_date, medical_check_status, documents_verified, mentor_employee_id, "
                    "laptop_spec, workstation_city, status, probation_exit_date, created_at, updated_at) "
                    "VALUES (?, ?, ?, ?, ?, ?, NULL, 'PENDING', 0, ?, ?, ?, 'PRE_ONBOARDING', NULL, ?, ?)",
                    (
                        handoff_id,
                        application_id,
                        accepted_offer["offer_id"],
                        app["candidate_id"],
                        req["req_id"],
                        start_date,
                        mentor,
                        laptop_spec,
                        req["city"],
                        clock,
                        clock,
                    ),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'PRE_ONBOARDING', updated_at = ? WHERE application_id = ?",
                    (clock, application_id),
                )
                handoff_row = dict(
                    conn.execute(
                        "SELECT * FROM onboarding_handoffs WHERE handoff_id = ?",
                        (handoff_id,),
                    ).fetchone()
                )
                return (
                    {"onboarding_handoff": handoff_row},
                    handoff_id,
                    "OFFER_ACCEPTED",
                    "PRE_ONBOARDING",
                )

            if act == "UPDATE_ONBOARDING":
                ho = conn.execute(
                    "SELECT * FROM onboarding_handoffs WHERE application_id = ?",
                    (application_id,),
                ).fetchone()
                if ho is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND,
                        f"投递 {application_id} 尚未创建待入职交接单。",
                    )
                assert_entity_state(
                    "onboarding_handoff",
                    str(ho["status"]),
                    ("PRE_ONBOARDING", "READY"),
                    entity_id=str(ho["handoff_id"]),
                    action="UPDATE_ONBOARDING",
                    message=f"交接单状态为 {ho['status']}，不可修改。",
                )
                new_start = planned_start_date or ho["planned_start_date"]
                new_mentor = mentor_employee_id or ho["mentor_employee_id"]
                new_laptop = laptop_spec or ho["laptop_spec"]
                new_docs = (
                    int(documents_verified)
                    if documents_verified is not None
                    else int(ho["documents_verified"])
                )
                new_status = (
                    "READY"
                    if (ho["medical_check_status"] == "PASSED" and new_docs == 1)
                    else "PRE_ONBOARDING"
                )
                assert_entity_transition(
                    "onboarding_handoff",
                    str(ho["status"]),
                    new_status,
                    entity_id=str(ho["handoff_id"]),
                    action="UPDATE_ONBOARDING",
                    allow_same=True,
                )
                conn.execute(
                    "UPDATE onboarding_handoffs SET planned_start_date = ?, mentor_employee_id = ?, "
                    "laptop_spec = ?, documents_verified = ?, status = ?, updated_at = ? WHERE handoff_id = ?",
                    (
                        new_start,
                        new_mentor,
                        new_laptop,
                        new_docs,
                        new_status,
                        clock,
                        ho["handoff_id"],
                    ),
                )
                updated = dict(
                    conn.execute(
                        "SELECT * FROM onboarding_handoffs WHERE handoff_id = ?",
                        (ho["handoff_id"],),
                    ).fetchone()
                )
                return (
                    {"onboarding_handoff": updated},
                    ho["handoff_id"],
                    ho["status"],
                    new_status,
                )

            if act == "MARK_NO_SHOW":
                ho = conn.execute(
                    "SELECT * FROM onboarding_handoffs WHERE application_id = ?",
                    (application_id,),
                ).fetchone()
                if ho is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"投递 {application_id} 无待入职交接单。"
                    )
                assert_entity_transition(
                    "onboarding_handoff",
                    str(ho["status"]),
                    "NO_SHOW",
                    entity_id=str(ho["handoff_id"]),
                    action="MARK_NO_SHOW",
                    message=f"交接单状态为 {ho['status']}，不可标记爽约。",
                )
                assert_entity_transition(
                    "application",
                    str(app["stage"]),
                    "NO_SHOW",
                    entity_id=application_id,
                    action="MARK_NO_SHOW",
                )
                conn.execute(
                    "UPDATE onboarding_handoffs SET status = 'NO_SHOW', updated_at = ? WHERE handoff_id = ?",
                    (clock, ho["handoff_id"]),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'NO_SHOW', updated_at = ? WHERE application_id = ?",
                    (clock, application_id),
                )
                conn.execute(
                    "UPDATE requisitions SET hc_reserved = MAX(0, hc_reserved - 1), updated_at = ? WHERE req_id = ?",
                    (clock, ho["req_id"]),
                )
                updated_req = dict(
                    conn.execute(
                        "SELECT req_id, hc_total, hc_reserved, hc_filled, status FROM requisitions WHERE req_id = ?",
                        (ho["req_id"],),
                    ).fetchone()
                )
                return (
                    {
                        "handoff_id": ho["handoff_id"],
                        "status": "NO_SHOW",
                        "requisition_hc": updated_req,
                    },
                    ho["handoff_id"],
                    ho["status"],
                    "NO_SHOW",
                )

            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER,
                f"不支持的 action={action!r}，仅支持 EXTEND_OFFER/INITIATE_ONBOARDING/UPDATE_ONBOARDING/MARK_NO_SHOW。",
            )

        return execute_write_tool(
            self._db,
            profile="recruiter",
            tool_name="rec_issue_offer_and_handoff",
            operator_id=operator_id,
            allowed_roles=("HR_RECRUITER", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "action": act,
                "application_id": application_id,
                "offer_id": offer_id,
                "mentor_employee_id": mentor_employee_id,
                "laptop_spec": laptop_spec,
                "planned_start_date": planned_start_date,
                "documents_verified": documents_verified,
            },
            entity_type="offer_or_handoff",
            default_entity_id=offer_id or application_id,
            action_name=act,
            handler=_run,
        )

    # ---------------- 背调风控 (vendor_ops) ----------------

    def vop_initiate_background_check(
        self,
        *,
        operator_id: str,
        application_id: str,
        vendor_name: str = "全景背调",
        package_level: str = "STANDARD",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        pkg = require_enum(
            package_level or "STANDARD", BGC_PACKAGE_LEVELS, "package_level"
        )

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
            assert_entity_state(
                "application",
                str(app["stage"]),
                ("OFFER_ACCEPTED",),
                entity_id=application_id,
                action="INITIATE_BGC",
                message=f"投递 {application_id} 当前处于 {app['stage']}，仅 OFFER_ACCEPTED 阶段允许发起背调。",
            )
            existing_bgc = conn.execute(
                "SELECT bgc_id, status FROM background_checks "
                "WHERE application_id = ? "
                "AND status IN ('INITIATED', 'IN_PROGRESS', 'GREEN', 'YELLOW_WAIVED', 'APPEAL_CLEARED') "
                "ORDER BY initiated_at DESC LIMIT 1",
                (application_id,),
            ).fetchone()
            if existing_bgc is not None:
                raise RecruitmentError(
                    ErrorCode.INVALID_STATE_TRANSITION,
                    f"投递 {application_id} 已存在进行中或已放行的背调记录 {existing_bgc['bgc_id']}（{existing_bgc['status']}），禁止重复发起。",
                    {
                        "entity_type": "background_check",
                        "entity_id": str(existing_bgc["bgc_id"]),
                        "current_state": str(existing_bgc["status"]),
                        "target_state": "INITIATED",
                        "allowed_states": [],
                        "action": "INITIATE_BGC",
                    },
                )
            cand = conn.execute(
                "SELECT * FROM candidates WHERE candidate_id = ?",
                (app["candidate_id"],),
            ).fetchone()
            # R13 书面授权前置校验
            if int(cand["bgc_consent_signed"]) != 1:
                raise RecruitmentError(
                    ErrorCode.BGC_CONSENT_MISSING,
                    f"候选人 {cand['candidate_id']} 尚未签署背调书面授权书，禁止发起第三方背调。",
                    {
                        "candidate_id": cand["candidate_id"],
                        "application_id": application_id,
                    },
                )
            bgc_id = next_entity_id(
                conn, "background_checks", "bgc_id", "BGC-2026-", width=3
            )
            init_items = {
                "identity": "PENDING",
                "education": "PENDING",
                "employment": "PENDING",
            }
            conn.execute(
                "INSERT INTO background_checks "
                "(bgc_id, application_id, candidate_id, vendor_name, package_level, status, items_json, "
                "risk_summary, waiver_approval_id, initiated_by, initiated_at, completed_at) "
                "VALUES (?, ?, ?, ?, ?, 'INITIATED', ?, '已向第三方背调机构下单', NULL, ?, ?, NULL)",
                (
                    bgc_id,
                    application_id,
                    cand["candidate_id"],
                    vendor_name,
                    pkg,
                    json.dumps(init_items),
                    op.employee_id,
                    clock,
                ),
            )
            row = conn.execute(
                "SELECT * FROM background_checks WHERE bgc_id = ?", (bgc_id,)
            ).fetchone()
            return (
                {"background_check": project_bgc(row, viewer_role="vendor_ops")},
                bgc_id,
                None,
                "INITIATED",
            )

        return execute_write_tool(
            self._db,
            profile="vendor_ops",
            tool_name="vop_initiate_background_check",
            operator_id=operator_id,
            allowed_roles=("VENDOR_OPS", "HR_LEAD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "application_id": application_id,
                "vendor_name": vendor_name,
                "package_level": pkg,
            },
            entity_type="background_check",
            default_entity_id=application_id,
            action_name="INITIATE_BGC",
            handler=_run,
        )

    def vop_handle_bgc_exception(
        self,
        *,
        operator_id: str,
        action: str,
        bgc_id: str,
        justification: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, BGC_EXCEPTION_ACTIONS, "action")
        if act == "GET_REPORT":

            def _get(
                conn: sqlite3.Connection, _op: OperatorContext, _clock: str
            ) -> dict[str, Any]:
                row = conn.execute(
                    "SELECT * FROM background_checks WHERE bgc_id = ?", (bgc_id,)
                ).fetchone()
                if row is None:
                    raise RecruitmentError(
                        ErrorCode.NOT_FOUND, f"背调记录 {bgc_id} 不存在。"
                    )
                return {"background_check": project_bgc(row, viewer_role="vendor_ops")}

            return execute_read_tool(
                self._db,
                profile="vendor_ops",
                tool_name="vop_handle_bgc_exception",
                operator_id=operator_id,
                allowed_roles=("VENDOR_OPS", "HR_LEAD", "HRD"),
                bound_operator=self._bound_operator,
                entity_type="background_check",
                entity_id=bgc_id,
                handler=_get,
            )

        def _run(
            conn: sqlite3.Connection, op: OperatorContext, clock: str
        ) -> tuple[dict[str, Any], str, str | None, str | None]:
            bgc = conn.execute(
                "SELECT * FROM background_checks WHERE bgc_id = ?", (bgc_id,)
            ).fetchone()
            if bgc is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"背调记录 {bgc_id} 不存在。"
                )
            app = conn.execute(
                "SELECT req_id FROM applications WHERE application_id = ?",
                (bgc["application_id"],),
            ).fetchone()
            req = conn.execute(
                "SELECT department_id FROM requisitions WHERE req_id = ?",
                (app["req_id"],),
            ).fetchone()
            old_status = str(bgc["status"])

            if act == "REQUEST_YELLOW_WAIVER":
                if old_status == "RED":
                    raise RecruitmentError(
                        ErrorCode.BGC_RED_BLOCKED,
                        f"背调 {bgc_id} 为红灯严重风险，禁止走黄灯特批，仅允许发起申诉复核（FILE_RED_APPEAL）。",
                        {"bgc_id": bgc_id, "status": old_status},
                    )
                assert_entity_state(
                    "background_check",
                    old_status,
                    ("YELLOW",),
                    entity_id=bgc_id,
                    action="REQUEST_YELLOW_WAIVER",
                    message=f"仅 YELLOW 状态背调可申请黄灯特批，当前状态为 {old_status}。",
                )
                pending_waiver = conn.execute(
                    "SELECT approval_id FROM approval_workflows "
                    "WHERE biz_type = 'BGC_YELLOW_WAIVER' AND biz_id = ? AND status = 'PENDING' LIMIT 1",
                    (bgc_id,),
                ).fetchone()
                if pending_waiver is not None:
                    raise RecruitmentError(
                        ErrorCode.INVALID_STATE_TRANSITION,
                        f"背调 {bgc_id} 已存在待审黄灯特批单 {pending_waiver['approval_id']}，禁止重复发起。",
                        {
                            "entity_type": "background_check",
                            "entity_id": bgc_id,
                            "current_state": old_status,
                            "target_state": "YELLOW_WAIVED",
                            "allowed_states": ["YELLOW_WAIVED"],
                            "action": "REQUEST_YELLOW_WAIVER",
                        },
                    )
                approval = create_approval_workflow(
                    conn,
                    biz_type="BGC_YELLOW_WAIVER",
                    biz_id=bgc_id,
                    requester_id=op.employee_id,
                    department_id=req["department_id"],
                    role_chain=["DEPT_VP", "HRD"],
                    payload={
                        "bgc_id": bgc_id,
                        "application_id": bgc["application_id"],
                        "risk_summary": bgc["risk_summary"],
                        "justification": justification,
                    },
                    clock_iso=clock,
                )
                conn.execute(
                    "UPDATE background_checks SET waiver_approval_id = ? WHERE bgc_id = ?",
                    (approval["approval_id"], bgc_id),
                )
                updated = conn.execute(
                    "SELECT * FROM background_checks WHERE bgc_id = ?", (bgc_id,)
                ).fetchone()
                return (
                    {
                        "background_check": project_bgc(
                            updated, viewer_role="vendor_ops"
                        ),
                        "approval": approval,
                    },
                    bgc_id,
                    old_status,
                    old_status,
                )

            if act == "FILE_RED_APPEAL":
                assert_entity_transition(
                    "background_check",
                    old_status,
                    "APPEAL_PENDING",
                    entity_id=bgc_id,
                    action="FILE_RED_APPEAL",
                    message=f"仅 RED 状态背调可发起申诉复核，当前状态为 {old_status}。",
                )
                conn.execute(
                    "UPDATE background_checks SET status = 'APPEAL_PENDING', risk_summary = COALESCE(risk_summary, '') || ? "
                    "WHERE bgc_id = ?",
                    (f" [申诉说明:{justification}]", bgc_id),
                )
                updated = conn.execute(
                    "SELECT * FROM background_checks WHERE bgc_id = ?", (bgc_id,)
                ).fetchone()
                return (
                    {
                        "background_check": project_bgc(
                            updated, viewer_role="vendor_ops"
                        )
                    },
                    bgc_id,
                    old_status,
                    "APPEAL_PENDING",
                )

            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER,
                f"不支持的 action={action!r}，仅支持 GET_REPORT/REQUEST_YELLOW_WAIVER/FILE_RED_APPEAL。",
            )

        return execute_write_tool(
            self._db,
            profile="vendor_ops",
            tool_name="vop_handle_bgc_exception",
            operator_id=operator_id,
            allowed_roles=("VENDOR_OPS", "HR_LEAD", "HRD"),
            bound_operator=self._bound_operator,
            idempotency_key=idempotency_key,
            request_payload={
                "operator_id": operator_id,
                "action": act,
                "bgc_id": bgc_id,
                "justification": justification,
            },
            entity_type="background_check",
            default_entity_id=bgc_id,
            action_name=act,
            handler=_run,
        )
