"""工具业务化审批卡片与安全结果投影格式化器（对应 ToolApprovalFormatter.java）。"""

from __future__ import annotations

import json
import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from typing import Any

from tool.model.tool_models import FormattedToolArgument

_SUMMARY_PLACEHOLDER_RE = re.compile(r"\{([^{}]+)\}")


@dataclass(frozen=True, slots=True)
class ApprovalCardProjection:
    """面向业务用户的工具审批卡片安全投影。"""

    display_name: str | None
    business_summary: str | None
    formatted_arguments: list[FormattedToolArgument] = field(default_factory=list)
    hidden_argument_count: int = 0
    safe_sandbox_projection: dict[str, Any] | None = None


class ToolApprovalFormatter:
    """按白名单标签映射格式化面向业务用户的待审批参数与工具结果，屏蔽未声明的敏感字段。"""

    MAX_FORMATTED_ARGUMENT_VALUE_CHARS = 500
    MAX_APPROVAL_SUMMARY_RENDERED_CHARS = 1000

    BUILTIN_DISPLAY_NAMES: dict[str, str] = {
        "builtin_knowledge_search": "查阅企业知识库",
        "knowledge_search": "查阅企业知识库",
        "builtin_session_file_list": "查看会话文件",
        "session_file_list": "查看会话文件",
        "list_session_files": "查看会话文件",
        "builtin_session_file_read": "读取会话文件",
        "read_session_file": "读取会话文件",
        "builtin_save_user_memory": "记录个人工作偏好",
        "save_user_memory": "记录个人工作偏好",
        "builtin_dispatch_subagents": "协调协作助手",
        "dispatch_subagents": "协调协作助手",
        "dispatch_subagent": "协调协作助手",
        "builtin_request_user_input": "请求补充信息",
        "request_user_input": "请求补充信息",
        "builtin_skill_load": "加载技能指南",
        "skill_load": "加载技能指南",
        "builtin_skill_read_resource": "读取技能资源",
        "skill_read_resource": "读取技能资源",
        "builtin_skill_execute": "执行技能脚本",
        "skill_execute": "执行技能脚本",
        "builtin_sandbox_execute": "沙盒执行脚本",
        "sandbox_execute": "沙盒执行脚本",
    }

    @classmethod
    def format_approval_card(
        cls,
        *,
        tool_id: str | None,
        tool_kind: str | None,
        model_name: str | None,
        meta_display_name: str | None = None,
        approval_summary_template: str | None = None,
        parameter_labels: Mapping[str, str] | None = None,
        arguments: Mapping[str, Any] | None = None,
    ) -> ApprovalCardProjection:
        """组装面向业务人员的中文待审批卡片投影。"""
        display_name = cls.resolve_display_name(
            tool_id=tool_id,
            tool_kind=tool_kind,
            model_name=model_name,
            meta_display_name=meta_display_name,
        )
        safe_args = dict(arguments) if arguments else {}
        safe_labels = dict(parameter_labels) if parameter_labels else {}
        business_summary = cls.render_approval_summary(approval_summary_template, safe_args)
        formatted, hidden_count = cls.project_whitelisted_fields(safe_args, safe_labels)
        return ApprovalCardProjection(
            display_name=display_name,
            business_summary=business_summary,
            formatted_arguments=formatted,
            hidden_argument_count=hidden_count,
        )

    @classmethod
    def resolve_display_name(
        cls,
        *,
        tool_id: str | None,
        tool_kind: str | None,
        model_name: str | None,
        meta_display_name: str | None = None,
    ) -> str | None:
        if (tool_kind or "").lower() != "mcp":
            if tool_id and tool_id in cls.BUILTIN_DISPLAY_NAMES:
                return cls.BUILTIN_DISPLAY_NAMES[tool_id]
            if model_name and model_name in cls.BUILTIN_DISPLAY_NAMES:
                return cls.BUILTIN_DISPLAY_NAMES[model_name]
        return meta_display_name

    @classmethod
    def render_approval_summary(
        cls,
        template: str | None,
        arguments: Mapping[str, Any] | None = None,
    ) -> str | None:
        """使用纯正则 {key} 字典查表安全渲染审批摘要，严禁使用 str.format 防止格式化注入。"""
        if not template or not template.strip():
            return None
        cleaned = cls._sanitize_display_text(template).strip()
        if not cleaned:
            return None
        safe_args = arguments or {}

        def _replace(match: re.Match[str]) -> str:
            key = match.group(1)
            if key in safe_args:
                return cls.format_argument_value(safe_args[key])
            return match.group(0)

        rendered = _SUMMARY_PLACEHOLDER_RE.sub(_replace, cleaned)
        return cls._truncate_text(rendered, cls.MAX_APPROVAL_SUMMARY_RENDERED_CHARS)

    @classmethod
    def project_whitelisted_fields(
        cls,
        payload: Mapping[str, Any] | None,
        labels: Mapping[str, str] | None = None,
    ) -> tuple[list[FormattedToolArgument], int]:
        """按白名单标签映射严格投影可读字段，未映射字段仅计入隐藏计数绝不透出原键名。"""
        if not payload:
            return [], 0
        safe_labels = labels or {}
        formatted: list[FormattedToolArgument] = []
        for key, label in safe_labels.items():
            if key in payload:
                formatted.append(
                    FormattedToolArgument(
                        key=key,
                        label=label,
                        value=cls.format_argument_value(payload[key]),
                    )
                )
        hidden_count = sum(1 for key in payload if key not in safe_labels)
        return formatted, hidden_count

    @classmethod
    def project_whitelisted_results(
        cls,
        outcome_data: Mapping[str, Any] | None,
        result_labels: Mapping[str, str] | None = None,
    ) -> list[FormattedToolArgument]:
        """按 result_labels 白名单精确抽取 MCP 结果字段，绝不透出未命中字段或原始文本。"""
        if not result_labels or not outcome_data:
            return []
        target_mapping: Mapping[str, Any] | None = None
        structured = outcome_data.get("structured")
        if isinstance(structured, Mapping):
            target_mapping = {str(k): v for k, v in structured.items()}
        elif isinstance(outcome_data.get("text"), str) and outcome_data["text"].strip():
            try:
                parsed = json.loads(outcome_data["text"])
                if isinstance(parsed, dict):
                    target_mapping = {str(k): v for k, v in parsed.items()}
            except (json.JSONDecodeError, TypeError):
                target_mapping = None
        if not target_mapping:
            return []
        items, _ = cls.project_whitelisted_fields(target_mapping, result_labels)
        return items

    @classmethod
    def format_argument_value(cls, value: Any) -> str:
        """将工具原始 JSON 参数值格式化为面向业务用户的安全可读文本。"""
        if value is None:
            return "无"
        if isinstance(value, bool):
            return "是" if value else "否"
        if isinstance(value, (int, float)):
            return str(value)
        if isinstance(value, str):
            return cls._truncate_text(
                cls._sanitize_display_text(value),
                cls.MAX_FORMATTED_ARGUMENT_VALUE_CHARS,
            )
        if isinstance(value, Sequence) and not isinstance(value, (str, bytes, bytearray)):
            if not value:
                return "无"
            if all(item is None or isinstance(item, (bool, int, float, str)) for item in value):
                joined = "、".join(cls.format_argument_value(item) for item in value)
                return cls._truncate_text(joined, cls.MAX_FORMATTED_ARGUMENT_VALUE_CHARS)
            try:
                compact = json.dumps(list(value), ensure_ascii=False)
            except TypeError:
                compact = str(value)
            return cls._truncate_text(
                cls._sanitize_display_text(compact),
                cls.MAX_FORMATTED_ARGUMENT_VALUE_CHARS,
            )
        if isinstance(value, Mapping):
            if not value:
                return "无"
            try:
                compact = json.dumps(dict(value), ensure_ascii=False)
            except TypeError:
                compact = str(value)
            return cls._truncate_text(
                cls._sanitize_display_text(compact),
                cls.MAX_FORMATTED_ARGUMENT_VALUE_CHARS,
            )
        return cls._truncate_text(
            cls._sanitize_display_text(str(value)),
            cls.MAX_FORMATTED_ARGUMENT_VALUE_CHARS,
        )

    @staticmethod
    def format_arguments(
        arguments: Mapping[str, Any] | None,
        labels: Mapping[str, str] | None = None,
    ) -> tuple[list[FormattedToolArgument], int]:
        """兼容旧调用签名：无 labels 时直接展示键值，有 labels 时按白名单投影。"""
        if not arguments:
            return [], 0
        if not labels:
            items = [
                FormattedToolArgument(
                    key=str(k),
                    label=str(k),
                    value=ToolApprovalFormatter.format_argument_value(v),
                )
                for k, v in arguments.items()
            ]
            return items, 0
        return ToolApprovalFormatter.project_whitelisted_fields(arguments, labels)

    @staticmethod
    def _sanitize_display_text(text: str) -> str:
        if not text:
            return ""
        out: list[str] = []
        for ch in text:
            if ch in ("\r", "\n", "\t"):
                out.append(" ")
            elif ord(ch) < 32 or ord(ch) == 127:
                continue
            else:
                out.append(ch)
        return "".join(out)

    @staticmethod
    def _truncate_text(text: str, max_chars: int) -> str:
        if len(text) <= max_chars:
            return text
        return text[: max(0, max_chars - 3)] + "..."
