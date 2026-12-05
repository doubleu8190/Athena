"""子智能体业务服务（对应 SubagentService.java）。"""

from __future__ import annotations

from access.model.access_models import ResourceAccessTarget
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from access.service.access_policy_service import AccessPolicyService
from config.time_config import TimeConfig
from security.model.auth_context import AuthContext
from security.model.user_role import UserRole
from tool.service.tool_governance_service import ToolGovernanceService
from web.domain_exception import DomainException

from common.ids import Ids
from subagent.entity.subagent_entity import SubagentEntity
from subagent.model.subagent_models import (
    AvailableToolGroupResponse,
    AvailableToolItemResponse,
    CreateSubagentRequest,
    SubagentAvailableToolsResponse,
    SubagentListResponse,
    SubagentResponse,
    UpdateSubagentRequest,
)
from subagent.repository.subagent_repository import SubagentRepository

_FORBIDDEN_SUBAGENT_TOOL_IDS = frozenset(
    {
        "builtin_dispatch_subagent",
        "dispatch_subagent",
        "builtin_dispatch_subagents",
        "dispatch_subagents",
    }
)


class SubagentService:
    def __init__(
        self,
        subagent_repository: SubagentRepository,
        access_policy: AccessPolicyService,
        tool_governance_service: ToolGovernanceService | None = None,
    ) -> None:
        self._repository = subagent_repository
        self._access_policy = access_policy
        self._tool_governance_service = tool_governance_service

    async def create_subagent(
        self, ctx: AuthContext, req: CreateSubagentRequest
    ) -> SubagentResponse:
        self._require_admin(ctx)
        self._validate_allowed_tools(req.allowed_tool_ids)
        scope = self._parse_scope(req.visibility_scope)
        await self._access_policy.require_manage_scope(ctx.user.id, scope, req.owner_department_id)
        now = TimeConfig.utc_now()
        entity = SubagentEntity(
            id=Ids.new_id("sub"),
            slug=req.slug.strip(),
            name=req.name.strip(),
            description=req.description.strip(),
            system_prompt=req.system_prompt.strip(),
            model_profile_id=req.model_profile_id,
            allowed_tool_ids=list(req.allowed_tool_ids),
            allowed_skill_ids=list(req.allowed_skill_ids),
            max_rounds=req.max_llm_requests if req.max_llm_requests is not None else req.max_rounds,
            enabled=req.enabled,
            visibility_scope=scope.value,
            owner_id=ctx.user.id,
            owner_department_id=req.owner_department_id,
            created_at=now,
            updated_at=now,
        )
        await self._repository.insert(entity)
        return self._to_response(entity)

    async def list_subagents(
        self,
        ctx: AuthContext,
        *,
        offset: int = 0,
        limit: int = 20,
        enabled: bool | None = None,
    ) -> SubagentListResponse:
        self._require_admin(ctx)
        rows = await self._repository.list_active()
        visible: list[SubagentEntity] = []
        for r in rows:
            if enabled is not None and r.enabled != enabled:
                continue
            if await self._access_policy.can_read(ctx.user.id, self._access_target(r)):
                visible.append(r)
        total = len(visible)
        paged = visible[offset : offset + limit]
        return SubagentListResponse(
            items=[self._to_response(r) for r in paged],
            total=total,
            offset=offset,
            limit=limit,
        )

    async def list_available_tools(self, ctx: AuthContext) -> SubagentAvailableToolsResponse:
        """管理员：汇总子智能体可绑定的可用工具目录（按内置与 MCP 分组，排除自派发工具）。"""
        self._require_admin(ctx)
        if self._tool_governance_service is None:
            return SubagentAvailableToolsResponse(groups=[])
        catalog = await self._tool_governance_service.list_visible_tools(
            ctx, page=1, page_size=1000
        )
        builtin_items: list[AvailableToolItemResponse] = []
        mcp_items: list[AvailableToolItemResponse] = []
        for tool in catalog.items:
            if tool.tool_id in _FORBIDDEN_SUBAGENT_TOOL_IDS:
                continue
            item = AvailableToolItemResponse(
                tool_id=tool.tool_id,
                name=tool.display_name or tool.model_name,
                description=tool.description,
                source_type=tool.tool_kind,
                requires_approval=tool.requires_approval,
            )
            if tool.tool_kind == "builtin":
                builtin_items.append(item)
            else:
                mcp_items.append(item)
        groups: list[AvailableToolGroupResponse] = []
        if builtin_items:
            groups.append(
                AvailableToolGroupResponse(
                    group_key="builtin", label="内置工具", items=builtin_items
                )
            )
        if mcp_items:
            groups.append(
                AvailableToolGroupResponse(group_key="mcp", label="MCP 工具", items=mcp_items)
            )
        return SubagentAvailableToolsResponse(groups=groups)

    async def get_subagent(self, ctx: AuthContext, subagent_id: str) -> SubagentResponse:
        """管理员：获取单个子智能体详情。"""
        self._require_admin(ctx)
        entity = await self._require_active_subagent(subagent_id)
        if not await self._access_policy.can_read(ctx.user.id, self._access_target(entity)):
            raise DomainException(403, "permission_denied")
        return self._to_response(entity)

    async def update_subagent(
        self, ctx: AuthContext, subagent_id: str, req: UpdateSubagentRequest
    ) -> SubagentResponse:
        self._require_admin(ctx)
        entity = await self._require_manageable_subagent(ctx, subagent_id)
        fields = req.model_fields_set
        if "name" in fields and req.name is not None:
            entity.name = req.name.strip()
        if "description" in fields and req.description is not None:
            entity.description = req.description.strip()
        if "system_prompt" in fields and req.system_prompt is not None:
            entity.system_prompt = req.system_prompt.strip()
        if "model_profile_id" in fields:
            entity.model_profile_id = req.model_profile_id
        if "allowed_tool_ids" in fields and req.allowed_tool_ids is not None:
            self._validate_allowed_tools(req.allowed_tool_ids)
            entity.allowed_tool_ids = list(req.allowed_tool_ids)
        if "allowed_skill_ids" in fields and req.allowed_skill_ids is not None:
            entity.allowed_skill_ids = list(req.allowed_skill_ids)
        if "max_rounds" in fields and req.max_rounds is not None:
            entity.max_rounds = req.max_rounds
        if "max_llm_requests" in fields and req.max_llm_requests is not None:
            entity.max_rounds = req.max_llm_requests
        if "slug" in fields and req.slug is not None:
            entity.slug = req.slug.strip()
        if "visibility_scope" in fields and req.visibility_scope is not None:
            new_scope = self._parse_scope(req.visibility_scope)
            dept_id = (
                req.owner_department_id
                if "owner_department_id" in fields
                else entity.owner_department_id
            )
            await self._access_policy.require_manage_scope(ctx.user.id, new_scope, dept_id)
            entity.visibility_scope = new_scope.value
            entity.owner_department_id = dept_id
        if "enabled" in fields and req.enabled is not None:
            entity.enabled = req.enabled
        entity.updated_at = TimeConfig.utc_now()
        await self._repository.update_entity(entity)
        return self._to_response(entity)

    async def set_subagent_enabled(
        self, ctx: AuthContext, subagent_id: str, enabled: bool
    ) -> SubagentResponse:
        """管理员：启停指定子智能体。"""
        self._require_admin(ctx)
        entity = await self._require_manageable_subagent(ctx, subagent_id)
        entity.enabled = enabled
        entity.updated_at = TimeConfig.utc_now()
        await self._repository.update_entity(entity)
        return self._to_response(entity)

    async def delete_subagent(self, ctx: AuthContext, subagent_id: str) -> None:
        self._require_admin(ctx)
        await self._require_manageable_subagent(ctx, subagent_id)
        await self._repository.soft_delete(subagent_id, TimeConfig.utc_now())

    async def _require_active_subagent(self, subagent_id: str) -> SubagentEntity:
        entity = await self._repository.select_by_id(subagent_id)
        if entity is None or entity.deleted_time is not None:
            raise DomainException(404, "subagent_not_found")
        return entity

    async def _require_manageable_subagent(
        self, ctx: AuthContext, subagent_id: str
    ) -> SubagentEntity:
        entity = await self._require_active_subagent(subagent_id)
        if not await self._access_policy.can_manage(ctx.user.id, self._access_target(entity)):
            raise DomainException(403, "permission_denied")
        return entity

    @staticmethod
    def _access_target(entity: SubagentEntity) -> ResourceAccessTarget:
        return ResourceAccessTarget(
            resource_type=ResourceType.SUBAGENT,
            resource_id=entity.id,
            visibility_scope=VisibilityScope(entity.visibility_scope),
            owner_id=entity.owner_id,
            owner_department_id=entity.owner_department_id,
        )

    @staticmethod
    def _require_admin(ctx: AuthContext) -> None:
        if ctx.user.role not in {UserRole.SUPER_ADMIN, UserRole.DEPT_ADMIN}:
            raise DomainException(403, "admin_required")

    @staticmethod
    def _parse_scope(raw_scope: str) -> VisibilityScope:
        try:
            return VisibilityScope(raw_scope)
        except ValueError as exc:
            raise DomainException(422, "subagent_request_invalid") from exc

    @staticmethod
    def _validate_allowed_tools(tool_ids: list[str]) -> None:
        if any(tid in _FORBIDDEN_SUBAGENT_TOOL_IDS for tid in tool_ids):
            raise DomainException(422, "subagent_forbidden_tool")

    @staticmethod
    def _to_response(entity: SubagentEntity) -> SubagentResponse:
        return SubagentResponse(
            id=entity.id,
            slug=entity.slug,
            name=entity.name,
            description=entity.description,
            system_prompt=entity.system_prompt,
            model_profile_id=entity.model_profile_id,
            allowed_tool_ids=list(entity.allowed_tool_ids or []),
            allowed_skill_ids=list(entity.allowed_skill_ids or []),
            max_rounds=entity.max_rounds,
            max_llm_requests=entity.max_rounds,
            timeout_seconds=None,
            enabled=entity.enabled,
            visibility_scope=entity.visibility_scope,
            owner_department_id=entity.owner_department_id,
            visibility_grants=[],
            version=1,
            created_by=entity.owner_id,
            created_at=entity.created_at,
            updated_at=entity.updated_at,
        )
