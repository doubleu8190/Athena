"""权限评估与授权 DTO 模型（对应 AccessModels.java）。"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime

from pydantic import BaseModel
from security.model.user_role import UserRole

from access.model.grant_target_type import GrantTargetType
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope


class VisibilityGrantInput(BaseModel):
    target_type: GrantTargetType
    target_id: str
    include_subdepartments: bool = True


class VisibilityGrantResponse(BaseModel):
    id: str
    target_type: str
    target_id: str
    include_subdepartments: bool
    created_at: datetime


@dataclass(frozen=True, slots=True)
class ResourceAccessTarget:
    resource_type: ResourceType
    resource_id: str
    visibility_scope: VisibilityScope
    owner_id: str | None = None
    owner_department_id: str | None = None


@dataclass(frozen=True, slots=True)
class UserAccessSnapshot:
    user_id: str
    role: UserRole
    is_active: bool
    department_ids: frozenset[str] = field(default_factory=frozenset)
    ancestor_department_ids: frozenset[str] = field(default_factory=frozenset)
    managed_department_ids: frozenset[str] = field(default_factory=frozenset)
