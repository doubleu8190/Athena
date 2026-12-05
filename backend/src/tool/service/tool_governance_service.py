"""工具目录治理服务（对应 ToolGovernanceService.java）。"""

from __future__ import annotations

from config.time_config import TimeConfig
from mcp.entity.mcp_tool_entity import McpToolEntity
from mcp.repository.mcp_tool_repository import McpToolRepository
from mcp.service.mcp_service import McpService
from sandbox.sandbox_models import SandboxModels
from sandbox.sandbox_tool_executor import SandboxToolExecutor
from security.model.auth_context import AuthContext
from security.model.user_role import UserRole
from web.domain_exception import DomainException

from tool.model.tool_models import (
    AdminToolBatchApprovalResponse,
    AdminToolListResponse,
    AdminToolResponse,
    ToolBatchApprovalRequest,
    ToolCatalogResponse,
    ToolDescriptorResponse,
    ToolMetadataPatchRequest,
)
from tool.runtime.mcp_identity_argument_binder import McpIdentityArgumentBinder


class ToolGovernanceService:
    """汇总当前用户可见的内置工具与 MCP 工具目录，并提供管理员治理能力。"""

    def __init__(
        self,
        mcp_service: McpService,
        identity_binder: McpIdentityArgumentBinder,
        sandbox_tool_executor: SandboxToolExecutor | None = None,
        tool_repository: McpToolRepository | None = None,
    ) -> None:
        self._mcp_service = mcp_service
        self._identity_binder = identity_binder
        self._sandbox_tool_executor = sandbox_tool_executor
        self._tool_repository = tool_repository

    async def list_visible_tools(
        self, ctx: AuthContext, *, page: int = 1, page_size: int = 200
    ) -> ToolCatalogResponse:
        items = self._builtin_public_tools()
        servers = await self._mcp_service.list_servers(ctx, page=1, page_size=1000)
        for server in servers.items:
            if not server.enabled:
                continue
            for tool in server.tools:
                if not tool.enabled:
                    continue
                items.append(
                    ToolDescriptorResponse(
                        tool_id=tool.id,
                        model_name=tool.remote_name,
                        tool_kind="mcp",
                        display_name=tool.display_name or tool.remote_name,
                        description=tool.description or "",
                        input_schema=self._identity_binder.project_schema_for_model(
                            tool.input_schema
                        ),
                        requires_approval=tool.requires_approval,
                    )
                )
        total = len(items)
        start = max(page - 1, 0) * page_size
        return ToolCatalogResponse(
            items=items[start : start + page_size],
            total=total,
            page=page,
            page_size=page_size,
        )

    async def get_public_tool(self, ctx: AuthContext, tool_id: str) -> ToolDescriptorResponse:
        catalog = await self.list_visible_tools(ctx, page=1, page_size=1000)
        for item in catalog.items:
            if item.tool_id == tool_id:
                return item
        raise DomainException(404, "tool_not_found")

    async def list_admin_tools(
        self, ctx: AuthContext, *, page: int = 1, page_size: int = 20
    ) -> AdminToolListResponse:
        """管理员：分页列出全部内置与 MCP 工具治理信息。"""
        self._require_admin(ctx)
        items = [self._builtin_to_admin(t) for t in self._builtin_public_tools()]
        if self._tool_repository is not None:
            mcp_tools = await self._tool_repository.list_all()
            items.extend(self._mcp_to_admin(t) for t in mcp_tools)
        else:
            servers = await self._mcp_service.list_servers(ctx, page=1, page_size=1000)
            for s in servers.items:
                for t in s.tools:
                    items.append(
                        AdminToolResponse(
                            tool_id=t.id,
                            model_name=t.remote_name,
                            tool_kind="mcp",
                            description=t.description or "",
                            input_schema=dict(t.input_schema),
                            server_id=t.server_id,
                            remote_name=t.remote_name,
                            requires_approval=t.requires_approval,
                            enabled=t.enabled,
                            display_name=t.display_name,
                            result_labels=dict(t.result_labels_json),
                        )
                    )
        total = len(items)
        start = max(page - 1, 0) * page_size
        return AdminToolListResponse(
            items=items[start : start + page_size],
            total=total,
            page=page,
            page_size=page_size,
        )

    async def get_admin_tool(self, ctx: AuthContext, tool_id: str) -> AdminToolResponse:
        """管理员：查询单个工具治理详情。"""
        self._require_admin(ctx)
        for builtin in self._builtin_public_tools():
            if builtin.tool_id == tool_id:
                return self._builtin_to_admin(builtin)
        if self._tool_repository is None:
            raise DomainException(404, "tool_not_found")
        entity = await self._tool_repository.select_by_id(tool_id)
        if entity is None:
            raise DomainException(404, "tool_not_found")
        return self._mcp_to_admin(entity)

    async def update_tool_metadata(
        self, ctx: AuthContext, tool_id: str, req: ToolMetadataPatchRequest
    ) -> AdminToolResponse:
        """管理员：局部更新单个 MCP 工具的审批开关与展示元信息。"""
        self._require_admin(ctx)
        if not req.model_fields_set:
            raise DomainException(422, "mcp_request_invalid")
        if any(b.tool_id == tool_id for b in self._builtin_public_tools()):
            raise DomainException(409, "builtin_tool_readonly")
        if self._tool_repository is None:
            raise DomainException(404, "tool_not_found")
        entity = await self._tool_repository.select_by_id(tool_id)
        if entity is None:
            raise DomainException(404, "tool_not_found")

        fields = req.model_fields_set
        if "requires_approval" in fields and req.requires_approval is not None:
            entity.requires_approval = req.requires_approval
        if "display_name" in fields:
            entity.display_name = req.display_name.strip() if req.display_name else None
        if "description" in fields:
            entity.description = req.description.strip() if req.description else None
        if "enabled" in fields and req.enabled is not None:
            entity.enabled = req.enabled
        if "result_labels" in fields and req.result_labels is not None:
            entity.result_labels_json = dict(req.result_labels)
        entity.updated_at = TimeConfig.utc_now()
        await self._tool_repository.update_entity(entity)
        return self._mcp_to_admin(entity)

    async def batch_update_tool_approval(
        self, ctx: AuthContext, req: ToolBatchApprovalRequest
    ) -> AdminToolBatchApprovalResponse:
        """管理员：单事务原子批量更新 MCP 工具审批开关，任一工具不存在则整批回滚。"""
        self._require_admin(ctx)
        if self._tool_repository is None:
            raise DomainException(404, "tool_not_found")
        deduped_ids = list(dict.fromkeys(req.tool_ids))
        updated = await self._tool_repository.batch_update_approval(
            deduped_ids, req.requires_approval, TimeConfig.utc_now()
        )
        if len(updated) != len(deduped_ids):
            raise DomainException(404, "tool_not_found")
        return AdminToolBatchApprovalResponse(
            updated_count=len(updated),
            items=[self._mcp_to_admin(t) for t in updated],
        )

    def _builtin_public_tools(self) -> list[ToolDescriptorResponse]:
        items: list[ToolDescriptorResponse] = [
            ToolDescriptorResponse(
                tool_id="builtin_knowledge_search",
                model_name="knowledge_search",
                tool_kind="builtin",
                display_name="知识库检索",
                description="检索当前用户可读的企业或项目知识库。",
            ),
            ToolDescriptorResponse(
                tool_id="builtin_save_user_memory",
                model_name="save_user_memory",
                tool_kind="builtin",
                display_name="保存用户记忆",
                description="保存用户明确要求记住的长期偏好或背景事实。",
            ),
        ]
        if self._sandbox_tool_executor is not None and self._sandbox_tool_executor.is_available:
            items.append(
                ToolDescriptorResponse(
                    tool_id=SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                    model_name=SandboxModels.SANDBOX_EXECUTE_MODEL_NAME,
                    tool_kind="builtin",
                    display_name="隔离沙盒代码执行",
                    description="在断网隔离容器中执行 Python/Bash/Node.js 脚本。",
                    requires_approval=True,
                )
            )
        return items

    @staticmethod
    def _require_admin(ctx: AuthContext) -> None:
        if ctx.user.role not in {UserRole.SUPER_ADMIN, UserRole.DEPT_ADMIN}:
            raise DomainException(403, "admin_required")

    @staticmethod
    def _builtin_to_admin(item: ToolDescriptorResponse) -> AdminToolResponse:
        return AdminToolResponse(
            tool_id=item.tool_id,
            model_name=item.model_name,
            tool_kind=item.tool_kind,
            description=item.description,
            input_schema=dict(item.input_schema),
            server_id=None,
            remote_name=None,
            requires_approval=item.requires_approval,
            enabled=True,
            display_name=item.display_name,
        )

    @staticmethod
    def _mcp_to_admin(entity: McpToolEntity) -> AdminToolResponse:
        return AdminToolResponse(
            tool_id=entity.id,
            model_name=entity.remote_name,
            tool_kind="mcp",
            description=entity.description or "",
            input_schema=dict(entity.input_schema or {}),
            server_id=entity.server_id,
            remote_name=entity.remote_name,
            requires_approval=entity.requires_approval,
            enabled=entity.enabled,
            display_name=entity.display_name,
            result_labels=dict(entity.result_labels_json or {}),
        )
