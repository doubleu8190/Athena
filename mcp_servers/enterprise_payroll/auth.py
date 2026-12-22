"""身份鉴权、RBAC/ABAC 行级权限校验、假名化投影与敏感字段脱敏层。"""

from __future__ import annotations

import hashlib
import json
import sqlite3
from dataclasses import dataclass
from typing import Any

from mcp_servers.enterprise_payroll.errors import ErrorCode, PayrollError

_SENSITIVE_KEY_EXACT = frozenset(
    {
        "bank_account",
        "bank_account_number",
        "bank_account_hash",
        "bank_card",
        "id_card",
        "id_card_number",
        "phone",
        "mobile",
        "email",
        "address",
        "home_address",
    }
)
_ALLOWED_KEY_EXACT = frozenset({"bank_account_last4", "bank_account_changed_flag"})


@dataclass(frozen=True)
class OperatorContext:
    """经过校验的操作人运行时上下文。"""

    employee_id: str
    name: str
    department_id: str
    roles: frozenset[str]
    managed_pay_group_ids: frozenset[str]
    managed_department_ids: frozenset[str]


def mask_employee_id(employee_id: str) -> str:
    digest = hashlib.sha256(f"athena-emp-mask:{employee_id}".encode("utf-8")).hexdigest()[:6].upper()
    return f"EMP-MASK-{digest}"


def is_internal_auditor_only(ctx: OperatorContext) -> bool:
    return "INTERNAL_AUDITOR" in ctx.roles and ctx.roles.isdisjoint(
        {"PAYROLL_SPECIALIST", "PAYROLL_AUDITOR"}
    )


def project_employee_identity(
    ctx: OperatorContext,
    employee_id: str,
    employee_name: str | None = None,
) -> dict[str, str | None]:
    """按角色投影员工标识：内审仅可见假名化工号且隐藏真实姓名。"""
    if is_internal_auditor_only(ctx):
        return {
            "employee_id": mask_employee_id(employee_id),
            "employee_name": None,
        }
    return {
        "employee_id": employee_id,
        "employee_name": employee_name,
    }


def sanitize_detail(value: Any, ctx: OperatorContext | None = None) -> Any:
    """递归脱敏字典/列表中的敏感字段；内审角色同步假名化 employee_id。"""
    if isinstance(value, dict):
        sanitized: dict[str, Any] = {}
        for k, v in value.items():
            key_lower = k.lower()
            if key_lower in _ALLOWED_KEY_EXACT:
                sanitized[k] = v
                continue
            if key_lower in _SENSITIVE_KEY_EXACT or (
                "bank" in key_lower and "last4" not in key_lower and "changed" not in key_lower
            ):
                sanitized[k] = "***REDACTED***"
                continue
            if ctx is not None and is_internal_auditor_only(ctx):
                if key_lower == "employee_id" and isinstance(v, str):
                    sanitized[k] = mask_employee_id(v)
                    continue
                if key_lower == "employee_ids" and isinstance(v, list):
                    sanitized[k] = [
                        mask_employee_id(item) if isinstance(item, str) else item
                        for item in v
                    ]
                    continue
                if key_lower in ("employee_name", "name") and isinstance(v, str):
                    sanitized[k] = None
                    continue
            sanitized[k] = sanitize_detail(v, ctx)
        return sanitized
    if isinstance(value, list):
        return [sanitize_detail(item, ctx) for item in value]
    return value


def authenticate_operator(
    conn: sqlite3.Connection,
    *,
    operator_id: str,
    allowed_roles: set[str] | frozenset[str] | tuple[str, ...],
    bound_operator: str | None = None,
) -> OperatorContext:
    """校验操作人工号硬绑定、在职状态与 RBAC 角色交集。"""
    op_id = (operator_id or "").strip()
    if not op_id:
        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            "operator_id 不能为空。",
            {"field": "operator_id"},
        )

    if bound_operator and op_id != bound_operator:
        raise PayrollError(
            ErrorCode.OPERATOR_MISMATCH,
            f"当前 MCP 实例已绑定操作人 {bound_operator}，拒绝使用 {op_id} 调用。",
            {"bound_operator": bound_operator, "provided_operator": op_id},
        )

    row = conn.execute(
        "SELECT * FROM employees WHERE employee_id = ?",
        (op_id,),
    ).fetchone()
    if row is None:
        raise PayrollError(
            ErrorCode.OPERATOR_NOT_FOUND,
            f"员工工号 {op_id} 不存在。",
            {"operator_id": op_id},
        )
    if row["employment_status"] != "ACTIVE":
        raise PayrollError(
            ErrorCode.OPERATOR_INACTIVE,
            f"员工 {op_id} 当前状态为 {row['employment_status']}，无权操作。",
            {"operator_id": op_id, "employment_status": row["employment_status"]},
        )

    roles = frozenset(json.loads(row["roles_json"]))
    allowed_set = frozenset(allowed_roles)
    if allowed_set and roles.isdisjoint(allowed_set):
        raise PayrollError(
            ErrorCode.PERMISSION_DENIED,
            f"员工 {op_id}（角色 {sorted(roles)}）无权执行此操作，所需角色：{sorted(allowed_set)}。",
            {
                "operator_id": op_id,
                "operator_roles": sorted(roles),
                "required_roles": sorted(allowed_set),
            },
        )

    return OperatorContext(
        employee_id=row["employee_id"],
        name=row["name"],
        department_id=row["department_id"],
        roles=roles,
        managed_pay_group_ids=frozenset(json.loads(row["managed_pay_group_ids_json"])),
        managed_department_ids=frozenset(json.loads(row["managed_department_ids_json"])),
    )


