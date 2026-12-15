"""虚拟时钟管理与 5 项到期批处理作业引擎。

所有业务逻辑严禁调用系统 datetime.now()，统一通过本模块读取或推进库内虚拟时钟。
"""

from __future__ import annotations

import json
import sqlite3
from datetime import date, datetime, timedelta, timezone
from typing import Any

from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError

CN_TZ = timezone(timedelta(hours=8))


def parse_iso_datetime(value: str, field_name: str = "timestamp") -> datetime:
    """解析 ISO-8601 时间戳，无时区时默认按 +08:00 处理。"""
    cleaned = value.strip()
    if not cleaned:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"{field_name} 不能为空。",
            {"field": field_name},
        )
    try:
        dt = datetime.fromisoformat(cleaned.replace("Z", "+00:00"))
    except ValueError as exc:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"{field_name} 时间格式不合法（需 ISO-8601）：{value!r}",
            {"field": field_name, "value": value},
        ) from exc
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=CN_TZ)
    return dt


def format_iso(dt: datetime) -> str:
    """统一格式化为 +08:00 ISO-8601 字符串。"""
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=CN_TZ)
    return dt.astimezone(CN_TZ).isoformat(timespec="seconds")


def get_clock_iso(conn: sqlite3.Connection) -> str:
    """读取当前虚拟时钟 ISO 字符串。"""
    row = conn.execute(
        "SELECT value FROM system_meta WHERE key = 'virtual_clock_iso'"
    ).fetchone()
    if row is None:
        raise RecruitmentError(
            ErrorCode.INVALID_STATE_TRANSITION,
            "system_meta 缺少 virtual_clock_iso 配置。",
        )
    return str(row[0])


def get_clock_dt(conn: sqlite3.Connection) -> datetime:
    """读取当前虚拟时钟 datetime 对象。"""
    return parse_iso_datetime(get_clock_iso(conn), "virtual_clock_iso")


def get_clock_date(conn: sqlite3.Connection) -> date:
    """读取当前虚拟时钟日期。"""
    return get_clock_dt(conn).date()


def add_hours_iso(base_iso: str, hours: float) -> str:
    """基于给定 ISO 时间增加指定小时数。"""
    return format_iso(parse_iso_datetime(base_iso) + timedelta(hours=hours))


def add_days_iso(base_iso: str, days: int) -> str:
    """基于给定 ISO 时间增加指定天数。"""
    return format_iso(parse_iso_datetime(base_iso) + timedelta(days=days))


