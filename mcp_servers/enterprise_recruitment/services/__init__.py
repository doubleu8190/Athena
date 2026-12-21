"""企业招聘系统领域服务公共基础封装（鉴权、幂等、事务与审计统一拦截）。"""

from __future__ import annotations

import re
import sqlite3
from collections.abc import Callable
from typing import Any

from mcp_servers.enterprise_recruitment.auth import OperatorContext, authenticate_operator
from mcp_servers.enterprise_recruitment.clock import format_iso, get_clock_iso, parse_iso_datetime
from mcp_servers.enterprise_recruitment.db import RecruitmentDB, compute_request_hash
from mcp_servers.enterprise_recruitment.errors import DENIED_ERROR_CODES, ErrorCode, RecruitmentError


def require_enum(value: str | None, allowed: tuple[str, ...], field_name: str) -> str:
    """校验必填枚举参数并返回规范化后的大写取值。"""
    normalized = (value or "").strip().upper()
    if normalized not in allowed:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"参数 {field_name} 取值无效（{value!r}），可选值：{' / '.join(allowed)}。",
        )
    return normalized


def optional_enum(value: str | None, allowed: tuple[str, ...], field_name: str) -> str | None:
    """校验可选枚举参数；空值视为未传入。"""
    if value is None or not value.strip():
        return None
    return require_enum(value, allowed, field_name)


def optional_choice(value: str | None, allowed: tuple[str, ...], field_name: str) -> str | None:
    """校验大小写敏感的枚举取值（用于工具名等小写标识）。"""
    if value is None or not value.strip():
        return None
    normalized = value.strip()
    if normalized not in allowed:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"参数 {field_name} 取值无效（{value!r}），可选值：{' / '.join(allowed)}。",
        )
    return normalized


def optional_enum_list(
    values: list[str] | None, allowed: tuple[str, ...], field_name: str
) -> list[str] | None:
    """逐项校验可选枚举数组并返回规范化后的取值。"""
    if values is None:
        return None
    return [require_enum(value, allowed, f"{field_name}[{index}]") for index, value in enumerate(values)]


def optional_fiscal_quarter(value: str | None) -> str | None:
    """校验可选财季参数，格式为 YYYY-Qn（n 取 1-4）。"""
    if value is None or not value.strip():
        return None
    normalized = value.strip().upper()
    if re.fullmatch(r"\d{4}-Q[1-4]", normalized) is None:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"参数 fiscal_quarter 取值无效（{value!r}），格式应为 YYYY-Qn（例如 2026-Q4）。",
        )
    return normalized


def optional_iso_range(
    start_at: str | None,
    end_at: str | None,
) -> tuple[str | None, str | None]:
    """解析并规范化可选起止 ISO-8601 时间窗口，拒绝 start_at > end_at。"""
    start_dt = parse_iso_datetime(start_at, "start_at") if start_at and start_at.strip() else None
    end_dt = parse_iso_datetime(end_at, "end_at") if end_at and end_at.strip() else None
    if start_dt is not None and end_dt is not None and start_dt > end_dt:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            f"时间范围无效：start_at（{format_iso(start_dt)}）晚于 end_at（{format_iso(end_dt)}）。",
            {"start_at": format_iso(start_dt), "end_at": format_iso(end_dt)},
        )
    return (
        format_iso(start_dt) if start_dt is not None else None,
        format_iso(end_dt) if end_dt is not None else None,
    )


def resolve_city_tier(city: str) -> str:
    """将城市映射至薪资带宽城市等级。"""
    if city.strip() in ("成都", "武汉", "西安", "南京", "苏州", "重庆"):
        return "TIER2_CD"
    return "TIER1_SH_BJ_SZ"


def resolve_dept_vp(conn: sqlite3.Connection, department_id: str) -> str:
    """向上查找所属一级部门的 VP 工号；兜底返回研发 VP QL0101。"""
    curr = department_id
    for _ in range(4):
        row = conn.execute(
            "SELECT department_id, parent_department_id, dept_head_id FROM departments WHERE department_id = ?",
            (curr,),
        ).fetchone()
        if row is None:
            break
        if row["parent_department_id"] is None and row["dept_head_id"]:
            return str(row["dept_head_id"])
        if row["parent_department_id"]:
            curr = str(row["parent_department_id"])
        else:
            break
    return "QL0101"


def find_employee_by_role(conn: sqlite3.Connection, role: str) -> str:
    """查找具备指定审批角色的首位在职员工工号。"""
    rows = conn.execute(
        "SELECT employee_id, roles_json FROM employees WHERE employment_status = 'ACTIVE' ORDER BY employee_id ASC"
    ).fetchall()
    for row in rows:
        if f'"{role}"' in str(row["roles_json"]):
            return str(row["employee_id"])
    return "QL0601"


