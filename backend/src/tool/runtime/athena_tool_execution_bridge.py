"""Run 执行器与工具运行时桥接实现（对应 AthenaToolExecutionBridge.java）。"""

from __future__ import annotations

import json
import time
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any

from access.model.access_models import ResourceAccessTarget
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from config.athena_properties import AthenaProperties
from mcp.client.mcp_transport_client import McpTransportClient
from mcp.repository.mcp_server_repository import McpServerRepository
from mcp.repository.mcp_tool_repository import McpToolRepository
from mcp.service.mcp_service import McpService
from sandbox.sandbox_models import SandboxModels

from tool.runtime.builtin_tool_executor import BuiltinToolExecutor
from tool.runtime.mcp_identity_argument_binder import McpIdentityArgumentBinder
from tool.runtime.tool_arguments_validator import ToolArgumentsValidator
from tool.service.tool_approval_formatter import ToolApprovalFormatter

if TYPE_CHECKING:
    from access.service.access_policy_service import AccessPolicyService
    from subagent.repository.subagent_repository import SubagentRepository


@dataclass(frozen=True, slots=True)
class ResolvedRunTool:
    """单次 Run 解析出的可用工具定义与治理元数据。"""

    tool_id: str
    model_name: str
    tool_kind: str
    requires_approval: bool
    input_schema: dict[str, Any]
    result_labels_json: dict[str, str] = field(default_factory=dict)
    approval_summary_template: str | None = None
    parameter_labels_json: dict[str, str] = field(default_factory=dict)
    openai_tool: dict[str, Any] = field(default_factory=dict)
    display_name: str | None = None
    description: str = ""


@dataclass(frozen=True, slots=True)
class ResolvedRunTools:
    """本次 Run 可用工具聚合结果（含 OpenAI tools 清单与按模型名称索引的元数据）。"""

    tools: list[dict[str, Any]] = field(default_factory=list)
    by_name: dict[str, ResolvedRunTool] = field(default_factory=dict)
    metadata: list[ResolvedRunTool] = field(default_factory=list)


