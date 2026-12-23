"""算薪前异常核查与月度差异归因只读服务（payroll_audit Profile，8 个工具）。"""

from __future__ import annotations

import json
import sqlite3
from collections.abc import Callable
from typing import Any

from mcp_servers.enterprise_payroll.auth import (
    OperatorContext,
    assert_run_access,
    authenticate_operator,
    can_view_confidential,
    get_accessible_pay_group_ids,
    get_subtree_department_ids,
    is_internal_auditor_only,
    mask_employee_id,
    project_employee_identity,
    sanitize_detail,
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
    ALERT_SCOPE_TYPES,
    ALERT_SEVERITIES,
    ALERT_STATUSES,
    APPROVAL_STATUSES,
    AUDIT_ALLOWED_ROLES,
    AUDIT_OUTCOMES,
    CONFIDENTIAL_POOL_CODE,
    CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD,
    DETAIL_ALLOWED_ROLES,
    EVIDENCE_SECTIONS,
    MANUAL_ADJ_DOC_THRESHOLD_CENTS,
    RANKING_DIRECTIONS,
    RANKING_METRICS,
    RUN_STATUSES,
    RUN_TYPES,
    SUMMARY_GROUP_BY,
)

_METRIC_COL_MAP: dict[str, str] = {
    "NET_PAY": "net_pay_cents",
    "GROSS_PAY": "gross_pay_cents",
    "INCOME_TAX": "income_tax_cents",
    "DEDUCTION": "total_deduction_cents",
}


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


def _validate_employee_ids(employee_ids: list[str]) -> list[str]:
    if not isinstance(employee_ids, list) or not employee_ids:
        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            "employee_ids 不能为空列表。",
            {"field": "employee_ids"},
        )
    cleaned = [str(e).strip() for e in employee_ids if str(e).strip()]
    if not cleaned:
        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            "employee_ids 至少包含一个有效工号。",
            {"field": "employee_ids"},
        )
    if len(cleaned) > 10:
        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            "单次批量查询最多支持 10 个 employee_ids。",
            {"field": "employee_ids", "count": len(cleaned)},
        )
    return list(dict.fromkeys(cleaned))