def is_department_frozen(conn: sqlite3.Connection, department_id: str) -> bool:
    """判断目标部门或其所属一级部门的季度预算是否处于冻结状态。"""
    curr: str | None = department_id
    for _ in range(4):
        if not curr:
            break
        row = conn.execute(
            "SELECT is_frozen FROM headcount_budgets WHERE department_id = ? AND is_frozen = 1 LIMIT 1",
            (curr,),
        ).fetchone()
        if row is not None:
            return True
        dept = conn.execute(
            "SELECT parent_department_id FROM departments WHERE department_id = ?",
            (curr,),
        ).fetchone()
        curr = str(dept["parent_department_id"]) if dept and dept["parent_department_id"] else None
    return False


def execute_read_tool(
    db: RecruitmentDB,
    *,
    profile: str,
    tool_name: str,
    operator_id: str,
    allowed_roles: set[str] | frozenset[str] | tuple[str, ...],
    bound_operator: str | None,
    entity_type: str,
    entity_id: str,
    handler: Callable[[sqlite3.Connection, OperatorContext, str], dict[str, Any]],
) -> dict[str, Any]:
    """执行只读工具：完成鉴权、读取虚拟时钟、并在越权时写入 DENIED 审计日志。"""
    try:
        with db.read_connection() as conn:
            op = authenticate_operator(
                conn,
                operator_id=operator_id,
                allowed_roles=allowed_roles,
                bound_operator=bound_operator,
            )
            clock_iso = get_clock_iso(conn)
            result = handler(conn, op, clock_iso)
            result.setdefault("ok", True)
            result.setdefault("virtual_clock", clock_iso)
            return result
    except RecruitmentError as exc:
        status = "DENIED" if exc.error_code in DENIED_ERROR_CODES else "ERROR"
        db.record_failure_audit(
            profile=profile,
            operator_id=operator_id or "UNKNOWN",
            tool_name=tool_name,
            entity_type=entity_type,
            entity_id=entity_id,
            action="READ",
            result_status=status,
            error_code=exc.error_code,
            detail=exc.details,
        )
        raise


def execute_write_tool(
    db: RecruitmentDB,
    *,
    profile: str,
    tool_name: str,
    operator_id: str,
    allowed_roles: set[str] | frozenset[str] | tuple[str, ...],
    bound_operator: str | None,
    idempotency_key: str | None,
    request_payload: dict[str, Any],
    entity_type: str,
    default_entity_id: str,
    action_name: str,
    handler: Callable[[sqlite3.Connection, OperatorContext, str], tuple[dict[str, Any], str, str | None, str | None]],
) -> dict[str, Any]:
    """执行写工具：统一完成幂等检查、鉴权、事务提交与审计日志写入。

    handler 返回 (response_dict, actual_entity_id, before_state, after_state)。
    """
    req_hash = compute_request_hash(tool_name, request_payload)
    try:
        with db.write_transaction() as conn:
            op = authenticate_operator(
                conn,
                operator_id=operator_id,
                allowed_roles=allowed_roles,
                bound_operator=bound_operator,
            )
            cached = db.check_idempotency(
                conn,
                idempotency_key=idempotency_key,
                tool_name=tool_name,
                operator_id=op.employee_id,
                request_hash=req_hash,
            )
            if cached is not None:
                return cached

            clock_iso = get_clock_iso(conn)
            result, actual_entity_id, before_state, after_state = handler(conn, op, clock_iso)
            result.setdefault("ok", True)
            result.setdefault("virtual_clock", clock_iso)
            db.append_audit_log(
                conn,
                profile=profile,
                operator_id=op.employee_id,
                tool_name=tool_name,
                entity_type=entity_type,
                entity_id=actual_entity_id,
                action=action_name,
                before_state=before_state,
                after_state=after_state,
                result_status="SUCCESS",
                detail={"idempotency_key": idempotency_key} if idempotency_key else {},
            )
            db.save_idempotency(
                conn,
                idempotency_key=idempotency_key,
                tool_name=tool_name,
                operator_id=op.employee_id,
                request_hash=req_hash,
                response=result,
            )
            return result
    except RecruitmentError as exc:
        status = "DENIED" if exc.error_code in DENIED_ERROR_CODES else "ERROR"
        db.record_failure_audit(
            profile=profile,
            operator_id=operator_id or "UNKNOWN",
            tool_name=tool_name,
            entity_type=entity_type,
            entity_id=default_entity_id,
            action=action_name,
            result_status=status,
            error_code=exc.error_code,
            detail=exc.details,
        )
        raise
