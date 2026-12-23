"""人力成本即席分析与薪酬合规审计只读服务（comp_analytics Profile，7 个工具）。"""

from __future__ import annotations

import json
import sqlite3
from collections.abc import Callable
from typing import Any

from mcp_servers.enterprise_payroll.auth import (
    OperatorContext,
    authenticate_operator,
    is_hrbp_only,
    mask_employee_id,
    resolve_allowed_department_ids,
    sanitize_detail,
    should_pseudonymize_in_comp_analytics,
)
from mcp_servers.enterprise_payroll.db import BASELINE_CLOCK_ISO, PayrollDB
from mcp_servers.enterprise_payroll.errors import (
    DENIED_ERROR_CODES,
    ErrorCode,
    PayrollError,
)
from mcp_servers.enterprise_payroll.services import (
    cents_to_yuan,
    normalize_iso_bound,
    pct_change,
    yuan_to_cents,
)
from mcp_servers.enterprise_payroll.vocab import (
    AUDIT_OUTCOMES,
    COMP_ANALYTICS_ALLOWED_ROLES,
    COMP_AUDIT_SENSITIVE_ROLES,
    COMP_COST_GROUP_BY,
    COMP_OT_SEV_GROUP_BY,
    CONFIDENTIAL_POOL_CODE,
    CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD,
    EXCEPTION_TYPES,
    MANUAL_ADJ_DOC_THRESHOLD_CENTS,
    SMALL_SAMPLE_MASKED_CODE,
)

_ITEM_CODE_COMPONENT: dict[str, str] = {
    "ITEM_BASE": "BASE",
    "ITEM_MEAL": "BASE",
    "ITEM_OT_WEEKDAY": "OVERTIME",
    "ITEM_OT_WEEKEND": "OVERTIME",
    "ITEM_OT_HOLIDAY": "OVERTIME",
    "ITEM_PROJ_BONUS": "BONUS",
    "ITEM_ANNUAL_BONUS": "BONUS",
    "ITEM_RETENTION_BONUS": "BONUS",
    "ITEM_SEVERANCE": "SEVERANCE",
    "ITEM_ER_BENEFIT": "EMPLOYER_CONTRIBUTION",
}


def _validate_period_range(start_period: str, end_period: str) -> tuple[str, str]:
    s = (start_period or "").strip()
    e = (end_period or "").strip()
    if len(s) != 7 or len(e) != 7 or s[4] != "-" or e[4] != "-":
        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            "start_period / end_period 格式须为 YYYY-MM。",
            {"start_period": s, "end_period": e},
        )
    if s > e:
        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            "start_period 不能晚于 end_period。",
            {"start_period": s, "end_period": e},
        )
    return s, e


def _validate_enum(
    value: str | None,
    allowed: tuple[str, ...],
    field: str,
    *,
    required: bool = False,
) -> str | None:
    if value is None or not value.strip():
        if required:
            raise PayrollError(
                ErrorCode.INVALID_PARAMETER,
                f"{field} 不能为空，允许值：{list(allowed)}。",
                {"field": field, "allowed": list(allowed)},
            )
        return None
    normalized = value.strip().upper()
    if normalized not in allowed:
        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            f"{field} 取值非法：{value}，允许值：{list(allowed)}。",
            {"field": field, "value": value, "allowed": list(allowed)},
        )
    return normalized


def _validate_pagination(limit: int, offset: int, max_limit: int = 100) -> tuple[int, int]:
    if not isinstance(limit, int) or limit < 1 or limit > max_limit:
        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            f"limit 必须为 1..{max_limit} 的整数。",
            {"field": "limit", "value": limit},
        )
    if not isinstance(offset, int) or offset < 0:
        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            "offset 必须为大于等于 0 的整数。",
            {"field": "offset", "value": offset},
        )
    return limit, offset


def _period_quarter(period: str) -> str:
    year, month = period.split("-")
    q = (int(month) - 1) // 3 + 1
    return f"{year}-Q{q}"


def _component_of_item(item_code: str, category: str) -> str:
    if item_code in _ITEM_CODE_COMPONENT:
        return _ITEM_CODE_COMPONENT[item_code]
    if category == "EMPLOYER_CONTRIBUTION":
        return "EMPLOYER_CONTRIBUTION"
    if "OT" in item_code or "OVERTIME" in item_code:
        return "OVERTIME"
    if "BONUS" in item_code:
        return "BONUS"
    if "SEVERANCE" in item_code:
        return "SEVERANCE"
    return "BASE"


