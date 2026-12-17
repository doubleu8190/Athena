"""招聘漏斗、HC 与周期指标、渠道 ROI、面试官 SLA 与全量审计日志查询服务。"""

from __future__ import annotations

import json
import sqlite3
from typing import Any

from mcp_servers.enterprise_recruitment.auth import (
    OperatorContext,
    get_subtree_department_ids,
)
from mcp_servers.enterprise_recruitment.clock import parse_iso_datetime
from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.services import (
    execute_read_tool,
    optional_choice,
    optional_enum,
    optional_fiscal_quarter,
)
from mcp_servers.enterprise_recruitment.vocab import (
    AUDIT_RESULT_STATUSES,
    RECRUITMENT_TYPES,
    TOOL_NAMES,
)

ANALYTICS_ROLES = ("ANALYST", "HR_LEAD", "HRD", "CFO")


class AnalyticsService:
    """招聘数据分析与合规审计查询服务（不包含个体隐私明细）。"""

    def __init__(self, db: RecruitmentDB, *, bound_operator: str | None = None) -> None:
        self._db = db
        self._bound_operator = bound_operator

    def ana_get_hiring_funnel(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
        req_id: str | None = None,
        recruitment_type: str | None = None,
    ) -> dict[str, Any]:
        recruitment_type = optional_enum(recruitment_type, RECRUITMENT_TYPES, "recruitment_type")

        def _run(conn: sqlite3.Connection, _op: OperatorContext, _clock: str) -> dict[str, Any]:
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
            clause = f"WHERE {' AND '.join(where)}" if where else ""

            rows = conn.execute(
                f"SELECT a.stage, COUNT(*) AS cnt FROM applications a "
                f"JOIN requisitions r ON a.req_id = r.req_id {clause} "
                f"GROUP BY a.stage ORDER BY a.stage ASC",
                params,
            ).fetchall()
            stage_counts = {str(r["stage"]): int(r["cnt"]) for r in rows}
            total_apps = sum(stage_counts.values())
            interview_plus = sum(
                stage_counts.get(s, 0)
                for s in (
                    "INTERVIEWING",
                    "OFFER_DRAFT",
                    "OFFER_APPROVAL",
                    "OFFER_EXTENDED",
                    "NEGOTIATING",
                    "OFFER_ACCEPTED",
                    "PRE_ONBOARDING",
                    "ONBOARDED",
                )
            )
            offer_plus = sum(
                stage_counts.get(s, 0)
                for s in ("OFFER_EXTENDED", "NEGOTIATING", "OFFER_ACCEPTED", "PRE_ONBOARDING", "ONBOARDED")
            )
            onboarded = stage_counts.get("ONBOARDED", 0)
            return {
                "total_applications": total_apps,
                "stage_counts": stage_counts,
                "conversion_rates_pct": {
                    "to_interview_pct": round(interview_plus / total_apps * 100.0, 2) if total_apps else 0.0,
                    "to_offer_pct": round(offer_plus / total_apps * 100.0, 2) if total_apps else 0.0,
                    "to_onboard_pct": round(onboarded / total_apps * 100.0, 2) if total_apps else 0.0,
                },
            }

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
    ) -> dict[str, Any]:
        fiscal_quarter = optional_fiscal_quarter(fiscal_quarter)

        def _run(conn: sqlite3.Connection, _op: OperatorContext, clock: str) -> dict[str, Any]:
            clock_dt = parse_iso_datetime(clock)
            where: list[str] = []
            params: list[Any] = []
            if department_id:
                sub = get_subtree_department_ids(conn, frozenset({department_id}))
                placeholders = ",".join("?" for _ in sub)
                where.append(f"department_id IN ({placeholders})")
                params.extend(sorted(sub))
            clause = f"WHERE {' AND '.join(where)}" if where else ""
            reqs = conn.execute(f"SELECT * FROM requisitions {clause} ORDER BY req_id ASC", params).fetchall()

            total_hc = 0
            reserved_hc = 0
            filled_hc = 0
            ttf_days_list: list[float] = []
            overdue_open_reqs: list[dict[str, Any]] = []

            for r in reqs:
                total_hc += int(r["hc_total"])
                reserved_hc += int(r["hc_reserved"])
                filled_hc += int(r["hc_filled"])
                if r["opened_at"]:
                    open_dt = parse_iso_datetime(r["opened_at"])
                    if r["closed_at"]:
                        close_dt = parse_iso_datetime(r["closed_at"])
                        ttf_days_list.append(max(0.0, (close_dt - open_dt).total_seconds() / 86400.0))
                    elif r["status"] == "OPEN":
                        open_days = round(max(0.0, (clock_dt - open_dt).total_seconds() / 86400.0), 1)
                        if open_days >= 30.0:
                            overdue_open_reqs.append(
                                {
                                    "req_id": r["req_id"],
                                    "job_title": r["job_title"],
                                    "department_id": r["department_id"],
                                    "open_days": open_days,
                                    "hc_remaining": int(r["hc_total"]) - int(r["hc_reserved"]) - int(r["hc_filled"]),
                                }
                            )

            b_where = list(where)
            b_params = list(params)
            if fiscal_quarter:
                b_where.append("fiscal_quarter = ?")
                b_params.append(fiscal_quarter)
            b_clause = f"WHERE {' AND '.join(b_where)}" if b_where else ""
            budgets = [
                {**dict(b), "is_frozen": bool(b["is_frozen"])}
                for b in conn.execute(f"SELECT * FROM headcount_budgets {b_clause} ORDER BY department_id ASC", b_params).fetchall()
            ]
            return {
                "summary": {
                    "requisition_count": len(reqs),
                    "hc_total": total_hc,
                    "hc_reserved": reserved_hc,
                    "hc_filled": filled_hc,
                    "hc_fill_rate_pct": round(filled_hc / total_hc * 100.0, 2) if total_hc else 0.0,
                    "avg_time_to_fill_days": round(sum(ttf_days_list) / len(ttf_days_list), 1) if ttf_days_list else None,
                },
                "overdue_open_requisitions": overdue_open_reqs,
                "department_budgets": budgets,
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
    ) -> dict[str, Any]:
        def _run(conn: sqlite3.Connection, _op: OperatorContext, _clock: str) -> dict[str, Any]:
            where: list[str] = []
            params: list[Any] = []
            if department_id:
                sub = get_subtree_department_ids(conn, frozenset({department_id}))
                placeholders = ",".join("?" for _ in sub)
                where.append(f"r.department_id IN ({placeholders})")
                params.extend(sorted(sub))
            clause = f"WHERE {' AND '.join(where)}" if where else ""
            rows = conn.execute(
                f"SELECT a.application_id, a.source_channel, a.stage "
                f"FROM applications a JOIN requisitions r ON a.req_id = r.req_id {clause}",
                params,
            ).fetchall()

            # 统计各渠道猎头费与内推奖金支出
            agency_cost_map: dict[str, float] = {}
            for s in conn.execute(
                "SELECT application_id, fee_amount_cny FROM agency_settlements WHERE status != 'VOIDED_PROBATION_EXIT'"
            ).fetchall():
                agency_cost_map[s["application_id"]] = float(s["fee_amount_cny"])
            ref_cost_map: dict[str, float] = {}
            for rb in conn.execute(
                "SELECT application_id, bonus_amount_cny FROM referral_bonuses WHERE status NOT IN ('INELIGIBLE_POLICY', 'VOIDED')"
            ).fetchall():
                ref_cost_map[rb["application_id"]] = float(rb["bonus_amount_cny"])

            stats: dict[str, dict[str, Any]] = {}
            for r in rows:
                ch = str(r["source_channel"])
                bucket = stats.setdefault(
                    ch,
                    {"channel": ch, "applications": 0, "interviewed": 0, "offers_extended": 0, "offers_accepted": 0, "onboarded": 0, "total_cost_cny": 0.0},
                )
                bucket["applications"] += 1
                st = str(r["stage"])
                if st in ("INTERVIEWING", "OFFER_DRAFT", "OFFER_APPROVAL", "OFFER_EXTENDED", "NEGOTIATING", "OFFER_ACCEPTED", "PRE_ONBOARDING", "ONBOARDED"):
                    bucket["interviewed"] += 1
                if st in ("OFFER_EXTENDED", "NEGOTIATING", "OFFER_ACCEPTED", "PRE_ONBOARDING", "ONBOARDED"):
                    bucket["offers_extended"] += 1
                if st in ("OFFER_ACCEPTED", "PRE_ONBOARDING", "ONBOARDED"):
                    bucket["offers_accepted"] += 1
                if st == "ONBOARDED":
                    bucket["onboarded"] += 1
                bucket["total_cost_cny"] += agency_cost_map.get(r["application_id"], 0.0) + ref_cost_map.get(r["application_id"], 0.0)

            channels = []
            for ch in sorted(stats.keys()):
                b = stats[ch]
                apps_n = b["applications"]
                off_n = b["offers_extended"]
                onb_n = b["onboarded"]
                b["interview_rate_pct"] = round(b["interviewed"] / apps_n * 100.0, 2) if apps_n else 0.0
                b["offer_accept_rate_pct"] = round(b["offers_accepted"] / off_n * 100.0, 2) if off_n else 0.0
                b["onboard_rate_pct"] = round(onb_n / apps_n * 100.0, 2) if apps_n else 0.0
                b["cost_per_hire_cny"] = round(b["total_cost_cny"] / onb_n, 2) if onb_n else 0.0
                channels.append(b)
            return {"channels": channels}

        return execute_read_tool(
            self._db,
            profile="analytics",
            tool_name="ana_get_channel_roi_report",
            operator_id=operator_id,
            allowed_roles=ANALYTICS_ROLES,
            bound_operator=self._bound_operator,
            entity_type="analytics_channel_roi",
            entity_id=department_id or "ALL",
            handler=_run,
        )

    def ana_get_interviewer_sla_report(
        self,
        *,
        operator_id: str,
        department_id: str | None = None,
    ) -> dict[str, Any]:
        def _run(conn: sqlite3.Connection, _op: OperatorContext, _clock: str) -> dict[str, Any]:
            allowed_depts = get_subtree_department_ids(conn, frozenset({department_id})) if department_id else None
            emp_rows = conn.execute("SELECT employee_id, name, department_id FROM employees WHERE employment_status = 'ACTIVE'").fetchall()
            emp_map = {e["employee_id"]: dict(e) for e in emp_rows}

            iv_rows = conn.execute("SELECT * FROM interviews WHERE status != 'CANCELLED'").fetchall()
            fb_rows = conn.execute("SELECT * FROM interview_feedbacks").fetchall()
            fb_by_iv_emp = {(f["interview_id"], f["interviewer_id"]): f for f in fb_rows}

            stats: dict[str, dict[str, Any]] = {}
            overdue_list: list[dict[str, Any]] = []

            for iv in iv_rows:
                iv_emps = json.loads(iv["interviewer_ids_json"])
                for emp_id in iv_emps:
                    emp = emp_map.get(emp_id)
                    if emp is None:
                        continue
                    if allowed_depts is not None and emp["department_id"] not in allowed_depts:
                        continue
                    rec = stats.setdefault(
                        emp_id,
                        {
                            "interviewer_id": emp_id,
                            "name": emp["name"],
                            "department_id": emp["department_id"],
                            "assigned_interviews": 0,
                            "feedback_submitted": 0,
                            "on_time_submissions": 0,
                            "overdue_count": 0,
                            "scores": [],
                        },
                    )
                    rec["assigned_interviews"] += 1
                    fb = fb_by_iv_emp.get((iv["interview_id"], emp_id))
                    if fb is not None:
                        rec["feedback_submitted"] += 1
                        rec["scores"].append(float(fb["overall_score"]))
                        if parse_iso_datetime(fb["submitted_at"]) <= parse_iso_datetime(iv["feedback_due_at"]):
                            rec["on_time_submissions"] += 1
                    elif int(iv["sla_overdue"]) == 1:
                        rec["overdue_count"] += 1
                        overdue_list.append(
                            {
                                "interview_id": iv["interview_id"],
                                "interviewer_id": emp_id,
                                "feedback_due_at": iv["feedback_due_at"],
                            }
                        )

            items = []
            for emp_id in sorted(stats.keys()):
                s = stats[emp_id]
                scores = s.pop("scores")
                sub_cnt = s["feedback_submitted"]
                s["on_time_rate_pct"] = round(s["on_time_submissions"] / sub_cnt * 100.0, 2) if sub_cnt else 0.0
                s["avg_score"] = round(sum(scores) / len(scores), 2) if scores else None
                items.append(s)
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
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        result_status = optional_enum(result_status, AUDIT_RESULT_STATUSES, "result_status")
        tool_name = optional_choice(tool_name, TOOL_NAMES, "tool_name")

        def _run(conn: sqlite3.Connection, _op: OperatorContext, _clock: str) -> dict[str, Any]:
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
            clause = f"WHERE {' AND '.join(where)}" if where else ""
            total = int(conn.execute(f"SELECT COUNT(*) FROM audit_logs {clause}", params).fetchone()[0])
            rows = conn.execute(
                f"SELECT * FROM audit_logs {clause} ORDER BY audit_id DESC LIMIT ? OFFSET ?",
                [*params, limit, offset],
            ).fetchall()
            items = []
            for r in rows:
                d = dict(r)
                d["detail"] = json.loads(d.pop("detail_json") or "{}")
                items.append(d)
            return {"items": items, "total": total, "limit": limit, "offset": offset}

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
