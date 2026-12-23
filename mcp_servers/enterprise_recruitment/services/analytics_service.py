"""招聘漏斗、HC 与周期指标、渠道 ROI、面试官 SLA、流失归因与全量审计日志查询服务。"""

from __future__ import annotations

import json
import sqlite3
from typing import Any

from mcp_servers.enterprise_recruitment.auth import (
    OperatorContext,
    get_subtree_department_ids,
    mask_email,
    mask_phone,
    sanitize_detail,
)
from mcp_servers.enterprise_recruitment.clock import parse_iso_datetime
from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.services import (
    execute_read_tool,
    optional_choice,
    optional_enum,
    optional_fiscal_quarter,
    optional_iso_range,
)
from mcp_servers.enterprise_recruitment.vocab import (
    ANALYTICS_FUNNEL_GROUP_BY,
    ANALYTICS_HC_GROUP_BY,
    AUDIT_RESULT_STATUSES,
    RECRUITMENT_TYPES,
    REQUISITION_STATUSES,
    TOOL_NAMES,
)

ANALYTICS_ROLES = ("ANALYST", "HR_LEAD", "HRD", "CFO")

_INTERVIEW_PLUS_STAGES = (
    "INTERVIEWING",
    "OFFER_DRAFT",
    "OFFER_APPROVAL",
    "OFFER_EXTENDED",
    "NEGOTIATING",
    "OFFER_ACCEPTED",
    "PRE_ONBOARDING",
    "ONBOARDED",
)

_OFFER_PLUS_STAGES = (
    "OFFER_EXTENDED",
    "NEGOTIATING",
    "OFFER_ACCEPTED",
    "PRE_ONBOARDING",
    "ONBOARDED",
)

_TERMINAL_APPLICATION_STAGES = frozenset(
    {"ONBOARDED", "REJECTED", "WITHDRAWN", "NO_SHOW", "TALENT_POOLED"}
)

_REDACTED_AUDIT_KEYS = frozenset(
    {
        "id_card_last4",
        "monthly_salary_cny",
        "current_salary_monthly_cny",
        "expected_salary_monthly_cny",
        "sign_on_bonus_cny",
        "annual_package_cny",
    }
)


def _sanitize_audit_detail(detail: Any) -> Any:
    """递归脱敏审计日志明细中的手机号、邮箱与个人薪资等敏感字段。"""
    if isinstance(detail, dict):
        sanitized: dict[str, Any] = {}
        for key, value in detail.items():
            key_lower = str(key).lower()
            if key_lower == "phone" and isinstance(value, str):
                sanitized[key] = mask_phone(value)
            elif key_lower == "email" and isinstance(value, str):
                sanitized[key] = mask_email(value)
            elif key_lower in _REDACTED_AUDIT_KEYS:
                sanitized[key] = "[REDACTED]"
            else:
                sanitized[key] = _sanitize_audit_detail(value)
        return sanitized
    if isinstance(detail, list):
        return [_sanitize_audit_detail(item) for item in detail]
    return detail


def _compute_funnel_metrics(stage_counts: dict[str, int]) -> dict[str, Any]:
    total_apps = sum(stage_counts.values())
    interview_plus = sum(stage_counts.get(s, 0) for s in _INTERVIEW_PLUS_STAGES)
    offer_plus = sum(stage_counts.get(s, 0) for s in _OFFER_PLUS_STAGES)
    onboarded = stage_counts.get("ONBOARDED", 0)
    return {
        "total_applications": total_apps,
        "stage_counts": stage_counts,
        "conversion_rates_pct": {
            "to_interview_pct": round(interview_plus / total_apps * 100.0, 2)
            if total_apps
            else 0.0,
            "to_offer_pct": round(offer_plus / total_apps * 100.0, 2)
            if total_apps
            else 0.0,
            "to_onboard_pct": round(onboarded / total_apps * 100.0, 2)
            if total_apps
            else 0.0,
        },
    }