class CompAnalyticsService:
    """只读人力成本即席分析与薪酬合规审计服务。"""

    def __init__(self, db: PayrollDB, *, bound_operator: str | None = None) -> None:
        self.db = db
        self.bound_operator = bound_operator.strip() if bound_operator else None

    def _run_audited(
        self,
        *,
        operator_id: str,
        tool_name: str,
        allowed_roles: frozenset[str],
        entity_type: str,
        entity_id: str,
        fn: Callable[[sqlite3.Connection, OperatorContext], dict[str, Any]],
    ) -> dict[str, Any]:
        op_id = (operator_id or "").strip() or "UNKNOWN"
        try:
            with self.db.connect() as conn:
                ctx = authenticate_operator(
                    conn,
                    operator_id=operator_id,
                    allowed_roles=allowed_roles,
                    bound_operator=self.bound_operator,
                )
                result = fn(conn, ctx)
            self.db.write_audit_log(
                operator_id=op_id,
                profile="comp_analytics",
                tool_name=tool_name,
                action="QUERY",
                entity_type=entity_type,
                entity_id=entity_id,
                outcome="SUCCESS",
                detail={"entity_id": entity_id},
            )
            return result
        except PayrollError as exc:
            outcome = "DENIED" if exc.error_code in DENIED_ERROR_CODES else "ERROR"
            self.db.write_audit_log(
                operator_id=op_id,
                profile="comp_analytics",
                tool_name=tool_name,
                action="QUERY",
                entity_type=entity_type,
                entity_id=entity_id,
                outcome=outcome,
                error_code=exc.error_code,
                detail={"message": exc.message},
            )
            raise

    @staticmethod
    def _dept_filter_sql(dept_ids: frozenset[str] | None, col: str) -> tuple[str, list[Any]]:
        if dept_ids is None:
            return "", []
        placeholders = ",".join("?" for _ in dept_ids)
        return f" AND {col} IN ({placeholders})", sorted(dept_ids)

    def comp_list_org_and_periods(
        self,
        *,
        operator_id: str,
        department_keyword: str | None = None,
        pay_group_keyword: str | None = None,
        fiscal_year: int | None = None,
    ) -> dict[str, Any]:
        dept_kw = department_keyword.strip() if department_keyword and department_keyword.strip() else None
        pg_kw = pay_group_keyword.strip() if pay_group_keyword and pay_group_keyword.strip() else None

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            allowed_depts = resolve_allowed_department_ids(conn, ctx, None)
            dept_rows = conn.execute("SELECT * FROM departments ORDER BY department_id").fetchall()
            depts = [
                {
                    "department_id": r["department_id"],
                    "parent_department_id": r["parent_department_id"],
                    "name": r["name"],
                    "cost_center_code": r["cost_center_code"],
                    "status": r["status"],
                }
                for r in dept_rows
                if (allowed_depts is None or r["department_id"] in allowed_depts)
                and (
                    dept_kw is None
                    or dept_kw in r["name"]
                    or dept_kw.upper() in r["department_id"].upper()
                )
            ]

            pg_rows = conn.execute("SELECT * FROM pay_groups ORDER BY pay_group_id").fetchall()
            pgs = [
                {
                    "pay_group_id": r["pay_group_id"],
                    "name": r["name"],
                    "legal_entity": r["legal_entity"],
                    "is_confidential": bool(r["is_confidential"]),
                }
                for r in pg_rows
                if (not is_hrbp_only(ctx) or r["is_confidential"] == 0)
                and (
                    pg_kw is None
                    or pg_kw in r["name"]
                    or pg_kw.upper() in r["pay_group_id"].upper()
                )
            ]

            families = [
                r["job_family"]
                for r in conn.execute(
                    "SELECT DISTINCT job_family FROM compensation_bands ORDER BY job_family"
                ).fetchall()
            ]
            period_rows = conn.execute(
                "SELECT DISTINCT period FROM payroll_runs ORDER BY period"
            ).fetchall()
            periods = [
                {"period": r["period"], "quarter": _period_quarter(r["period"])}
                for r in period_rows
                if fiscal_year is None or r["period"].startswith(f"{fiscal_year}-")
            ]

            return {
                "baseline_date": BASELINE_CLOCK_ISO[:10],
                "departments": depts,
                "pay_groups": pgs,
                "job_families": families,
                "periods": periods,
                "ambiguity_hints": {
                    "multiple_departments": bool(dept_kw and len(depts) > 1),
                },
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="comp_list_org_and_periods",
            allowed_roles=COMP_ANALYTICS_ALLOWED_ROLES,
            entity_type="comp_scope",
            entity_id=str(fiscal_year or "ALL"),
            fn=_execute,
        )

    def comp_get_labor_cost_vs_budget(
        self,
        *,
        operator_id: str,
        start_period: str,
        end_period: str,
        department_id: str | None = None,
        group_by: str = "NONE",
    ) -> dict[str, Any]:
        s_per, e_per = _validate_period_range(start_period, end_period)
        gb = _validate_enum(group_by, COMP_COST_GROUP_BY, "group_by", required=True)

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            dept_ids = resolve_allowed_department_ids(conn, ctx, department_id)
            dept_sql, dept_params = self._dept_filter_sql(dept_ids, "r.department_id")
            bud_dept_sql, bud_dept_params = self._dept_filter_sql(dept_ids, "department_id")
            conf_sql = " AND r.is_confidential = 0" if is_hrbp_only(ctx) else ""

            actual_rows = conn.execute(
                f"""
                SELECT pr.period, r.department_id, r.employee_id, r.is_confidential,
                       r.gross_pay_cents, r.employer_cost_cents
                FROM payroll_employee_results r
                JOIN payroll_runs pr ON pr.run_id = r.run_id
                WHERE pr.run_type = 'REGULAR'
                  AND pr.period >= ? AND pr.period <= ?
                  {dept_sql} {conf_sql}
                """,
                [s_per, e_per, *dept_params],
            ).fetchall()

            budget_rows = conn.execute(
                f"""
                SELECT department_id, period, budget_headcount, budget_gross_cents,
                       budget_employer_cost_cents, budget_overtime_cents,
                       budget_bonus_cents, budget_severance_cents
                FROM department_labor_budgets
                WHERE period >= ? AND period <= ? {bud_dept_sql}
                """,
                [s_per, e_per, *bud_dept_params],
            ).fetchall()

            actual_cost = sum(int(r["employer_cost_cents"]) for r in actual_rows)
            actual_gross = sum(int(r["gross_pay_cents"]) for r in actual_rows)
            unique_emps = {r["employee_id"] for r in actual_rows}
            person_months = len(actual_rows)
            budget_cost = sum(int(b["budget_employer_cost_cents"]) for b in budget_rows)
            has_budget = len(budget_rows) > 0 and budget_cost > 0

            summary = {
                "has_budget": has_budget,
                "actual_person_months": person_months,
                "unique_employees": len(unique_emps),
                "budget_person_months": sum(int(b["budget_headcount"]) for b in budget_rows) if has_budget else None,
                "actual_gross_yuan": cents_to_yuan(actual_gross),
                "actual_employer_cost_yuan": cents_to_yuan(actual_cost),
                "budget_employer_cost_yuan": cents_to_yuan(budget_cost) if has_budget else None,
                "variance_yuan": cents_to_yuan(actual_cost - budget_cost) if has_budget else None,
                "variance_pct": pct_change(actual_cost, budget_cost if has_budget else None),
                "avg_cost_per_person_month_yuan": (
                    cents_to_yuan(int(round(actual_cost / person_months)))
                    if person_months >= CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD
                    else None
                ),
            }

            breakdown: list[dict[str, Any]] = []
            if gb == "DEPARTMENT":
                breakdown = self._cost_breakdown_by_dept(conn, actual_rows, budget_rows)
            elif gb == "PERIOD":
                breakdown = self._cost_breakdown_by_period(actual_rows, budget_rows)
            elif gb == "COST_COMPONENT":
                breakdown = self._cost_breakdown_by_component(
                    conn, s_per, e_per, dept_ids, is_hrbp_only(ctx), budget_rows
                )

            return {
                "start_period": s_per,
                "end_period": e_per,
                "department_id": department_id,
                "group_by": gb,
                "summary": summary,
                "breakdown": breakdown,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="comp_get_labor_cost_vs_budget",
            allowed_roles=COMP_ANALYTICS_ALLOWED_ROLES,
            entity_type="labor_cost",
            entity_id=f"{department_id or 'COMPANY'}:{s_per}:{e_per}",
            fn=_execute,
        )

    def _cost_breakdown_by_dept(
        self,
        conn: sqlite3.Connection,
        actual_rows: list[sqlite3.Row],
        budget_rows: list[sqlite3.Row],
    ) -> list[dict[str, Any]]:
        dept_names = {
            r["department_id"]: r["name"]
            for r in conn.execute("SELECT department_id, name FROM departments").fetchall()
        }
        emp_sets: dict[str, set[str]] = {}
        conf_flags: dict[str, bool] = {}
        for r in actual_rows:
            emp_sets.setdefault(r["department_id"], set()).add(r["employee_id"])
            if r["is_confidential"] == 1:
                conf_flags[r["department_id"]] = True

        def _bucket_key(dept_id: str) -> str:
            if len(emp_sets.get(dept_id, set())) < CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD:
                return CONFIDENTIAL_POOL_CODE if conf_flags.get(dept_id) else SMALL_SAMPLE_MASKED_CODE
            return dept_id

        actual_map: dict[str, dict[str, int]] = {}
        for r in actual_rows:
            k = _bucket_key(r["department_id"])
            b = actual_map.setdefault(k, {"pm": 0, "actual": 0, "gross": 0})
            b["pm"] += 1
            b["actual"] += int(r["employer_cost_cents"])
            b["gross"] += int(r["gross_pay_cents"])

        budget_map: dict[str, int] = {}
        for br in budget_rows:
            k = _bucket_key(br["department_id"])
            budget_map[k] = budget_map.get(k, 0) + int(br["budget_employer_cost_cents"])

        keys = sorted(set(actual_map.keys()) | set(budget_map.keys()))
        items: list[dict[str, Any]] = []
        for k in keys:
            act = actual_map.get(k, {"pm": 0, "actual": 0, "gross": 0})
            bud = budget_map.get(k)
            has_b = bud is not None and bud > 0
            label = (
                "保密人员汇总池"
                if k == CONFIDENTIAL_POOL_CODE
                else "小样本脱敏汇总池"
                if k == SMALL_SAMPLE_MASKED_CODE
                else dept_names.get(k, k)
            )
            items.append(
                {
                    "group_key": k,
                    "group_name": label,
                    "person_months": act["pm"],
                    "actual_employer_cost_yuan": cents_to_yuan(act["actual"]),
                    "budget_employer_cost_yuan": cents_to_yuan(bud) if has_b else None,
                    "variance_yuan": cents_to_yuan(act["actual"] - bud) if has_b else None,
                    "variance_pct": pct_change(act["actual"], bud if has_b else None),
                    "avg_cost_per_person_month_yuan": (
                        None
                        if k in (CONFIDENTIAL_POOL_CODE, SMALL_SAMPLE_MASKED_CODE) or act["pm"] < CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD
                        else cents_to_yuan(int(round(act["actual"] / act["pm"])))
                    ),
                }
            )
        return items

    def _cost_breakdown_by_period(
        self,
        actual_rows: list[sqlite3.Row],
        budget_rows: list[sqlite3.Row],
    ) -> list[dict[str, Any]]:
        actual_map: dict[str, dict[str, int]] = {}
        for r in actual_rows:
            b = actual_map.setdefault(r["period"], {"pm": 0, "actual": 0})
            b["pm"] += 1
            b["actual"] += int(r["employer_cost_cents"])
        budget_map: dict[str, int] = {}
        for br in budget_rows:
            budget_map[br["period"]] = budget_map.get(br["period"], 0) + int(br["budget_employer_cost_cents"])
        items = []
        for per in sorted(set(actual_map.keys()) | set(budget_map.keys())):
            act = actual_map.get(per, {"pm": 0, "actual": 0})
            bud = budget_map.get(per)
            has_b = bud is not None and bud > 0
            items.append(
                {
                    "group_key": per,
                    "group_name": per,
                    "person_months": act["pm"],
                    "actual_employer_cost_yuan": cents_to_yuan(act["actual"]),
                    "budget_employer_cost_yuan": cents_to_yuan(bud) if has_b else None,
                    "variance_yuan": cents_to_yuan(act["actual"] - bud) if has_b else None,
                    "variance_pct": pct_change(act["actual"], bud if has_b else None),
                }
            )
        return items

    def _cost_breakdown_by_component(
        self,
        conn: sqlite3.Connection,
        start_period: str,
        end_period: str,
        dept_ids: frozenset[str] | None,
        hide_conf: bool,
        budget_rows: list[sqlite3.Row],
    ) -> list[dict[str, Any]]:
        dept_sql, dept_params = self._dept_filter_sql(dept_ids, "r.department_id")
        conf_sql = " AND r.is_confidential = 0" if hide_conf else ""
        rows = conn.execute(
            f"""
            SELECT li.item_code, li.category, SUM(li.amount_cents) AS total_cents
            FROM payroll_line_items li
            JOIN payroll_employee_results r ON r.result_id = li.result_id
            JOIN payroll_runs pr ON pr.run_id = li.run_id
            WHERE pr.run_type = 'REGULAR'
              AND pr.period >= ? AND pr.period <= ?
              AND li.category IN ('EARNING', 'EMPLOYER_CONTRIBUTION')
              {dept_sql} {conf_sql}
            GROUP BY li.item_code, li.category
            """,
            [start_period, end_period, *dept_params],
        ).fetchall()

        totals: dict[str, int] = {
            "BASE": 0,
            "OVERTIME": 0,
            "BONUS": 0,
            "SEVERANCE": 0,
            "EMPLOYER_CONTRIBUTION": 0,
        }
        for r in rows:
            comp = _component_of_item(r["item_code"], r["category"])
            totals[comp] += int(r["total_cents"] or 0)

        bud_ot = sum(int(b["budget_overtime_cents"]) for b in budget_rows)
        bud_bonus = sum(int(b["budget_bonus_cents"]) for b in budget_rows)
        bud_sev = sum(int(b["budget_severance_cents"]) for b in budget_rows)
        bud_gross = sum(int(b["budget_gross_cents"]) for b in budget_rows)
        bud_er = sum(int(b["budget_employer_cost_cents"]) for b in budget_rows)
        bud_map: dict[str, int | None] = {
            "BASE": max(bud_gross - bud_ot - bud_bonus - bud_sev, 0) if budget_rows else None,
            "OVERTIME": bud_ot if budget_rows else None,
            "BONUS": bud_bonus if budget_rows else None,
            "SEVERANCE": bud_sev if budget_rows else None,
            "EMPLOYER_CONTRIBUTION": max(bud_er - bud_gross, 0) if budget_rows else None,
        }
        labels = {
            "BASE": "基本工资与固定津贴",
            "OVERTIME": "加班费",
            "BONUS": "奖金与专项激励",
            "SEVERANCE": "离职补偿金",
            "EMPLOYER_CONTRIBUTION": "企业社保公积金承担",
        }
        return [
            {
                "group_key": k,
                "group_name": labels[k],
                "actual_yuan": cents_to_yuan(totals[k]),
                "budget_yuan": cents_to_yuan(bud_map[k]),
                "variance_yuan": (
                    cents_to_yuan(totals[k] - bud_map[k])
                    if bud_map[k] is not None
                    else None
                ),
                "variance_pct": pct_change(totals[k], bud_map[k]),
            }
            for k in ("BASE", "OVERTIME", "BONUS", "SEVERANCE", "EMPLOYER_CONTRIBUTION")
        ]

    def comp_get_cost_trend_and_drivers(
        self,
        *,
        operator_id: str,
        start_period: str,
        end_period: str,
        department_id: str | None = None,
        top_n_drivers: int = 5,
    ) -> dict[str, Any]:
        s_per, e_per = _validate_period_range(start_period, end_period)
        if not isinstance(top_n_drivers, int) or top_n_drivers < 1 or top_n_drivers > 20:
            raise PayrollError(ErrorCode.INVALID_PARAMETER, "top_n_drivers 必须为 1..20 的整数。")

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            dept_ids = resolve_allowed_department_ids(conn, ctx, department_id)
            dept_sql, dept_params = self._dept_filter_sql(dept_ids, "r.department_id")
            conf_sql = " AND r.is_confidential = 0" if is_hrbp_only(ctx) else ""

            rows = conn.execute(
                f"""
                SELECT pr.period, COUNT(*) AS hc, SUM(r.employer_cost_cents) AS cost_cents,
                       SUM(r.gross_pay_cents) AS gross_cents
                FROM payroll_employee_results r
                JOIN payroll_runs pr ON pr.run_id = r.run_id
                WHERE pr.run_type = 'REGULAR'
                  AND pr.period >= ? AND pr.period <= ?
                  {dept_sql} {conf_sql}
                GROUP BY pr.period
                ORDER BY pr.period
                """,
                [s_per, e_per, *dept_params],
            ).fetchall()

            trend: list[dict[str, Any]] = []
            prev_cost: int | None = None
            for r in rows:
                cost = int(r["cost_cents"] or 0)
                trend.append(
                    {
                        "period": r["period"],
                        "headcount": int(r["hc"]),
                        "gross_yuan": cents_to_yuan(int(r["gross_cents"] or 0)),
                        "employer_cost_yuan": cents_to_yuan(cost),
                        "mom_diff_yuan": cents_to_yuan(cost - prev_cost) if prev_cost is not None else None,
                        "mom_pct_change": pct_change(cost, prev_cost),
                    }
                )
                prev_cost = cost

            drivers: list[dict[str, Any]] = []
            if len(rows) >= 2:
                first_p = rows[0]["period"]
                last_p = rows[-1]["period"]

                def _item_sum(period: str) -> dict[str, tuple[str, int]]:
                    irows = conn.execute(
                        f"""
                        SELECT li.item_code, MAX(li.item_name) AS item_name, SUM(li.amount_cents) AS total_cents
                        FROM payroll_line_items li
                        JOIN payroll_employee_results r ON r.result_id = li.result_id
                        JOIN payroll_runs pr ON pr.run_id = li.run_id
                        WHERE pr.run_type = 'REGULAR' AND pr.period = ?
                          AND li.category IN ('EARNING', 'EMPLOYER_CONTRIBUTION')
                          {dept_sql} {conf_sql}
                        GROUP BY li.item_code
                        """,
                        [period, *dept_params],
                    ).fetchall()
                    return {ir["item_code"]: (ir["item_name"], int(ir["total_cents"] or 0)) for ir in irows}

                m_first = _item_sum(first_p)
                m_last = _item_sum(last_p)
                all_codes = sorted(set(m_first.keys()) | set(m_last.keys()))
                total_abs_delta = sum(
                    abs(m_last.get(c, ("", 0))[1] - m_first.get(c, ("", 0))[1])
                    for c in all_codes
                )
                for c in all_codes:
                    name = m_last.get(c, m_first.get(c, (c, 0)))[0]
                    v1 = m_first.get(c, (name, 0))[1]
                    v2 = m_last.get(c, (name, 0))[1]
                    diff = v2 - v1
                    drivers.append(
                        {
                            "item_code": c,
                            "item_name": name,
                            "start_yuan": cents_to_yuan(v1),
                            "end_yuan": cents_to_yuan(v2),
                            "diff_yuan": cents_to_yuan(diff),
                            "contribution_pct": (
                                round((abs(diff) / total_abs_delta) * 100.0, 2)
                                if total_abs_delta > 0
                                else None
                            ),
                        }
                    )
                drivers.sort(key=lambda d: abs(d["diff_yuan"] or 0.0), reverse=True)
                drivers = drivers[:top_n_drivers]

            return {
                "start_period": s_per,
                "end_period": e_per,
                "department_id": department_id,
                "trend": trend,
                "top_drivers": drivers,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="comp_get_cost_trend_and_drivers",
            allowed_roles=COMP_ANALYTICS_ALLOWED_ROLES,
            entity_type="cost_trend",
            entity_id=f"{department_id or 'COMPANY'}:{s_per}:{e_per}",
            fn=_execute,
        )

    def comp_get_pay_band_compliance(
        self,
        *,
        operator_id: str,
        period: str,
        department_id: str | None = None,
        job_family: str | None = None,
        level: str | None = None,
        only_outliers: bool = False,
    ) -> dict[str, Any]:
        per = (period or "").strip()
        if len(per) != 7 or per[4] != "-":
            raise PayrollError(ErrorCode.INVALID_PARAMETER, "period 格式须为 YYYY-MM。")
        jf = job_family.strip().upper() if job_family and job_family.strip() else None
        lv = level.strip().upper() if level and level.strip() else None

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            dept_ids = resolve_allowed_department_ids(conn, ctx, department_id)
            dept_sql, dept_params = self._dept_filter_sql(dept_ids, "r.department_id")
            conf_sql = " AND r.is_confidential = 0" if is_hrbp_only(ctx) else ""
            params: list[Any] = [per, *dept_params]
            extra_sql = ""
            if jf:
                extra_sql += " AND e.job_family = ?"
                params.append(jf)
            if lv:
                extra_sql += " AND e.level = ?"
                params.append(lv)

            rows = conn.execute(
                f"""
                SELECT r.employee_id, e.name AS employee_name, r.department_id, r.is_confidential,
                       e.job_family, e.level, e.band_id,
                       li.amount_cents AS base_cents,
                       b.min_monthly_base_cents, b.mid_monthly_base_cents, b.max_monthly_base_cents
                FROM payroll_employee_results r
                JOIN payroll_runs pr ON pr.run_id = r.run_id
                JOIN employees e ON e.employee_id = r.employee_id
                JOIN payroll_line_items li ON li.result_id = r.result_id AND li.item_code = 'ITEM_BASE'
                LEFT JOIN compensation_bands b ON b.band_id = e.band_id
                WHERE pr.run_type = 'REGULAR' AND pr.period = ?
                  {dept_sql} {conf_sql} {extra_sql}
                ORDER BY r.department_id, r.employee_id
                """,
                params,
            ).fetchall()

            override_rows = conn.execute(
                """
                SELECT employee_id, exception_id, approval_status, level1_approver,
                       level2_approver, required_approval_level
                FROM comp_exception_approvals
                WHERE period = ? AND exception_type = 'BAND_OVERRIDE' AND approval_status = 'APPROVED'
                """,
                (per,),
            ).fetchall()
            valid_overrides: dict[str, str] = {}
            for ov in override_rows:
                if int(ov["required_approval_level"]) >= 2 and not ov["level2_approver"]:
                    continue
                valid_overrides[ov["employee_id"]] = ov["exception_id"]

            dept_counts: dict[str, int] = {}
            for r in rows:
                dept_counts[r["department_id"]] = dept_counts.get(r["department_id"], 0) + 1

            total_eval = 0
            above_max_cnt = 0
            below_min_cnt = 0
            with_override_cnt = 0
            missing_override_cnt = 0
            total_overage_cents = 0
            compa_ratios: list[float] = []
            items: list[dict[str, Any]] = []
            hrbp = is_hrbp_only(ctx)
            masked_count = 0

            for r in rows:
                if r["mid_monthly_base_cents"] is None:
                    continue
                total_eval += 1
                base_c = int(r["base_cents"])
                min_c = int(r["min_monthly_base_cents"])
                mid_c = int(r["mid_monthly_base_cents"])
                max_c = int(r["max_monthly_base_cents"])
                ratio = round(base_c / mid_c, 4) if mid_c > 0 else None
                if ratio is not None:
                    compa_ratios.append(ratio)

                band_status = "IN_BAND"
                overage_c = 0
                override_status = None
                if base_c > max_c:
                    band_status = "ABOVE_MAX"
                    overage_c = base_c - max_c
                    above_max_cnt += 1
                    total_overage_cents += overage_c
                    if r["employee_id"] in valid_overrides:
                        override_status = "HAS_VALID_OVERRIDE"
                        with_override_cnt += 1
                    else:
                        override_status = "MISSING_OVERRIDE"
                        missing_override_cnt += 1
                elif base_c < min_c:
                    band_status = "BELOW_MIN"
                    below_min_cnt += 1

                if only_outliers and band_status == "IN_BAND":
                    continue
                if hrbp:
                    continue
                if dept_counts.get(r["department_id"], 0) < CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD:
                    masked_count += 1
                    continue
                items.append(
                    {
                        "employee_id": (
                            mask_employee_id(r["employee_id"])
                            if should_pseudonymize_in_comp_analytics(ctx)
                            else r["employee_id"]
                        ),
                        "employee_name": (
                            None
                            if should_pseudonymize_in_comp_analytics(ctx)
                            else r["employee_name"]
                        ),
                        "department_id": r["department_id"],
                        "job_family": r["job_family"],
                        "level": r["level"],
                        "band_status": band_status,
                        "compa_ratio": ratio,
                        "overage_yuan": cents_to_yuan(overage_c),
                        "override_status": override_status,
                    }
                )

            in_band_cnt = total_eval - above_max_cnt - below_min_cnt
            small_sample_masked = bool(
                total_eval > 0 and total_eval < CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD
            )
            return {
                "period": per,
                "department_id": department_id,
                "evaluated_count": total_eval,
                "in_band_count": in_band_cnt,
                "compliance_rate_pct": (
                    round((in_band_cnt / total_eval) * 100.0, 2) if total_eval > 0 else None
                ),
                "avg_compa_ratio": (
                    None
                    if small_sample_masked or not compa_ratios
                    else round(sum(compa_ratios) / len(compa_ratios), 4)
                ),
                "above_max_count": above_max_cnt,
                "below_min_count": below_min_cnt,
                "with_valid_override_count": with_override_cnt,
                "missing_override_count": missing_override_cnt,
                "total_overage_yuan": (
                    None if small_sample_masked else cents_to_yuan(total_overage_cents)
                ),
                "small_sample_masked_count": masked_count if not hrbp else 0,
                "small_sample_pool_code": (
                    SMALL_SAMPLE_MASKED_CODE if (small_sample_masked or masked_count > 0) else None
                ),
                "items": items,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="comp_get_pay_band_compliance",
            allowed_roles=COMP_ANALYTICS_ALLOWED_ROLES,
            entity_type="pay_band_compliance",
            entity_id=f"{department_id or 'COMPANY'}:{per}",
            fn=_execute,
        )

    def comp_get_exception_and_manual_adj_audit(
        self,
        *,
        operator_id: str,
        start_period: str,
        end_period: str,
        department_id: str | None = None,
        exception_type: str | None = None,
        min_abs_amount_yuan: float | None = None,
        only_compliance_issues: bool = False,
    ) -> dict[str, Any]:
        s_per, e_per = _validate_period_range(start_period, end_period)
        exc_type = _validate_enum(exception_type, EXCEPTION_TYPES, "exception_type")
        min_abs_cents = yuan_to_cents(min_abs_amount_yuan)

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            dept_ids = resolve_allowed_department_ids(conn, ctx, department_id)
            dept_sql, dept_params = self._dept_filter_sql(dept_ids, "department_id")
            items: list[dict[str, Any]] = []

            exc_sql = f"""
                SELECT * FROM comp_exception_approvals
                WHERE period >= ? AND period <= ? {dept_sql}
            """
            exc_params: list[Any] = [s_per, e_per, *dept_params]
            if exc_type:
                exc_sql += " AND exception_type = ?"
                exc_params.append(exc_type)
            for r in conn.execute(exc_sql, exc_params).fetchall():
                amt = int(r["amount_cents"])
                if min_abs_cents is not None and abs(amt) < min_abs_cents:
                    continue
                flags: list[str] = []
                if r["approval_status"] != "APPROVED" and r["related_run_id"]:
                    flags.append("UNAPPROVED_IN_PAYROLL")
                if (
                    r["approval_status"] == "APPROVED"
                    and int(r["required_approval_level"]) >= 2
                    and not r["level2_approver"]
                ):
                    flags.append("MISSING_L2_APPROVAL")
                if r["requested_by"] in (r["level1_approver"], r["level2_approver"]):
                    flags.append("SOD_VIOLATION")
                if abs(amt) >= MANUAL_ADJ_DOC_THRESHOLD_CENTS and not r["supporting_doc_ref"]:
                    flags.append("MISSING_SUPPORTING_DOC")
                if only_compliance_issues and not flags:
                    continue
                items.append(
                    {
                        "source": "EXCEPTION_APPROVAL",
                        "record_id": r["exception_id"],
                        "employee_id": (
                            mask_employee_id(r["employee_id"])
                            if should_pseudonymize_in_comp_analytics(ctx)
                            else r["employee_id"]
                        ),
                        "department_id": r["department_id"],
                        "period": r["period"],
                        "record_type": r["exception_type"],
                        "amount_yuan": cents_to_yuan(amt),
                        "approval_status": r["approval_status"],
                        "compliance_flags": flags,
                        "related_run_id": r["related_run_id"],
                    }
                )

            if exc_type is None or exc_type == "LARGE_MANUAL_ADJ":
                adj_dept_sql, adj_dept_params = self._dept_filter_sql(dept_ids, "e.department_id")
                adj_rows = conn.execute(
                    f"""
                    SELECT m.*, pr.period, e.department_id
                    FROM manual_adjustments m
                    JOIN payroll_runs pr ON pr.run_id = m.run_id
                    JOIN employees e ON e.employee_id = m.employee_id
                    WHERE pr.period >= ? AND pr.period <= ? {adj_dept_sql}
                    """,
                    [s_per, e_per, *adj_dept_params],
                ).fetchall()
                for r in adj_rows:
                    amt = int(r["amount_cents"])
                    if min_abs_cents is not None and abs(amt) < min_abs_cents:
                        continue
                    flags = []
                    if r["approval_status"] != "APPROVED":
                        flags.append("UNAPPROVED_IN_PAYROLL")
                    if r["approved_by"] and r["submitted_by"] == r["approved_by"]:
                        flags.append("SOD_VIOLATION")
                    if abs(amt) >= MANUAL_ADJ_DOC_THRESHOLD_CENTS and not r["supporting_doc_ref"]:
                        flags.append("MISSING_SUPPORTING_DOC")
                    if only_compliance_issues and not flags:
                        continue
                    items.append(
                        {
                            "source": "MANUAL_ADJUSTMENT",
                            "record_id": r["adjustment_id"],
                            "employee_id": (
                                mask_employee_id(r["employee_id"])
                                if should_pseudonymize_in_comp_analytics(ctx)
                                else r["employee_id"]
                            ),
                            "department_id": r["department_id"],
                            "period": r["period"],
                            "record_type": r["item_code"],
                            "amount_yuan": cents_to_yuan(amt),
                            "approval_status": r["approval_status"],
                            "compliance_flags": flags,
                            "related_run_id": r["run_id"],
                        }
                    )

            flag_counts: dict[str, int] = {}
            for item in items:
                for f in item["compliance_flags"]:
                    flag_counts[f] = flag_counts.get(f, 0) + 1
            return {
                "start_period": s_per,
                "end_period": e_per,
                "total_count": len(items),
                "compliance_issue_count": sum(1 for i in items if i["compliance_flags"]),
                "flag_counts": flag_counts,
                "items": items,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="comp_get_exception_and_manual_adj_audit",
            allowed_roles=COMP_AUDIT_SENSITIVE_ROLES,
            entity_type="comp_exception_audit",
            entity_id=f"{department_id or 'COMPANY'}:{s_per}:{e_per}",
            fn=_execute,
        )

    def comp_get_overtime_and_severance_analysis(
        self,
        *,
        operator_id: str,
        start_period: str,
        end_period: str,
        department_id: str | None = None,
        group_by: str = "DEPARTMENT",
    ) -> dict[str, Any]:
        s_per, e_per = _validate_period_range(start_period, end_period)
        gb = _validate_enum(group_by, COMP_OT_SEV_GROUP_BY, "group_by", required=True)

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            dept_ids = resolve_allowed_department_ids(conn, ctx, department_id)
            dept_sql, dept_params = self._dept_filter_sql(dept_ids, "r.department_id")
            conf_sql = " AND r.is_confidential = 0" if is_hrbp_only(ctx) else ""
            gcol = "r.department_id" if gb == "DEPARTMENT" else "pr.period"

            gross_rows = conn.execute(
                f"""
                SELECT {gcol} AS gkey, SUM(r.gross_pay_cents) AS gross_cents,
                       COUNT(DISTINCT r.employee_id) AS emp_cnt
                FROM payroll_employee_results r
                JOIN payroll_runs pr ON pr.run_id = r.run_id
                WHERE pr.run_type = 'REGULAR'
                  AND pr.period >= ? AND pr.period <= ?
                  {dept_sql} {conf_sql}
                GROUP BY {gcol}
                """,
                [s_per, e_per, *dept_params],
            ).fetchall()
            gross_map = {r["gkey"]: (int(r["gross_cents"] or 0), int(r["emp_cnt"] or 0)) for r in gross_rows}

            li_rows = conn.execute(
                f"""
                SELECT {gcol} AS gkey, li.item_code, SUM(li.amount_cents) AS total_cents,
                       COUNT(DISTINCT li.employee_id) AS emp_cnt
                FROM payroll_line_items li
                JOIN payroll_employee_results r ON r.result_id = li.result_id
                JOIN payroll_runs pr ON pr.run_id = li.run_id
                WHERE pr.run_type = 'REGULAR'
                  AND pr.period >= ? AND pr.period <= ?
                  AND li.item_code IN ('ITEM_OT_WEEKDAY', 'ITEM_OT_WEEKEND', 'ITEM_OT_HOLIDAY', 'ITEM_SEVERANCE')
                  {dept_sql} {conf_sql}
                GROUP BY {gcol}, li.item_code
                """,
                [s_per, e_per, *dept_params],
            ).fetchall()

            ot_map: dict[str, int] = {}
            ot_weekend_map: dict[str, int] = {}
            ot_holiday_map: dict[str, int] = {}
            sev_map: dict[str, int] = {}
            sev_cnt_map: dict[str, int] = {}
            for r in li_rows:
                k = r["gkey"]
                amt = int(r["total_cents"] or 0)
                if r["item_code"] in ("ITEM_OT_WEEKDAY", "ITEM_OT_WEEKEND", "ITEM_OT_HOLIDAY"):
                    ot_map[k] = ot_map.get(k, 0) + amt
                if r["item_code"] == "ITEM_OT_WEEKEND":
                    ot_weekend_map[k] = ot_weekend_map.get(k, 0) + amt
                if r["item_code"] == "ITEM_OT_HOLIDAY":
                    ot_holiday_map[k] = ot_holiday_map.get(k, 0) + amt
                if r["item_code"] == "ITEM_SEVERANCE":
                    sev_map[k] = sev_map.get(k, 0) + amt
                    sev_cnt_map[k] = sev_cnt_map.get(k, 0) + int(r["emp_cnt"] or 0)

            total_gross = sum(v[0] for v in gross_map.values())
            total_ot = sum(ot_map.values())
            total_sev = sum(sev_map.values())
            total_sev_cnt = sum(sev_cnt_map.values())

            breakdown = []
            for k in sorted(gross_map.keys()):
                g_cents, _ = gross_map[k]
                ot_c = ot_map.get(k, 0)
                sev_c = sev_map.get(k, 0)
                sev_n = sev_cnt_map.get(k, 0)
                breakdown.append(
                    {
                        "group_key": k,
                        "gross_yuan": cents_to_yuan(g_cents),
                        "overtime_yuan": cents_to_yuan(ot_c),
                        "overtime_weekend_yuan": cents_to_yuan(ot_weekend_map.get(k, 0)),
                        "overtime_holiday_yuan": cents_to_yuan(ot_holiday_map.get(k, 0)),
                        "overtime_ratio_pct": (
                            round((ot_c / g_cents) * 100.0, 2) if g_cents > 0 else None
                        ),
                        "severance_yuan": cents_to_yuan(sev_c),
                        "severance_headcount": sev_n,
                        "avg_severance_yuan": (
                            cents_to_yuan(int(round(sev_c / sev_n)))
                            if sev_n >= CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD
                            else None
                        ),
                    }
                )

            return {
                "start_period": s_per,
                "end_period": e_per,
                "group_by": gb,
                "summary": {
                    "total_gross_yuan": cents_to_yuan(total_gross),
                    "total_overtime_yuan": cents_to_yuan(total_ot),
                    "overtime_ratio_pct": (
                        round((total_ot / total_gross) * 100.0, 2) if total_gross > 0 else None
                    ),
                    "total_severance_yuan": cents_to_yuan(total_sev),
                    "total_severance_headcount": total_sev_cnt,
                    "avg_severance_yuan": (
                        cents_to_yuan(int(round(total_sev / total_sev_cnt)))
                        if total_sev_cnt >= CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD
                        else None
                    ),
                },
                "breakdown": breakdown,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="comp_get_overtime_and_severance_analysis",
            allowed_roles=COMP_ANALYTICS_ALLOWED_ROLES,
            entity_type="ot_severance",
            entity_id=f"{department_id or 'COMPANY'}:{s_per}:{e_per}",
            fn=_execute,
        )

    def comp_query_compliance_audit_logs(
        self,
        *,
        operator_id: str,
        start_at: str | None = None,
        end_at: str | None = None,
        outcome: str | None = None,
        error_code: str | None = None,
        profile: str | None = None,
        entity_type: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        s_at = normalize_iso_bound(start_at, field="start_at")
        e_at = normalize_iso_bound(end_at, field="end_at")
        if s_at and e_at and s_at > e_at:
            raise PayrollError(ErrorCode.INVALID_PARAMETER, "start_at 不能晚于 end_at。")
        out_f = _validate_enum(outcome, AUDIT_OUTCOMES, "outcome")
        lim, off = _validate_pagination(limit, offset)
        ec = error_code.strip().upper() if error_code and error_code.strip() else None
        prof = profile.strip() if profile and profile.strip() else None
        et = entity_type.strip() if entity_type and entity_type.strip() else None

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            clauses: list[str] = []
            params: list[Any] = []
            if s_at:
                clauses.append("occurred_at >= ?")
                params.append(s_at)
            if e_at:
                clauses.append("occurred_at <= ?")
                params.append(e_at)
            if out_f:
                clauses.append("outcome = ?")
                params.append(out_f)
            if ec:
                clauses.append("error_code = ?")
                params.append(ec)
            if prof:
                clauses.append("profile = ?")
                params.append(prof)
            if et:
                clauses.append("entity_type = ?")
                params.append(et)

            if is_hrbp_only(ctx):
                allowed_depts = resolve_allowed_department_ids(conn, ctx, None) or frozenset()
                if allowed_depts:
                    dept_placeholders = ",".join("?" for _ in allowed_depts)
                    clauses.append(
                        f"(operator_id = ? OR entity_id IN ({dept_placeholders}))"
                    )
                    params.append(ctx.employee_id)
                    params.extend(sorted(allowed_depts))
                else:
                    clauses.append("operator_id = ?")
                    params.append(ctx.employee_id)

            where_sql = f"WHERE {' AND '.join(clauses)}" if clauses else ""
            rows = conn.execute(
                f"SELECT * FROM payroll_audit_logs {where_sql} ORDER BY occurred_at DESC, log_id DESC",
                params,
            ).fetchall()

            error_code_counts: dict[str, int] = {}
            outcome_counts: dict[str, int] = {}
            for r in rows:
                outcome_counts[r["outcome"]] = outcome_counts.get(r["outcome"], 0) + 1
                if r["error_code"]:
                    error_code_counts[r["error_code"]] = error_code_counts.get(r["error_code"], 0) + 1

            page = rows[off : off + lim]
            items = [
                {
                    "log_id": r["log_id"],
                    "occurred_at": r["occurred_at"],
                    "operator_id": (
                        mask_employee_id(r["operator_id"])
                        if should_pseudonymize_in_comp_analytics(ctx)
                        else r["operator_id"]
                    ),
                    "profile": r["profile"],
                    "action": r["action"],
                    "entity_type": r["entity_type"],
                    "entity_id": r["entity_id"],
                    "outcome": r["outcome"],
                    "error_code": r["error_code"],
                    "detail": sanitize_detail(
                        json.loads(r["detail_json"]) if r["detail_json"] else {},
                        ctx,
                    ),
                }
                for r in page
            ]
            return {
                "total": len(rows),
                "outcome_counts": outcome_counts,
                "error_code_counts": error_code_counts,
                "limit": lim,
                "offset": off,
                "items": items,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="comp_query_compliance_audit_logs",
            allowed_roles=COMP_AUDIT_SENSITIVE_ROLES,
            entity_type="compliance_audit_log",
            entity_id=error_code or outcome or "ALL",
            fn=_execute,
        )
