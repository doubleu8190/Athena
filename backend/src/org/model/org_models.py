"""组织架构请求与响应模型（对应 OrgModels.java）。"""

from __future__ import annotations

from datetime import datetime

from pydantic import BaseModel, Field


class DepartmentResponse(BaseModel):
    id: str
    external_id: str | None = None
    parent_id: str | None = None
    name: str
    path: str
    order_index: int = 0
    status: str = "active"


class DepartmentListResponse(BaseModel):
    items: list[DepartmentResponse]


class DeptAdminScopeItem(BaseModel):
    department_id: str
    include_subdepartments: bool = True


class OrgUserResponse(BaseModel):
    id: str
    email: str
    display_name: str
    status: str
    role: str
    auth_provider: str
    employee_no: str | None = None
    avatar_url: str | None = None
    job_title: str | None = None
    department_ids: list[str] = Field(default_factory=list)
    admin_scopes: list[DeptAdminScopeItem] = Field(default_factory=list)
    created_at: datetime
    updated_at: datetime


class OrgUserListResponse(BaseModel):
    items: list[OrgUserResponse]


class UpdateUserRoleRequest(BaseModel):
    role: str
    admin_scopes: list[DeptAdminScopeItem] = Field(default_factory=list)


class UpdateUserStatusRequest(BaseModel):
    status: str


class FeishuSyncResponse(BaseModel):
    departments_synced: int
    users_synced: int
    synced_at: datetime
