"""通用工具调用审批卡片、参数提取及白名单结果投影组件（对应 ToolCallProjectionHelper.java）。"""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from typing import TYPE_CHECKING, Any

from sandbox.sandbox_models import SandboxModels
from tool.service.tool_approval_formatter import ApprovalCardProjection, ToolApprovalFormatter
from web.domain_exception import DomainException

if TYPE_CHECKING:
    from mcp.entity.mcp_tool_entity import McpToolEntity
    from tool.runtime.mcp_identity_argument_binder import McpIdentityArgumentBinder

    from run.entity.run_entity import RunEntity
    from run.entity.run_tool_call_entity import RunToolCallEntity


class ToolCallProjectionHelper:
    """为 Run 与 Subagent 共用的工具审批卡片投影、沙盒安全摘要及白名单结果脱敏助手。"""

    SANDBOX_PARAMETER_LABELS: dict[str, str] = {
        "runtime": "运行环境",
        "purpose": "执行目的",
        "input_file_ids": "输入文件",
        "timeout_seconds": "超时(秒)",
    }
    DEFAULT_PREVIEW_MAX_CHARS = 400

    def __init__(
        self,
        approval_formatter: ToolApprovalFormatter | None = None,
        identity_binder: McpIdentityArgumentBinder | None = None,
    ) -> None:
        self._formatter = approval_formatter or ToolApprovalFormatter()
        self._identity_binder = identity_binder

    @staticmethod
    def is_sandbox_execute_call(tool_id: str | None, model_name: str | None) -> bool:
        return SandboxModels.is_sandbox_execute_call(tool_id, model_name)

    @classmethod
    def build_safe_sandbox_projection(
        cls,
        arguments: Mapping[str, Any] | None,
        run_input_file_ids: Sequence[str] | None = None,
        *,
        preview_max_chars: int = DEFAULT_PREVIEW_MAX_CHARS,
    ) -> dict[str, Any]:
        """构造 sandbox_execute 的安全审批投影。"""
        safe_args = dict(arguments) if arguments else {}
        raw_runtime = safe_args.get("runtime")
        runtime_str = (
            raw_runtime.strip()
            if isinstance(raw_runtime, str) and raw_runtime.strip()
            else "python"
        )
        valid_runtime = True
        try:
            normalized_runtime = SandboxModels.normalize_runtime(runtime_str)
        except DomainException:
            valid_runtime = False
            normalized_runtime = runtime_str

        raw_purpose = safe_args.get("purpose")
        purpose = (
            raw_purpose.strip()
            if isinstance(raw_purpose, str) and raw_purpose.strip()
            else None
        )

        raw_script = safe_args.get("script")
        script = raw_script if isinstance(raw_script, str) else ""
        valid_script = (
            bool(script.strip())
            and len(script) <= SandboxModels.MAX_INLINE_SCRIPT_CHARS
            and "\x00" not in script
        )
        merged_input_ids = list(
            SandboxModels.merge_input_file_ids(
                run_input_file_ids, safe_args.get("input_file_ids")
            )
        )
        explicit_timeout = SandboxModels.extract_explicit_timeout_seconds(
            safe_args.get("timeout_seconds")
        )
        can_approve = valid_runtime and valid_script
        payload_sha256 = (
            SandboxModels.compute_sandbox_approval_hash(
                normalized_runtime, script, merged_input_ids, explicit_timeout
            )
            if can_approve
            else ""
        )
        line_count = SandboxModels.count_script_lines(script)
        preview = (
            script
            if len(script) <= preview_max_chars
            else script[: max(0, preview_max_chars - 3)] + "..."
        )
        return {
            "can_approve": can_approve,
            "runtime": normalized_runtime,
            "purpose": purpose,
            "line_count": line_count,
            "char_count": len(script),
            "script": script,
            "preview": preview,
            "payload_sha256": payload_sha256,
            "script_sha256": payload_sha256,
            "input_file_ids": merged_input_ids,
            "timeout_seconds": explicit_timeout,
        }

    def build_tool_card_projection(
        self,
        *,
        tool_id: str | None,
        tool_kind: str | None,
        model_name: str | None,
        arguments: Mapping[str, Any] | None,
        mcp_tool: McpToolEntity | None = None,
        run: RunEntity | None = None,
        meta_display_name: str | None = None,
        approval_summary_template: str | None = None,
        parameter_labels: Mapping[str, str] | None = None,
    ) -> ApprovalCardProjection:
        """构建工具审批卡片投影：MCP 按白名单脱敏，sandbox_execute 剥离原始脚本。"""
        safe_args = dict(arguments) if arguments else {}
        resolved_display_name = (
            getattr(mcp_tool, "display_name", None)
            if mcp_tool is not None
            else meta_display_name
        )
        summary_tpl = approval_summary_template
        labels: dict[str, str] = dict(parameter_labels) if parameter_labels else {}

        if mcp_tool is not None and not labels:
            raw_param_labels = getattr(mcp_tool, "parameter_labels_json", None)
            if isinstance(raw_param_labels, Mapping):
                labels = {str(k): str(v) for k, v in raw_param_labels.items()}
        if mcp_tool is not None and summary_tpl is None:
            summary_tpl = getattr(mcp_tool, "approval_summary_template", None)

        formatted_source_args = safe_args
        if mcp_tool is not None and run is not None and self._identity_binder is not None:
            apply_fn = getattr(self._identity_binder, "apply_for_display", None)
            if callable(apply_fn):
                formatted_source_args = apply_fn(
                    run.owner_id,
                    getattr(mcp_tool, "input_schema", None) or {},
                    formatted_source_args,
                )

        safe_sandbox_projection: dict[str, Any] | None = None
        if mcp_tool is None and self.is_sandbox_execute_call(tool_id, model_name):
            purpose = safe_args.get("purpose")
            has_purpose = isinstance(purpose, str) and bool(purpose.strip())
            summary_tpl = (
                "在隔离沙盒中运行 {runtime} 脚本：{purpose}"
                if has_purpose
                else "在隔离沙盒中运行 {runtime} 脚本"
            )
            labels = dict(self.SANDBOX_PARAMETER_LABELS)
            without_script = {k: v for k, v in safe_args.items() if k != "script"}
            formatted_source_args = without_script
            run_input_ids = getattr(run, "input_file_ids", None) if run is not None else None
            safe_sandbox_projection = self.build_safe_sandbox_projection(
                safe_args, run_input_ids
            )

        base = self._formatter.format_approval_card(
            tool_id=tool_id,
            tool_kind=tool_kind,
            model_name=model_name,
            meta_display_name=resolved_display_name,
            approval_summary_template=summary_tpl,
            parameter_labels=labels,
            arguments=formatted_source_args,
        )
        if safe_sandbox_projection is None:
            return base
        return ApprovalCardProjection(
            display_name=base.display_name,
            business_summary=base.business_summary,
            formatted_arguments=base.formatted_arguments,
            hidden_argument_count=base.hidden_argument_count,
            safe_sandbox_projection=safe_sandbox_projection,
        )

    def build_projection_for_call(
        self,
        call: RunToolCallEntity,
        *,
        arguments: Mapping[str, Any] | None,
        mcp_tool: McpToolEntity | None = None,
        run: RunEntity | None = None,
    ) -> ApprovalCardProjection:
        """基于 RunToolCallEntity 构造审批卡片投影。"""
        return self.build_tool_card_projection(
            tool_id=call.tool_id,
            tool_kind=call.tool_kind,
            model_name=call.model_name,
            arguments=arguments,
            mcp_tool=mcp_tool,
            run=run,
        )

    @classmethod
    def compute_expected_sandbox_approval_hash(
        cls,
        arguments: Mapping[str, Any] | None,
        run_input_file_ids: Sequence[str] | None = None,
    ) -> str | None:
        projection = cls.build_safe_sandbox_projection(arguments, run_input_file_ids)
        if projection["can_approve"]:
            return str(projection["payload_sha256"])
        return None

    def project_whitelisted_results(
        self,
        outcome: Mapping[str, Any] | None,
        result_labels: Mapping[str, str] | None,
    ) -> list[dict[str, str]]:
        """按 result_labels_json 白名单抽取安全结果字段，屏蔽未声明字段。"""
        items = self._formatter.project_whitelisted_results(outcome, result_labels)
        return [item.model_dump() for item in items]
