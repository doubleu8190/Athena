"""企业组织架构、飞书通讯录同步与 Mock 种子模块（对应 com.athena.org.*）。"""

from org.client.feishu_client import FeishuClient
from org.controller.org_controller import build_org_router
from org.entity.department_entity import DepartmentEntity
from org.entity.dept_admin_scope_entity import DeptAdminScopeEntity
from org.entity.user_department_entity import UserDepartmentEntity
from org.entity.user_entity import UserEntity
from org.repository.department_repository import DepartmentRepository
from org.repository.dept_admin_scope_repository import DeptAdminScopeRepository
from org.repository.user_department_repository import UserDepartmentRepository
from org.repository.user_repository import UserRepository
from org.service.mock_org_seeder import MockOrgSeeder
from org.service.org_service import OrgService

__all__ = [
    "DepartmentEntity",
    "DepartmentRepository",
    "DeptAdminScopeEntity",
    "DeptAdminScopeRepository",
    "FeishuClient",
    "MockOrgSeeder",
    "OrgService",
    "UserDepartmentEntity",
    "UserDepartmentRepository",
    "UserEntity",
    "UserRepository",
    "build_org_router",
]
