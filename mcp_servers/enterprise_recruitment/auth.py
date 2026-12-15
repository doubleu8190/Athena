"""身份鉴权、RBAC/ABAC 行级权限校验、职责分离（SoD）与字段脱敏投影层。"""

from __future__ import annotations

import json
import sqlite3
from dataclasses import dataclass
from typing import Any

from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError


@dataclass(frozen=True)
class OperatorContext:
    """经过校验的操作人运行时上下文。"""

    employee_id: str
    name: str
    email: str
    department_id: str
    job_title: str
    level: str
    roles: frozenset[str]
    managed_department_ids: frozenset[str]
    city: str
    prior_companies: frozenset[str]


def authenticate_operator(
    conn: sqlite3.Connection,
    *,
    operator_id: str,
    allowed_roles: set[str] | frozenset[str] | tuple[str, ...],
    bound_operator: str | None = None,
) -> OperatorContext:
    """执行操作者硬绑定校验、在职校验与 RBAC 角色校验。"""
    op_id = (operator_id or "").strip()
    if not op_id:
        raise RecruitmentError(
            ErrorCode.INVALID_PARAMETER,
            "operator_id 不能为空。",
            {"field": "operator_id"},
        )

    if bound_operator and op_id != bound_operator:
        raise RecruitmentError(
            ErrorCode.OPERATOR_MISMATCH,
            f"当前 MCP 实例已绑定操作人 {bound_operator}，拒绝使用 {op_id} 调用。",
            {"bound_operator": bound_operator, "provided_operator": op_id},
        )

    row = conn.execute(
        "SELECT * FROM employees WHERE employee_id = ?",
        (op_id,),
    ).fetchone()
    if row is None:
        raise RecruitmentError(
            ErrorCode.OPERATOR_NOT_FOUND,
            f"员工工号 {op_id} 不存在。",
            {"operator_id": op_id},
        )
    if row["employment_status"] != "ACTIVE":
        raise RecruitmentError(
            ErrorCode.OPERATOR_INACTIVE,
            f"员工 {op_id} 当前状态为 {row['employment_status']}，无权操作。",
            {"operator_id": op_id, "employment_status": row["employment_status"]},
        )

    roles = frozenset(json.loads(row["roles_json"]))
    allowed_set = frozenset(allowed_roles)
    if allowed_set and roles.isdisjoint(allowed_set):
        raise RecruitmentError(
            ErrorCode.PERMISSION_DENIED,
            f"员工 {op_id}（角色 {sorted(roles)}）无权执行此操作，所需角色：{sorted(allowed_set)}。",
            {
                "operator_id": op_id,
                "operator_roles": sorted(roles),
                "required_roles": sorted(allowed_set),
            },
        )

    managed = frozenset(json.loads(row["managed_department_ids_json"]))
    prior = frozenset(json.loads(row["prior_companies_json"]))
    return OperatorContext(
        employee_id=row["employee_id"],
        name=row["name"],
        email=row["email"],
        department_id=row["department_id"],
        job_title=row["job_title"],
        level=row["level"],
        roles=roles,
        managed_department_ids=managed,
        city=row["city"],
        prior_companies=prior,
    )


def get_subtree_department_ids(
    conn: sqlite3.Connection, root_dept_ids: frozenset[str]
) -> frozenset[str]:
    """展开部门树，获取给定部门集合及其全部下属二级部门 ID。"""
    if not root_dept_ids:
        return frozenset()
    all_depts = conn.execute(
        "SELECT department_id, parent_department_id FROM departments"
    ).fetchall()
    children_map: dict[str, list[str]] = {}
    for row in all_depts:
        parent = row["parent_department_id"]
        if parent:
            children_map.setdefault(parent, []).append(row["department_id"])

    result = set(root_dept_ids)
    queue = list(root_dept_ids)
    while queue:
        curr = queue.pop(0)
        for child in children_map.get(curr, []):
            if child not in result:
                result.add(child)
                queue.append(child)
    return frozenset(result)


def assert_department_scope(
    conn: sqlite3.Connection,
    operator: OperatorContext,
    target_department_id: str,
) -> None:
    """ABAC 校验：确保用人主管仅可访问本人管辖部门及其子部门。"""
    if "HR_LEAD" in operator.roles or "HRD" in operator.roles or "CFO" in operator.roles:
        return
    allowed_depts = get_subtree_department_ids(conn, operator.managed_department_ids)
    if target_department_id not in allowed_depts:
        raise RecruitmentError(
            ErrorCode.DEPARTMENT_SCOPE_DENIED,
            f"操作人 {operator.employee_id} 无权访问部门 {target_department_id} 的招聘数据。",
            {
                "operator_id": operator.employee_id,
                "target_department_id": target_department_id,
                "managed_departments": sorted(allowed_depts),
            },
        )


