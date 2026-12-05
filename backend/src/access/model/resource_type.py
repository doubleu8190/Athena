"""受控资源类型枚举（对应 ResourceType.java）。"""

from __future__ import annotations

from enum import StrEnum


class ResourceType(StrEnum):
    KNOWLEDGE_BASE = "knowledge_base"
    SKILL = "skill"
    MCP_SERVER = "mcp_server"
    SUBAGENT = "subagent"
