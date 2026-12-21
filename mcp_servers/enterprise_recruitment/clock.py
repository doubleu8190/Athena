"""虚拟时钟管理与 5 项到期批处理作业引擎。

所有业务逻辑严禁调用系统 datetime.now()，统一通过本模块读取或推进库内虚拟时钟。
"""

from __future__ import annotations

import sqlite3
from datetime import date, datetime, timedelta, timezone
from typing import Any

from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.state_machine import (
    AGENCY_SETTLEMENT_SM,
    APPLICATION_SM,
    ASSESSMENT_SM,
    OFFER_SM,
    REFERRAL_BONUS_SM,
)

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
    clock_date_str = parse_iso_datetime(clock_iso).date().isoformat()
    temp_tables = (
        "_athena_due_offers",
        "_athena_due_assessments",
        "_athena_due_interviews",
        "_athena_due_ownerships",
        "_athena_due_settlements",
        "_athena_due_referrals",
    )
    for name in temp_tables:
        conn.execute(f"DROP TABLE IF EXISTS temp.{name}")

    try:
        # 1. Offer 逾期回收作业：EXTENDED 且 expires_at <= clock -> EXPIRED，投递 WITHDRAWN，原子释放 hc_reserved
        OFFER_SM.assert_transition(
            "EXTENDED", "EXPIRED", entity_id="DUE_JOB", action="AUTO_EXPIRE_OFFER"
        )
        APPLICATION_SM.assert_transition(
            "OFFER_EXTENDED", "WITHDRAWN", entity_id="DUE_JOB", action="AUTO_EXPIRE_OFFER"
        )
        conn.execute(
            """
            CREATE TEMP TABLE _athena_due_offers AS
            SELECT offer_id, application_id, req_id
            FROM offers
            WHERE status = 'EXTENDED'
              AND expires_at IS NOT NULL
              AND expires_at <= ?
            ORDER BY offer_id ASC
            """,
            (clock_iso,),
        )
        conn.execute(
            "UPDATE offers SET status = 'EXPIRED', responded_at = ? "
            "WHERE offer_id IN (SELECT offer_id FROM temp._athena_due_offers)",
            (clock_iso,),
        )
        conn.execute(
            "UPDATE applications SET stage = 'WITHDRAWN', updated_at = ? "
            "WHERE application_id IN (SELECT application_id FROM temp._athena_due_offers)",
            (clock_iso,),
        )
        conn.execute(
            "UPDATE requisitions "
            "SET hc_reserved = MAX(0, hc_reserved - ("
            "SELECT COUNT(*) FROM temp._athena_due_offers d WHERE d.req_id = requisitions.req_id"
            ")), updated_at = ? "
            "WHERE req_id IN (SELECT req_id FROM temp._athena_due_offers)",
            (clock_iso,),
        )
        expired_offers = [
            dict(row)
            for row in conn.execute(
                "SELECT offer_id, application_id, req_id FROM temp._athena_due_offers "
                "ORDER BY offer_id ASC"
            ).fetchall()
        ]

        # 2. 测评超时作业：ASSIGNED / IN_PROGRESS 且 deadline_at <= clock -> EXPIRED
        ASSESSMENT_SM.assert_transition(
            "ASSIGNED", "EXPIRED", entity_id="DUE_JOB", action="AUTO_EXPIRE_ASSESSMENT"
        )
        ASSESSMENT_SM.assert_transition(
            "IN_PROGRESS", "EXPIRED", entity_id="DUE_JOB", action="AUTO_EXPIRE_ASSESSMENT"
        )
        conn.execute(
            """
            CREATE TEMP TABLE _athena_due_assessments AS
            SELECT assessment_id
            FROM assessments
            WHERE status IN ('ASSIGNED', 'IN_PROGRESS')
              AND deadline_at <= ?
            ORDER BY assessment_id ASC
            """,
            (clock_iso,),
        )
        conn.execute(
            "UPDATE assessments SET status = 'EXPIRED' "
            "WHERE assessment_id IN (SELECT assessment_id FROM temp._athena_due_assessments)"
        )
        expired_assessments = [
            row["assessment_id"]
            for row in conn.execute(
                "SELECT assessment_id FROM temp._athena_due_assessments ORDER BY assessment_id ASC"
            ).fetchall()
        ]

        # 3. 面评 SLA 超时告警作业：COMPLETED 且 feedback_due_at <= clock 且存在未交面评的面试官 -> sla_overdue = 1
        conn.execute(
            """
            CREATE TEMP TABLE _athena_due_interviews AS
            SELECT i.interview_id
            FROM interviews i
            WHERE i.status = 'COMPLETED'
              AND i.sla_overdue = 0
              AND i.feedback_due_at <= ?
              AND EXISTS (
                  SELECT 1
                  FROM interview_interviewers ii
                  WHERE ii.interview_id = i.interview_id
                    AND NOT EXISTS (
                        SELECT 1
                        FROM interview_feedbacks fb
                        WHERE fb.interview_id = i.interview_id
                          AND fb.interviewer_id = ii.interviewer_id
                    )
              )
            ORDER BY i.interview_id ASC
            """,
            (clock_iso,),
        )
        conn.execute(
            "UPDATE interviews SET sla_overdue = 1 "
            "WHERE interview_id IN (SELECT interview_id FROM temp._athena_due_interviews)"
        )
        overdue_interviews = [
            row["interview_id"]
            for row in conn.execute(
                "SELECT interview_id FROM temp._athena_due_interviews ORDER BY interview_id ASC"
            ).fetchall()
        ]

        # 4. 猎头归属保护期到期作业：ACTIVE 且 expires_at <= clock -> EXPIRED
        conn.execute(
            """
            CREATE TEMP TABLE _athena_due_ownerships AS
            SELECT ownership_id
            FROM agency_ownerships
            WHERE status = 'ACTIVE'
              AND expires_at <= ?
            ORDER BY ownership_id ASC
            """,
            (clock_iso,),
        )
        conn.execute(
            "UPDATE agency_ownerships SET status = 'EXPIRED' "
            "WHERE ownership_id IN (SELECT ownership_id FROM temp._athena_due_ownerships)"
        )
        expired_ownerships = [
            row["ownership_id"]
            for row in conn.execute(
                "SELECT ownership_id FROM temp._athena_due_ownerships ORDER BY ownership_id ASC"
            ).fetchall()
        ]

        # 5a. 猎头过保期满期作业：LOCKED_IN_GUARANTEE 且 guarantee_end_date <= clock_date 且未试用期离职 -> ELIGIBLE
        AGENCY_SETTLEMENT_SM.assert_transition(
            "LOCKED_IN_GUARANTEE",
            "ELIGIBLE",
            entity_id="DUE_JOB",
            action="AUTO_ELIGIBLE_SETTLEMENT",
        )
        conn.execute(
            """
            CREATE TEMP TABLE _athena_due_settlements AS
            SELECT s.settlement_id
            FROM agency_settlements s
            JOIN onboarding_handoffs h ON s.handoff_id = h.handoff_id
            WHERE s.status = 'LOCKED_IN_GUARANTEE'
              AND h.status != 'PROBATION_EXITED'
              AND s.guarantee_end_date <= ?
            ORDER BY s.settlement_id ASC
            """,
            (clock_date_str,),
        )
        conn.execute(
            "UPDATE agency_settlements SET status = 'ELIGIBLE', updated_at = ? "
            "WHERE settlement_id IN (SELECT settlement_id FROM temp._athena_due_settlements)",
            (clock_iso,),
        )
        eligible_settlements = [
            row["settlement_id"]
            for row in conn.execute(
                "SELECT settlement_id FROM temp._athena_due_settlements "
                "ORDER BY settlement_id ASC"
            ).fetchall()
        ]

        # 5b. 内推 90 天满期作业：WAITING_PROBATION 且 eligible_date <= clock_date -> ELIGIBLE
        REFERRAL_BONUS_SM.assert_transition(
            "WAITING_PROBATION",
            "ELIGIBLE",
            entity_id="DUE_JOB",
            action="AUTO_ELIGIBLE_REFERRAL",
        )
        conn.execute(
            """
            CREATE TEMP TABLE _athena_due_referrals AS
            SELECT bonus_id
            FROM referral_bonuses
            WHERE status = 'WAITING_PROBATION'
              AND eligible_date IS NOT NULL
              AND eligible_date <= ?
            ORDER BY bonus_id ASC
            """,
            (clock_date_str,),
        )
        conn.execute(
            "UPDATE referral_bonuses SET status = 'ELIGIBLE' "
            "WHERE bonus_id IN (SELECT bonus_id FROM temp._athena_due_referrals)"
        )
        eligible_referrals = [
            row["bonus_id"]
            for row in conn.execute(
                "SELECT bonus_id FROM temp._athena_due_referrals ORDER BY bonus_id ASC"
            ).fetchall()
        ]

        conn.execute(
            "INSERT OR REPLACE INTO system_meta (key, value) VALUES ('last_job_run_iso', ?)",
            (clock_iso,),
        )
    finally:
        for name in temp_tables:
            conn.execute(f"DROP TABLE IF EXISTS temp.{name}")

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