def assert_sod_for_approval(
    conn: sqlite3.Connection,
    *,
    approval_id: str,
    requester_id: str,
    operator_id: str,
) -> None:
    """职责分离（SoD）校验：提交人不得自审，且同一员工不可跨节点重复审批同一审批单。"""
    if operator_id == requester_id:
        raise RecruitmentError(
            ErrorCode.SOD_VIOLATION,
            f"职责分离拦截：审批单 {approval_id} 的发起人 {requester_id} 不得审批自己的申请。",
            {"approval_id": approval_id, "operator_id": operator_id, "requester_id": requester_id},
        )

    prior_row = conn.execute(
        "SELECT step_no FROM approval_nodes "
        "WHERE approval_id = ? AND decided_by = ? AND decision = 'APPROVED' LIMIT 1",
        (approval_id, operator_id),
    ).fetchone()
    if prior_row is not None:
        raise RecruitmentError(
            ErrorCode.SOD_VIOLATION,
            f"职责分离拦截：员工 {operator_id} 已在审批单 {approval_id} 第 {prior_row['step_no']} 步放行，不可重复审批。",
            {
                "approval_id": approval_id,
                "operator_id": operator_id,
                "previous_step_no": prior_row["step_no"],
            },
        )


def mask_phone(phone: str | None) -> str | None:
    """手机号中间四位脱敏（138****1234）。"""
    if not phone:
        return phone
    if len(phone) >= 7:
        return f"{phone[:3]}****{phone[-4:]}"
    return "****"


def mask_email(email: str | None) -> str | None:
    """邮箱本地部分脱敏（z***@example.com）。"""
    if not email or "@" not in email:
        return "****"
    local, domain = email.split("@", 1)
    prefix = local[:1] if local else "*"
    return f"{prefix}***@{domain}"


def project_candidate(
    candidate_row: sqlite3.Row | dict[str, Any],
    *,
    viewer_role: str,
    allow_hm_salary: bool = False,
) -> dict[str, Any]:
    """按调用方视图对候选人字段执行脱敏与投影。

    viewer_role: 'recruiter' | 'approver' | 'vendor_ops' | 'hiring_manager' | 'interviewer' | 'analytics'
    """
    c = dict(candidate_row)
    skills = json.loads(c["skills_json"]) if isinstance(c.get("skills_json"), str) else c.get("skills", [])
    base: dict[str, Any] = {
        "candidate_id": c["candidate_id"],
        "name": c["name"],
        "city": c["city"],
        "years_experience": c["years_experience"],
        "education_degree": c["education_degree"],
        "school": c["school"],
        "current_company": c["current_company"],
        "current_title": c["current_title"],
        "skills": skills,
        "resume_summary": c["resume_summary"],
        "is_campus_grad": bool(c["is_campus_grad"]),
        "graduation_year": c["graduation_year"],
    }

    if viewer_role in ("recruiter", "approver", "vendor_ops"):
        base.update(
            {
                "phone": c["phone"],
                "email": c["email"],
                "id_card_last4": c["id_card_last4"],
                "current_salary_monthly_cny": c["current_salary_monthly_cny"],
                "expected_salary_monthly_cny": c["expected_salary_monthly_cny"],
                "bgc_consent_signed": bool(c["bgc_consent_signed"]),
                "bgc_consent_signed_at": c["bgc_consent_signed_at"],
            }
        )
    elif viewer_role == "hiring_manager":
        base.update(
            {
                "phone": mask_phone(c["phone"]),
                "email": c["email"],
                "id_card_last4": None,
            }
        )
        if allow_hm_salary:
            base["current_salary_monthly_cny"] = c["current_salary_monthly_cny"]
            base["expected_salary_monthly_cny"] = c["expected_salary_monthly_cny"]
    elif viewer_role == "interviewer":
        base.update(
            {
                "phone": mask_phone(c["phone"]),
                "email": mask_email(c["email"]),
            }
        )
    else:
        # analytics: 仅脱敏 ID 与基本画像
        base = {
            "candidate_id": c["candidate_id"],
            "city": c["city"],
            "years_experience": c["years_experience"],
            "education_degree": c["education_degree"],
            "is_campus_grad": bool(c["is_campus_grad"]),
        }
    return base


def project_bgc(
    bgc_row: sqlite3.Row | dict[str, Any] | None,
    *,
    viewer_role: str,
) -> dict[str, Any] | None:
    """按角色投影背调信息：recruiter/hiring_manager 仅见灯号与摘要，vendor_ops/approver 见分项详情。"""
    if bgc_row is None:
        return None
    if viewer_role == "interviewer":
        return None
    b = dict(bgc_row)
    summary: dict[str, Any] = {
        "bgc_id": b["bgc_id"],
        "vendor_name": b["vendor_name"],
        "package_level": b["package_level"],
        "status": b["status"],
        "waiver_approval_id": b["waiver_approval_id"],
        "initiated_at": b["initiated_at"],
        "completed_at": b["completed_at"],
    }
    if viewer_role in ("vendor_ops", "approver"):
        summary["items"] = json.loads(b["items_json"]) if isinstance(b["items_json"], str) else b["items_json"]
        summary["risk_summary"] = b["risk_summary"]
    elif viewer_role == "recruiter":
        summary["risk_summary"] = b["risk_summary"]
    return summary
