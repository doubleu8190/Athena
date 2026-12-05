"""MCP Server 与工具目录管理服务（对应 McpService.java）。"""

from __future__ import annotations

from access.model.access_models import ResourceAccessTarget
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from access.service.access_policy_service import AccessPolicyService
from config.time_config import TimeConfig
from security.crypto.secret_cipher import SecretCipher
from security.model.auth_context import AuthContext
from web.domain_exception import DomainException

from common.ids import Ids
from common.secret_purpose import SecretPurpose
from mcp.client.mcp_transport_client import McpTransportClient
from mcp.entity.mcp_server_entity import McpServerEntity
from mcp.entity.mcp_tool_entity import McpToolEntity
from mcp.model.mcp_models import (
    CreateMcpServerRequest,
    McpSecretMetadataResponse,
    McpServerListResponse,
    McpServerResponse,
    McpServerToolItemResponse,
    McpServerToolListResponse,
    McpToolResponse,
    PatchMcpServerRequest,
    UpdateMcpServerRequest,
)
from mcp.repository.mcp_server_repository import McpServerRepository
from mcp.repository.mcp_tool_repository import McpToolRepository


class McpService:
    def __init__(
        self,
        server_repository: McpServerRepository,
        tool_repository: McpToolRepository,
        access_policy: AccessPolicyService,
        secret_cipher: SecretCipher | None = None,
        transport_client: McpTransportClient | None = None,
    ) -> None:
        self._server_repository = server_repository
        self._tool_repository = tool_repository
        self._access_policy = access_policy
        self._secret_cipher = secret_cipher
        self._transport_client = transport_client or McpTransportClient()

    async def create_server(
        self, ctx: AuthContext, req: CreateMcpServerRequest
    ) -> McpServerResponse:
        scope = self._parse_scope(req.visibility_scope)
        await self._access_policy.require_manage_scope(ctx.user.id, scope, req.owner_department_id)
        transport = self._normalize_transport(req.transport)
        endpoint_url = req.endpoint_url or req.url
        self._validate_transport_fields(transport, endpoint_url, req.command)

        now = TimeConfig.utc_now()
        server_id = Ids.new_id("mcps")
        ciphertext, nonce, key_version = self._seal_secrets(server_id, transport, req.secrets)
        entity = McpServerEntity(
            id=server_id,
            name=req.name.strip(),
            description=req.description.strip() if req.description else None,
            transport=transport,
            endpoint_url=endpoint_url,
            command=req.command,
            args=list(req.args),
            secret_ciphertext=ciphertext,
            secret_nonce=nonce,
            secret_key_version=key_version,
            config_version=1,
            enabled=req.enabled,
            visibility_scope=scope.value,
            owner_id=ctx.user.id,
            owner_department_id=req.owner_department_id,
            created_at=now,
            updated_at=now,
        )
        await self._server_repository.insert(entity)
        return await self._to_response(entity)

    async def list_servers(
        self, ctx: AuthContext, page: int = 1, page_size: int = 20
    ) -> McpServerListResponse:
        rows = await self._server_repository.list_active()
        visible_rows: list[McpServerEntity] = []
        for row in rows:
            if await self._access_policy.can_read(
                ctx.user.id,
                ResourceAccessTarget(
                    resource_type=ResourceType.MCP_SERVER,
                    resource_id=row.id,
                    visibility_scope=VisibilityScope(row.visibility_scope),
                    owner_id=row.owner_id,
                    owner_department_id=row.owner_department_id,
                ),
            ):
                visible_rows.append(row)
        total = len(visible_rows)
        start = max(page - 1, 0) * page_size
        paged_rows = visible_rows[start : start + page_size]
        items = [await self._to_response(row) for row in paged_rows]
        return McpServerListResponse(items=items, total=total, page=page, page_size=page_size)

    async def get_server(self, ctx: AuthContext, server_id: str) -> McpServerResponse:
        """查询单个 MCP Server 详情（校验读取权限）。"""
        entity = await self._require_active_server(server_id)
        if not await self._access_policy.can_read(ctx.user.id, self._access_target(entity)):
            raise DomainException(403, "permission_denied")
        return await self._to_response(entity)

    async def update_server(
        self, ctx: AuthContext, server_id: str, req: UpdateMcpServerRequest
    ) -> McpServerResponse:
        """管理员全量更新 MCP Server 配置（PUT，支持乐观锁与密钥替换）。"""
        entity = await self._require_manageable_server(ctx, server_id)
        if (
            req.expected_config_version is not None
            and req.expected_config_version != entity.config_version
        ):
            raise DomainException(409, "mcp_config_version_conflict")

        scope = self._parse_scope(req.visibility_scope)
        await self._access_policy.require_manage_scope(ctx.user.id, scope, req.owner_department_id)
        transport = self._normalize_transport(req.transport)
        endpoint_url = req.endpoint_url or req.url
        self._validate_transport_fields(transport, endpoint_url, req.command)

        old_transport = entity.transport
        entity.name = req.name.strip()
        entity.description = req.description.strip() if req.description else None
        entity.transport = transport
        entity.endpoint_url = endpoint_url
        entity.command = req.command
        entity.args = list(req.args)
        entity.enabled = req.enabled
        entity.visibility_scope = scope.value
        entity.owner_department_id = req.owner_department_id
        if req.secrets is not None:
            ciphertext, nonce, key_version = self._seal_secrets(server_id, transport, req.secrets)
            entity.secret_ciphertext = ciphertext
            entity.secret_nonce = nonce
            entity.secret_key_version = key_version
        elif transport != old_transport and entity.secret_ciphertext:
            # 切换传输方式时按旧 transport 用途解封并用新 transport 重新封装，防止 AAD 失配
            existing_secrets = await self.open_server_secrets(
                entity, transport_override=old_transport
            )
            ciphertext, nonce, key_version = self._seal_secrets(
                server_id, transport, existing_secrets
            )
            entity.secret_ciphertext = ciphertext
            entity.secret_nonce = nonce
            entity.secret_key_version = key_version
        entity.config_version += 1
        entity.updated_at = TimeConfig.utc_now()
        await self._server_repository.update_entity(entity)
        return await self._to_response(entity)

    async def patch_server(
        self, ctx: AuthContext, server_id: str, req: PatchMcpServerRequest
    ) -> McpServerResponse:
        """管理员局部更新 MCP Server 配置（PATCH，支持密钥增量合并与可选重发现）。"""
        mutated = req.model_fields_set - {"expected_config_version"}
        if not mutated and not req.rediscover:
            raise DomainException(422, "mcp_request_invalid")

        entity = await self._require_manageable_server(ctx, server_id)
        if (
            req.expected_config_version is not None
            and req.expected_config_version != entity.config_version
        ):
            raise DomainException(409, "mcp_config_version_conflict")

        fields = req.model_fields_set
        if "visibility_scope" in fields or "owner_department_id" in fields:
            scope = self._parse_scope(req.visibility_scope or entity.visibility_scope)
            dept_id = (
                req.owner_department_id
                if "owner_department_id" in fields
                else entity.owner_department_id
            )
            await self._access_policy.require_manage_scope(ctx.user.id, scope, dept_id)
            entity.visibility_scope = scope.value
            entity.owner_department_id = dept_id

        old_transport = entity.transport
        if "name" in fields and req.name is not None:
            entity.name = req.name.strip()
        if "description" in fields:
            entity.description = req.description.strip() if req.description else None
        if "transport" in fields and req.transport is not None:
            entity.transport = self._normalize_transport(req.transport)
        if "endpoint_url" in fields or "url" in fields:
            entity.endpoint_url = req.endpoint_url if "endpoint_url" in fields else req.url
        if "command" in fields:
            entity.command = req.command
        if "args" in fields and req.args is not None:
            entity.args = list(req.args)
        if "enabled" in fields and req.enabled is not None:
            entity.enabled = req.enabled

        self._validate_transport_fields(entity.transport, entity.endpoint_url, entity.command)

        # 增量合并或切换 transport 时：按旧 transport 用途解封旧密文，再按新 transport 重新封装
        secrets_mutated = req.secrets_upsert is not None or req.secrets_remove is not None
        transport_changed_with_secrets = (
            entity.transport != old_transport and bool(entity.secret_ciphertext)
        )
        if secrets_mutated or transport_changed_with_secrets:
            merged_secrets = await self.open_server_secrets(
                entity, transport_override=old_transport
            )
            for key in req.secrets_remove or []:
                merged_secrets.pop(key, None)
            for key, val in (req.secrets_upsert or {}).items():
                merged_secrets[key] = val
            ciphertext, nonce, key_version = self._seal_secrets(
                server_id, entity.transport, merged_secrets
            )
            entity.secret_ciphertext = ciphertext
            entity.secret_nonce = nonce
            entity.secret_key_version = key_version

        entity.config_version += 1
        entity.updated_at = TimeConfig.utc_now()
        await self._server_repository.update_entity(entity)

        if req.rediscover:
            await self._discover_and_sync_tools(entity)
        return await self._to_response(entity)

    async def set_server_enabled(
        self,
        ctx: AuthContext,
        server_id: str,
        enabled: bool,
        expected_config_version: int | None = None,
    ) -> McpServerResponse:
        """管理员启停 MCP Server（递增 config_version）。"""
        entity = await self._require_manageable_server(ctx, server_id)
        if expected_config_version is not None and expected_config_version != entity.config_version:
            raise DomainException(409, "mcp_config_version_conflict")
        entity.enabled = enabled
        entity.config_version += 1
        entity.updated_at = TimeConfig.utc_now()
        await self._server_repository.update_entity(entity)
        return await self._to_response(entity)

    async def rediscover_server(self, ctx: AuthContext, server_id: str) -> McpServerResponse:
        """管理员触发 MCP Server 工具增量重发现（保留现有工具审批元数据）。"""
        entity = await self._require_manageable_server(ctx, server_id)
        await self._discover_and_sync_tools(entity)
        entity.updated_at = TimeConfig.utc_now()
        await self._server_repository.update_entity(entity)
        return await self._to_response(entity)

    async def list_server_tools(
        self, ctx: AuthContext, server_id: str, page: int = 1, page_size: int = 20
    ) -> McpServerToolListResponse:
        """管理员分页查看指定 MCP Server 下属工具目录。"""
        entity = await self._require_manageable_server(ctx, server_id)
        tools = await self._tool_repository.list_by_server(entity.id)
        total = len(tools)
        start = max(page - 1, 0) * page_size
        paged = tools[start : start + page_size]
        return McpServerToolListResponse(
            items=[
                McpServerToolItemResponse(
                    tool_id=t.id,
                    model_name=t.remote_name,
                    description=t.description or "",
                    input_schema=dict(t.input_schema or {}),
                    server_id=t.server_id,
                    remote_name=t.remote_name,
                    requires_approval=t.requires_approval,
                    display_name=t.display_name,
                    enabled=t.enabled,
                    result_labels=dict(t.result_labels_json or {}),
                )
                for t in paged
            ],
            total=total,
            page=page,
            page_size=page_size,
        )

    async def delete_server(self, ctx: AuthContext, server_id: str) -> None:
        await self._require_manageable_server(ctx, server_id)
        await self._server_repository.soft_delete(server_id, TimeConfig.utc_now())

    async def open_server_secrets(
        self, server: McpServerEntity, *, transport_override: str | None = None
    ) -> dict[str, str]:
        if not server.secret_ciphertext or not server.secret_nonce or not server.secret_key_version:
            return {}
        if self._secret_cipher is None:
            raise DomainException(503, "mcp_secret_key_missing")
        effective_transport = transport_override or server.transport
        purpose = (
            SecretPurpose.HTTP_HEADERS
            if effective_transport == "http"
            else SecretPurpose.STDIO_ENVIRONMENT
        )
        return self._secret_cipher.open(
            server.id,
            purpose,
            server.secret_ciphertext,
            server.secret_nonce,
            server.secret_key_version,
        )

    async def _discover_and_sync_tools(self, server: McpServerEntity) -> None:
        secrets = await self.open_server_secrets(server)
        if server.transport == "http":
            if not server.endpoint_url:
                raise DomainException(422, "mcp_config_invalid")
            discovery = await self._transport_client.list_tools_http(
                server.endpoint_url, headers=secrets
            )
        else:
            if not server.command:
                raise DomainException(422, "mcp_config_invalid")
            discovery = await self._transport_client.list_tools_stdio(
                server.command, list(server.args or []), env=secrets
            )
        if not discovery.ok:
            raise DomainException(502, f"mcp_rediscover_failed:{discovery.code}")

        existing_by_name = {
            t.remote_name: t for t in await self._tool_repository.list_by_server(server.id)
        }
        now = TimeConfig.utc_now()
        synced: list[McpToolEntity] = []
        for discovered in discovery.tools:
            prev = existing_by_name.get(discovered.remote_name)
            synced.append(
                McpToolEntity(
                    id=prev.id if prev is not None else Ids.new_id("mcpt"),
                    server_id=server.id,
                    remote_name=discovered.remote_name,
                    display_name=prev.display_name if prev is not None else None,
                    description=discovered.description,
                    input_schema=dict(discovered.input_schema),
                    result_labels_json=dict(prev.result_labels_json) if prev is not None else {},
                    requires_approval=prev.requires_approval if prev is not None else True,
                    enabled=prev.enabled if prev is not None else True,
                    created_at=prev.created_at if prev is not None else now,
                    updated_at=now,
                )
            )
        await self._tool_repository.replace_server_tools(server.id, synced)

    async def _require_active_server(self, server_id: str) -> McpServerEntity:
        entity = await self._server_repository.select_by_id(server_id)
        if entity is None or entity.deleted_time is not None:
            raise DomainException(404, "mcp_server_not_found")
        return entity

    async def _require_manageable_server(self, ctx: AuthContext, server_id: str) -> McpServerEntity:
        entity = await self._require_active_server(server_id)
        if not await self._access_policy.can_manage(ctx.user.id, self._access_target(entity)):
            raise DomainException(403, "permission_denied")
        return entity

    @staticmethod
    def _access_target(entity: McpServerEntity) -> ResourceAccessTarget:
        return ResourceAccessTarget(
            resource_type=ResourceType.MCP_SERVER,
            resource_id=entity.id,
            visibility_scope=VisibilityScope(entity.visibility_scope),
            owner_id=entity.owner_id,
            owner_department_id=entity.owner_department_id,
        )

    @staticmethod
    def _parse_scope(raw_scope: str) -> VisibilityScope:
        try:
            return VisibilityScope(raw_scope)
        except ValueError as exc:
            raise DomainException(422, "mcp_request_invalid") from exc

    @staticmethod
    def _normalize_transport(transport: str) -> str:
        if transport == "streamable_http":
            return "http"
        return transport

    @staticmethod
    def _validate_transport_fields(
        transport: str, endpoint_url: str | None, command: str | None
    ) -> None:
        if transport == "http" and (not endpoint_url or not endpoint_url.strip()):
            raise DomainException(422, "mcp_config_invalid")
        if transport == "stdio" and (not command or not command.strip()):
            raise DomainException(422, "mcp_config_invalid")

    def _seal_secrets(
        self, server_id: str, transport: str, secrets: dict[str, str]
    ) -> tuple[bytes | None, bytes | None, int | None]:
        if not secrets:
            return None, None, None
        if self._secret_cipher is None:
            raise DomainException(503, "mcp_secret_key_missing")
        purpose = (
            SecretPurpose.HTTP_HEADERS if transport == "http" else SecretPurpose.STDIO_ENVIRONMENT
        )
        sealed = self._secret_cipher.seal(server_id, purpose, secrets)
        return sealed.ciphertext, sealed.nonce, sealed.key_version

    async def _to_response(self, entity: McpServerEntity) -> McpServerResponse:
        tools = await self._tool_repository.list_by_server(entity.id)
        secret_keys: list[McpSecretMetadataResponse] = []
        if entity.secret_ciphertext and entity.secret_nonce and entity.secret_key_version:
            try:
                opened = await self.open_server_secrets(entity)
                secret_keys = [
                    McpSecretMetadataResponse(name=k, has_value=bool(v)) for k, v in opened.items()
                ]
            except DomainException:
                secret_keys = []
        transport_out = "streamable_http" if entity.transport == "http" else entity.transport
        config_obj: dict[str, object] = (
            {"url": entity.endpoint_url or ""}
            if entity.transport == "http"
            else {"command": entity.command or "", "args": list(entity.args or []), "cwd": None}
        )
        return McpServerResponse(
            id=entity.id,
            name=entity.name,
            description=entity.description,
            transport=transport_out,
            config=config_obj,
            secrets=secret_keys,
            endpoint_url=entity.endpoint_url,
            command=entity.command,
            args=list(entity.args or []),
            config_version=entity.config_version,
            enabled=entity.enabled,
            visibility_scope=entity.visibility_scope,
            owner_department_id=entity.owner_department_id,
            visibility_grants=[],
            created_by=entity.owner_id,
            tools=[self._to_tool_response(t) for t in tools],
            created_at=entity.created_at,
            updated_at=entity.updated_at,
            tools_discovered_at=tools[0].updated_at if tools else None,
        )

    @staticmethod
    def _to_tool_response(tool: McpToolEntity) -> McpToolResponse:
        return McpToolResponse(
            id=tool.id,
            server_id=tool.server_id,
            remote_name=tool.remote_name,
            display_name=tool.display_name,
            description=tool.description,
            input_schema=dict(tool.input_schema or {}),
            result_labels_json=dict(tool.result_labels_json or {}),
            requires_approval=tool.requires_approval,
            enabled=tool.enabled,
        )
