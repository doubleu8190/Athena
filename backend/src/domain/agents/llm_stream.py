"""不依赖供应商 SDK 的 Agent 模型流事件。"""

from __future__ import annotations

from dataclasses import dataclass
from enum import StrEnum
from typing import TypeAlias


class StreamFinishReason(StrEnum):
    """供应商返回的模型流结束原因。"""

    STOP = "stop"
    TOOL_CALLS = "tool_calls"
    LENGTH = "length"
    FILTERED = "filtered"
    UNKNOWN = "unknown"


@dataclass(frozen=True, slots=True)
class TextDelta:
    """模型返回的一段普通文字。"""

    text: str


@dataclass(frozen=True, slots=True)
class ToolCallDelta:
    """模型逐步返回的某个工具调用片段。"""

    index: int
    tool_call_id: str | None = None
    name_fragment: str | None = None
    arguments_fragment: str | None = None

    def __post_init__(self) -> None:
        """拒绝负调用序号和空片段。"""
        if self.index < 0:
            raise ValueError("agent_tool_call_index_invalid")
        for value in (self.tool_call_id, self.name_fragment, self.arguments_fragment):
            if value == "":
                raise ValueError("agent_tool_call_fragment_empty")


@dataclass(frozen=True, slots=True)
class StreamEnd:
    """模型流正常结束标记；仅 stop 表示最终文字轮完成。"""

    reason: StreamFinishReason


AgentLLMStreamEvent: TypeAlias = TextDelta | ToolCallDelta | StreamEnd


def stream_end_allows_tool_execution(
    reason: StreamFinishReason, *, all_calls_complete: bool
) -> bool:
    """判断供应商流结束事件是否允许执行已收集的完整工具调用。

    参数：``reason`` 是供应商结束原因；``all_calls_complete`` 表示每个调用 ID、
    工具名和参数 JSON 均已完整收集且通过解析。
    返回：仅完整 tool_calls 结束可进入工具校验和执行。
    异常：无预期业务异常。
    """
    return reason is StreamFinishReason.TOOL_CALLS and all_calls_complete


__all__ = [
    "AgentLLMStreamEvent",
    "StreamEnd",
    "StreamFinishReason",
    "TextDelta",
    "ToolCallDelta",
    "stream_end_allows_tool_execution",
]
