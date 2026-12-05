"""非生产本地 Mock 组织与典型角色账号幂等种子（对应 MockOrgSeeder.java）。"""

from __future__ import annotations

from config.athena_properties import AthenaProperties
from config.time_config import TimeConfig
from security.crypto.argon2_password_hasher import Argon2PasswordHasher

from org.entity.department_entity import DepartmentEntity
from org.entity.dept_admin_scope_entity import DeptAdminScopeEntity
from org.entity.user_department_entity import UserDepartmentEntity
from org.entity.user_entity import UserEntity
from org.repository.department_repository import DepartmentRepository
from org.repository.dept_admin_scope_repository import DeptAdminScopeRepository
from org.repository.user_department_repository import UserDepartmentRepository
from org.repository.user_repository import UserRepository


class MockOrgSeeder:
    """在非生产且 ATHENA_AUTH_MOCK_ENABLED=true 时幂等初始化 Mock 部门与角色账号。"""

    def __init__(
        self,
        properties: AthenaProperties,
        department_repository: DepartmentRepository,
        user_repository: UserRepository,
        user_department_repository: UserDepartmentRepository,
        dept_admin_scope_repository: DeptAdminScopeRepository,
        password_hasher: Argon2PasswordHasher,
    ) -> None:
        self._properties = properties
        self._department_repository = department_repository
        self._user_repository = user_repository
        self._user_department_repository = user_department_repository
        self._dept_admin_scope_repository = dept_admin_scope_repository
        self._password_hasher = password_hasher

    async def seed_if_enabled(self) -> None:
        if self._properties.is_production or not self._properties.auth_mock_enabled:
            return
        now = TimeConfig.utc_now()
        depts = [
            DepartmentEntity(
                id="dept_root",
                external_id="feishu_root",
                parent_id=None,
                name="Athena 集团",
                path="/dept_root",
                order_index=0,
                status="active",
                created_at=now,
                updated_at=now,
            ),
            DepartmentEntity(
                id="dept_hr",
                external_id="feishu_hr",
                parent_id="dept_root",
                name="人力资源部",
                path="/dept_root/dept_hr",
                order_index=1,
                status="active",
                created_at=now,
                updated_at=now,
            ),
            DepartmentEntity(
                id="dept_eng",
                external_id="feishu_eng",
                parent_id="dept_root",
                name="研发中心",
                path="/dept_root/dept_eng",
                order_index=2,
                status="active",
                created_at=now,
                updated_at=now,
            ),
        ]
        for dept in depts:
            await self._department_repository.upsert(dept)

        pw_hash = self._password_hasher.hash_password("AthenaMock123!")
        seed_users = [
            (
                "user_super_admin",
                "admin@athena.local",
                "系统管理员",
                "super_admin",
                "E0001",
                "dept_root",
            ),
            (
                "user_hr_admin",
                "hr.admin@athena.local",
                "HR 部门管理员",
                "dept_admin",
                "E1001",
                "dept_hr",
            ),
            ("user_eng_member", "dev@athena.local", "研发成员", "member", "E2001", "dept_eng"),
        ]
        for uid, email, name, role, emp_no, dept_id in seed_users:
            existing = await self._user_repository.select_by_id(uid)
            if existing is None:
                await self._user_repository.upsert(
                    UserEntity(
                        id=uid,
                        email=email,
                        password_hash=pw_hash,
                        display_name=name,
                        status="active",
                        role=role,
                        auth_provider="mock",
                        employee_no=emp_no,
                        created_at=now,
                        updated_at=now,
                    )
                )
            await self._user_department_repository.replace_for_user(
                uid, [UserDepartmentEntity(user_id=uid, department_id=dept_id, is_primary=True)]
            )
            if role == "dept_admin":
                await self._dept_admin_scope_repository.replace_for_user(
                    uid,
                    [
                        DeptAdminScopeEntity(
                            user_id=uid,
                            department_id=dept_id,
                            include_subdepartments=True,
                            granted_by="user_super_admin",
                            created_at=now,
                        )
                    ],
                )