def run_due_jobs(conn: sqlite3.Connection, clock_iso: str) -> dict[str, Any]:
    """按确定性顺序执行 5 项虚拟时钟到期批处理作业，返回触发事件摘要。"""
    clock_dt = parse_iso_datetime(clock_iso)
    clock_date_str = clock_dt.date().isoformat()

    expired_offers: list[dict[str, Any]] = []
    expired_assessments: list[str] = []
    overdue_interviews: list[str] = []
    expired_ownerships: list[str] = []
    eligible_settlements: list[str] = []
    eligible_referrals: list[str] = []

    # 1. Offer 逾期回收作业：EXTENDED 且 expires_at <= clock -> EXPIRED，投递 WITHDRAWN，原子释放 hc_reserved
    offer_rows = conn.execute(
        "SELECT offer_id, application_id, req_id, expires_at FROM offers "
        "WHERE status = 'EXTENDED' AND expires_at IS NOT NULL ORDER BY offer_id ASC"
    ).fetchall()
    for row in offer_rows:
        if parse_iso_datetime(row["expires_at"]) <= clock_dt:
            conn.execute(
                "UPDATE offers SET status = 'EXPIRED', responded_at = ? WHERE offer_id = ?",
                (clock_iso, row["offer_id"]),
            )
            conn.execute(
                "UPDATE applications SET stage = 'WITHDRAWN', updated_at = ? WHERE application_id = ?",
                (clock_iso, row["application_id"]),
            )
            conn.execute(
                "UPDATE requisitions SET hc_reserved = MAX(0, hc_reserved - 1), updated_at = ? "
                "WHERE req_id = ?",
                (clock_iso, row["req_id"]),
            )
            expired_offers.append(
                {
                    "offer_id": row["offer_id"],
                    "application_id": row["application_id"],
                    "req_id": row["req_id"],
                }
            )

    # 2. 测评超时作业：ASSIGNED / IN_PROGRESS 且 deadline_at <= clock -> EXPIRED
    assess_rows = conn.execute(
        "SELECT assessment_id, deadline_at FROM assessments "
        "WHERE status IN ('ASSIGNED', 'IN_PROGRESS') ORDER BY assessment_id ASC"
    ).fetchall()
    for row in assess_rows:
        if parse_iso_datetime(row["deadline_at"]) <= clock_dt:
            conn.execute(
                "UPDATE assessments SET status = 'EXPIRED' WHERE assessment_id = ?",
                (row["assessment_id"],),
            )
            expired_assessments.append(row["assessment_id"])

    # 3. 面评 SLA 超时告警作业：COMPLETED 且 feedback_due_at <= clock 且存在未交面评的面试官 -> sla_overdue = 1
    iv_rows = conn.execute(
        "SELECT interview_id, interviewer_ids_json, feedback_due_at FROM interviews "
        "WHERE status = 'COMPLETED' AND sla_overdue = 0 ORDER BY interview_id ASC"
    ).fetchall()
    for row in iv_rows:
        if parse_iso_datetime(row["feedback_due_at"]) <= clock_dt:
            expected_interviewers = set(json.loads(row["interviewer_ids_json"]))
            fb_rows = conn.execute(
                "SELECT interviewer_id FROM interview_feedbacks WHERE interview_id = ?",
                (row["interview_id"],),
            ).fetchall()
            submitted = {r["interviewer_id"] for r in fb_rows}
            if not expected_interviewers.issubset(submitted):
                conn.execute(
                    "UPDATE interviews SET sla_overdue = 1 WHERE interview_id = ?",
                    (row["interview_id"],),
                )
                overdue_interviews.append(row["interview_id"])

    # 4. 猎头归属保护期到期作业：ACTIVE 且 expires_at <= clock -> EXPIRED
    own_rows = conn.execute(
        "SELECT ownership_id, expires_at FROM agency_ownerships "
        "WHERE status = 'ACTIVE' ORDER BY ownership_id ASC"
    ).fetchall()
    for row in own_rows:
        if parse_iso_datetime(row["expires_at"]) <= clock_dt:
            conn.execute(
                "UPDATE agency_ownerships SET status = 'EXPIRED' WHERE ownership_id = ?",
                (row["ownership_id"],),
            )
            expired_ownerships.append(row["ownership_id"])

    # 5a. 猎头过保期满期作业：LOCKED_IN_GUARANTEE 且 guarantee_end_date <= clock_date 且未试用期离职 -> ELIGIBLE
    stl_rows = conn.execute(
        "SELECT s.settlement_id, s.guarantee_end_date, h.status AS handoff_status "
        "FROM agency_settlements s "
        "JOIN onboarding_handoffs h ON s.handoff_id = h.handoff_id "
        "WHERE s.status = 'LOCKED_IN_GUARANTEE' ORDER BY s.settlement_id ASC"
    ).fetchall()
    for row in stl_rows:
        if row["handoff_status"] == "PROBATION_EXITED":
            continue
        if str(row["guarantee_end_date"]) <= clock_date_str:
            conn.execute(
                "UPDATE agency_settlements SET status = 'ELIGIBLE', updated_at = ? "
                "WHERE settlement_id = ?",
                (clock_iso, row["settlement_id"]),
            )
            eligible_settlements.append(row["settlement_id"])

    # 5b. 内推 90 天满期作业：WAITING_PROBATION 且 eligible_date <= clock_date -> ELIGIBLE
    ref_rows = conn.execute(
        "SELECT bonus_id, eligible_date FROM referral_bonuses "
        "WHERE status = 'WAITING_PROBATION' AND eligible_date IS NOT NULL ORDER BY bonus_id ASC"
    ).fetchall()
    for row in ref_rows:
        if str(row["eligible_date"]) <= clock_date_str:
            conn.execute(
                "UPDATE referral_bonuses SET status = 'ELIGIBLE' WHERE bonus_id = ?",
                (row["bonus_id"],),
            )
            eligible_referrals.append(row["bonus_id"])

    conn.execute(
        "INSERT OR REPLACE INTO system_meta (key, value) VALUES ('last_job_run_iso', ?)",
        (clock_iso,),
    )

    return {
        "expired_offers": expired_offers,
        "expired_assessments": expired_assessments,
        "overdue_interviews": overdue_interviews,
        "expired_ownerships": expired_ownerships,
        "eligible_settlements": eligible_settlements,
        "eligible_referrals": eligible_referrals,
    }


def advance_virtual_clock(
    conn: sqlite3.Connection,
    *,
    delta_hours: float | None = None,
    delta_days: float | None = None,
    target_iso: str | None = None,
) -> dict[str, Any]:
    """推进虚拟时钟（禁止时间倒流）并自动执行到期批处理作业。"""
    current_dt = get_clock_dt(conn)
    if target_iso is not None:
        new_dt = parse_iso_datetime(target_iso, "target_iso")
    else:
        total_hours = float(delta_hours or 0.0) + float(delta_days or 0.0) * 24.0
        if total_hours < 0:
            raise RecruitmentError(
                ErrorCode.CLOCK_REWIND_FORBIDDEN,
                "禁止将虚拟时钟向过去倒流。",
                {"delta_hours": delta_hours, "delta_days": delta_days},
            )
        new_dt = current_dt + timedelta(hours=total_hours)

    if new_dt < current_dt:
        raise RecruitmentError(
            ErrorCode.CLOCK_REWIND_FORBIDDEN,
            f"目标时间 {format_iso(new_dt)} 早于当前虚拟时钟 {format_iso(current_dt)}，禁止时间倒流。",
            {"current_clock": format_iso(current_dt), "target_clock": format_iso(new_dt)},
        )

    new_iso = format_iso(new_dt)
    conn.execute(
        "INSERT OR REPLACE INTO system_meta (key, value) VALUES ('virtual_clock_iso', ?)",
        (new_iso,),
    )
    jobs_summary = run_due_jobs(conn, new_iso)
    return {
        "previous_clock": format_iso(current_dt),
        "virtual_clock": new_iso,
        "jobs_triggered": jobs_summary,
    }
