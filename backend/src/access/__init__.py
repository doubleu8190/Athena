"""资源可见性授权与统一权限评估模块（对应 com.athena.access.*）。"""

from access.entity.resource_visibility_grant_entity import ResourceVisibilityGrantEntity
from access.mapper.resource_visibility_grant_mapper import ResourceVisibilityGrantMapper
from access.model.access_models import (
    ResourceAccessTarget,
    UserAccessSnapshot,
    VisibilityGrantInput,
    VisibilityGrantResponse,
)
from access.model.grant_target_type import GrantTargetType
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from access.service.access_policy_evaluator import AccessPolicyEvaluator
from access.service.access_policy_service import AccessPolicyService

__all__ = [
    "AccessPolicyEvaluator",
    "AccessPolicyService",
    "GrantTargetType",
    "ResourceAccessTarget",
    "ResourceType",
    "ResourceVisibilityGrantEntity",
    "ResourceVisibilityGrantMapper",
    "UserAccessSnapshot",
    "VisibilityGrantInput",
    "VisibilityGrantResponse",
    "VisibilityScope",
]