def get_accessible_pay_group_ids(
    conn: sqlite3.Connection, ctx: OperatorContext
) -> frozenset[str]:
    """计算操作人可访问的薪资组 ID 集合。"""
    rows = conn.execute("SELECT pay_group_id, is_confidential FROM pay_groups").fetchall()
    if "FINANCE_REVIEWER" in ctx.roles or "INTERNAL_AUDITOR" in ctx.roles:
        return frozenset(r["pay_group_id"] for r in rows)
    if "PAYROLL_AUDITOR" in ctx.roles:
        return frozenset(
            r["pay_group_id"]
            for r in rows
            if r["is_confidential"] == 0 or r["pay_group_id"] in ctx.managed_pay_group_ids
        )
    if "PAYROLL_SPECIALIST" in ctx.roles:
        return frozenset(
            r["pay_group_id"]
            for r in rows
            if r["pay_group_id"] in ctx.managed_pay_group_ids
        )
    return frozenset()


def can_view_confidential(ctx: OperatorContext, pay_group_id: str) -> bool:
    if "INTERNAL_AUDITOR" in ctx.roles:
        return True
    return pay_group_id in ctx.managed_pay_group_ids


def assert_run_access(
    conn: sqlite3.Connection,
    ctx: OperatorContext,
    run_row: sqlite3.Row,
) -> bool:
    """校验操作人对指定算薪批次的薪资组与保密级别访问权，返回是否具有保密组全明细权限。"""
    pg = conn.execute(
        "SELECT pay_group_id, is_confidential FROM pay_groups WHERE pay_group_id = ?",
        (run_row["pay_group_id"],),
    ).fetchone()
    if pg is None:
        raise PayrollError(ErrorCode.NOT_FOUND, f"薪资组 {run_row['pay_group_id']} 不存在。")

    accessible = get_accessible_pay_group_ids(conn, ctx)
    if pg["is_confidential"] == 1:
        if "FINANCE_REVIEWER" in ctx.roles:
            return False
        if pg["pay_group_id"] not in accessible or not can_view_confidential(
            ctx, pg["pay_group_id"]
        ):
            raise PayrollError(
                ErrorCode.CONFIDENTIAL_SCOPE_DENIED,
                f"操作人 {ctx.employee_id} 无权访问保密薪资组 {pg['pay_group_id']}。",
                {"pay_group_id": pg["pay_group_id"], "run_id": run_row["run_id"]},
            )
        return True

    if pg["pay_group_id"] not in accessible:
        raise PayrollError(
            ErrorCode.PAY_GROUP_SCOPE_DENIED,
            f"操作人 {ctx.employee_id} 无权访问薪资组 {pg['pay_group_id']}。",
            {"pay_group_id": pg["pay_group_id"], "run_id": run_row["run_id"]},
        )
    return True


def is_hrbp_only(ctx: OperatorContext) -> bool:
    return "HRBP" in ctx.roles and ctx.roles.isdisjoint(
        {"CFO", "HRD", "INTERNAL_AUDITOR", "PAYROLL_AUDITOR"}
    )


def should_pseudonymize_in_comp_analytics(ctx: OperatorContext) -> bool:
    return bool(ctx.roles & {"INTERNAL_AUDITOR", "HRBP"}) and ctx.roles.isdisjoint(
        {"PAYROLL_AUDITOR", "PAYROLL_SPECIALIST", "HRD", "CFO"}
    )


def resolve_allowed_department_ids(
    conn: sqlite3.Connection,
    ctx: OperatorContext,
    requested_department_id: str | None = None,
) -> frozenset[str] | None:
    """解析操作人在分析工具中可访问的部门集合；None 表示全公司。"""
    req_dept = requested_department_id.strip() if requested_department_id and requested_department_id.strip() else None
    if not is_hrbp_only(ctx):
        if req_dept is None:
            return None
        return get_subtree_department_ids(conn, req_dept)

    allowed: set[str] = set()
    for managed_id in ctx.managed_department_ids:
        allowed.update(get_subtree_department_ids(conn, managed_id))
    if not allowed:
        raise PayrollError(
            ErrorCode.DEPARTMENT_SCOPE_DENIED,
            f"HRBP {ctx.employee_id} 未分配管辖部门。",
            {"operator_id": ctx.employee_id},
        )
    if req_dept is None:
        return frozenset(allowed)
    requested_subtree = get_subtree_department_ids(conn, req_dept)
    if not requested_subtree.issubset(allowed):
        raise PayrollError(
            ErrorCode.DEPARTMENT_SCOPE_DENIED,
            f"操作人 {ctx.employee_id} 无权访问部门 {req_dept} 的人力成本数据。",
            {
                "operator_id": ctx.employee_id,
                "requested_department_id": req_dept,
                "allowed_root_departments": sorted(ctx.managed_department_ids),
            },
        )
    return requested_subtree


def get_subtree_department_ids(
    conn: sqlite3.Connection, root_dept_id: str
) -> frozenset[str]:
    rows = conn.execute(
        "SELECT department_id, parent_department_id FROM departments"
    ).fetchall()
    children: dict[str, list[str]] = {}
    exists = False
    for row in rows:
        if row["department_id"] == root_dept_id:
            exists = True
        parent = row["parent_department_id"]
        if parent:
            children.setdefault(parent, []).append(row["department_id"])
    if not exists:
        raise PayrollError(
            ErrorCode.NOT_FOUND,
            f"部门 {root_dept_id} 不存在。",
            {"department_id": root_dept_id},
        )
    result = {root_dept_id}
    queue = [root_dept_id]
    while queue:
        curr = queue.pop(0)
        for child in children.get(curr, []):
            if child not in result:
                result.add(child)
                queue.append(child)
    return frozenset(result)