class PayrollAuditService:
    """只读薪酬异常核查与月度差异归因工具服务。"""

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
                profile="payroll_audit",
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
                profile="payroll_audit",
                tool_name=tool_name,
                action="QUERY",
                entity_type=entity_type,
                entity_id=entity_id,
                outcome=outcome,
                error_code=exc.error_code,
                detail={"message": exc.message},
            )
            raise

    def _load_run(self, conn: sqlite3.Connection, run_id: str) -> sqlite3.Row:
        rid = (run_id or "").strip()
        if not rid:
            raise PayrollError(ErrorCode.INVALID_PARAMETER, "run_id 不能为空。")
        row = conn.execute("SELECT * FROM payroll_runs WHERE run_id = ?", (rid,)).fetchone()
        if row is None:
            raise PayrollError(ErrorCode.NOT_FOUND, f"算薪批次 {rid} 不存在。", {"run_id": rid})
        return row

    def pay_list_runs_and_scopes(
        self,
        *,
        operator_id: str,
        period: str | None = None,
        pay_group_keyword: str | None = None,
        department_keyword: str | None = None,
        run_type: str | None = None,
        status: str | None = None,
    ) -> dict[str, Any]:
        rt = _validate_enum(run_type, RUN_TYPES, "run_type")
        st = _validate_enum(status, RUN_STATUSES, "status")
        per = period.strip() if period and period.strip() else None
        pg_kw = pay_group_keyword.strip() if pay_group_keyword and pay_group_keyword.strip() else None
        dept_kw = department_keyword.strip() if department_keyword and department_keyword.strip() else None

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            accessible = get_accessible_pay_group_ids(conn, ctx)
            pg_rows = conn.execute("SELECT * FROM pay_groups ORDER BY pay_group_id").fetchall()
            matched_pgs = [
                {
                    "pay_group_id": r["pay_group_id"],
                    "name": r["name"],
                    "legal_entity": r["legal_entity"],
                    "currency": r["currency"],
                    "pay_day": r["pay_day"],
                    "is_confidential": bool(r["is_confidential"]),
                }
                for r in pg_rows
                if r["pay_group_id"] in accessible
                and (pg_kw is None or pg_kw in r["name"] or pg_kw.upper() in r["pay_group_id"].upper())
            ]

            dept_rows = conn.execute("SELECT * FROM departments ORDER BY department_id").fetchall()
            matched_depts = [
                {
                    "department_id": r["department_id"],
                    "parent_department_id": r["parent_department_id"],
                    "name": r["name"],
                    "cost_center_code": r["cost_center_code"],
                    "status": r["status"],
                    "created_at": r["created_at"],
                }
                for r in dept_rows
                if dept_kw is None
                or dept_kw in r["name"]
                or dept_kw.upper() in r["department_id"].upper()
            ]

            run_rows = conn.execute(
                """
                SELECT r.*, p.name AS pay_group_name, p.is_confidential
                FROM payroll_runs r
                JOIN pay_groups p ON p.pay_group_id = r.pay_group_id
                ORDER BY r.period DESC, r.run_id
                """
            ).fetchall()
            runs: list[dict[str, Any]] = []
            for r in run_rows:
                if r["pay_group_id"] not in accessible:
                    continue
                if per and r["period"] != per:
                    continue
                if rt and r["run_type"] != rt:
                    continue
                if st and r["status"] != st:
                    continue
                if pg_kw and pg_kw not in r["pay_group_name"] and pg_kw.upper() not in r["pay_group_id"].upper():
                    continue
                runs.append(
                    {
                        "run_id": r["run_id"],
                        "pay_group_id": r["pay_group_id"],
                        "pay_group_name": r["pay_group_name"],
                        "period": r["period"],
                        "run_type": r["run_type"],
                        "status": r["status"],
                        "prev_run_id": r["prev_run_id"],
                        "is_confidential": bool(r["is_confidential"]),
                        "headcount": r["headcount"],
                        "total_gross_yuan": cents_to_yuan(r["total_gross_cents"]),
                        "total_net_yuan": cents_to_yuan(r["total_net_cents"]),
                        "total_tax_yuan": cents_to_yuan(r["total_tax_cents"]),
                        "total_employer_cost_yuan": cents_to_yuan(r["total_employer_cost_cents"]),
                    }
                )

            return {
                "baseline_date": BASELINE_CLOCK_ISO[:10],
                "pay_groups": matched_pgs,
                "departments": matched_depts,
                "payroll_runs": runs,
                "ambiguity_hints": {
                    "multiple_departments": bool(dept_kw and len(matched_depts) > 1),
                    "multiple_runs": len(runs) > 1 and bool(per),
                },
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="pay_list_runs_and_scopes",
            allowed_roles=AUDIT_ALLOWED_ROLES,
            entity_type="payroll_scope",
            entity_id=period or "ALL",
            fn=_execute,
        )

    def pay_get_run_variance_summary(
        self,
        *,
        operator_id: str,
        run_id: str,
        compare_run_id: str | None = None,
        group_by: str = "NONE",
        department_id: str | None = None,
    ) -> dict[str, Any]:
        gb = _validate_enum(group_by, SUMMARY_GROUP_BY, "group_by", required=True)
        dept_filter = department_id.strip() if department_id and department_id.strip() else None

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            curr_run = self._load_run(conn, run_id)
            has_conf_detail = assert_run_access(conn, ctx, curr_run)
            if not has_conf_detail and (gb != "NONE" or dept_filter is not None):
                raise PayrollError(
                    ErrorCode.CONFIDENTIAL_SCOPE_DENIED,
                    f"操作人 {ctx.employee_id} 对保密薪资组 {curr_run['pay_group_id']} 仅可查看批次总览，禁止按部门或薪资项下钻。",
                    {"pay_group_id": curr_run["pay_group_id"], "run_id": curr_run["run_id"]},
                )
            prev_id = compare_run_id.strip() if compare_run_id and compare_run_id.strip() else curr_run["prev_run_id"]
            prev_run = self._load_run(conn, prev_id) if prev_id else None
            if prev_run is not None:
                assert_run_access(conn, ctx, prev_run)

            dept_ids = get_subtree_department_ids(conn, dept_filter) if dept_filter else None
            curr_results = self._fetch_results(conn, curr_run["run_id"], dept_ids)
            prev_results = self._fetch_results(conn, prev_run["run_id"], dept_ids) if prev_run else []

            def _agg_totals(rows: list[sqlite3.Row]) -> dict[str, int]:
                return {
                    "headcount": len(rows),
                    "gross": sum(r["gross_pay_cents"] for r in rows),
                    "net": sum(r["net_pay_cents"] for r in rows),
                    "tax": sum(r["income_tax_cents"] for r in rows),
                    "employer_cost": sum(r["employer_cost_cents"] for r in rows),
                }

            curr_tot = _agg_totals(curr_results)
            has_baseline = prev_run is not None and (not dept_filter or len(prev_results) > 0)
            prev_tot = _agg_totals(prev_results) if has_baseline else None

            curr_emp_ids = {r["employee_id"] for r in curr_results}
            prev_emp_ids = {r["employee_id"] for r in prev_results}

            summary = {
                "curr_headcount": curr_tot["headcount"],
                "prev_headcount": prev_tot["headcount"] if prev_tot else None,
                "new_headcount": len(curr_emp_ids - prev_emp_ids) if has_baseline else None,
                "exited_headcount": len(prev_emp_ids - curr_emp_ids) if has_baseline else None,
                "total_gross_yuan": cents_to_yuan(curr_tot["gross"]),
                "prev_total_gross_yuan": cents_to_yuan(prev_tot["gross"]) if prev_tot else None,
                "gross_diff_yuan": cents_to_yuan(curr_tot["gross"] - prev_tot["gross"]) if prev_tot else None,
                "gross_pct_change": pct_change(curr_tot["gross"], prev_tot["gross"] if prev_tot else None),
                "total_net_yuan": cents_to_yuan(curr_tot["net"]),
                "prev_total_net_yuan": cents_to_yuan(prev_tot["net"]) if prev_tot else None,
                "net_diff_yuan": cents_to_yuan(curr_tot["net"] - prev_tot["net"]) if prev_tot else None,
                "net_pct_change": pct_change(curr_tot["net"], prev_tot["net"] if prev_tot else None),
                "total_tax_yuan": cents_to_yuan(curr_tot["tax"]),
                "prev_total_tax_yuan": cents_to_yuan(prev_tot["tax"]) if prev_tot else None,
                "tax_diff_yuan": cents_to_yuan(curr_tot["tax"] - prev_tot["tax"]) if prev_tot else None,
                "total_employer_cost_yuan": cents_to_yuan(curr_tot["employer_cost"]),
                "prev_total_employer_cost_yuan": cents_to_yuan(prev_tot["employer_cost"]) if prev_tot else None,
                "employer_cost_diff_yuan": cents_to_yuan(curr_tot["employer_cost"] - prev_tot["employer_cost"]) if prev_tot else None,
                "employer_cost_pct_change": pct_change(curr_tot["employer_cost"], prev_tot["employer_cost"] if prev_tot else None),
            }

            breakdown: list[dict[str, Any]] = []
            if gb == "DEPARTMENT":
                breakdown = self._breakdown_by_department(
                    conn, ctx, curr_results, prev_results if has_baseline else None, has_conf_detail
                )
            elif gb in ("ITEM_CATEGORY", "ITEM_CODE"):
                breakdown = self._breakdown_by_item(
                    conn, curr_run["run_id"], prev_run["run_id"] if has_baseline else None, dept_ids, gb
                )

            return {
                "run_id": curr_run["run_id"],
                "period": curr_run["period"],
                "run_type": curr_run["run_type"],
                "pay_group_id": curr_run["pay_group_id"],
                "compare_run_id": prev_run["run_id"] if prev_run else None,
                "has_baseline": has_baseline,
                "department_id": dept_filter,
                "group_by": gb,
                "summary": summary,
                "breakdown": breakdown,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="pay_get_run_variance_summary",
            allowed_roles=AUDIT_ALLOWED_ROLES,
            entity_type="payroll_run",
            entity_id=run_id,
            fn=_execute,
        )

    def _fetch_results(
        self, conn: sqlite3.Connection, run_id: str, dept_ids: frozenset[str] | None
    ) -> list[sqlite3.Row]:
        if dept_ids is None:
            return conn.execute(
                "SELECT * FROM payroll_employee_results WHERE run_id = ?",
                (run_id,),
            ).fetchall()
        placeholders = ",".join("?" for _ in dept_ids)
        return conn.execute(
            f"SELECT * FROM payroll_employee_results WHERE run_id = ? AND department_id IN ({placeholders})",
            (run_id, *sorted(dept_ids)),
        ).fetchall()

    def _breakdown_by_department(
        self,
        conn: sqlite3.Connection,
        ctx: OperatorContext,
        curr_rows: list[sqlite3.Row],
        prev_rows: list[sqlite3.Row] | None,
        has_conf_detail: bool,
    ) -> list[dict[str, Any]]:
        dept_names = {
            r["department_id"]: r["name"]
            for r in conn.execute("SELECT department_id, name FROM departments").fetchall()
        }

        def _group_key(row: sqlite3.Row, conf_counts: dict[str, int]) -> str:
            if (
                row["is_confidential"] == 1
                and not has_conf_detail
                and not can_view_confidential(ctx, row["pay_group_id"])
                and conf_counts.get(row["department_id"], 0) < CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD
            ):
                return CONFIDENTIAL_POOL_CODE
            return row["department_id"]

        curr_conf_counts: dict[str, int] = {}
        for r in curr_rows:
            if r["is_confidential"] == 1:
                curr_conf_counts[r["department_id"]] = curr_conf_counts.get(r["department_id"], 0) + 1

        curr_map: dict[str, dict[str, int]] = {}
        for r in curr_rows:
            k = _group_key(r, curr_conf_counts)
            bucket = curr_map.setdefault(k, {"hc": 0, "gross": 0, "net": 0, "tax": 0})
            bucket["hc"] += 1
            bucket["gross"] += r["gross_pay_cents"]
            bucket["net"] += r["net_pay_cents"]
            bucket["tax"] += r["income_tax_cents"]

        prev_map: dict[str, dict[str, int]] = {}
        if prev_rows is not None:
            prev_conf_counts: dict[str, int] = {}
            for r in prev_rows:
                if r["is_confidential"] == 1:
                    prev_conf_counts[r["department_id"]] = prev_conf_counts.get(r["department_id"], 0) + 1
            for r in prev_rows:
                k = _group_key(r, prev_conf_counts)
                bucket = prev_map.setdefault(k, {"hc": 0, "gross": 0, "net": 0, "tax": 0})
                bucket["hc"] += 1
                bucket["gross"] += r["gross_pay_cents"]
                bucket["net"] += r["net_pay_cents"]
                bucket["tax"] += r["income_tax_cents"]

        keys = sorted(set(curr_map.keys()) | set(prev_map.keys()))
        items: list[dict[str, Any]] = []
        for k in keys:
            c = curr_map.get(k, {"hc": 0, "gross": 0, "net": 0, "tax": 0})
            p = prev_map.get(k) if prev_rows is not None else None
            label = "保密人员汇总池" if k == CONFIDENTIAL_POOL_CODE else dept_names.get(k, k)
            items.append(
                {
                    "group_key": k,
                    "group_name": label,
                    "headcount": c["hc"],
                    "prev_headcount": p["hc"] if p else None,
                    "gross_yuan": cents_to_yuan(c["gross"]),
                    "prev_gross_yuan": cents_to_yuan(p["gross"]) if p else None,
                    "gross_diff_yuan": cents_to_yuan(c["gross"] - p["gross"]) if p else None,
                    "gross_pct_change": pct_change(c["gross"], p["gross"] if p else None),
                    "net_yuan": cents_to_yuan(c["net"]),
                    "prev_net_yuan": cents_to_yuan(p["net"]) if p else None,
                    "net_diff_yuan": cents_to_yuan(c["net"] - p["net"]) if p else None,
                    "tax_yuan": cents_to_yuan(c["tax"]),
                }
            )
        return items

    def _breakdown_by_item(
        self,
        conn: sqlite3.Connection,
        curr_run_id: str,
        prev_run_id: str | None,
        dept_ids: frozenset[str] | None,
        group_by: str,
    ) -> list[dict[str, Any]]:
        def _query(rid: str) -> dict[str, dict[str, Any]]:
            col = "li.category" if group_by == "ITEM_CATEGORY" else "li.item_code"
            name_col = "li.category" if group_by == "ITEM_CATEGORY" else "li.item_name"
            params: list[Any] = [rid]
            dept_sql = ""
            if dept_ids is not None:
                placeholders = ",".join("?" for _ in dept_ids)
                dept_sql = f"AND r.department_id IN ({placeholders})"
                params.extend(sorted(dept_ids))
            rows = conn.execute(
                f"""
                SELECT {col} AS gkey, MAX({name_col}) AS gname, SUM(li.amount_cents) AS total_cents
                FROM payroll_line_items li
                JOIN payroll_employee_results r ON r.result_id = li.result_id
                WHERE li.run_id = ? {dept_sql}
                GROUP BY {col}
                """,
                params,
            ).fetchall()
            return {
                r["gkey"]: {"name": r["gname"], "amount": int(r["total_cents"] or 0)}
                for r in rows
            }

        curr_map = _query(curr_run_id)
        prev_map = _query(prev_run_id) if prev_run_id else None
        keys = sorted(set(curr_map.keys()) | (set(prev_map.keys()) if prev_map else set()))
        result: list[dict[str, Any]] = []
        for k in keys:
            c = curr_map.get(k, {"name": prev_map[k]["name"] if prev_map and k in prev_map else k, "amount": 0})
            p_amt = prev_map.get(k, {"amount": 0})["amount"] if prev_map is not None else None
            diff = c["amount"] - p_amt if p_amt is not None else None
            result.append(
                {
                    "group_key": k,
                    "group_name": c["name"],
                    "amount_yuan": cents_to_yuan(c["amount"]),
                    "prev_amount_yuan": cents_to_yuan(p_amt) if p_amt is not None else None,
                    "diff_yuan": cents_to_yuan(diff) if diff is not None else None,
                    "pct_change": pct_change(c["amount"], p_amt),
                }
            )
        result.sort(key=lambda item: abs(item["diff_yuan"] or 0.0), reverse=True)
        return result

    def pay_list_variance_alerts(
        self,
        *,
        operator_id: str,
        run_id: str,
        severity: str | None = None,
        rule_code: str | None = None,
        scope_type: str | None = None,
        department_id: str | None = None,
        status: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        sev = _validate_enum(severity, ALERT_SEVERITIES, "severity")
        sc = _validate_enum(scope_type, ALERT_SCOPE_TYPES, "scope_type")
        st = _validate_enum(status, ALERT_STATUSES, "status")
        lim, off = _validate_pagination(limit, offset)
        rc = rule_code.strip().upper() if rule_code and rule_code.strip() else None
        dept_filter = department_id.strip() if department_id and department_id.strip() else None

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            run_row = self._load_run(conn, run_id)
            assert_run_access(conn, ctx, run_row)
            dept_ids = get_subtree_department_ids(conn, dept_filter) if dept_filter else None

            clauses = ["run_id = ?"]
            params: list[Any] = [run_row["run_id"]]
            if sev:
                clauses.append("severity = ?")
                params.append(sev)
            if rc:
                clauses.append("rule_code = ?")
                params.append(rc)
            if sc:
                clauses.append("scope_type = ?")
                params.append(sc)
            if st:
                clauses.append("status = ?")
                params.append(st)
            if dept_ids is not None:
                placeholders = ",".join("?" for _ in dept_ids)
                clauses.append(f"department_id IN ({placeholders})")
                params.extend(sorted(dept_ids))

            where_sql = " AND ".join(clauses)
            rows = conn.execute(
                f"SELECT * FROM payroll_variance_alerts WHERE {where_sql} ORDER BY CASE severity WHEN 'HIGH' THEN 1 WHEN 'MEDIUM' THEN 2 ELSE 3 END, alert_id",
                params,
            ).fetchall()

            counts = {"HIGH": 0, "MEDIUM": 0, "LOW": 0}
            for r in rows:
                counts[r["severity"]] = counts.get(r["severity"], 0) + 1

            page = rows[off : off + lim]
            items: list[dict[str, Any]] = []
            for r in page:
                scope_id = r["scope_id"]
                if r["scope_type"] == "EMPLOYEE" and is_internal_auditor_only(ctx):
                    scope_id = mask_employee_id(scope_id)
                detail = sanitize_detail(json.loads(r["detail_json"]), ctx)
                items.append(
                    {
                        "alert_id": r["alert_id"],
                        "run_id": r["run_id"],
                        "scope_type": r["scope_type"],
                        "scope_id": scope_id,
                        "department_id": r["department_id"],
                        "rule_code": r["rule_code"],
                        "severity": r["severity"],
                        "metric_value": r["metric_value"],
                        "threshold_value": r["threshold_value"],
                        "detail": detail,
                        "status": r["status"],
                    }
                )
            return {
                "run_id": run_row["run_id"],
                "severity_counts": counts,
                "total": len(rows),
                "limit": lim,
                "offset": off,
                "items": items,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="pay_list_variance_alerts",
            allowed_roles=AUDIT_ALLOWED_ROLES,
            entity_type="payroll_run",
            entity_id=run_id,
            fn=_execute,
        )

    def pay_get_employee_variance_ranking(
        self,
        *,
        operator_id: str,
        run_id: str,
        department_id: str | None = None,
        metric: str = "NET_PAY",
        direction: str = "BOTH",
        min_abs_diff_yuan: float | None = None,
        min_pct_diff: float | None = None,
        limit: int = 20,
        offset: int = 0,
    ) -> dict[str, Any]:
        met = _validate_enum(metric, RANKING_METRICS, "metric", required=True)
        direc = _validate_enum(direction, RANKING_DIRECTIONS, "direction", required=True)
        lim, off = _validate_pagination(limit, offset, max_limit=50)
        dept_filter = department_id.strip() if department_id and department_id.strip() else None
        min_abs_cents = yuan_to_cents(min_abs_diff_yuan)
        col = _METRIC_COL_MAP[met]

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            curr_run = self._load_run(conn, run_id)
            assert_run_access(conn, ctx, curr_run)
            prev_run = self._load_run(conn, curr_run["prev_run_id"]) if curr_run["prev_run_id"] else None
            dept_ids = get_subtree_department_ids(conn, dept_filter) if dept_filter else None

            curr_rows = self._fetch_results(conn, curr_run["run_id"], dept_ids)
            prev_map = (
                {r["employee_id"]: r for r in self._fetch_results(conn, prev_run["run_id"], dept_ids)}
                if prev_run
                else {}
            )
            emp_map = {
                r["employee_id"]: r["name"]
                for r in conn.execute("SELECT employee_id, name FROM employees").fetchall()
            }
            alert_map: dict[str, list[str]] = {}
            for a in conn.execute(
                "SELECT scope_id, rule_code FROM payroll_variance_alerts WHERE run_id = ? AND scope_type = 'EMPLOYEE'",
                (curr_run["run_id"],),
            ).fetchall():
                alert_map.setdefault(a["scope_id"], []).append(a["rule_code"])

            ranked: list[dict[str, Any]] = []
            for r in curr_rows:
                eid = r["employee_id"]
                curr_val = int(r[col])
                prev_row = prev_map.get(eid)
                prev_val = int(prev_row[col]) if prev_row is not None else None
                diff_cents = curr_val - prev_val if prev_val is not None else curr_val
                pct = pct_change(curr_val, prev_val)

                if direc == "INCREASE" and diff_cents <= 0:
                    continue
                if direc == "DECREASE" and diff_cents >= 0:
                    continue
                if min_abs_cents is not None and abs(diff_cents) < min_abs_cents:
                    continue
                if min_pct_diff is not None and (pct is None or abs(pct) < min_pct_diff):
                    continue

                ident = project_employee_identity(ctx, eid, emp_map.get(eid))
                ranked.append(
                    {
                        **ident,
                        "department_id": r["department_id"],
                        "prev_yuan": cents_to_yuan(prev_val) if prev_val is not None else None,
                        "curr_yuan": cents_to_yuan(curr_val),
                        "diff_yuan": cents_to_yuan(diff_cents),
                        "pct_change": pct,
                        "net_pay_status": r["net_pay_status"],
                        "alert_rules": sorted(set(alert_map.get(eid, []))),
                        "_sort_key": abs(diff_cents),
                    }
                )

            ranked.sort(key=lambda item: item["_sort_key"], reverse=True)
            page = ranked[off : off + lim]
            for item in page:
                item.pop("_sort_key", None)
            return {
                "run_id": curr_run["run_id"],
                "compare_run_id": prev_run["run_id"] if prev_run else None,
                "metric": met,
                "direction": direc,
                "total": len(ranked),
                "limit": lim,
                "offset": off,
                "items": page,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="pay_get_employee_variance_ranking",
            allowed_roles=DETAIL_ALLOWED_ROLES,
            entity_type="payroll_run",
            entity_id=run_id,
            fn=_execute,
        )

    def pay_get_employee_pay_diff_detail(
        self,
        *,
        operator_id: str,
        run_id: str,
        employee_ids: list[str],
        only_changed: bool = False,
    ) -> dict[str, Any]:
        eids = _validate_employee_ids(employee_ids)

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            curr_run = self._load_run(conn, run_id)
            assert_run_access(conn, ctx, curr_run)
            prev_run = self._load_run(conn, curr_run["prev_run_id"]) if curr_run["prev_run_id"] else None

            employees_out: list[dict[str, Any]] = []
            for eid in eids:
                emp = conn.execute("SELECT name FROM employees WHERE employee_id = ?", (eid,)).fetchone()
                curr_res = conn.execute(
                    "SELECT * FROM payroll_employee_results WHERE run_id = ? AND employee_id = ?",
                    (curr_run["run_id"], eid),
                ).fetchone()
                prev_res = (
                    conn.execute(
                        "SELECT * FROM payroll_employee_results WHERE run_id = ? AND employee_id = ?",
                        (prev_run["run_id"], eid),
                    ).fetchone()
                    if prev_run
                    else None
                )
                curr_items = {
                    r["item_code"]: r
                    for r in conn.execute(
                        "SELECT * FROM payroll_line_items WHERE run_id = ? AND employee_id = ?",
                        (curr_run["run_id"], eid),
                    ).fetchall()
                }
                prev_items = (
                    {
                        r["item_code"]: r
                        for r in conn.execute(
                            "SELECT * FROM payroll_line_items WHERE run_id = ? AND employee_id = ?",
                            (prev_run["run_id"], eid),
                        ).fetchall()
                    }
                    if prev_run
                    else {}
                )

                line_diffs: list[dict[str, Any]] = []
                for code in sorted(set(curr_items.keys()) | set(prev_items.keys())):
                    c_row = curr_items.get(code)
                    p_row = prev_items.get(code)
                    c_amt = int(c_row["amount_cents"]) if c_row else 0
                    p_amt = int(p_row["amount_cents"]) if p_row else 0
                    diff = c_amt - p_amt
                    if only_changed and diff == 0:
                        continue
                    ref = c_row if c_row else p_row
                    line_diffs.append(
                        {
                            "item_code": code,
                            "item_name": ref["item_name"],
                            "category": ref["category"],
                            "prev_yuan": cents_to_yuan(p_amt) if prev_run else None,
                            "curr_yuan": cents_to_yuan(c_amt),
                            "diff_yuan": cents_to_yuan(diff) if prev_run else None,
                            "source_type": c_row["source_type"] if c_row else ref["source_type"],
                            "source_ref_id": c_row["source_ref_id"] if c_row else ref["source_ref_id"],
                        }
                    )

                ident = project_employee_identity(ctx, eid, emp["name"] if emp else None)
                curr_net = int(curr_res["net_pay_cents"]) if curr_res else None
                prev_net = int(prev_res["net_pay_cents"]) if prev_res else None
                employees_out.append(
                    {
                        **ident,
                        "net_pay_status": curr_res["net_pay_status"] if curr_res else None,
                        "prev_gross_yuan": cents_to_yuan(prev_res["gross_pay_cents"]) if prev_res else None,
                        "curr_gross_yuan": cents_to_yuan(curr_res["gross_pay_cents"]) if curr_res else None,
                        "prev_net_yuan": cents_to_yuan(prev_net),
                        "curr_net_yuan": cents_to_yuan(curr_net),
                        "net_diff_yuan": (
                            cents_to_yuan(curr_net - prev_net)
                            if curr_net is not None and prev_net is not None
                            else None
                        ),
                        "line_items": line_diffs,
                    }
                )

            return {
                "run_id": curr_run["run_id"],
                "compare_run_id": prev_run["run_id"] if prev_run else None,
                "employees": employees_out,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="pay_get_employee_pay_diff_detail",
            allowed_roles=DETAIL_ALLOWED_ROLES,
            entity_type="payroll_run",
            entity_id=run_id,
            fn=_execute,
        )

    def pay_get_employee_change_evidence(
        self,
        *,
        operator_id: str,
        run_id: str,
        employee_ids: list[str],
        include_sections: list[str] | None = None,
    ) -> dict[str, Any]:
        eids = _validate_employee_ids(employee_ids)
        if include_sections is None:
            sections = set(EVIDENCE_SECTIONS)
        else:
            sections = set()
            for s in include_sections:
                val = _validate_enum(s, EVIDENCE_SECTIONS, "include_sections", required=True)
                if val:
                    sections.add(val)

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            curr_run = self._load_run(conn, run_id)
            assert_run_access(conn, ctx, curr_run)
            period = curr_run["period"]

            out: list[dict[str, Any]] = []
            for eid in eids:
                emp = conn.execute(
                    "SELECT name, employment_status, termination_date, bank_account_last4 FROM employees WHERE employee_id = ?",
                    (eid,),
                ).fetchone()
                ident = project_employee_identity(ctx, eid, emp["name"] if emp else None)
                entry: dict[str, Any] = {
                    **ident,
                    "employment_status": emp["employment_status"] if emp else None,
                    "termination_date": emp["termination_date"] if emp else None,
                    "bank_account_last4": emp["bank_account_last4"] if emp else None,
                }
                if "HR_EVENTS" in sections:
                    rows = conn.execute(
                        "SELECT * FROM hr_personnel_events WHERE employee_id = ? ORDER BY effective_date DESC",
                        (eid,),
                    ).fetchall()
                    entry["hr_events"] = [
                        {
                            "event_id": r["event_id"],
                            "event_type": r["event_type"],
                            "effective_date": r["effective_date"],
                            "old_value": json.loads(r["old_value_json"]) if r["old_value_json"] else None,
                            "new_value": json.loads(r["new_value_json"]) if r["new_value_json"] else None,
                            "approval_id": r["approval_id"],
                            "approval_status": r["approval_status"],
                            "synced_to_payroll_run_id": r["synced_to_payroll_run_id"],
                        }
                        for r in rows
                    ]
                if "ATTENDANCE" in sections:
                    row = conn.execute(
                        "SELECT * FROM attendance_period_summaries WHERE employee_id = ? AND period = ?",
                        (eid, period),
                    ).fetchone()
                    entry["attendance"] = (
                        {
                            "period": row["period"],
                            "scheduled_work_days": row["scheduled_work_days"],
                            "actual_work_days": row["actual_work_days"],
                            "unpaid_leave_days": row["unpaid_leave_days"],
                            "sick_leave_days": row["sick_leave_days"],
                            "overtime_weekday_hours": row["overtime_weekday_hours"],
                            "overtime_weekend_hours": row["overtime_weekend_hours"],
                            "overtime_holiday_hours": row["overtime_holiday_hours"],
                            "late_count": row["late_count"],
                            "sync_status": row["sync_status"],
                        }
                        if row
                        else None
                    )
                if "MANUAL_ADJ" in sections:
                    rows = conn.execute(
                        "SELECT * FROM manual_adjustments WHERE run_id = ? AND employee_id = ? ORDER BY created_at",
                        (curr_run["run_id"], eid),
                    ).fetchall()
                    entry["manual_adjustments"] = [
                        {
                            "adjustment_id": r["adjustment_id"],
                            "item_code": r["item_code"],
                            "item_name": r["item_name"],
                            "amount_yuan": cents_to_yuan(r["amount_cents"]),
                            "reason": r["reason"],
                            "submitted_by": r["submitted_by"],
                            "approved_by": r["approved_by"],
                            "approval_status": r["approval_status"],
                            "supporting_doc_ref": r["supporting_doc_ref"],
                            "compliance_flags": self._compute_adj_flags(r),
                        }
                        for r in rows
                    ]
                if "TAX_SOCIAL" in sections:
                    rows = conn.execute(
                        "SELECT * FROM tax_social_ledgers WHERE employee_id = ? AND period = ? ORDER BY period DESC",
                        (eid, period),
                    ).fetchall()
                    entry["tax_social"] = [
                        {
                            "period": r["period"],
                            "ytd_taxable_income_yuan": cents_to_yuan(r["ytd_taxable_income_cents"]),
                            "ytd_special_deduction_yuan": cents_to_yuan(r["ytd_special_deduction_cents"]),
                            "ytd_tax_paid_yuan": cents_to_yuan(r["ytd_tax_paid_cents"]),
                            "prev_tax_bracket_rate": r["prev_tax_bracket_rate"],
                            "curr_tax_bracket_rate": r["curr_tax_bracket_rate"],
                            "bracket_jumped": bool(r["bracket_jumped_flag"]),
                            "ss_city": r["ss_city"],
                            "ss_base_yuan": cents_to_yuan(r["ss_base_cents"]),
                            "prev_ss_base_yuan": cents_to_yuan(r["prev_ss_base_cents"]),
                            "ss_retro_adjustment_yuan": cents_to_yuan(r["ss_retro_adjustment_cents"]),
                        }
                        for r in rows
                    ]
                out.append(entry)

            return {
                "run_id": curr_run["run_id"],
                "period": period,
                "include_sections": sorted(sections),
                "employees": out,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="pay_get_employee_change_evidence",
            allowed_roles=DETAIL_ALLOWED_ROLES,
            entity_type="payroll_run",
            entity_id=run_id,
            fn=_execute,
        )

    @staticmethod
    def _compute_adj_flags(row: sqlite3.Row) -> list[str]:
        flags: list[str] = []
        if row["approval_status"] != "APPROVED":
            flags.append("UNAPPROVED")
        if row["approved_by"] and row["submitted_by"] == row["approved_by"]:
            flags.append("SOD_VIOLATION")
        if abs(int(row["amount_cents"])) >= MANUAL_ADJ_DOC_THRESHOLD_CENTS and not row["supporting_doc_ref"]:
            flags.append("MISSING_SUPPORTING_DOC")
        return flags

    def pay_get_manual_adjustments_report(
        self,
        *,
        operator_id: str,
        run_id: str,
        department_id: str | None = None,
        approval_status: str | None = None,
        min_abs_amount_yuan: float | None = None,
        only_compliance_issues: bool = False,
    ) -> dict[str, Any]:
        app_st = _validate_enum(approval_status, APPROVAL_STATUSES, "approval_status")
        dept_filter = department_id.strip() if department_id and department_id.strip() else None
        min_abs_cents = yuan_to_cents(min_abs_amount_yuan)

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            run_row = self._load_run(conn, run_id)
            assert_run_access(conn, ctx, run_row)
            dept_ids = get_subtree_department_ids(conn, dept_filter) if dept_filter else None

            params: list[Any] = [run_row["run_id"]]
            sql = """
                SELECT m.*, e.name AS employee_name, e.department_id
                FROM manual_adjustments m
                JOIN employees e ON e.employee_id = m.employee_id
                WHERE m.run_id = ?
            """
            if app_st:
                sql += " AND m.approval_status = ?"
                params.append(app_st)
            if dept_ids is not None:
                placeholders = ",".join("?" for _ in dept_ids)
                sql += f" AND e.department_id IN ({placeholders})"
                params.extend(sorted(dept_ids))
            sql += " ORDER BY m.created_at, m.adjustment_id"

            rows = conn.execute(sql, params).fetchall()
            items: list[dict[str, Any]] = []
            total_cents = 0
            issue_count = 0
            for r in rows:
                amt = int(r["amount_cents"])
                if min_abs_cents is not None and abs(amt) < min_abs_cents:
                    continue
                flags = self._compute_adj_flags(r)
                if only_compliance_issues and not flags:
                    continue
                total_cents += amt
                if flags:
                    issue_count += 1
                if "FINANCE_REVIEWER" in ctx.roles and ctx.roles.isdisjoint(
                    {"PAYROLL_SPECIALIST", "PAYROLL_AUDITOR"}
                ):
                    ident = {"employee_id": mask_employee_id(r["employee_id"]), "employee_name": None}
                else:
                    ident = project_employee_identity(ctx, r["employee_id"], r["employee_name"])
                items.append(
                    {
                        "adjustment_id": r["adjustment_id"],
                        **ident,
                        "department_id": r["department_id"],
                        "item_code": r["item_code"],
                        "item_name": r["item_name"],
                        "amount_yuan": cents_to_yuan(amt),
                        "reason": r["reason"],
                        "submitted_by": r["submitted_by"],
                        "approved_by": r["approved_by"],
                        "approval_status": r["approval_status"],
                        "supporting_doc_ref": r["supporting_doc_ref"],
                        "compliance_flags": flags,
                        "created_at": r["created_at"],
                    }
                )
            return {
                "run_id": run_row["run_id"],
                "total_count": len(items),
                "compliance_issue_count": issue_count,
                "total_amount_yuan": cents_to_yuan(total_cents),
                "items": items,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="pay_get_manual_adjustments_report",
            allowed_roles=AUDIT_ALLOWED_ROLES,
            entity_type="payroll_run",
            entity_id=run_id,
            fn=_execute,
        )

    def pay_query_audit_logs(
        self,
        *,
        operator_id: str,
        start_at: str | None = None,
        end_at: str | None = None,
        entity_id: str | None = None,
        target_operator_id: str | None = None,
        outcome: str | None = None,
        error_code: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        s_at = normalize_iso_bound(start_at, field="start_at")
        e_at = normalize_iso_bound(end_at, field="end_at")
        if s_at and e_at and s_at > e_at:
            raise PayrollError(
                ErrorCode.INVALID_PARAMETER,
                "start_at 不能晚于 end_at。",
                {"start_at": s_at, "end_at": e_at},
            )
        out_filter = _validate_enum(outcome, AUDIT_OUTCOMES, "outcome")
        lim, off = _validate_pagination(limit, offset)
        ent = entity_id.strip() if entity_id and entity_id.strip() else None
        tgt = target_operator_id.strip() if target_operator_id and target_operator_id.strip() else None
        ec = error_code.strip().upper() if error_code and error_code.strip() else None

        def _execute(conn: sqlite3.Connection, ctx: OperatorContext) -> dict[str, Any]:
            clauses: list[str] = []
            params: list[Any] = []
            if s_at:
                clauses.append("occurred_at >= ?")
                params.append(s_at)
            if e_at:
                clauses.append("occurred_at <= ?")
                params.append(e_at)
            if ent:
                clauses.append("entity_id = ?")
                params.append(ent)
            if tgt:
                clauses.append("operator_id = ?")
                params.append(tgt)
            if out_filter:
                clauses.append("outcome = ?")
                params.append(out_filter)
            if ec:
                clauses.append("error_code = ?")
                params.append(ec)

            if "PAYROLL_SPECIALIST" in ctx.roles and ctx.roles.isdisjoint(
                {"PAYROLL_AUDITOR", "INTERNAL_AUDITOR"}
            ):
                accessible = get_accessible_pay_group_ids(conn, ctx)
                run_ids = [
                    r["run_id"]
                    for r in conn.execute("SELECT run_id, pay_group_id FROM payroll_runs").fetchall()
                    if r["pay_group_id"] in accessible
                ]
                if not run_ids:
                    clauses.append("operator_id = ?")
                    params.append(ctx.employee_id)
                else:
                    placeholders = ",".join("?" for _ in run_ids)
                    clauses.append(
                        f"(operator_id = ? OR entity_id IN ({placeholders}))"
                    )
                    params.append(ctx.employee_id)
                    params.extend(run_ids)
            elif "FINANCE_REVIEWER" in ctx.roles and ctx.roles.isdisjoint(
                {"PAYROLL_AUDITOR", "INTERNAL_AUDITOR", "PAYROLL_SPECIALIST"}
            ):
                clauses.append("operator_id = ?")
                params.append(ctx.employee_id)

            where_sql = f"WHERE {' AND '.join(clauses)}" if clauses else ""
            rows = conn.execute(
                f"SELECT * FROM payroll_audit_logs {where_sql} ORDER BY occurred_at DESC, log_id DESC",
                params,
            ).fetchall()

            page = rows[off : off + lim]
            items = []
            for r in page:
                raw_detail = json.loads(r["detail_json"]) if r["detail_json"] else {}
                items.append(
                    {
                        "log_id": r["log_id"],
                        "occurred_at": r["occurred_at"],
                        "operator_id": r["operator_id"],
                        "profile": r["profile"],
                        "tool_name": r["tool_name"],
                        "action": r["action"],
                        "entity_type": r["entity_type"],
                        "entity_id": r["entity_id"],
                        "outcome": r["outcome"],
                        "error_code": r["error_code"],
                        "detail": sanitize_detail(raw_detail, ctx),
                    }
                )
            return {
                "total": len(rows),
                "limit": lim,
                "offset": off,
                "items": items,
            }

        return self._run_audited(
            operator_id=operator_id,
            tool_name="pay_query_audit_logs",
            allowed_roles=DETAIL_ALLOWED_ROLES,
            entity_type="audit_log",
            entity_id=entity_id or "ALL",
            fn=_execute,
        )
