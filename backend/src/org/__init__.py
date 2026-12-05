"""企业组织架构、飞书通讯录同步与 Mock 种子模块（对应 com.athena.org.*）。"""

from org.client.feishu_client import FeishuClient
from org.controller.org_controller import build_org_router
from org.entity.department_entity import DepartmentEntity
from org.entity.dept_admin_scope_entity import DeptAdminScopeEntity
from org.entity.user_department_entity import UserDepartmentEntity
from org.entity.user_entity import UserEntity
from org.mapper.department_mapper import DepartmentMapper
from org.mapper.dept_admin_scope_mapper import DeptAdminScopeMapper
from org.mapper.user_department_mapper import UserDepartmentMapper
from org.mapper.user_mapper import UserMapper
from org.service.mock_org_seeder import MockOrgSeeder
from org.service.org_service import OrgService

__all__ = [
    "DepartmentEntity",
    "DepartmentMapper",
    "DeptAdminScopeEntity",
    "DeptAdminScopeMapper",
    "FeishuClient",
    "MockOrgSeeder",
    "OrgService",
    "UserDepartmentEntity",
    "UserDepartmentMapper",
    "UserEntity",
    "UserMapper",
    "build_org_router",
]