class AthenaToolExecutionBridge:
    """统一编排工具可见性聚合、参数校验、MCP 操作人身份强绑定、内置工具分派与 MCP 远程调用。"""

    MAX_OUTPUT_CHARS = SandboxModels.MAX_OUTPUT_CHARS
    MAX_SUBAGENT_DEPTH = 1

    _SCHEMA_KNOWLEDGE_SEARCH: dict[str, Any] = {
        "type": "object",
        "properties": {
            "query": {"type": "string", "minLength": 1, "description": "检索关键词或问题"},
            "limit": {
                "type": "integer",
                "minimum": 1,
                "maximum": 8,
                "description": "返回命中片段数量上限（1-8）",
            },
        },
        "required": ["query"],
        "additionalProperties": False,
    }
    _SCHEMA_SAVE_USER_MEMORY: dict[str, Any] = {
        "type": "object",
        "properties": {
            "content": {
                "type": "string",
                "minLength": 1,
                "maxLength": 500,
                "description": "需要记住的用户偏好或工作习惯",
            }
        },
        "required": ["content"],
        "additionalProperties": False,
    }
    _SCHEMA_SESSION_FILE_LIST: dict[str, Any] = {
        "type": "object",
        "properties": {
            "limit": {
                "type": "integer",
                "minimum": 1,
                "maximum": 100,
                "description": "返回文件数量上限",
            },
            "after_file_id": {
                "type": "string",
                "minLength": 1,
                "maxLength": 128,
                "description": "分页游标文件 ID",
            },
        },
        "additionalProperties": False,
    }
    _SCHEMA_SESSION_FILE_READ: dict[str, Any] = {
        "type": "object",
        "properties": {
            "file_id": {
                "type": "string",
                "minLength": 1,
                "maxLength": 128,
                "description": "要读取的会话文件 ID",
            },
            "offset": {
                "type": "integer",
                "minimum": 0,
                "description": "文本字节偏移量（默认 0）",
            },
            "limit_bytes": {
                "type": "integer",
                "minimum": 1,
                "maximum": 65536,
                "description": "单次读取字节数上限（1-65536）",
            },
        },
        "required": ["file_id"],
        "additionalProperties": False,
    }
    _SCHEMA_SANDBOX_EXECUTE: dict[str, Any] = {
        "type": "object",
        "properties": {
            "runtime": {
                "type": "string",
                "enum": ["python", "bash", "sh", "node", "auto"],
                "description": "脚本运行环境",
            },
            "script": {
                "type": "string",
                "minLength": 1,
                "maxLength": SandboxModels.MAX_INLINE_SCRIPT_CHARS,
                "description": "要执行的完整脚本代码",
            },
            "purpose": {"type": "string", "maxLength": 200, "description": "执行目的简述"},
            "input_file_ids": {
                "type": "array",
                "items": {"type": "string", "minLength": 1},
                "description": "需要挂载到 /workspace/inputs/ 的会话文件 ID 列表",
            },
            "timeout_seconds": {
                "type": "integer",
                "minimum": 1,
                "maximum": 180,
                "description": "执行超时时间（秒）",
            },
        },
        "required": ["runtime", "script"],
        "additionalProperties": False,
    }
    _SCHEMA_REQUEST_USER_INPUT: dict[str, Any] = {
        "type": "object",
        "properties": {
            "question": {
                "type": "string",
                "minLength": 1,
                "maxLength": 1000,
                "description": "向用户提出的问题",
            },
            "options": {
                "type": "array",
                "items": {"type": "string", "minLength": 1},
                "description": "可选预设选项",
            },
        },
        "required": ["question"],
        "additionalProperties": False,
    }
    _SCHEMA_DISPATCH_SUBAGENT: dict[str, Any] = {
        "type": "object",
        "properties": {
            "slug": {"type": "string", "minLength": 1, "description": "子智能体 slug"},
            "task": {"type": "string", "minLength": 1, "description": "委派任务描述"},
        },
        "required": ["slug", "task"],
        "additionalProperties": False,
    }

    def __init__(
        self,
        builtin_executor: BuiltinToolExecutor,
        mcp_service: McpService,
        mcp_server_repository: McpServerRepository,
        mcp_tool_repository: McpToolRepository,
        mcp_transport_client: McpTransportClient,
        identity_binder: McpIdentityArgumentBinder,
        *,
        access_policy_service: AccessPolicyService | None = None,
        subagent_repository: SubagentRepository | None = None,
        properties: AthenaProperties | None = None,
    ) -> None:
        self._builtin = builtin_executor
        self._mcp_service = mcp_service
        self._mcp_server_repository = mcp_server_repository
        self._mcp_tool_repository = mcp_tool_repository
        self._mcp_transport = mcp_transport_client
        self._identity_binder = identity_binder
        self._access_policy = access_policy_service
        self._subagent_repository = subagent_repository
        self._properties = properties or AthenaProperties()

    async def resolve_run_tools(
        self,
        *,
        owner_id: str,
        knowledge_base_ids: Sequence[str] | None = None,
        depth: int = 0,
        allowed_tool_ids: Sequence[str] | None = None,
        include_sandbox: bool | None = None,
    ) -> ResolvedRunTools:
        """按用户可见性与配置聚合本次 Run 可用的工具清单及元数据。"""
        if not owner_id or not owner_id.strip():
            return ResolvedRunTools()

        resolved: list[ResolvedRunTool] = []

        # 1. 内置核心工具
        if knowledge_base_ids is None or len(knowledge_base_ids) > 0:
            resolved.append(
                self._build_resolved_tool(
                    tool_id="builtin_knowledge_search",
                    model_name="knowledge_search",
                    tool_kind="builtin",
                    requires_approval=False,
                    display_name="查阅企业知识库",
                    description="检索当前项目或个人授权的知识库片段",
                    input_schema=self._SCHEMA_KNOWLEDGE_SEARCH,
                )
            )
        resolved.append(
            self._build_resolved_tool(
                tool_id="builtin_save_user_memory",
                model_name="save_user_memory",
                tool_kind="builtin",
                requires_approval=False,
                display_name="记录个人工作偏好",
                description="保存用户明确要求记住的长期偏好",
                input_schema=self._SCHEMA_SAVE_USER_MEMORY,
            )
        )
        resolved.append(
            self._build_resolved_tool(
                tool_id="builtin_session_file_list",
                model_name="list_session_files",
                tool_kind="builtin",
                requires_approval=False,
                display_name="查看会话文件",
                description="列出当前会话上传或生成的可用文件",
                input_schema=self._SCHEMA_SESSION_FILE_LIST,
            )
        )
        resolved.append(
            self._build_resolved_tool(
                tool_id="builtin_session_file_read",
                model_name="read_session_file",
                tool_kind="builtin",
                requires_approval=False,
                display_name="读取会话文件",
                description="按偏移量分片读取当前会话文件的文本内容",
                input_schema=self._SCHEMA_SESSION_FILE_READ,
            )
        )

        # 2. 受控隔离沙盒执行工具
        sandbox_enabled = (
            include_sandbox
            if include_sandbox is not None
            else self._properties.sandbox.tool_enabled
        )
        if sandbox_enabled:
            resolved.append(
                self._build_resolved_tool(
                    tool_id=SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                    model_name=SandboxModels.SANDBOX_EXECUTE_MODEL_NAME,
                    tool_kind="builtin",
                    requires_approval=self._properties.sandbox.tool_requires_approval,
                    display_name="沙盒执行脚本",
                    description="在隔离沙盒容器中执行 Python / Bash / Node.js 脚本",
                    input_schema=self._SCHEMA_SANDBOX_EXECUTE,
                )
            )

        # 3. 交互式补充输入工具
        resolved.append(
            self._build_resolved_tool(
                tool_id="builtin_request_user_input",
                model_name="request_user_input",
                tool_kind="builtin",
                requires_approval=False,
                display_name="请求补充信息",
                description="当关键信息缺失时向用户发起结构化追问",
                input_schema=self._SCHEMA_REQUEST_USER_INPUT,
            )
        )

        # 4. 实时权限过滤后的可见 MCP 工具
        servers = await self._mcp_server_repository.list_active(enabled_only=True)
        visible_server_ids: list[str] = []
        for server in servers:
            if await self._can_read_resource(
                owner_id=owner_id,
                resource_type=ResourceType.MCP_SERVER,
                resource_id=server.id,
                visibility_scope=server.visibility_scope,
                resource_owner_id=server.owner_id,
                owner_department_id=server.owner_department_id,
            ):
                visible_server_ids.append(server.id)

        if visible_server_ids:
            mcp_tools = await self._mcp_tool_repository.list_enabled_by_servers(visible_server_ids)
            for tool in mcp_tools:
                projected_schema = self._identity_binder.project_schema_for_model(
                    tool.input_schema or {"type": "object", "properties": {}}
                )
                resolved.append(
                    self._build_resolved_tool(
                        tool_id=tool.id,
                        model_name=tool.remote_name,
                        tool_kind="mcp",
                        requires_approval=bool(tool.requires_approval),
                        display_name=tool.display_name or tool.remote_name,
                        description=tool.description or "",
                        input_schema=projected_schema,
                        result_labels_json=dict(tool.result_labels_json or {}),
                        approval_summary_template=getattr(
                            tool, "approval_summary_template", None
                        ),
                        parameter_labels_json=dict(
                            getattr(tool, "parameter_labels_json", None) or {}
                        ),
                    )
                )

        # 5. Subagent 委派工具（受嵌套深度限制，子 Run 禁止嵌套委派）
        if depth < self.MAX_SUBAGENT_DEPTH:
            expose_subagent = True
            if self._subagent_repository is not None:
                subagents = await self._subagent_repository.list_active(enabled_only=True)
                expose_subagent = any(
                    [
                        await self._can_read_resource(
                            owner_id=owner_id,
                            resource_type=ResourceType.SUBAGENT,
                            resource_id=sa.id,
                            visibility_scope=sa.visibility_scope,
                            resource_owner_id=sa.owner_id,
                            owner_department_id=sa.owner_department_id,
                        )
                        for sa in subagents
                    ]
                )
            if expose_subagent:
                resolved.append(
                    self._build_resolved_tool(
                        tool_id="builtin_dispatch_subagent",
                        model_name="dispatch_subagent",
                        tool_kind="builtin",
                        requires_approval=False,
                        display_name="协调协作助手",
                        description="委派专业子智能体执行子任务",
                        input_schema=self._SCHEMA_DISPATCH_SUBAGENT,
                    )
                )

        # 6. 子 Run 白名单过滤
        if allowed_tool_ids is not None:
            allowed_set = set(allowed_tool_ids)
            resolved = [
                item
                for item in resolved
                if item.tool_id in allowed_set
                and not (depth > 0 and item.model_name == "dispatch_subagent")
            ]

        return ResolvedRunTools(
            tools=[item.openai_tool for item in resolved],
            by_name={item.model_name: item for item in resolved},
            metadata=resolved,
        )

    async def execute_tool(
        self,
        *,
        tool_kind: str,
        tool_id: str | None,
        tool_name: str,
        arguments: Mapping[str, Any],
        input_schema: Mapping[str, Any] | None,
        run_id: str,
        session_id: str,
        owner_id: str,
        tool_call_id: str,
        project_id: str | None = None,
        knowledge_base_ids: list[str] | None = None,
        run_input_file_ids: list[str] | None = None,
        approved_payload_sha256: str | None = None,
        result_labels: Mapping[str, str] | None = None,
    ) -> dict[str, Any]:
        """校验参数并分派执行工具，统一记录耗时、安全错误码、产物列表及输出脱敏截断。"""
        started = time.monotonic()

        err = ToolArgumentsValidator.validate(input_schema, arguments)
        if err is not None:
            return self._finalize_outcome(
                {
                    "status": "error",
                    "code": "tool_arguments_invalid",
                    "message": err,
                },
                started=started,
            )

        try:
            if tool_kind == "builtin":
                raw_outcome = await self._builtin.execute(
                    tool_name=tool_name,
                    arguments=arguments,
                    run_id=run_id,
                    session_id=session_id,
                    owner_id=owner_id,
                    tool_call_id=tool_call_id,
                    project_id=project_id,
                    knowledge_base_ids=knowledge_base_ids,
                    run_input_file_ids=run_input_file_ids,
                    approved_payload_sha256=approved_payload_sha256,
                )
                return self._finalize_outcome(raw_outcome, started=started)

            if tool_kind == "mcp" and tool_id:
                tool_row = await self._mcp_tool_repository.select_by_id(tool_id)
                if tool_row is None or not tool_row.enabled:
                    return self._finalize_outcome(
                        {
                            "status": "error",
                            "code": "tool_unavailable",
                            "message": "MCP 工具不可用。",
                        },
                        started=started,
                    )
                server = await self._mcp_server_repository.select_by_id(tool_row.server_id)
                if server is None or not server.enabled or server.deleted_time is not None:
                    return self._finalize_outcome(
                        {
                            "status": "error",
                            "code": "tool_unavailable",
                            "message": "MCP 服务不可用。",
                        },
                        started=started,
                    )

                bound = await self._identity_binder.bind_arguments_json(
                    run_id=run_id,
                    owner_id=owner_id,
                    tool_id=tool_id,
                    original_schema=tool_row.input_schema,
                    raw_arguments_json=json.dumps(dict(arguments), ensure_ascii=False),
                )
                if not bound.ok:
                    return self._finalize_outcome(
                        {
                            "status": "error",
                            "code": bound.error_code or "mcp_identity_binding_failed",
                            "message": bound.error_message or "操作人身份绑定校验失败。",
                        },
                        started=started,
                    )
                effective_args = json.loads(bound.effective_arguments_json or "{}")
                secrets = await self._mcp_service.open_server_secrets(server)
                if server.transport == "http" and server.endpoint_url:
                    res = await self._mcp_transport.call_http(
                        server.endpoint_url, tool_row.remote_name, effective_args, headers=secrets
                    )
                elif server.transport == "stdio" and server.command:
                    res = await self._mcp_transport.call_stdio(
                        server.command,
                        list(server.args or []),
                        tool_row.remote_name,
                        effective_args,
                        env=secrets,
                    )
                else:
                    return self._finalize_outcome(
                        {
                            "status": "error",
                            "code": "mcp_transport_invalid",
                            "message": "MCP 传输配置无效。",
                        },
                        started=started,
                    )

                outcome: dict[str, Any] = {
                    "status": "ok" if res.ok else "error",
                    "code": res.code,
                    "message": res.message,
                    "text": res.text,
                    "structured": res.structured,
                }
                effective_labels = (
                    dict(result_labels)
                    if result_labels
                    else dict(tool_row.result_labels_json or {})
                )
                if effective_labels:
                    whitelisted = ToolApprovalFormatter.project_whitelisted_results(
                        outcome, effective_labels
                    )
                    outcome["whitelisted_results"] = [item.model_dump() for item in whitelisted]
                return self._finalize_outcome(outcome, started=started)

            return self._finalize_outcome(
                {
                    "status": "error",
                    "code": "tool_unknown",
                    "message": f"未知工具类型：{tool_kind}",
                },
                started=started,
            )
        except Exception:
            # 兜底屏蔽未捕获异常细节，仅向外暴露安全错误码
            return self._finalize_outcome(
                {
                    "status": "error",
                    "code": "tool_execution_failed",
                    "message": "工具执行失败，请稍后重试。",
                },
                started=started,
            )

    @staticmethod
    def _build_resolved_tool(
        *,
        tool_id: str,
        model_name: str,
        tool_kind: str,
        requires_approval: bool,
        display_name: str | None,
        description: str,
        input_schema: dict[str, Any],
        result_labels_json: dict[str, str] | None = None,
        approval_summary_template: str | None = None,
        parameter_labels_json: dict[str, str] | None = None,
    ) -> ResolvedRunTool:
        openai_tool = {
            "type": "function",
            "function": {
                "name": model_name,
                "description": description,
                "parameters": input_schema,
            },
        }
        return ResolvedRunTool(
            tool_id=tool_id,
            model_name=model_name,
            tool_kind=tool_kind,
            requires_approval=requires_approval,
            input_schema=input_schema,
            result_labels_json=result_labels_json or {},
            approval_summary_template=approval_summary_template,
            parameter_labels_json=parameter_labels_json or {},
            openai_tool=openai_tool,
            display_name=display_name,
            description=description,
        )

    async def _can_read_resource(
        self,
        *,
        owner_id: str,
        resource_type: ResourceType,
        resource_id: str,
        visibility_scope: str,
        resource_owner_id: str | None,
        owner_department_id: str | None,
    ) -> bool:
        if self._access_policy is not None:
            return await self._access_policy.can_read(
                owner_id,
                ResourceAccessTarget(
                    resource_type=resource_type,
                    resource_id=resource_id,
                    visibility_scope=VisibilityScope(visibility_scope),
                    owner_id=resource_owner_id,
                    owner_department_id=owner_department_id,
                ),
            )
        return (
            resource_owner_id == owner_id
            or visibility_scope == VisibilityScope.COMPANY.value
        )

    @classmethod
    def _finalize_outcome(
        cls, outcome: dict[str, Any], *, started: float
    ) -> dict[str, Any]:
        duration_ms = max(0, int((time.monotonic() - started) * 1000))
        result = dict(outcome)
        result["duration_ms"] = duration_ms

        is_ok = result.get("status") == "ok"
        if not is_ok:
            raw_code = str(result.get("code") or "tool_execution_failed")
            result["safe_error_code"] = raw_code
        else:
            result.setdefault("safe_error_code", None)

        # 透传产物列表（兼容顶层 artifacts 与 data.artifacts 两种结构）
        artifacts = result.get("artifacts")
        if artifacts is None and isinstance(result.get("data"), Mapping):
            artifacts = result["data"].get("artifacts")
        if isinstance(artifacts, Sequence) and not isinstance(artifacts, (str, bytes)):
            result["artifacts"] = list(artifacts)
        else:
            result["artifacts"] = []

        # 截断超长文本输出并标记 truncated
        truncated = bool(result.get("truncated", False))
        for text_key in ("text", "output"):
            val = result.get(text_key)
            if isinstance(val, str) and len(val) > cls.MAX_OUTPUT_CHARS:
                result[text_key] = val[: cls.MAX_OUTPUT_CHARS]
                truncated = True
        if isinstance(result.get("data"), Mapping):
            data_dict = dict(result["data"])
            for text_key in ("output", "text"):
                val = data_dict.get(text_key)
                if isinstance(val, str) and len(val) > cls.MAX_OUTPUT_CHARS:
                    data_dict[text_key] = val[: cls.MAX_OUTPUT_CHARS]
                    truncated = True
            if data_dict.get("truncated"):
                truncated = True
            result["data"] = data_dict
        result["truncated"] = truncated
        # 确保 outcome 恒含字符串 summary，避免前端展开详情时触发 undefined.trim() 异常
        if not isinstance(result.get("summary"), str):
            raw_msg = result.get("message")
            result["summary"] = raw_msg if isinstance(raw_msg, str) else ""
        return result