class AnalyticsService:
    """招聘数据分析与合规审计查询服务（不包含个体隐私明细）。"""

    def __init__(self, db: RecruitmentDB, *, bound_operator: str | None = None) -> None:
        self._db = db
        self._bound_operator = bound_operator

    def ana_list_org_and_requisitions(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        status: str | None = None,
        recruitment_type: str | None = None,
        keyword: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        status = optional_enum(status, REQUISITION_STATUSES, "status")
        recruitment_type = optional_enum(
            recruitment_type, RECRUITMENT_TYPES, "recruitment_type"
        )
        kw = keyword.strip() if keyword and keyword.strip() else None

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            dept_where: list[str] = []
            dept_params: list[Any] = []
            sub_depts: frozenset[str] | None = None
            if department_id:
                sub_depts = get_subtree_department_ids(conn, frozenset({department_id}))
                placeholders = ",".join("?" for _ in sub_depts)
                dept_where.append(f"department_id IN ({placeholders})")
                dept_params.extend(sorted(sub_depts))
            if kw:
                like = f"%{kw}%"
                dept_where.append("(department_id LIKE ? OR department_name LIKE ?)")
                dept_params.extend([like, like])
            dept_clause = f"WHERE {' AND '.join(dept_where)}" if dept_where else ""
            departments = [
                dict(row)
                for row in conn.execute(
                    f"SELECT department_id, department_name, parent_department_id, dept_head_id "
                    f"FROM departments {dept_clause} ORDER BY department_id ASC",
                    dept_params,
                ).fetchall()
            ]

            req_where: list[str] = []
            req_params: list[Any] = []
            if sub_depts is not None:
                placeholders = ",".join("?" for _ in sub_depts)
                req_where.append(f"department_id IN ({placeholders})")
                req_params.extend(sorted(sub_depts))
            if status:
                req_where.append("status = ?")
                req_params.append(status)
            if recruitment_type:
                req_where.append("recruitment_type = ?")
                req_params.append(recruitment_type)
            if kw:
                like = f"%{kw}%"
                req_where.append("(req_id LIKE ? OR job_title LIKE ?)")
                req_params.extend([like, like])
            req_clause = f"WHERE {' AND '.join(req_where)}" if req_where else ""
            total_reqs = int(
                conn.execute(
                    f"SELECT COUNT(*) FROM requisitions {req_clause}", req_params
                ).fetchone()[0]
            )
            requisitions = [
                dict(row)
                for row in conn.execute(
                    f"SELECT req_id, job_title, department_id, status, priority, "
                    f"recruitment_type, hc_total, hc_reserved, hc_filled, opened_at "
                    f"FROM requisitions {req_clause} "
                    f"ORDER BY req_id ASC LIMIT ? OFFSET ?",
                    [*req_params, limit, offset],
                ).fetchall()
            ]
            return {
                "departments": departments,
                "requisitions": requisitions,
                "total_requisitions": total_reqs,
                "limit": limit,
                "offset": offset,
            }

        return execute_read_tool(
            self._db,
            profile="analytics",
            tool_name="ana_list_org_and_requisitions",
            operator_id=operator_id,
            allowed_roles=ANALYTICS_ROLES,
            bound_operator=self._bound_operator,
            entity_type="analytics_org_catalog",
            entity_id=department_id or kw or "ALL",
            handler=_run,
        )

    def ana_get_bottleneck_and_loss_reasons(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        req_id: str | None = None,
        recruitment_type: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
    ) -> dict[str, Any]:
        recruitment_type = optional_enum(
            recruitment_type, RECRUITMENT_TYPES, "recruitment_type"
        )
        start_iso, end_iso = optional_iso_range(start_at, end_at)

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, clock: str
        ) -> dict[str, Any]:
            clock_dt = parse_iso_datetime(clock)
            where: list[str] = []
            params: list[Any] = []
            if department_id:
                sub = get_subtree_department_ids(conn, frozenset({department_id}))
                placeholders = ",".join("?" for _ in sub)
                where.append(f"r.department_id IN ({placeholders})")
                params.extend(sorted(sub))
            if req_id:
                where.append("a.req_id = ?")
                params.append(req_id)
            if recruitment_type:
                where.append("r.recruitment_type = ?")
                params.append(recruitment_type)
            if start_iso:
                where.append("a.applied_at >= ?")
                params.append(start_iso)
            if end_iso:
                where.append("a.applied_at <= ?")
                params.append(end_iso)
            clause = f"WHERE {' AND '.join(where)}" if where else ""

            app_rows = conn.execute(
                f"SELECT a.application_id, a.stage, a.applied_at, a.updated_at "
                f"FROM applications a "
                f"JOIN requisitions r ON a.req_id = r.req_id {clause}",
                params,
            ).fetchall()
            dwell_buckets: dict[str, list[float]] = {}
            for row in app_rows:
                stage = str(row["stage"])
                applied_dt = parse_iso_datetime(str(row["applied_at"]))
                end_dt = (
                    parse_iso_datetime(str(row["updated_at"]))
                    if stage in _TERMINAL_APPLICATION_STAGES and row["updated_at"]
                    else clock_dt
                )
                days = max(0.0, (end_dt - applied_dt).total_seconds() / 86400.0)
                dwell_buckets.setdefault(stage, []).append(days)
            stage_dwell_days = {
                stage: {
                    "count": len(values),
                    "avg_days": round(sum(values) / len(values), 1),
                }
                for stage, values in sorted(dwell_buckets.items())
            }

            rej_where = list(where) + ["a.stage = 'REJECTED'"]
            rej_clause = f"WHERE {' AND '.join(rej_where)}"
            rejection_reasons = [
                {"reason": str(row["reason"]), "count": int(row["cnt"])}
                for row in conn.execute(
                    f"SELECT COALESCE(NULLIF(TRIM(a.rejection_reason), ''), 'UNSPECIFIED') AS reason, "
                    f"COUNT(*) AS cnt "
                    f"FROM applications a "
                    f"JOIN requisitions r ON a.req_id = r.req_id {rej_clause} "
                    f"GROUP BY reason ORDER BY cnt DESC, reason ASC",
                    params,
                ).fetchall()
            ]

            offer_where = list(where) + ["o.is_latest = 1"]
            offer_clause = f"WHERE {' AND '.join(offer_where)}"
            offer_row = conn.execute(
                f"SELECT COUNT(*) AS total_offers, "
                f"COALESCE(SUM(CASE WHEN o.status = 'DECLINED' THEN 1 ELSE 0 END), 0) AS declined_count, "
                f"COALESCE(SUM(CASE WHEN o.status = 'EXPIRED' THEN 1 ELSE 0 END), 0) AS expired_count, "
                f"COALESCE(SUM(CASE WHEN o.band_status != 'IN_BAND' THEN 1 ELSE 0 END), 0) AS over_band_count "
                f"FROM offers o "
                f"JOIN applications a ON o.application_id = a.application_id "
                f"JOIN requisitions r ON a.req_id = r.req_id {offer_clause}",
                params,
            ).fetchone()
            decline_where = list(offer_where) + ["o.status = 'DECLINED'"]
            decline_clause = f"WHERE {' AND '.join(decline_where)}"
            decline_reasons = [
                {"reason": str(row["reason"]), "count": int(row["cnt"])}
                for row in conn.execute(
                    f"SELECT COALESCE(NULLIF(TRIM(o.decline_reason), ''), 'UNSPECIFIED') AS reason, "
                    f"COUNT(*) AS cnt "
                    f"FROM offers o "
                    f"JOIN applications a ON o.application_id = a.application_id "
                    f"JOIN requisitions r ON a.req_id = r.req_id {decline_clause} "
                    f"GROUP BY reason ORDER BY cnt DESC, reason ASC",
                    params,
                ).fetchall()
            ]
            offer_loss_summary = {
                "total_offers": int(offer_row["total_offers"]),
                "declined_count": int(offer_row["declined_count"]),
                "expired_count": int(offer_row["expired_count"]),
                "over_band_count": int(offer_row["over_band_count"]),
                "decline_reasons": decline_reasons,
            }

            bgc_rows = conn.execute(
                f"SELECT bc.status, COUNT(*) AS cnt "
                f"FROM background_checks bc "
                f"JOIN applications a ON bc.application_id = a.application_id "
                f"JOIN requisitions r ON a.req_id = r.req_id {clause} "
                f"GROUP BY bc.status ORDER BY bc.status ASC",
                params,
            ).fetchall()
            status_counts = {str(row["status"]): int(row["cnt"]) for row in bgc_rows}
            bgc_risk_summary = {
                "total_checks": sum(status_counts.values()),
                "status_counts": status_counts,
            }
            return {
                "stage_dwell_days": stage_dwell_days,
                "rejection_reasons": rejection_reasons,
                "offer_loss_summary": offer_loss_summary,
                "bgc_risk_summary": bgc_risk_summary,
            }

        return execute_read_tool(
            self._db,
            profile="analytics",
            tool_name="ana_get_bottleneck_and_loss_reasons",
            operator_id=operator_id,
            allowed_roles=ANALYTICS_ROLES,
            bound_operator=self._bound_operator,
            entity_type="analytics_bottleneck",
            entity_id=req_id or department_id or "ALL",
            handler=_run,
        )

    def ana_get_hiring_funnel(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        req_id: str | None = None,
        recruitment_type: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        group_by: str | None = None,
    ) -> dict[str, Any]:
        recruitment_type = optional_enum(
            recruitment_type, RECRUITMENT_TYPES, "recruitment_type"
        )
        group_by_norm = (
            optional_enum(group_by, ANALYTICS_FUNNEL_GROUP_BY, "group_by") or "NONE"
        )
        start_iso, end_iso = optional_iso_range(start_at, end_at)

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            where: list[str] = []
            params: list[Any] = []
            if department_id:
                sub = get_subtree_department_ids(conn, frozenset({department_id}))
                placeholders = ",".join("?" for _ in sub)
                where.append(f"r.department_id IN ({placeholders})")
                params.extend(sorted(sub))
            if req_id:
                where.append("a.req_id = ?")
                params.append(req_id)
            if recruitment_type:
                where.append("r.recruitment_type = ?")
                params.append(recruitment_type)
            if start_iso:
                where.append("a.applied_at >= ?")
                params.append(start_iso)
            if end_iso:
                where.append("a.applied_at <= ?")
                params.append(end_iso)
            clause = f"WHERE {' AND '.join(where)}" if where else ""

            rows = conn.execute(
                f"SELECT a.stage, COUNT(*) AS cnt FROM applications a "
                f"JOIN requisitions r ON a.req_id = r.req_id {clause} "
                f"GROUP BY a.stage ORDER BY a.stage ASC",
                params,
            ).fetchall()
            stage_counts = {str(r["stage"]): int(r["cnt"]) for r in rows}
            result = _compute_funnel_metrics(stage_counts)

            breakdown: list[dict[str, Any]] = []
            if group_by_norm in ("DEPARTMENT", "REQUISITION"):
                key_expr = (
                    "r.department_id"
                    if group_by_norm == "DEPARTMENT"
                    else "a.req_id"
                )
                grouped_rows = conn.execute(
                    f"SELECT {key_expr} AS group_key, a.stage, COUNT(*) AS cnt "
                    f"FROM applications a "
                    f"JOIN requisitions r ON a.req_id = r.req_id {clause} "
                    f"GROUP BY group_key, a.stage ORDER BY group_key ASC, a.stage ASC",
                    params,
                ).fetchall()
                buckets: dict[str, dict[str, int]] = {}
                for row in grouped_rows:
                    buckets.setdefault(str(row["group_key"]), {})[
                        str(row["stage"])
                    ] = int(row["cnt"])
                for key, counts in sorted(buckets.items()):
                    item = {"group_key": key, **_compute_funnel_metrics(counts)}
                    breakdown.append(item)
            result["breakdown"] = breakdown
            return result

        return execute_read_tool(
            self._db,
            profile="analytics",
            tool_name="ana_get_hiring_funnel",
            operator_id=operator_id,
            allowed_roles=ANALYTICS_ROLES,
            bound_operator=self._bound_operator,
            entity_type="analytics_funnel",
            entity_id=req_id or department_id or "ALL",
            handler=_run,
        )

    def ana_get_hc_and_ttf_metrics(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        fiscal_quarter: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        group_by: str | None = None,
    ) -> dict[str, Any]:
        fiscal_quarter = optional_fiscal_quarter(fiscal_quarter)
        group_by_norm = (
            optional_enum(group_by, ANALYTICS_HC_GROUP_BY, "group_by") or "NONE"
        )
        start_iso, end_iso = optional_iso_range(start_at, end_at)

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, clock: str
        ) -> dict[str, Any]:
            clock_dt = parse_iso_datetime(clock)
            dept_where: list[str] = []
            dept_params: list[Any] = []
            if department_id:
                sub = get_subtree_department_ids(conn, frozenset({department_id}))
                placeholders = ",".join("?" for _ in sub)
                dept_where.append(f"department_id IN ({placeholders})")
                dept_params.extend(sorted(sub))

            where = list(dept_where)
            params = list(dept_params)
            if start_iso:
                where.append("opened_at >= ?")
                params.append(start_iso)
            if end_iso:
                where.append("opened_at <= ?")
                params.append(end_iso)
            clause = f"WHERE {' AND '.join(where)}" if where else ""
            summary_row = conn.execute(
                f"SELECT COUNT(*) AS requisition_count, "
                f"COALESCE(SUM(hc_total), 0) AS hc_total, "
                f"COALESCE(SUM(hc_reserved), 0) AS hc_reserved, "
                f"COALESCE(SUM(hc_filled), 0) AS hc_filled, "
                f"AVG(CASE WHEN opened_at IS NOT NULL AND opened_at != '' "
                f"AND closed_at IS NOT NULL AND closed_at != '' "
                f"THEN MAX(0.0, julianday(closed_at) - julianday(opened_at)) END) AS avg_ttf_days "
                f"FROM requisitions {clause}",
                params,
            ).fetchone()
            overdue_open_reqs: list[dict[str, Any]] = []
            overdue_clause = f"{clause} AND " if clause else "WHERE "
            overdue_rows = conn.execute(
                f"SELECT req_id, job_title, department_id, opened_at, "
                f"hc_total, hc_reserved, hc_filled "
                f"FROM requisitions {overdue_clause}"
                f"status = 'OPEN' AND opened_at IS NOT NULL AND opened_at != '' "
                f"AND (closed_at IS NULL OR closed_at = '') "
                f"ORDER BY req_id ASC",
                params,
            ).fetchall()
            for r in overdue_rows:
                open_dt = parse_iso_datetime(r["opened_at"])
                open_days = round(
                    max(0.0, (clock_dt - open_dt).total_seconds() / 86400.0), 1
                )
                if open_days >= 30.0:
                    overdue_open_reqs.append(
                        {
                            "req_id": r["req_id"],
                            "job_title": r["job_title"],
                            "department_id": r["department_id"],
                            "open_days": open_days,
                            "hc_remaining": int(r["hc_total"])
                            - int(r["hc_reserved"])
                            - int(r["hc_filled"]),
                        }
                    )

            breakdown: list[dict[str, Any]] = []
            if group_by_norm == "DEPARTMENT":
                dept_rows = conn.execute(
                    f"SELECT department_id, COUNT(*) AS requisition_count, "
                    f"COALESCE(SUM(hc_total), 0) AS hc_total, "
                    f"COALESCE(SUM(hc_reserved), 0) AS hc_reserved, "
                    f"COALESCE(SUM(hc_filled), 0) AS hc_filled, "
                    f"AVG(CASE WHEN opened_at IS NOT NULL AND opened_at != '' "
                    f"AND closed_at IS NOT NULL AND closed_at != '' "
                    f"THEN MAX(0.0, julianday(closed_at) - julianday(opened_at)) END) AS avg_ttf_days "
                    f"FROM requisitions {clause} "
                    f"GROUP BY department_id ORDER BY department_id ASC",
                    params,
                ).fetchall()
                for row in dept_rows:
                    d_total = int(row["hc_total"])
                    d_filled = int(row["hc_filled"])
                    d_ttf = row["avg_ttf_days"]
                    breakdown.append(
                        {
                            "department_id": str(row["department_id"]),
                            "requisition_count": int(row["requisition_count"]),
                            "hc_total": d_total,
                            "hc_reserved": int(row["hc_reserved"]),
                            "hc_filled": d_filled,
                            "hc_fill_rate_pct": round(d_filled / d_total * 100.0, 2)
                            if d_total
                            else 0.0,
                            "avg_time_to_fill_days": round(float(d_ttf), 1)
                            if d_ttf is not None
                            else None,
                        }
                    )

            b_where = list(dept_where)
            b_params = list(dept_params)
            if fiscal_quarter:
                b_where.append("fiscal_quarter = ?")
                b_params.append(fiscal_quarter)
            b_clause = f"WHERE {' AND '.join(b_where)}" if b_where else ""
            budgets = [
                {**dict(b), "is_frozen": bool(b["is_frozen"])}
                for b in conn.execute(
                    f"SELECT * FROM headcount_budgets {b_clause} ORDER BY department_id ASC",
                    b_params,
                ).fetchall()
            ]
            hc_total = int(summary_row["hc_total"])
            hc_filled = int(summary_row["hc_filled"])
            avg_ttf_days = summary_row["avg_ttf_days"]
            return {
                "summary": {
                    "requisition_count": int(summary_row["requisition_count"]),
                    "hc_total": hc_total,
                    "hc_reserved": int(summary_row["hc_reserved"]),
                    "hc_filled": hc_filled,
                    "hc_fill_rate_pct": round(hc_filled / hc_total * 100.0, 2)
                    if hc_total
                    else 0.0,
                    "avg_time_to_fill_days": (
                        round(float(avg_ttf_days), 1)
                        if avg_ttf_days is not None
                        else None
                    ),
                },
                "overdue_open_requisitions": overdue_open_reqs,
                "department_budgets": budgets,
                "breakdown": breakdown,
            }

        return execute_read_tool(
            self._db,
            profile="analytics",
            tool_name="ana_get_hc_and_ttf_metrics",
            operator_id=operator_id,
            allowed_roles=ANALYTICS_ROLES,
            bound_operator=self._bound_operator,
            entity_type="analytics_hc_ttf",
            entity_id=department_id or "ALL",
            handler=_run,
        )

    def ana_get_channel_roi_report(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        req_id: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
    ) -> dict[str, Any]:
        start_iso, end_iso = optional_iso_range(start_at, end_at)

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            where: list[str] = []
            scope_params: list[Any] = []
            settlement_where: list[str] = ["s.status != 'VOIDED_PROBATION_EXIT'"]
            referral_where: list[str] = [
                "rb.status NOT IN ('INELIGIBLE_POLICY', 'VOIDED')"
            ]
            if department_id:
                sub = get_subtree_department_ids(conn, frozenset({department_id}))
                placeholders = ",".join("?" for _ in sub)
                where.append(f"r.department_id IN ({placeholders})")
                settlement_where.append(f"sr.department_id IN ({placeholders})")
                referral_where.append(f"rr.department_id IN ({placeholders})")
                scope_params.extend(sorted(sub))
            if req_id:
                where.append("a.req_id = ?")
                settlement_where.append("sa.req_id = ?")
                referral_where.append("ra.req_id = ?")
                scope_params.append(req_id)
            if start_iso:
                where.append("a.applied_at >= ?")
                settlement_where.append("sa.applied_at >= ?")
                referral_where.append("ra.applied_at >= ?")
                scope_params.append(start_iso)
            if end_iso:
                where.append("a.applied_at <= ?")
                settlement_where.append("sa.applied_at <= ?")
                referral_where.append("ra.applied_at <= ?")
                scope_params.append(end_iso)

            clause = f"WHERE {' AND '.join(where)}" if where else ""
            if scope_params:
                settlement_scope = (
                    "JOIN applications sa ON sa.application_id = s.application_id "
                    "JOIN requisitions sr ON sr.req_id = sa.req_id "
                    f"WHERE {' AND '.join(settlement_where)}"
                )
                referral_scope = (
                    "JOIN applications ra ON ra.application_id = rb.application_id "
                    "JOIN requisitions rr ON rr.req_id = ra.req_id "
                    f"WHERE {' AND '.join(referral_where)}"
                )
            else:
                settlement_scope = f"WHERE {' AND '.join(settlement_where)}"
                referral_scope = f"WHERE {' AND '.join(referral_where)}"

            rows = conn.execute(
                f"SELECT a.source_channel AS channel, "
                f"COUNT(*) AS applications, "
                f"SUM(CASE WHEN a.stage IN ("
                f"'INTERVIEWING', 'OFFER_DRAFT', 'OFFER_APPROVAL', 'OFFER_EXTENDED', "
                f"'NEGOTIATING', 'OFFER_ACCEPTED', 'PRE_ONBOARDING', 'ONBOARDED'"
                f") THEN 1 ELSE 0 END) AS interviewed, "
                f"SUM(CASE WHEN a.stage IN ("
                f"'OFFER_EXTENDED', 'NEGOTIATING', 'OFFER_ACCEPTED', "
                f"'PRE_ONBOARDING', 'ONBOARDED'"
                f") THEN 1 ELSE 0 END) AS offers_extended, "
                f"SUM(CASE WHEN a.stage IN ("
                f"'OFFER_ACCEPTED', 'PRE_ONBOARDING', 'ONBOARDED'"
                f") THEN 1 ELSE 0 END) AS offers_accepted, "
                f"SUM(CASE WHEN a.stage = 'ONBOARDED' THEN 1 ELSE 0 END) AS onboarded, "
                f"COALESCE(SUM(COALESCE(stl.cost, 0.0) + COALESCE(rb.cost, 0.0)), 0.0) "
                f"AS total_cost_cny "
                f"FROM applications a "
                f"JOIN requisitions r ON a.req_id = r.req_id "
                f"LEFT JOIN ("
                f"SELECT s.application_id, SUM(s.fee_amount_cny) AS cost "
                f"FROM agency_settlements s {settlement_scope} "
                f"GROUP BY s.application_id"
                f") stl ON stl.application_id = a.application_id "
                f"LEFT JOIN ("
                f"SELECT rb.application_id, SUM(rb.bonus_amount_cny) AS cost "
                f"FROM referral_bonuses rb {referral_scope} "
                f"GROUP BY rb.application_id"
                f") rb ON rb.application_id = a.application_id "
                f"{clause} "
                f"GROUP BY a.source_channel ORDER BY a.source_channel ASC",
                [*scope_params, *scope_params, *scope_params],
            ).fetchall()

            channels = []
            for row in rows:
                bucket = dict(row)
                bucket["channel"] = str(bucket["channel"])
                bucket["applications"] = int(bucket["applications"])
                bucket["interviewed"] = int(bucket["interviewed"])
                bucket["offers_extended"] = int(bucket["offers_extended"])
                bucket["offers_accepted"] = int(bucket["offers_accepted"])
                bucket["onboarded"] = int(bucket["onboarded"])
                bucket["total_cost_cny"] = float(bucket["total_cost_cny"] or 0.0)
                apps_n = bucket["applications"]
                off_n = bucket["offers_extended"]
                onb_n = bucket["onboarded"]
                bucket["interview_rate_pct"] = (
                    round(bucket["interviewed"] / apps_n * 100.0, 2) if apps_n else 0.0
                )
                bucket["offer_accept_rate_pct"] = (
                    round(bucket["offers_accepted"] / off_n * 100.0, 2)
                    if off_n
                    else 0.0
                )
                bucket["onboard_rate_pct"] = (
                    round(onb_n / apps_n * 100.0, 2) if apps_n else 0.0
                )
                bucket["cost_per_hire_cny"] = (
                    round(bucket["total_cost_cny"] / onb_n, 2) if onb_n else 0.0
                )
                channels.append(bucket)
            return {"channels": channels}

        return execute_read_tool(
            self._db,
            profile="analytics",
            tool_name="ana_get_channel_roi_report",
            operator_id=operator_id,
            allowed_roles=ANALYTICS_ROLES,
            bound_operator=self._bound_operator,
            entity_type="analytics_channel_roi",
            entity_id=req_id or department_id or "ALL",
            handler=_run,
        )

    def ana_get_interviewer_sla_report(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        only_overdue: bool = False,
    ) -> dict[str, Any]:
        start_iso, end_iso = optional_iso_range(start_at, end_at)

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            extra_filter = ""
            params: list[Any] = []
            if department_id:
                allowed_depts = get_subtree_department_ids(
                    conn, frozenset({department_id})
                )
                placeholders = ",".join("?" for _ in allowed_depts)
                extra_filter += f" AND e.department_id IN ({placeholders})"
                params.extend(sorted(allowed_depts))
            if start_iso:
                extra_filter += " AND iv.start_at >= ?"
                params.append(start_iso)
            if end_iso:
                extra_filter += " AND iv.start_at <= ?"
                params.append(end_iso)

            rows = conn.execute(
                f"SELECT e.employee_id, e.name, e.department_id, "
                f"COUNT(*) AS assigned_interviews, "
                f"SUM(CASE WHEN fb.feedback_id IS NOT NULL THEN 1 ELSE 0 END) AS feedback_submitted, "
                f"SUM(CASE WHEN fb.feedback_id IS NOT NULL "
                f"AND julianday(fb.submitted_at) <= julianday(iv.feedback_due_at) "
                f"THEN 1 ELSE 0 END) AS on_time_submissions, "
                f"SUM(CASE WHEN fb.feedback_id IS NULL AND iv.sla_overdue = 1 "
                f"THEN 1 ELSE 0 END) AS overdue_count, "
                f"AVG(fb.overall_score) AS avg_score "
                f"FROM interviews iv "
                f"JOIN interview_interviewers ii ON ii.interview_id = iv.interview_id "
                f"JOIN employees e ON e.employee_id = ii.interviewer_id "
                f"LEFT JOIN interview_feedbacks fb "
                f"ON fb.interview_id = iv.interview_id AND fb.interviewer_id = e.employee_id "
                f"WHERE iv.status != 'CANCELLED' "
                f"AND e.employment_status = 'ACTIVE'{extra_filter} "
                f"GROUP BY e.employee_id, e.name, e.department_id "
                f"ORDER BY e.employee_id ASC",
                params,
            ).fetchall()
            items = []
            for row in rows:
                item = {
                    "interviewer_id": row["employee_id"],
                    "name": row["name"],
                    "department_id": row["department_id"],
                    "assigned_interviews": int(row["assigned_interviews"]),
                    "feedback_submitted": int(row["feedback_submitted"]),
                    "on_time_submissions": int(row["on_time_submissions"]),
                    "overdue_count": int(row["overdue_count"]),
                }
                if only_overdue and item["overdue_count"] <= 0:
                    continue
                sub_cnt = item["feedback_submitted"]
                item["on_time_rate_pct"] = (
                    round(item["on_time_submissions"] / sub_cnt * 100.0, 2)
                    if sub_cnt
                    else 0.0
                )
                avg_score = row["avg_score"]
                item["avg_score"] = (
                    round(float(avg_score), 2) if avg_score is not None else None
                )
                items.append(item)
            overdue_rows = conn.execute(
                f"SELECT iv.interview_id, e.employee_id AS interviewer_id, "
                f"iv.feedback_due_at "
                f"FROM interviews iv "
                f"JOIN interview_interviewers ii ON ii.interview_id = iv.interview_id "
                f"JOIN employees e ON e.employee_id = ii.interviewer_id "
                f"LEFT JOIN interview_feedbacks fb "
                f"ON fb.interview_id = iv.interview_id AND fb.interviewer_id = e.employee_id "
                f"WHERE iv.status != 'CANCELLED' "
                f"AND e.employment_status = 'ACTIVE' AND iv.sla_overdue = 1 "
                f"AND fb.feedback_id IS NULL{extra_filter} "
                f"ORDER BY iv.interview_id ASC, e.employee_id ASC",
                params,
            ).fetchall()
            overdue_list = [dict(row) for row in overdue_rows]
            return {"interviewers": items, "overdue_items": overdue_list}

        return execute_read_tool(
            self._db,
            profile="analytics",
            tool_name="ana_get_interviewer_sla_report",
            operator_id=operator_id,
            allowed_roles=ANALYTICS_ROLES,
            bound_operator=self._bound_operator,
            entity_type="analytics_interviewer_sla",
            entity_id=department_id or "ALL",
            handler=_run,
        )

    def ana_query_audit_logs(
        self,
        *,
        operator_id: str,
        entity_id: str | None = None,
        target_operator_id: str | None = None,
        result_status: str | None = None,
        tool_name: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        error_code: str | None = None,
        profile: str | None = None,
        action: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        result_status = optional_enum(
            result_status, AUDIT_RESULT_STATUSES, "result_status"
        )
        tool_name = optional_choice(tool_name, TOOL_NAMES, "tool_name")
        start_iso, end_iso = optional_iso_range(start_at, end_at)

        def _run(
            conn: sqlite3.Connection, _op: OperatorContext, _clock: str
        ) -> dict[str, Any]:
            where: list[str] = []
            params: list[Any] = []
            if entity_id:
                where.append("entity_id = ?")
                params.append(entity_id)
            if target_operator_id:
                where.append("operator_id = ?")
                params.append(target_operator_id)
            if result_status:
                where.append("result_status = ?")
                params.append(result_status)
            if tool_name:
                where.append("tool_name = ?")
                params.append(tool_name)
            if start_iso:
                where.append("occurred_at >= ?")
                params.append(start_iso)
            if end_iso:
                where.append("occurred_at <= ?")
                params.append(end_iso)
            if error_code and error_code.strip():
                where.append("error_code = ?")
                params.append(error_code.strip().upper())
            if profile and profile.strip():
                where.append("profile = ?")
                params.append(profile.strip())
            if action and action.strip():
                where.append("action = ?")
                params.append(action.strip().upper())
            clause = f"WHERE {' AND '.join(where)}" if where else ""
            total = int(
                conn.execute(
                    f"SELECT COUNT(*) FROM audit_logs {clause}", params
                ).fetchone()[0]
            )
            rows = conn.execute(
                f"SELECT * FROM audit_logs {clause} ORDER BY audit_id DESC LIMIT ? OFFSET ?",
                [*params, limit, offset],
            ).fetchall()
            items = []
            for r in rows:
                d = dict(r)
                raw_detail = json.loads(d.pop("detail_json") or "{}")
                d["detail"] = sanitize_detail(_sanitize_audit_detail(raw_detail))
                items.append(d)
            return {
                "items": items,
                "total": total,
                "limit": limit,
                "offset": offset,
            }

        return execute_read_tool(
            self._db,
            profile="analytics",
            tool_name="ana_query_audit_logs",
            operator_id=operator_id,
            allowed_roles=ANALYTICS_ROLES,
            bound_operator=self._bound_operator,
            entity_type="audit_log",
            entity_id=entity_id or "QUERY",
            handler=_run,
        )
