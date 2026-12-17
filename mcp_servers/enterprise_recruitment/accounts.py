"""角色测试账号：为基线中的每个 RBAC 角色提供一个可独立绑定的账号。"""

from __future__ import annotations

import json
from dataclasses import asdict, dataclass
from typing import Any

from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError


@dataclass(frozen=True)
class RoleAccount:
    employee_id: str
    role: str
    name: str
    email: str
    department_id: str
    job_title: str
    level: str
    managed_department_ids: tuple[str, ...]


ROLE_ACCOUNTS: tuple[RoleAccount, ...] = (
    RoleAccount(
        "U9001", "HR_RECRUITER", "招聘专员角色账号", "u9001@role-accounts.athena.test",
        "DEPT_HR_TA", "角色账号-招聘专员", "P6", (),
    ),
    RoleAccount(
        "U9002", "HR_LEAD", "招聘负责人角色账号", "u9002@role-accounts.athena.test",
        "DEPT_HR_TA", "角色账号-招聘负责人", "M2", ("DEPT_HR_TA",),
    ),
    RoleAccount(
        "U9003", "HRD", "人力资源总监角色账号", "u9003@role-accounts.athena.test",
        "DEPT_HR", "角色账号-人力资源总监", "M3", ("DEPT_HR",),
    ),
    RoleAccount(
        "U9004", "HIRING_MANAGER", "用人主管角色账号", "u9004@role-accounts.athena.test",
        "DEPT_RD_PLAT", "角色账号-基础平台主管", "M2", ("DEPT_RD_PLAT",),
    ),
    RoleAccount(
        "U9005", "INTERVIEWER", "面试官角色账号", "u9005@role-accounts.athena.test",
        "DEPT_RD_PLAT", "角色账号-技术面试官", "P7", (),
    ),
    RoleAccount(
        "U9006", "DEPT_VP", "部门 VP 角色账号", "u9006@role-accounts.athena.test",
        "DEPT_RD", "角色账号-研发副总裁", "M3", ("DEPT_RD",),
    ),
    RoleAccount(
        "U9007", "APPROVER", "审批人角色账号", "u9007@role-accounts.athena.test",
        "DEPT_HR", "角色账号-审批人", "M2", (),
    ),
    RoleAccount(
        "U9008", "COMP_LEAD", "薪酬负责人角色账号", "u9008@role-accounts.athena.test",
        "DEPT_HR_COMP", "角色账号-薪酬绩效负责人", "M2", ("DEPT_HR_COMP",),
    ),
    RoleAccount(
        "U9009", "CFO", "财务负责人角色账号", "u9009@role-accounts.athena.test",
        "DEPT_EXEC", "角色账号-首席财务官", "M3", ("DEPT_EXEC",),
    ),
    RoleAccount(
        "U9010", "VENDOR_OPS", "供应商运营角色账号", "u9010@role-accounts.athena.test",
        "DEPT_HR_OPS", "角色账号-招聘运营与供应商管理员", "P6", (),
    ),
    RoleAccount(
        "U9011", "CAMPUS_OPS", "校招运营角色账号", "u9011@role-accounts.athena.test",
        "DEPT_HR_CAMPUS", "角色账号-校招运营专员", "P6", (),
    ),
    RoleAccount(
        "U9012", "ANALYST", "数据分析师角色账号", "u9012@role-accounts.athena.test",
        "DEPT_HR_OPS", "角色账号-招聘数据分析师", "P6", (),
    ),
    RoleAccount(
        "U9013", "EXECUTIVE", "集团高管角色账号", "u9013@role-accounts.athena.test",
        "DEPT_EXEC", "角色账号-集团高管", "M3", ("DEPT_EXEC",),
    ),
    RoleAccount(
        "U9014", "EMPLOYEE", "普通员工角色账号", "u9014@role-accounts.athena.test",
        "DEPT_RD_PLAT", "角色账号-普通员工", "P6", (),
    ),
)


def _account_view(account: RoleAccount) -> dict[str, Any]:
    view = asdict(account)
    view["managed_department_ids"] = list(account.managed_department_ids)
    view["roles"] = [account.role]
    return view


def provision_role_accounts(db: RecruitmentDB) -> dict[str, Any]:
    """幂等写入所有角色账号，已存在账号恢复为在职并覆盖为当前角色配置。"""

    created_ids: list[str] = []
    existing_ids: list[str] = []
    with db.write_transaction() as conn:
        for account in ROLE_ACCOUNTS:
            existing = conn.execute(
                "SELECT employee_id FROM employees WHERE employee_id = ?",
                (account.employee_id,),
            ).fetchone()
            email_owner = conn.execute(
                "SELECT employee_id FROM employees WHERE email = ?",
                (account.email,),
            ).fetchone()
            if email_owner is not None and email_owner["employee_id"] != account.employee_id:
                raise RecruitmentError(
                    ErrorCode.INVALID_PARAMETER,
                    f"角色账号邮箱 {account.email} 已被员工 {email_owner['employee_id']} 占用。",
                )
            values = (
                account.name,
                account.email,
                account.department_id,
                account.job_title,
                account.level,
                json.dumps([account.role], ensure_ascii=False),
                json.dumps(list(account.managed_department_ids), ensure_ascii=False),
                "上海",
                "ACTIVE",
                json.dumps([], ensure_ascii=False),
                account.employee_id,
            )
            if existing is None:
                conn.execute(
                    "INSERT INTO employees "
                    "(name, email, department_id, job_title, level, roles_json, "
                    "managed_department_ids_json, city, employment_status, prior_companies_json, employee_id) "
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    values,
                )
                created_ids.append(account.employee_id)
            else:
                conn.execute(
                    "UPDATE employees SET name = ?, email = ?, department_id = ?, job_title = ?, level = ?, "
                    "roles_json = ?, managed_department_ids_json = ?, city = ?, employment_status = ?, "
                    "prior_companies_json = ? WHERE employee_id = ?",
                    values,
                )
                existing_ids.append(account.employee_id)
            db.append_audit_log(
                conn,
                profile="admin",
                operator_id="SYSTEM",
                tool_name="provision_role_accounts",
                entity_type="employee",
                entity_id=account.employee_id,
                action="CREATE_ROLE_ACCOUNT" if existing is None else "SYNC_ROLE_ACCOUNT",
                after_state=account.role,
                detail={"role": account.role},
            )
    return {
        "ok": True,
        "account_count": len(ROLE_ACCOUNTS),
        "created_count": len(created_ids),
        "existing_count": len(existing_ids),
        "created_employee_ids": created_ids,
        "existing_employee_ids": existing_ids,
        "accounts": [_account_view(account) for account in ROLE_ACCOUNTS],
    }


def list_role_accounts(db: RecruitmentDB) -> dict[str, Any]:
    """查询当前状态库中已创建的角色账号及其在职状态。"""

    ids = [account.employee_id for account in ROLE_ACCOUNTS]
    placeholders = ",".join("?" for _ in ids)
    with db.read_connection() as conn:
        rows = conn.execute(
            f"SELECT employee_id, name, email, department_id, job_title, level, roles_json, "
            f"managed_department_ids_json, employment_status "
            f"FROM employees WHERE employee_id IN ({placeholders}) ORDER BY employee_id ASC",
            ids,
        ).fetchall()
    accounts = []
    for row in rows:
        account = dict(row)
        account["roles"] = json.loads(account.pop("roles_json"))
        account["managed_department_ids"] = json.loads(account.pop("managed_department_ids_json"))
        accounts.append(account)
    return {"ok": True, "account_count": len(accounts), "accounts": accounts}
