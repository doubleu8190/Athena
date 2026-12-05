"""认证请求与响应 DTO 模型（对应 AuthModels.java）。"""

from __future__ import annotations

from datetime import datetime

from pydantic import BaseModel, Field


class LoginRequest(BaseModel):
    email: str = Field(min_length=3, max_length=255)
    password: str = Field(min_length=1, max_length=256)
    remember_me: bool = False


class UpdateMeRequest(BaseModel):
    display_name: str | None = Field(default=None, max_length=120)


class ChangePasswordRequest(BaseModel):
    current_password: str = Field(min_length=1, max_length=256)
    new_password: str = Field(min_length=12, max_length=256)


class MockLoginRequest(BaseModel):
    user_id: str = Field(min_length=1, max_length=64)


class UserDepartmentItem(BaseModel):
    """用户所属部门摘要（与前端 schema.d.ts 对齐）。"""

    id: str
    name: str
    path: str = ""
    is_primary: bool = False


class UserResponse(BaseModel):
    id: str
    email: str
    display_name: str
    status: str
    role: str
    auth_provider: str
    employee_no: str | None = None
    avatar_url: str | None = None
    job_title: str | None = None
    departments: list[UserDepartmentItem] = Field(default_factory=list)
    managed_department_ids: list[str] = Field(default_factory=list)
    created_at: datetime
    updated_at: datetime


class AuthProvidersResponse(BaseModel):
    local_login_enabled: bool = True
    feishu_enabled: bool = False
    mock_enabled: bool = False


class MockUserItem(BaseModel):
    id: str
    email: str
    display_name: str
    role: str
    employee_no: str | None = None
    avatar_url: str | None = None
    job_title: str | None = None
    departments: list[UserDepartmentItem] = Field(default_factory=list)
    managed_department_ids: list[str] = Field(default_factory=list)


class MockUserListResponse(BaseModel):
    items: list[MockUserItem]
