"""带明确内容类型的持久 Agent 事件契约。"""

from __future__ import annotations

from datetime import datetime
from typing import Annotated, Literal, TypeAlias

from pydantic import Field, JsonValue, StrictInt, StrictStr, field_validator, model_validator

from .entities import AgentEventType, AgentInstanceState, AgentTaskState, InputRequestState, OperationState, RunState, WaitKind
from .json_mapping import StrictJsonModel


class AgentEventPayload(StrictJsonModel):
    """事件内容基类，拒绝未声明字段。"""

    @model_validator(mode="after")
    def validate_text_fields(self) -> AgentEventPayload:
        """拒绝空白事件身份，同时完整保留 message 文本片段。"""
        for field_name, value in self.__dict__.items():
            if field_name != "content" and type(value) is str and not value.strip():
                raise ValueError("agent_event_text_required")
        return self


class RunStateEvent(AgentEventPayload):
    kind: Literal["run_state"]
    previous: RunState | None
    current: RunState


class AgentStateEvent(AgentEventPayload):
    kind: Literal["agent_state"]
    agent_id: StrictStr
    previous: AgentInstanceState | None
    current: AgentInstanceState


class TaskStateEvent(AgentEventPayload):
    kind: Literal["task_state"]
    task_id: StrictStr
    agent_id: StrictStr
    generation: Annotated[StrictInt, Field(ge=1)]
    previous: AgentTaskState | None
    current: AgentTaskState
    result_ref: StrictStr | None = None
    error_code: StrictStr | None = None


class OperationEvent(AgentEventPayload):
    kind: Literal["operation"]
    operation_id: StrictStr
    agent_id: StrictStr
    task_id: StrictStr | None
    generation: Annotated[StrictInt, Field(ge=1)]
    state: OperationState
    admission_id: StrictStr | None = None
    result_ref: StrictStr | None = None


class WaitEvent(AgentEventPayload):
    kind: Literal["wait"]
    wait_id: StrictStr
    owner_id: StrictStr
    generation: Annotated[StrictInt, Field(ge=1)]
    wait_kind: WaitKind
    task_ids: tuple[StrictStr, ...] = ()
    approval_id: StrictStr | None = None
    input_request_id: StrictStr | None = None

    @model_validator(mode="after")
    def validate_wait_reference(self) -> WaitEvent:
        """确保等待事件的目标引用与等待类型匹配。"""
        if self.wait_kind is WaitKind.AGENTS:
            if not self.task_ids or self.approval_id or self.input_request_id:
                raise ValueError("agent_wait_event_reference_mismatch")
        elif self.wait_kind is WaitKind.APPROVAL:
            if not self.approval_id or self.task_ids or self.input_request_id:
                raise ValueError("approval_wait_event_reference_mismatch")
        elif not self.input_request_id or self.task_ids or self.approval_id:
            raise ValueError("input_wait_event_reference_mismatch")
        if any(not item.strip() for item in self.task_ids):
            raise ValueError("agent_wait_event_task_id_empty")
        return self


class InputEvent(AgentEventPayload):
    kind: Literal["input"]
    request_id: StrictStr
    agent_id: StrictStr
    task_id: StrictStr | None
    state: InputRequestState
    message: StrictStr | None = None

class MessageEvent(AgentEventPayload):
    kind: Literal["message"]
    message_id: StrictStr
    agent_id: StrictStr
    task_id: StrictStr | None
    sequence: Annotated[StrictInt, Field(ge=1)]
    role: StrictStr
    content: StrictStr | dict[str, JsonValue]
    model_invocation_id: StrictStr | None = None
    attempt: Annotated[StrictInt, Field(ge=1)] | None = None


AgentEventContent: TypeAlias = Annotated[
    RunStateEvent | AgentStateEvent | TaskStateEvent | OperationEvent | WaitEvent | InputEvent | MessageEvent,
    Field(discriminator="kind"),
]


_EVENT_CONTENT_KINDS: dict[AgentEventType, frozenset[str]] = {
    AgentEventType.RUN_STATE_CHANGED: frozenset({"run_state"}),
    AgentEventType.AGENT_CREATED: frozenset({"agent_state"}),
    AgentEventType.AGENT_STATE_CHANGED: frozenset({"agent_state"}),
    AgentEventType.TASK_QUEUED: frozenset({"task_state"}),
    AgentEventType.TASK_STATE_CHANGED: frozenset({"task_state"}),
    AgentEventType.OPERATION_RECORDED: frozenset({"operation"}),
    AgentEventType.OPERATION_ADMITTED: frozenset({"operation"}),
    AgentEventType.OPERATION_STATE_CHANGED: frozenset({"operation"}),
    AgentEventType.WAIT_REGISTERED: frozenset({"wait"}),
    AgentEventType.INPUT_REQUESTED: frozenset({"input"}),
    AgentEventType.INPUT_ANSWERED: frozenset({"input"}),
    AgentEventType.MESSAGE_RECEIVED: frozenset({"message"}),
    AgentEventType.MESSAGE_CONSUMED: frozenset({"message"}),
    AgentEventType.TOOL_RESULT: frozenset({"operation"}),
    AgentEventType.MODEL_MESSAGE_DELTA: frozenset({"message"}),
    AgentEventType.MODEL_MESSAGE_COMPLETED: frozenset({"message"}),
    AgentEventType.MODEL_MESSAGE_INTERRUPTED: frozenset({"message"}),
}


class AgentEventEnvelope(StrictJsonModel):
    """带稳定排序身份和按事件类型校验内容的持久事件信封。"""

    schema_version: Literal[1] = 1
    event_id: StrictStr
    transition_id: StrictStr
    session_id: StrictStr
    run_id: StrictStr
    session_seq: Annotated[StrictInt, Field(ge=1)]
    occurred_at: datetime
    event_type: AgentEventType
    content: AgentEventContent

    @field_validator("schema_version", mode="before")
    @classmethod
    def require_schema_version_one(cls, value: object) -> object:
        """拒绝 bool 冒充事件 schema 版本整数。"""
        if type(value) is not int or value != 1:
            raise ValueError("agent_event_schema_version_invalid")
        return value

    @model_validator(mode="after")
    def validate_content_kind(self) -> AgentEventEnvelope:
        """验证信封身份以及事件名称和内容 family 的对应关系。"""
        if not all(
            value.strip()
            for value in (self.event_id, self.transition_id, self.session_id, self.run_id)
        ):
            raise ValueError("agent_event_identity_required")
        allowed = _EVENT_CONTENT_KINDS[self.event_type]
        if self.content.kind not in allowed:
            raise ValueError("agent_event_content_type_mismatch")
        return self


__all__ = [
    "AgentEventContent",
    "AgentEventEnvelope",
    "AgentStateEvent",
    "InputEvent",
    "MessageEvent",
    "OperationEvent",
    "RunStateEvent",
    "TaskStateEvent",
    "WaitEvent",
]
